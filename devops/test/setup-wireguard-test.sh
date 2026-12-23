#!/usr/bin/env bash
# End-to-end test of setup-wireguard.sh in Docker. No real server is involved.
#
#   devops/test/setup-wireguard-test.sh [base image]   ubuntu:24.04 (default) or ubuntu:22.04
#   KEEP=1 ...                                         keep the containers for a look around
#
# Needs Docker with WireGuard in its kernel, and internet access for apt. The network 203.0.113.0/24 plays the internet:
# entry server .10, exit server .20 (its interface is named ens3), clients .30 and .31, a spare server .40, and a
# website .50 that returns the IP of its visitor and is also the DHCP server. The servers use strict rp_filter, and the
# entry server has ufw turned on.
set -euo pipefail

cd "$(dirname "$0")/../.."
BASE="${1:-ubuntu:24.04}"
P=wgsetup-test
IMAGE="$P:$(echo "$BASE" | tr ':' '-')"
NET=203.0.113
A=$NET.10 B=$NET.20 SPARE=$NET.40 WEB=$NET.50
TMP=$(mktemp -d)

on() { local container=$1; shift; docker exec -i "$P-$container" "$@"; }
sh_on() { docker exec -i "$P-$1" bash -c "$2"; }
cleanup() {
    docker rm -f -v "$P-entry" "$P-exit" "$P-client" "$P-client2" "$P-spare" "$P-web" > /dev/null 2>&1 || true
    docker network rm "$P" > /dev/null 2>&1 || true
}
finish() {
    local code=$?
    if [ "$code" -ne 0 ]; then echo "--- last output of the setup:"; tail -n 30 "$TMP/out" 2> /dev/null || true; fi
    [ -z "${SSH_AGENT_PID:-}" ] || kill "$SSH_AGENT_PID" 2> /dev/null || true
    [ "${KEEP:-0}" = 1 ] || cleanup
    rm -rf "${TMP:?}"
    exit "$code"
}
trap finish EXIT
ok() { echo "ok   $*"; }
bad() { echo "FAIL $*"; exit 1; }
expect() { local name=$1; shift; if "$@" > /dev/null 2>&1; then ok "$name"; else bad "$name"; fi; }
is() { [ "$2" = "$3" ] || bad "$1: '$2' instead of '$3'"; ok "$1"; }

# The script under test, run with the system bash (3.2 on macOS)
run() { PATH="$TMP/bin:$PATH" YES=1 CHECK_URL="http://$WEB/" /bin/bash devops/setup-wireguard.sh "$@" > "$TMP/out" 2>&1 < /dev/null; }
fails_with() {
    local name=$1 text=$2; shift 2
    if run "$@"; then bad "$name: it succeeded"; fi
    grep -qF "$text" "$TMP/out" || bad "$name: no message '$text'"
    ok "$name"
}
get() { on "$1" curl -fsS --max-time 6 "$2" 2> /dev/null; }
# Result of a TCP connection: open, dropped (no answer) or refused (also "unreachable"); container, address, port
tcp() {
    local out code=0
    out=$(on "$1" timeout 4 bash -c "< /dev/tcp/$2/$3" 2>&1) || code=$?
    case "$code:$out" in
        0:*) echo open ;;
        124:*) echo dropped ;;
        *refused* | *unreachable* | *"No route"*) echo refused ;;
        *) echo "error $code: $out" ;;
    esac
}
# In front of and behind the rules: a connection that they block works without the jump to them
blocked_by() { # name, server, built-in chain, expected result, connection
    local name=$1 server=$2 chain=$3 result=$4; shift 4
    is "$name" "$(tcp "$@")" "$result"
    sh_on "$server" "iptables -D $chain -j WGCHAIN-$chain"
    is "... only because of the rule" "$(tcp "$@")" open
    sh_on "$server" "iptables -I $chain -j WGCHAIN-$chain"
}
sees_exit() { [ "$(get client "http://$WEB/")" = "$B" ]; }
# A server notices only after about 15 seconds that the other one was restarted
wait_for_vpn() { for _ in $(seq 1 30); do sees_exit && return; sleep 1; done; return 1; }
state() { sh_on entry 'cat /etc/wireguard/*.conf | sha256sum; cat /sys/class/net/wg[01]/ifindex'; sh_on exit 'sha256sum < /etc/wireguard/wg0.conf; cat /sys/class/net/wg0/ifindex'; }
wait_boot() { for _ in $(seq 1 60); do sh_on "$1" 'systemctl is-active -q ssh' 2> /dev/null && return; sleep 1; done; bad "$1 doesn't boot"; }

# ---------- servers ----------
cleanup
docker build -q --load --build-arg "BASE=$BASE" -t "$IMAGE" devops/test > /dev/null
docker network create --subnet "$NET.0/24" "$P" > /dev/null
ssh-keygen -q -t ed25519 -N '' -f "$TMP/key"
server() { # name, ip, interface
    docker run -d --name "$P-$1" --privileged --cgroupns=private --tmpfs /run --tmpfs /tmp -p 127.0.0.1::22 \
        --sysctl net.ipv4.conf.all.rp_filter=1 --sysctl net.ipv4.conf.default.rp_filter=1 --sysctl net.ipv4.ip_forward=0 \
        --network "name=$P,ip=$2,driver-opt=com.docker.network.endpoint.ifname=$3" "$IMAGE" > /dev/null
}
server entry $A eth0; server exit $B ens3; server client $NET.30 eth0; server client2 $NET.31 eth0; server spare $SPARE eth0
docker run -d --name "$P-web" --cap-add NET_ADMIN --network "$P" --ip $WEB python:3-alpine python -c '
import http.server
class H(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        body = b"x" * 3000000 if self.path == "/big" else (self.client_address[0] + "\n").encode()
        self.send_response(200); self.send_header("Content-Length", str(len(body))); self.end_headers(); self.wfile.write(body)
http.server.ThreadingHTTPServer(("", 80), H).serve_forever()' > /dev/null
docker exec "$P-web" ip addr add 169.254.169.254/32 dev lo

mkdir "$TMP/bin"
printf '#!/bin/sh\nexec %s -F "%s" "$@"\n' "$(command -v ssh)" "$TMP/ssh_config" > "$TMP/bin/ssh"; chmod +x "$TMP/bin/ssh"
# Docker gives a container another host port when it restarts
write_ssh_config() {
    local name port
    : > "$TMP/ssh_config"; : > "$TMP/known_hosts"
    for name in entry:$A exit:$B client:$NET.30 spare:$SPARE; do
        port=$(docker port "$P-${name%%:*}" 22 | head -n 1); port=${port##*:}
        printf 'Host %s\n ForwardAgent yes\n HostName 127.0.0.1\n Port %s\n IdentityFile %s\n IdentitiesOnly yes\n UserKnownHostsFile %s\n' \
            "${name#*:}" "$port" "$TMP/key" "$TMP/known_hosts" >> "$TMP/ssh_config"
        for _ in $(seq 1 20); do ssh-keyscan -p "$port" 127.0.0.1 2> /dev/null > "$TMP/scan" && [ -s "$TMP/scan" ] && break; sleep 1; done
        cat "$TMP/scan" >> "$TMP/known_hosts"
    done
}
for name in entry exit client client2 spare; do
    wait_boot "$name"
    on "$name" install -d -m 700 /root/.ssh
    on "$name" sh -c 'cat > /root/.ssh/authorized_keys; chmod 600 /root/.ssh/authorized_keys' < "$TMP/key.pub"
done
write_ssh_config
eval "$(ssh-agent -s)" > /dev/null
ssh-add -q "$TMP/key"
on entry sh -c 'cat > /root/.ssh/rc' <<< 'echo "${SSH_AUTH_SOCK:-none}" >> /root/agent.log'
for name in client client2 entry; do
    sh_on "$name" 'apt-get -qq update; apt-get -qq -y install --no-install-recommends iptables curl' > /dev/null 2>&1
done
for name in client client2; do on "$name" apt-get -qq -y install --no-install-recommends wireguard-tools > /dev/null 2>&1; done
sh_on entry 'apt-get -qq -y install --no-install-recommends ufw > /dev/null 2>&1; ufw allow 22/tcp && ufw --force enable' > /dev/null
echo "== $BASE"

# ---------- before the setup ----------
run check $A $B || bad "check on fresh servers"
expect "check changes nothing" sh_on exit '[ ! -e /etc/wireguard ] && ! command -v wg'
sh_on spare 'cp /etc/os-release /root/; sed -i "s/^ID=.*/ID=debian/; s/^VERSION_ID=.*/VERSION_ID=12/" /etc/os-release'
fails_with "another system is refused" "unsupported system 'debian 12': Ubuntu 22.04 or 24.04 is needed" $A $SPARE
sh_on spare 'cat /root/os-release > /etc/os-release'
CLIENT_SUBNET=203.0.0.0/16 fails_with "an overlapping subnet is refused" "overlaps with the route" $A $B

sh_on entry "iptables -I OUTPUT -p udp -d $B --dport 80 -j DROP"
fails_with "a failure midway is reported" "no handshake with the exit server" $A $B
expect "clients are not served by a half-built chain" sh_on entry '[ ! -e /etc/wireguard/wg0.conf ] && ! ip link show wg0'
expect "... and the entry server is already protected from the exit server" sh_on entry 'ip link show wg1 && iptables -C INPUT -j WGCHAIN-INPUT'
waiting_key=$(sh_on entry 'wg pubkey < /etc/wireguard/wg0.key')
sh_on entry "iptables -D OUTPUT -p udp -d $B --dport 80 -j DROP"
on entry touch /etc/wireguard/wg0.conf.wgtmp.abcdef

# ---------- setup ----------
run $A $B || bad "setup"
ok "setup after the failed one"
grep -qF "Websites see the clients as $B" "$TMP/out" || bad "exit IP in the output"
expect "the key of the failed setup is reused and printed" grep -qxF "VPN_PUBLIC_KEY=$waiting_key" "$TMP/out"
{ sh_on entry 'cat /etc/wireguard/*.conf'; sh_on exit 'cat /etc/wireguard/*.conf'; } \
    | awk '$1 == "PrivateKey" { print $3 }' > "$TMP/private"
[ "$(sort -u "$TMP/private" | wc -l)" -eq 3 ] || bad "three different private keys"
if grep -qFf "$TMP/private" "$TMP/out"; then bad "private keys are printed"; fi
ok "private keys are not printed"
for name in entry exit; do
    on "$name" journalctl --no-pager > "$TMP/journal"
    grep -q 'WireGuard via wg-quick' "$TMP/journal" || bad "$name: the journal is not readable"
    if grep -qFf "$TMP/private" "$TMP/journal"; then bad "$name: private keys are in the journal"; fi
    ok "$name: private keys are not in the journal"
done
is "the ssh agent is not forwarded" "$(on entry sort -u /root/agent.log)" none
"$TMP/bin/ssh" root@$A true
expect "... although the ssh configuration asks for it (checks the test itself)" on entry grep -q /tmp/ /root/agent.log
on entry rm /root/.ssh/rc
for name in entry exit; do
    expect "$name: only root can read /etc/wireguard" sh_on "$name" \
        '[ "$(stat -c %a /etc/wireguard)" = 700 ] && [ -z "$(find /etc/wireguard -type f -perm /077)" ] && ! ls /etc/wireguard/*.key'
done
expect "the test client is removed" sh_on entry '[ -z "$(wg show wg0 peers)" ] && ! ip netns | grep wgcheck'
expect "ufw allows the port" sh_on entry "ufw status | grep '^80/udp.*ALLOW'"

# Clients, in the way the app adds them
add_client() { # container, address
    local key
    key=$(sh_on "$1" 'umask 077; wg genkey | tee /etc/wireguard/key | wg pubkey')
    printf '# BEGIN_PEER 0_%s\n[Peer]\nPublicKey = %s\nAllowedIPs = %s/32\n# END_PEER 0_%s\n' "$1" "$key" "$2" "$1" \
        | on entry sh -c 'cat >> /etc/wireguard/wg0.conf'
    on entry wg set wg0 peer "$key" allowed-ips "$2/32"
    sh_on "$1" "ip route add $NET.0/25 dev eth0 metric 1; ip link add wg0 type wireguard; ip addr add $2/32 dev wg0
        wg set wg0 private-key /etc/wireguard/key peer $(on entry wg show wg0 public-key) endpoint $A:80 allowed-ips 0.0.0.0/0 persistent-keepalive 5
        ip link set wg0 mtu 1420 up; ip route add $A/32 dev eth0; ip route add $NET.1/32 dev eth0; ip route del $NET.0/25; ip route del $NET.0/24
        ip route replace default dev wg0"
}
add_client client 10.0.0.2
add_client client2 10.0.0.3

# ---------- traffic ----------
expect "a client exits with the IP of the exit server" sees_exit
is "... and another client too" "$(get client2 "http://$WEB/")" "$B"
expect "large downloads work with the client MTU 1420" get client "http://$WEB/big"
sh_on entry 'iptables -t mangle -D FORWARD -j WGCHAIN-MSS'
code=0; get client "http://$WEB/big" > /dev/null || code=$?
is "... and time out without the MSS rule (checks the test itself)" "$code" 28
sh_on entry 'iptables -t mangle -I FORWARD -j WGCHAIN-MSS'
is "the entry server uses its own IP" "$(get entry "http://$WEB/")" "$A"
expect "the check of monitor.sh works" on entry curl -fsS -o /dev/null --max-time 5 --interface 'if!wg1' "http://$WEB/"
on exit ip route add 169.254.169.254 via $WEB
blocked_by "clients don't reach the metadata service" exit FORWARD refused client 169.254.169.254 80
blocked_by "clients don't reach the exit server itself" exit INPUT dropped client 10.1.0.2 22
blocked_by "clients don't reach the public IP of the exit server" exit INPUT dropped client $B 22
is "a client is reachable from the entry server" "$(tcp entry 10.0.0.3 22)" open
is "... but not from another client" "$(tcp client 10.0.0.3 22)" refused

# A hostile exit server: it sends everything into the tunnel, and the website knows the way back
hostile() {
    sh_on exit "wg set wg0 peer $(on entry wg show wg1 public-key) allowed-ips $1; ip route $2 $WEB/32 dev wg0"
    docker exec "$P-web" ip route "$2" 10.1.0.0/24 via $A
}
sh_on entry 'iptables -P FORWARD ACCEPT'   # ufw drops by default: from here on, only the rules of the setup protect
hostile 0.0.0.0/0 add
blocked_by "the exit server can't connect to the entry server" entry INPUT dropped exit 10.1.0.1 22
blocked_by "the exit server can't connect to the network of the entry server" entry FORWARD dropped exit $WEB 80
on entry systemctl stop wg-quick@wg0
blocked_by "wg0 stopped: the exit server can't connect to the entry server" entry INPUT dropped exit 10.1.0.1 22
blocked_by "wg0 stopped: the exit server can't connect to its network" entry FORWARD dropped exit $WEB 80
on entry systemctl start wg-quick@wg0
hostile 10.1.0.1/32 del
expect "a client connects again" wait_for_vpn

# A neighbour of the servers forges an address of the VPN; without rp_filter, which would hide the rule
forged() { # server, forged address, address of the server
    docker exec "$P-web" sh -c "ip addr add $2/32 dev lo; ip route add $NET.40 via $3"
    sh_on spare 'timeout 5 tcpdump -i eth0 -nn -c 1 "icmp[icmptype] = icmp-echo" 2> /dev/null' > "$TMP/forged" &
    local capture=$!
    sleep 2
    docker exec "$P-web" ping -I "$2" -c 2 -W 1 $NET.40 > /dev/null 2>&1 || true
    wait "$capture" || true
    docker exec "$P-web" sh -c "ip addr del $2/32 dev lo; ip route del $NET.40"
    if grep -q "echo request" "$TMP/forged"; then echo forwarded; else echo dropped; fi
}
for case in "exit 10.1.0.1 $B" "entry 10.0.0.2 $A"; do
    read -r name forged_ip server_ip <<< "$case"
    sh_on "$name" 'for f in /proc/sys/net/ipv4/conf/*/rp_filter; do echo 0 > "$f"; done'
    is "$name: forged packets of a neighbour are dropped" "$(forged "$name" "$forged_ip" "$server_ip")" dropped
    sh_on "$name" 'iptables -D FORWARD -j WGCHAIN-FORWARD; iptables -P FORWARD ACCEPT'
    is "... only because of the rule" "$(forged "$name" "$forged_ip" "$server_ip")" forwarded
    sh_on "$name" 'iptables -I FORWARD -j WGCHAIN-FORWARD
        for f in all default wg0 eth0 ens3; do [ ! -e /proc/sys/net/ipv4/conf/$f ] || echo 1 > /proc/sys/net/ipv4/conf/$f/rp_filter; done
        [ ! -e /proc/sys/net/ipv4/conf/wg1 ] || echo 2 > /proc/sys/net/ipv4/conf/wg1/rp_filter'
done

# ---------- kill switch ----------
leaks() { # name; the entry server itself connects to port 81 to prove that the capture works
    sh_on entry 'rm -f /run/leak.pcap; timeout 9 tcpdump -i eth0 -nn -U -w /run/leak.pcap "ip and (net 10.0.0.0/24 or host '$WEB')" > /dev/null 2>&1' &
    local capture=$! result
    sleep 2
    tcp entry $WEB 81 > /dev/null
    result=$(tcp client $WEB 80)
    on client ping -c 2 -W 1 $WEB > /dev/null 2>&1 || true
    wait "$capture" || true
    is "$1: clients have no internet" "$result" refused
    [ -n "$(sh_on entry 'tcpdump -nn -r /run/leak.pcap port 81 2> /dev/null')" ] || bad "$1: the capture doesn't work"
    is "$1: nothing leaves the entry server" "$(sh_on entry 'tcpdump -nn -r /run/leak.pcap not port 81 2> /dev/null')" ""
}
on entry systemctl stop wg-quick@wg1
leaks "wg1 stopped"
sh_on entry 'iptables -D FORWARD -j WGCHAIN-FORWARD'
leaks "wg1 stopped, only the routing rule"
sh_on entry 'iptables -I FORWARD -j WGCHAIN-FORWARD; ip rule del iif wg0 lookup 51820'
leaks "wg1 stopped, only the firewall"
on entry systemctl start wg-quick@wg1
expect "wg1 started: the routing rule is back and clients are online" wait_for_vpn

# ---------- one interface of the entry server stops while the other one starts ----------
rules() { # all, none or some of the rules
    sh_on entry 'n=0
        for r in "filter FORWARD WGCHAIN-FORWARD" "filter INPUT WGCHAIN-INPUT" "mangle FORWARD WGCHAIN-MSS" "nat POSTROUTING WGCHAIN-NAT"; do
            set -- $r; iptables -t $1 -C $2 -j $3 > /dev/null 2>&1 && n=$((n + 1)); done
        ip rule | grep -q "iif wg0 .*lookup 51820" && n=$((n + 1))
        ip route show table 51820 | grep -q "^unreachable default" && n=$((n + 1))
        case $n in 6) echo all ;; 0) echo none ;; *) echo some ;; esac'
}
for case in "wg0 wg1" "wg1 wg0"; do
    read -r starting stopping <<< "$case"
    on entry systemctl stop "wg-quick@$starting"
    sh_on entry "cp -p /etc/wireguard/$starting.conf /root/; sed -i '/^PreUp/a PreUp = sleep 6' /etc/wireguard/$starting.conf
        systemctl start --no-block wg-quick@$starting; sleep 2; systemctl stop wg-quick@$stopping"
    is "$stopping stops while $starting starts: the rules are gone for now (checks the test itself)" "$(rules)" none
    expect "... $starting starts" sh_on entry "for i in \$(seq 1 20); do systemctl is-active -q wg-quick@$starting && exit; sleep 1; done; exit 1"
    is "... and all rules are back" "$(rules)" all
    on entry mv "/root/$starting.conf" /etc/wireguard/
    on entry systemctl stop "wg-quick@$starting"
    is "... and gone when both are stopped" "$(rules)" none
    on entry systemctl start wg-quick@wg0 wg-quick@wg1
done
expect "clients are online again" wait_for_vpn

# ---------- systemd-networkd ----------
# Like a cloud server, with addresses from DHCP. With a read-only /sys it works without udev, as in a container.
docker exec "$P-web" apk add -q dnsmasq
docker exec "$P-web" dnsmasq --port=0 --dhcp-range=$NET.0,static --dhcp-option=3,$NET.1 \
    --dhcp-host="$(on entry cat /sys/class/net/eth0/address),$A"
for name in 1 2; do # 1: without the file, to prove that the test detects the problem
    if [ "$name" = 1 ]; then on entry mv /etc/systemd/networkd.conf.d/50-wireguard-chain.conf /root/; fi
    sh_on entry 'mount -o remount,bind,ro /sys; systemctl unmask systemd-networkd > /dev/null 2>&1
        printf "[Match]\nName=eth0\n[Network]\nDHCP=ipv4\n" > /etc/systemd/network/10-eth0.network
        systemctl start systemd-networkd; for i in $(seq 1 20); do networkctl status eth0 | grep -q "State: routable (configured)" && break; sleep 1; done'
    if [ "$name" = 1 ]; then
        on entry networkctl reconfigure eth0; sleep 5
        is "systemd-networkd removes the routing rule by default (checks the test itself)" "$(sh_on entry 'ip rule | grep -c "iif wg0"' || true)" 0
        sh_on entry 'systemd-run -q --unit=address-monitor sh -c "ip monitor address route > /run/address.log"'; sleep 1
        run $A $B || bad "setup while systemd-networkd is running"
        on entry systemctl stop address-monitor
        expect "the setup restarts it, without losing the address or the default route" sh_on entry '[ -s /run/address.log ] && ! grep -E "Deleted.*(eth0|default)" /run/address.log'
        expect "... and it works with the new settings" sh_on entry "systemctl is-active systemd-networkd
            grep ManageForeign /etc/systemd/networkd.conf.d/50-wireguard-chain.conf && ip -4 addr show dev eth0 | grep -F $A/ && ip route | grep default"
    fi
done
on entry networkctl reconfigure eth0; sleep 5
expect "... and then the routing rule and the unreachable route stay" sh_on entry 'ip rule | grep "iif wg0" && ip route show table 51820 | grep unreachable'
expect "... and clients stay online" wait_for_vpn
sh_on entry 'systemctl stop systemd-networkd.socket systemd-networkd; systemctl mask systemd-networkd > /dev/null 2>&1; rm /etc/systemd/network/10-eth0.network
    ip addr replace '$A/24' dev eth0; ip route replace default via '$NET.1   # stopping it, unlike restarting, gives up the DHCP lease

# ---------- repeated setup ----------
sh_on entry 'iptables -D FORWARD -j WGCHAIN-FORWARD; iptables -t mangle -D FORWARD -j WGCHAIN-MSS'
before=$(state)
run $A $B || bad "repeated setup"
[ "$(state)" = "$before" ] || bad "repeated setup: a configuration changed or an interface was recreated"
ok "repeated setup: same files with the clients in them, no interface restarted"
expect "repeated setup: firewall rules repaired" sh_on entry 'iptables -C FORWARD -j WGCHAIN-FORWARD && iptables -t mangle -C FORWARD -j WGCHAIN-MSS'
expect "repeated setup: rules not duplicated" sh_on entry '[ "$(iptables -S FORWARD | grep -c WGCHAIN)" = 1 ] && [ "$(ip rule | grep -c "iif wg0")" = 1 ]'
expect "clients still connected" sees_exit
run verify $A $B || bad "verify"
ok "verify"
fails_with "swapped IPs are refused" "are the two IPs swapped" $B $A
fails_with "another exit server is refused" "to replace it, see SETUP.md" $A $SPARE
CLIENT_SUBNET=10.7.0.0/24 fails_with "another client subnet is refused" "doesn't match CLIENT_SUBNET" $A $B
TUNNEL_SUBNET=10.8.0.0/24 fails_with "another tunnel subnet is refused" "doesn't match TUNNEL_SUBNET" $A $B
fails_with "remove refuses another exit server" "uses another exit server" remove $A $SPARE
fails_with "remove refuses another entry server" "belongs to another entry server" remove $SPARE $B
is "... and changes nothing" "$(state)" "$before"

# Interfaces deleted behind the back of systemd
on entry ip link del wg0
on exit wg-quick down wg0 > /dev/null 2>&1
run $A $B || bad "setup with deleted interfaces"
expect "deleted interfaces are repaired" wait_for_vpn

# The exit interface can't start with a new configuration: the old one must come back
on exit sed -i '/^ListenPort/i MTU = 1400' /etc/wireguard/wg0.conf
sh_on exit 'systemctl restart wg-quick@wg0; cat > /usr/local/sbin/iptables-restore; chmod +x /usr/local/sbin/iptables-restore' << 'FAKE'
#!/bin/bash
grep -q 'MTU = 1400' /etc/wireguard/wg0.conf || exit 1
exec /usr/sbin/iptables-restore "$@"
FAKE
fails_with "an interface that doesn't start is reported" "the previous state was put back" $A $B
on exit rm /usr/local/sbin/iptables-restore
expect "... and the previous one works again" wait_for_vpn
run $A $B || bad "setup after the failed restart"

# ---------- reboot ----------
reboot() { docker restart -t 20 "$@" > /dev/null; wait_boot entry; write_ssh_config; }
reboot "$P-exit" "$P-entry"
expect "the VPN works after a reboot of both servers" wait_for_vpn
is "the lock file created at boot is only for root" "$(on entry stat -c %a /run/wireguard-chain.lock)" 600
on entry sed -i 's/^PostUp = .*/PostUp = false/' /etc/wireguard/wg1.conf
reboot "$P-entry"
expect "wg1 fails at boot, but wg0 starts" sh_on entry '! ip link show wg1 && for i in $(seq 1 20); do ip link show wg0 && exit; sleep 1; done; exit 1'
for _ in $(seq 1 30); do [ "$(tcp client $WEB 80)" = refused ] && break; done   # the client connects again
leaks "wg1 fails at boot"
run $A $B || bad "setup after wg1 failed at boot"
expect "... and the setup repairs it" wait_for_vpn

# ---------- a dead exit server, replaced as described in SETUP.md ----------
docker stop -t 20 "$P-exit" > /dev/null
sh_on entry 'systemctl disable --now wg-quick@wg1 2> /dev/null; rm /etc/wireguard/wg1.conf'
clients=$(on entry sha256sum /etc/wireguard/wg0.conf)
run $A $SPARE || bad "setup with a new exit server"
for _ in $(seq 1 30); do [ "$(get client "http://$WEB/")" = $SPARE ] && break; sleep 1; done
is "a new exit server works with the same clients" "$(get client "http://$WEB/")" $SPARE
is "... and wg0.conf is unchanged" "$(on entry sha256sum /etc/wireguard/wg0.conf)" "$clients"
docker start "$P-exit" > /dev/null; wait_boot exit; write_ssh_config

# ---------- removal ----------
nothing_left() {
    local name left
    for name in "$@"; do
        left=$(sh_on "$name" 'ls /etc/wireguard | grep -v removed; ip -br link | grep wg; iptables-save | grep WGCHAIN
            ip rule | grep "iif wg0"; ip route show table 51820; ls /etc/sysctl.d /etc/systemd/networkd.conf.d | grep wireguard
            ls /etc/systemd/system/multi-user.target.wants | grep wg-quick; ufw show added | grep udp' 2> /dev/null || true)
        is "$name: nothing is left after the removal" "$left" ""
    done
}
on entry sh -c 'cp /etc/wireguard/wg0.conf /etc/wireguard/wg0.conf.bak; touch /etc/wireguard/wg0.conf.wgtmp.abcdef'
run remove $A $SPARE || bad "remove"
nothing_left entry spare
expect "the clients are kept in a copy, also the backup of the app" sh_on entry 'grep BEGIN_PEER /etc/wireguard/wg0.conf.removed-* && grep BEGIN_PEER /etc/wireguard/wg0.conf.bak.removed-*'
grep -q 'kept.*wg0.conf.bak.removed-' "$TMP/out" || bad "the kept backup is not mentioned"
fails_with "remove refuses an exit server without its entry server" "belongs to another entry server" remove $A $B
FORCE=1 run remove $A $B || bad "forced remove"
nothing_left exit

# ---------- other settings, given only to the setup ----------
export WG_PORT=51999 CLIENT_SUBNET=10.7.0.0/24 TUNNEL_SUBNET=10.8.0.0/24
sh_on entry 'cat > /usr/local/sbin/sysctl; chmod +x /usr/local/sbin/sysctl' << 'FAKE'
#!/bin/bash
case "$*" in *rp_filter*) exit 1 ;; esac
exec /usr/sbin/sysctl "$@"
FAKE
fails_with "a new wg1 that doesn't start is reported" "wg1 doesn't start" $A $B
expect "... and leaves no rules" sh_on entry '! iptables-save | grep WGCHAIN && ! ip rule | grep "iif wg0"'
on entry rm /usr/local/sbin/sysctl
run $A $B || bad "setup with other settings"
unset WG_PORT CLIENT_SUBNET TUNNEL_SUBNET
expect "other settings are used" sh_on entry '[ "$(wg show wg0 listen-port)" = 51999 ] && ip addr show wg0 | grep 10.7.0.1/24 && ip addr show wg1 | grep 10.8.0.1/24 && ufw status | grep ^51999/udp'
run verify $A $B || bad "verify without the settings"
ok "verify works without the settings"
fails_with "a repeated setup without them is refused" "use the settings of the first setup" $A $B
on entry ip link del wg0; on entry ip link del wg1
sh_on exit 'wg-quick down wg0' > /dev/null 2>&1
run remove $A $B || bad "remove without the settings"
nothing_left entry exit

# The entry and the exit server are the same for a website, e.g. because of a wrong route
run $A $B || bad "setup before the exit IP check"
printf '#!/bin/bash\nprintf "%%s\\n" %s\n' $A | on entry sh -c 'cat > /usr/local/bin/curl; chmod +x /usr/local/bin/curl'
fails_with "the IP of the entry server as exit IP is a failure" "not of the exit server" verify $A $B
on entry rm /usr/local/bin/curl
# As if a removal was interrupted after the first server
{ printf '%s=%s\n' ACTION remove ROLE exit CLIENT_SUBNET 10.0.0.0/24; cat devops/setup-wireguard-remote.sh; } | on exit bash -s 2> /dev/null
run remove $A $B || bad "repeated remove"
ok "an interrupted removal can be repeated without FORCE"
nothing_left entry exit

# ---------- a server with its own WireGuard ----------
printf '[Interface]\nAddress = 10.9.0.1/24\n' | on entry sh -c 'cat > /etc/wireguard/wg0.conf'
before=$(sh_on entry 'sha256sum /etc/wireguard/wg0.conf')
fails_with "a foreign wg0.conf is refused" "wasn't created by setup-wireguard.sh" $A $B
fails_with "... also by remove" "wasn't created by setup-wireguard.sh" remove $A $B
[ "$(sh_on entry 'sha256sum /etc/wireguard/wg0.conf')" = "$before" ] || bad "the foreign wg0.conf changed"
nothing_left exit
echo "All passed on $BASE"
