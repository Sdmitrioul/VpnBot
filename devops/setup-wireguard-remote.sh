# Server side of setup-wireguard.sh: it is piped through ssh and runs as root on the entry or the exit server.
# setup-wireguard.sh prepends the settings (ACTION, ROLE, CLIENT_SUBNET, ...) as variable assignments.
# Not meant to be run by hand.
#
# stdout is only for values that setup-wireguard.sh reads; messages go to stderr. Private keys never leave the
# server: they are not printed, logged or passed on a command line.
set -Eeuo pipefail
umask 077

RULES=/etc/wireguard/chain-rules.sh
SYSCTL_FILE=/etc/sysctl.d/99-wireguard-chain.conf
NETWORKD_FILE=/etc/systemd/networkd.conf.d/50-wireguard-chain.conf
MARKER="# Managed by setup-wireguard.sh, role:"
UFW_COMMENT="setup-wireguard.sh"
TABLE=51820

log() { echo "  [$ROLE] $*" >&2; }
warn() { echo "  [$ROLE] WARNING: $*" >&2; }
die() { echo "  [$ROLE] ERROR: $*" >&2; exit 1; }
# Prints the command as written, before expansion, so no values
trap 'echo "  [$ROLE] ERROR: failed: $BASH_COMMAND" >&2' ERR

# ---------- addresses ----------

ip_to_int() {
    local a b c d
    IFS=. read -r a b c d <<< "$1"
    echo $(((a << 24) + (b << 16) + (c << 8) + d))
}

int_to_ip() { echo "$(($1 >> 24 & 255)).$(($1 >> 16 & 255)).$(($1 >> 8 & 255)).$(($1 & 255))"; }

# First and last address of a subnet, as integers
subnet_range() {
    local first size
    first=$(ip_to_int "${1%/*}")
    size=$((1 << (32 - ${1#*/})))
    echo "$((first / size * size)) $((first / size * size + size - 1))"
}

overlaps() {
    local first1 last1 first2 last2
    read -r first1 last1 <<< "$(subnet_range "$1")"
    read -r first2 last2 <<< "$(subnet_range "$2")"
    [ "$first1" -le "$last2" ] && [ "$first2" -le "$last1" ]
}

# Address number $2 of the subnet $1
host() {
    local first last
    # shellcheck disable=SC2034
    read -r first last <<< "$(subnet_range "$1")"
    int_to_ip $((first + $2))
}

# ---------- state of the server ----------

conf() { echo "/etc/wireguard/$1.conf"; }
key_file() { echo "/etc/wireguard/$1.key"; }
managed() { grep -qxF "$MARKER $2" "$(conf "$1")" 2> /dev/null; }
link_exists() { ip link show dev "$1" > /dev/null 2>&1; }
ufw_status() { LC_ALL=C ufw status 2> /dev/null; }
ufw_active() { command -v ufw > /dev/null && ufw_status | grep -x 'Status: active' > /dev/null; }

# First value of a key in a configuration file
value() {
    [ -f "$1" ] || return 0
    awk -v key="$2" 'index($0, "=") { k = $0; sub(/[ \t]*=.*/, "", k); sub(/^[ \t]*/, "", k)
        if (k == key) { sub(/^[^=]*=[ \t]*/, ""); sub(/[ \t\r]*$/, ""); print; exit } }' "$1"
}

interfaces() { if [ "$ROLE" = entry ]; then echo "wg0 wg1"; else echo wg0; fi; }

# Refuses everything that this script didn't create, and swapped servers
check_ownership() {
    local interface other=exit
    [ "$ROLE" = entry ] || other=entry
    for interface in wg0 wg1; do
        if managed "$interface" "$other"; then
            die "this server is the $other server of an existing setup: are the two IPs swapped?"
        fi
    done
    for interface in $(interfaces); do
        if [ -e "$(conf "$interface")" ]; then
            managed "$interface" "$ROLE" \
                || die "$(conf "$interface") exists and wasn't created by setup-wireguard.sh: nothing was changed"
        elif link_exists "$interface"; then
            die "the interface $interface exists, but not $(conf "$interface"): nothing was changed"
        fi
    done
}

# The subnets of an existing setup can't be changed: interface, setting, expected address
check_unchanged() {
    local current
    current=$(value "$(conf "$1")" Address)
    [ -z "$current" ] || [ "$current" = "$3" ] \
        || die "$1.conf has Address = $current, which doesn't match $2=${!2}: use the settings of the first setup"
}

# verify works with the settings of the existing setup, whatever the environment says
load_settings() {
    WG_PORT=$(value "$(conf wg0)" ListenPort)
    if [ "$ROLE" = entry ]; then
        CLIENT_SUBNET=$(value "$(conf wg0)" Address)
        TUNNEL_SUBNET=$(value "$(conf wg1)" Address)
    fi
}

# ---------- actions ----------

# Read-only. Prints what shows whether two servers belong together: the exit server that the entry server uses and the
# public key of its tunnel, and the public key that the exit server accepts.
identify() {
    local key
    check_ownership
    if [ "$ROLE" = exit ]; then
        echo "peer $(value "$(conf wg0)" PublicKey)"
    else
        echo "endpoint $(value "$(conf wg1)" Endpoint)"
        if [ -e "$(conf wg1)" ] || [ -s "$(key_file wg1)" ]; then
            key=$(private_key wg1 | wg pubkey)
            echo "key $key"
        fi
    fi
}

# Read-only
preflight() {
    local os subnet route interface current
    # shellcheck source=/dev/null
    os=$(. /etc/os-release && echo "$ID ${VERSION_ID:-}")
    case "$os" in
        "ubuntu 22.04" | "ubuntu 24.04") ;;
        *) die "unsupported system '$os': Ubuntu 22.04 or 24.04 is needed" ;;
    esac
    [ -d /run/systemd/system ] || die "systemd is not running"
    command -v ip > /dev/null && command -v ss > /dev/null || die "iproute2 is not installed"
    [ -d /sys/module/wireguard ] || modprobe -n -q wireguard || die "the kernel has no WireGuard support"
    check_ownership

    ! overlaps "$CLIENT_SUBNET" "$TUNNEL_SUBNET" || die "CLIENT_SUBNET and TUNNEL_SUBNET overlap"
    while read -r route; do
        case "$route" in */*) ;; *) route="$route/32" ;; esac
        for subnet in "$CLIENT_SUBNET" "$TUNNEL_SUBNET"; do
            ! overlaps "$subnet" "$route" \
                || die "$subnet overlaps with the route $route of this server: set another CLIENT_SUBNET or TUNNEL_SUBNET"
        done
    done < <(ip -4 route show table all | awk '!/ dev wg[01]( |$)/ {
        for (i = 1; i <= 2; i++) if ($i ~ /^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+(\/[0-9]+)?$/) { print $i; break } }')
    if [ "$ROLE" = entry ]; then
        check_unchanged wg1 TUNNEL_SUBNET "$(host "$TUNNEL_SUBNET" 1)/${TUNNEL_SUBNET#*/}"
    else
        check_unchanged wg0 TUNNEL_SUBNET "$(host "$TUNNEL_SUBNET" 2)/${TUNNEL_SUBNET#*/}"
    fi
    if ! link_exists wg0 && [ -n "$(ss -Hlnu "sport = :$WG_PORT")" ]; then
        die "UDP port $WG_PORT is already in use"
    fi

    if [ "$ROLE" = entry ] && [ -e "$(conf wg0)" ]; then
        # wg0.conf holds the clients and belongs to the app once it's created, so it's never rewritten
        check_unchanged wg0 CLIENT_SUBNET "$(host "$CLIENT_SUBNET" 1)/${CLIENT_SUBNET#*/}"
        current=$(value "$(conf wg0)" ListenPort)
        [ "$current" = "$WG_PORT" ] || die "wg0.conf has ListenPort = $current, which doesn't match WG_PORT=$WG_PORT"
        current=$(value "$(conf wg1)" Endpoint)
        [ -z "$current" ] || [ "$current" = "$EXIT_IP:$WG_PORT" ] \
            || die "this server already uses the exit server $current: to replace it, see SETUP.md"
    fi

    for interface in $(interfaces); do
        if [ -e "$(conf "$interface")" ]; then
            log "$os, $interface: already set up"
        else
            log "$os, $interface: not set up yet"
        fi
    done
}

install_packages() {
    local package attempt missing=""
    for package in wireguard-tools iptables curl ca-certificates iputils-ping; do
        [ "$(dpkg-query -W -f '${db:Status-Status}' "$package" 2> /dev/null)" = installed ] || missing="$missing $package"
    done
    [ -n "$missing" ] || return 0
    log "installing$missing"
    if command -v cloud-init > /dev/null; then
        timeout 300 cloud-init status --wait > /dev/null 2>&1 || true
    fi
    export DEBIAN_FRONTEND=noninteractive NEEDRESTART_SUSPEND=1
    # The lock timeout doesn't cover the package lists, which a fresh server may be updating by itself
    for attempt in 1 2 3 4 5 6; do
        apt-get -qq -o DPkg::Lock::Timeout=300 update >&2 && break
        [ "$attempt" -lt 6 ] || die "apt-get update failed"
        sleep 10
    done
    # shellcheck disable=SC2086
    apt-get -qq -y -o DPkg::Lock::Timeout=300 install --no-install-recommends $missing > /dev/null \
        || die "installing packages failed"
}

# A new key waits in <interface>.key until the configuration with it works, so that a repeated setup reuses it
private_key() {
    local key
    key=$(value "$(conf "$1")" PrivateKey)
    if [ -z "$key" ] && [ -s "$(key_file "$1")" ]; then key=$(cat "$(key_file "$1")"); fi
    [ -n "$key" ] || die "no private key for $1"
    printf '%s\n' "$key"
}

# Installs the packages and prints the public keys
prepare() {
    local interface key
    check_ownership
    install_packages
    install -d -m 700 /etc/wireguard
    for interface in $(interfaces); do
        if [ ! -e "$(conf "$interface")" ] && [ ! -s "$(key_file "$interface")" ]; then
            wg genkey > "$(key_file "$interface")"
        fi
        key=$(private_key "$interface" | wg pubkey)
        echo "$interface $key"
    done
}

write_file() {
    local tmp
    rm -f "$1".wgtmp.*   # of an interrupted run
    tmp=$(mktemp "$1.wgtmp.XXXXXX")
    cat > "$tmp"
    chmod "$2" "$tmp"
    mv -f "$tmp" "$1"
}

enable_forwarding() {
    echo "net.ipv4.ip_forward = 1" | write_file "$SYSCTL_FILE" 644
    sysctl -q -p "$SYSCTL_FILE"
}

# systemd-networkd removes the routing rule and the unreachable route of chain-rules.sh as foreign when it configures
# a link again (e.g. "netplan apply"). Restarting it keeps the addresses of the server, and ssh connected.
configure_networkd() {
    [ ! -e "$NETWORKD_FILE" ] || return 0
    install -d -m 755 "${NETWORKD_FILE%/*}"
    printf '[Network]\nManageForeignRoutingPolicyRules=no\nManageForeignRoutes=no\n' | write_file "$NETWORKD_FILE" 644
    # Not "try-restart": it fails for a masked unit in systemd 249
    if systemctl is-active -q systemd-networkd; then
        systemctl restart systemd-networkd || { rm -f "$NETWORKD_FILE"; die "systemd-networkd doesn't restart"; }
    fi
}

# The script with the firewall and routing rules, which wg-quick runs from the hooks in the configurations
write_rules() {
    write_file "$RULES" 700 << 'RULES_EOF'
#!/usr/bin/env bash
# Managed by setup-wireguard.sh: firewall and routing rules of the VPN, called by the hooks in wg0.conf and wg1.conf.
# The rules are in chains of their own, in front of the existing ones. "up" can be repeated: it replaces them at once.
# "down" does nothing while an interface of the VPN still exists, because the rules protect each of them. On the entry
# server, "up" runs before and after an interface is created: the other one may stop, and run "down", in between.
#
#   chain-rules.sh up|down entry <client subnet>   clients (wg0) -> tunnel to the exit server (wg1)
#   chain-rules.sh up|down exit <tunnel subnet>    tunnel (wg0) -> internet
set -euo pipefail
ACTION=$1 ROLE=$2 SUBNET=$3
TABLE=51820
PRIORITY=100

# table, built-in chain, own chain
JUMPS="filter FORWARD WGCHAIN-FORWARD
filter INPUT WGCHAIN-INPUT
mangle FORWARD WGCHAIN-MSS
nat POSTROUTING WGCHAIN-NAT"

# wg0 and wg1 start in parallel at boot. The lock is only for root, so that nobody else can hold it.
umask 077
exec 9> /run/wireguard-chain.lock
flock 9

# Client traffic may only leave through wg1. This is ensured twice, whether or not wg1 exists: by the routing table
# (unreachable without the route of wg1) and by the firewall. The TCP segment size is limited to what fits in wg0,
# because "fragmentation needed" messages of this server don't find the way back through the exit server.
entry_rules() {
    cat << RULES
*filter
:WGCHAIN-FORWARD - [0:0]
:WGCHAIN-INPUT - [0:0]
-A WGCHAIN-FORWARD ! -i wg0 -s $SUBNET -j DROP
-A WGCHAIN-FORWARD -i wg0 -o wg1 -s $SUBNET -j ACCEPT
-A WGCHAIN-FORWARD -i wg0 -j REJECT
-A WGCHAIN-FORWARD -i wg1 -o wg0 -m conntrack --ctstate ESTABLISHED,RELATED -j ACCEPT
-A WGCHAIN-FORWARD -i wg1 -j DROP
-A WGCHAIN-FORWARD -o wg0 -j DROP
-A WGCHAIN-FORWARD -o wg1 -j DROP
-A WGCHAIN-INPUT -i wg1 -m conntrack --ctstate ESTABLISHED,RELATED -j ACCEPT
-A WGCHAIN-INPUT -i wg1 -j DROP
COMMIT
*mangle
:WGCHAIN-MSS - [0:0]
-A WGCHAIN-MSS -i wg0 -p tcp -m tcp --tcp-flags SYN,RST SYN -j TCPMSS --clamp-mss-to-pmtu
-A WGCHAIN-MSS -o wg0 -p tcp -m tcp --tcp-flags SYN,RST SYN -j TCPMSS --clamp-mss-to-pmtu
COMMIT
*nat
:WGCHAIN-NAT - [0:0]
-A WGCHAIN-NAT -s $SUBNET -o wg1 -j MASQUERADE
COMMIT
RULES
}

# Clients get the internet, but not the private networks and the metadata service of the provider (169.254.169.254,
# 168.63.129.16 on Azure), nor the services of this server. In both roles, the first rule drops packets of neighbours
# with a forged address of the VPN, which would otherwise leave with the IP of this server.
exit_rules() {
    cat << RULES
*filter
:WGCHAIN-FORWARD - [0:0]
:WGCHAIN-INPUT - [0:0]
-A WGCHAIN-FORWARD ! -i wg0 -s $SUBNET -j DROP
-A WGCHAIN-FORWARD -i wg0 -o wg0 -j REJECT
-A WGCHAIN-FORWARD -i wg0 -d 10.0.0.0/8 -j REJECT
-A WGCHAIN-FORWARD -i wg0 -d 172.16.0.0/12 -j REJECT
-A WGCHAIN-FORWARD -i wg0 -d 192.168.0.0/16 -j REJECT
-A WGCHAIN-FORWARD -i wg0 -d 169.254.0.0/16 -j REJECT
-A WGCHAIN-FORWARD -i wg0 -d 100.64.0.0/10 -j REJECT
-A WGCHAIN-FORWARD -i wg0 -d 168.63.129.16/32 -j REJECT
-A WGCHAIN-FORWARD -i wg0 -s $SUBNET -j ACCEPT
-A WGCHAIN-FORWARD -i wg0 -j DROP
-A WGCHAIN-FORWARD -o wg0 -m conntrack --ctstate ESTABLISHED,RELATED -j ACCEPT
-A WGCHAIN-FORWARD -o wg0 -j DROP
-A WGCHAIN-INPUT -i wg0 -m conntrack --ctstate ESTABLISHED,RELATED -j ACCEPT
-A WGCHAIN-INPUT -i wg0 -d $SUBNET -p icmp -j ACCEPT
-A WGCHAIN-INPUT -i wg0 -j DROP
COMMIT
*mangle
:WGCHAIN-MSS - [0:0]
COMMIT
*nat
:WGCHAIN-NAT - [0:0]
-A WGCHAIN-NAT -s $SUBNET ! -o wg0 -j MASQUERADE
COMMIT
RULES
}

up() {
    local table builtin chain
    "${ROLE}_rules" | iptables-restore -w 10 --noflush
    while read -r table builtin chain; do
        # iptables 1.8.7 prints the rule that it finds
        iptables -w 10 -t "$table" -C "$builtin" -j "$chain" > /dev/null 2>&1 \
            || iptables -w 10 -t "$table" -I "$builtin" -j "$chain"
    done <<< "$JUMPS"
    if [ "$ROLE" = entry ]; then
        ip -4 route replace unreachable default metric 4294967295 table "$TABLE"
        ip -4 rule show | grep "iif wg0 .*lookup $TABLE" > /dev/null \
            || ip -4 rule add iif wg0 lookup "$TABLE" priority "$PRIORITY"
    fi
}

down() {
    local table builtin chain interface
    for interface in wg0 wg1; do
        [ "$ROLE $interface" = "exit wg1" ] || ! ip link show dev "$interface" > /dev/null 2>&1 || return 0
    done
    if [ "$ROLE" = entry ]; then
        ip -4 rule del iif wg0 lookup "$TABLE" priority "$PRIORITY" 2> /dev/null || true
        ip -4 route del unreachable default metric 4294967295 table "$TABLE" 2> /dev/null || true
    fi
    while read -r table builtin chain; do
        iptables -w 10 -t "$table" -D "$builtin" -j "$chain" 2> /dev/null || true
        iptables -w 10 -t "$table" -F "$chain" 2> /dev/null || true
        iptables -w 10 -t "$table" -X "$chain" 2> /dev/null || true
    done <<< "$JUMPS"
}

"$ACTION"
RULES_EOF
}

# Deletes the ufw rules of this script, also for another port and while ufw is off
remove_ufw_rules() {
    local rule
    command -v ufw > /dev/null || return 0
    for rule in $(LC_ALL=C ufw show added | sed -nE "s|^ufw allow ([0-9]+/udp) comment '$UFW_COMMENT'\$|\1|p"); do
        [ "$rule" = "${1:-}" ] || ufw delete allow "$rule" > /dev/null
    done
}

# The script never turns a firewall on
allow_port() {
    remove_ufw_rules "$WG_PORT/udp"
    ufw_active || return 0
    if ! ufw_status | grep -E "^$WG_PORT/udp +ALLOW" > /dev/null; then
        log "ufw is active: allowing UDP port $WG_PORT"
        ufw allow "$WG_PORT/udp" comment "$UFW_COMMENT" > /dev/null
    fi
}

# Does nothing while another interface of the VPN exists
remove_rules() { "$RULES" down "$ROLE" "$CLIENT_SUBNET"; }

stop_interface() {
    systemctl stop "wg-quick@$1" 2> /dev/null || true
    if link_exists "$1"; then wg-quick down "$1" > /dev/null 2>&1 || ip link del dev "$1"; fi
    systemctl reset-failed "wg-quick@$1" 2> /dev/null || true
}

# Not "enable --now": it succeeds even when the interface doesn't start
start_interface() {
    systemctl start "wg-quick@$1" > /dev/null 2>&1 && link_exists "$1" && systemctl enable "wg-quick@$1" > /dev/null 2>&1
}

# Makes sure that an interface with an unchanged configuration is up and starts at boot, without restarting it
ensure_started() {
    if link_exists "$1"; then
        systemctl enable "wg-quick@$1" > /dev/null 2>&1
        log "$1 is unchanged"
    else
        # Without this, systemd may consider an interface that was deleted by hand still started
        stop_interface "$1"
        start_interface "$1" || die "$1 doesn't start, see: journalctl -u wg-quick@$1"
        log "$1 is up"
    fi
}

# Writes the configuration from stdin and (re)starts the interface, only if something changed. If it doesn't start,
# the previous state is put back.
apply_interface() {
    local interface=$1 new file
    file=$(conf "$interface")
    new=$(cat)
    if [ -e "$file" ] && [ "$new" = "$(cat "$file")" ]; then
        ensure_started "$interface"
        return
    fi
    if [ -e "$file" ]; then cp -p "$file" "$file.previous"; fi
    # Stopped with the old configuration, whose hooks belong to the running interface
    stop_interface "$interface"
    printf '%s\n' "$new" | write_file "$file" 600
    if ! start_interface "$interface"; then
        journalctl -u "wg-quick@$interface" -n 15 --no-pager -o cat >&2 || true
        stop_interface "$interface"
        if [ -e "$file.previous" ]; then
            mv -f "$file.previous" "$file"
            start_interface "$interface" || warn "the previous $interface doesn't start either"
        else
            systemctl disable "wg-quick@$interface" > /dev/null 2>&1 || true
            rm -f "/etc/wireguard/${interface:?}.conf"
            remove_rules
        fi
        die "$interface doesn't start: the previous state was put back"
    fi
    rm -f "/etc/wireguard/${interface:?}.conf.previous" "/etc/wireguard/${interface:?}.key"
    log "$interface is up"
}

setup_exit() {
    local key current
    check_ownership
    current=$(value "$(conf wg0)" PublicKey)
    if [ -n "$current" ] && [ "$current" != "$PEER_KEY" ]; then
        die "this exit server belongs to another entry server: to reuse it, run 'FORCE=1 setup-wireguard.sh remove' first"
    fi
    key=$(private_key wg0)
    enable_forwarding
    write_rules
    allow_port
    apply_interface wg0 << CONF
$MARKER exit
[Interface]
Address = $(host "$TUNNEL_SUBNET" 2)/${TUNNEL_SUBNET#*/}
ListenPort = $WG_PORT
PrivateKey = $key
PreUp = $RULES up exit $TUNNEL_SUBNET
PostDown = $RULES down exit $TUNNEL_SUBNET

[Peer]
PublicKey = $PEER_KEY
AllowedIPs = $(host "$TUNNEL_SUBNET" 1)/32
CONF
    "$RULES" up exit "$TUNNEL_SUBNET"
}

# Tunnel to the exit server. Its default route is only in the table used by clients, so the traffic of this server
# itself, ssh included, isn't affected. Loose rp_filter: replies to checks bound to wg1 (monitor.sh) don't match the
# main routing table.
setup_tunnel() {
    local key
    check_ownership
    key=$(private_key wg1)
    enable_forwarding
    configure_networkd
    write_rules
    apply_interface wg1 << CONF
$MARKER entry
[Interface]
Address = $(host "$TUNNEL_SUBNET" 1)/${TUNNEL_SUBNET#*/}
PrivateKey = $key
Table = $TABLE
PreUp = $RULES up entry $CLIENT_SUBNET
PostUp = $RULES up entry $CLIENT_SUBNET
PostUp = sysctl -q -w net.ipv4.conf.wg1.rp_filter=2
PostDown = $RULES down entry $CLIENT_SUBNET

[Peer]
PublicKey = $PEER_KEY
Endpoint = $EXIT_IP:$WG_PORT
AllowedIPs = 0.0.0.0/0
PersistentKeepalive = 25
CONF
    "$RULES" up entry "$CLIENT_SUBNET"
    check_tunnel
}

# Last, so that clients never use a half-built chain
setup_clients() {
    local key
    check_ownership
    allow_port
    if [ -e "$(conf wg0)" ]; then
        ensure_started wg0
    else
        key=$(private_key wg0)
        apply_interface wg0 << CONF
$MARKER entry
[Interface]
Address = $(host "$CLIENT_SUBNET" 1)/${CLIENT_SUBNET#*/}
ListenPort = $WG_PORT
PrivateKey = $key
MTU = 1280
PreUp = $RULES up entry $CLIENT_SUBNET
PostUp = $RULES up entry $CLIENT_SUBNET
PostDown = $RULES down entry $CLIENT_SUBNET
CONF
    fi
}

check_tunnel() {
    local handshake
    for _ in $(seq 1 20); do
        ping -c 1 -W 1 -I wg1 "$(host "$TUNNEL_SUBNET" 2)" > /dev/null 2>&1 || true
        handshake=$(wg show wg1 latest-handshakes | awk '{ print $2 }')
        if [ "${handshake:-0}" -gt $(($(date +%s) - 180)) ]; then
            log "wg1: handshake with the exit server"
            return 0
        fi
        sleep 1
    done
    die "no handshake with the exit server $EXIT_IP: does a firewall (also the provider's) block UDP port $WG_PORT there?"
}

remove_check_client() {
    local peer
    # The file remains after an interrupted check
    peer=$(cat /run/wgcheck.peer 2> /dev/null || true)
    if [ -n "$peer" ]; then wg set wg0 peer "$peer" remove || true; fi
    ip -n wgcheck link del wgcheck 2> /dev/null || true
    ip link del wgcheck 2> /dev/null || true
    ip netns del wgcheck 2> /dev/null || true
    rm -f /run/wgcheck.peer
}

# Connects a temporary client in a network namespace of this server, and prints the IP that a website sees
check_client() {
    local first last address used response seen
    remove_check_client
    trap remove_check_client EXIT
    # The highest free address: the app allocates from the lowest
    used=$(wg show wg0 allowed-ips)
    read -r first last <<< "$(subnet_range "$CLIENT_SUBNET")"
    while :; do
        last=$((last - 1))
        [ "$last" -gt $((first + 1)) ] || die "no free client address for the check"
        address=$(int_to_ip "$last")
        grep -wF "$address" <<< "$used" > /dev/null || break
    done

    ip netns add wgcheck
    ip link add wgcheck type wireguard
    wg set wgcheck private-key <(wg genkey) \
        peer "$(wg show wg0 public-key)" endpoint "127.0.0.1:$WG_PORT" allowed-ips 0.0.0.0/0
    wg show wgcheck public-key > /run/wgcheck.peer
    wg set wg0 peer "$(cat /run/wgcheck.peer)" allowed-ips "$address/32"
    # Its UDP socket stays in the namespace of the server
    ip link set wgcheck netns wgcheck
    ip -n wgcheck address add "$address/32" dev wgcheck
    ip -n wgcheck link set wgcheck mtu 1420 up
    ip -n wgcheck route add default dev wgcheck

    response=$(ip netns exec wgcheck curl -fsS --noproxy '*' --max-time 10 --retry 2 --retry-all-errors "$CHECK_URL") \
        || die "a test client has no internet through the VPN ($CHECK_URL)"
    # Either "ip=<address>" among other lines, or only the address
    seen=$(sed -nE 's/^(ip=)?([0-9]+(\.[0-9]+){3})$/\2/p' <<< "$response")
    [[ "$seen" =~ ^[0-9.]+$ ]] || die "$CHECK_URL didn't return the IPv4 address of its visitor"
    log "a test client reaches the internet through the VPN"
    echo "$seen"
}

verify() {
    local interface
    check_ownership
    for interface in $(interfaces); do
        [ -e "$(conf "$interface")" ] || die "$interface is not set up"
        link_exists "$interface" || die "$interface is down"
        systemctl is-enabled -q "wg-quick@$interface" || die "$interface doesn't start at boot: run the setup again"
    done
    load_settings
    [ "$(sysctl -n net.ipv4.ip_forward)" = 1 ] || die "IP forwarding is off: run the setup again"
    iptables -w 10 -C FORWARD -j WGCHAIN-FORWARD > /dev/null 2>&1 || die "firewall rules are missing: run the setup again"
    if [ "$ROLE" = entry ]; then
        ip -4 rule show | grep "iif wg0 lookup $TABLE" > /dev/null \
            || die "the routing rule for clients is missing: run the setup again"
        check_tunnel
        check_client
    else
        log "the exit server is set up"
    fi
}

remove() {
    local interface file suffix
    suffix="removed-$(date +%Y%m%d-%H%M%S)"
    check_ownership
    for interface in $(interfaces); do
        stop_interface "$interface"
        systemctl disable "wg-quick@$interface" > /dev/null 2>&1 || true
    done
    # Also when the interfaces were already gone, so that their hooks didn't run
    if [ -d /etc/wireguard ]; then
        write_rules
        remove_rules
    fi
    remove_ufw_rules
    for interface in $(interfaces); do
        if [ "$ROLE $interface" = "entry wg0" ]; then
            # wg0.conf.bak is the backup of the app
            for file in "$(conf wg0)" "$(conf wg0).bak"; do
                [ -e "$file" ] || continue
                mv "$file" "$file.$suffix"
                log "kept, with the server key and the clients: $file.$suffix"
            done
        fi
        rm -f "/etc/wireguard/${interface:?}.conf" "/etc/wireguard/${interface:?}.conf.previous" \
            "/etc/wireguard/${interface:?}.key"
    done
    rm -f /etc/wireguard/*.wgtmp.* /etc/wireguard/chain-rules.sh /etc/sysctl.d/99-wireguard-chain.conf \
        /etc/sysctl.d/99-wireguard-chain.conf.wgtmp.* /etc/systemd/networkd.conf.d/50-wireguard-chain.conf \
        /etc/systemd/networkd.conf.d/50-wireguard-chain.conf.wgtmp.* /run/wireguard-chain.lock
    log "removed; packages stay installed, and IP forwarding stays on until a reboot"
}

main() {
    case "$ACTION" in
        preflight | identify | prepare | setup_exit | setup_tunnel | setup_clients | verify | remove) "$ACTION" ;;
        *) die "unknown action '$ACTION'" ;;
    esac
}

# The script itself comes from stdin, so it must be read completely before a command can consume the rest
main < /dev/null
exit
