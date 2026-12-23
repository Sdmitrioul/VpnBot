#!/usr/bin/env bash
# Sets up WireGuard on two fresh servers: clients -> entry server -> exit server -> internet.
#
#   devops/setup-wireguard.sh [setup] <entry IP> <exit IP>   set up both servers, test the VPN, print the app settings
#   devops/setup-wireguard.sh check <entry IP> <exit IP>     only check whether the servers are suitable (read-only)
#   devops/setup-wireguard.sh verify <entry IP> <exit IP>    test an existing setup with a temporary client
#   devops/setup-wireguard.sh remove <entry IP> <exit IP>    remove what the setup created
#
# Settings (environment variables, with their defaults):
#   SSH_USER=root                 root, or a user with passwordless sudo
#   WG_PORT=80                    UDP port of WireGuard on both servers
#   CLIENT_SUBNET=10.0.0.0/24     addresses of the clients; the entry server gets the first one
#   TUNNEL_SUBNET=10.1.0.0/24     addresses of the tunnel between the servers
#   CHECK_URL=https://1.1.1.1/cdn-cgi/trace   page that shows the IP of its visitor, used to test the VPN
#   YES=1                         don't ask for confirmation
#   FORCE=1                       let remove go on when the two servers don't belong together
#
# It can be repeated: existing keys and clients are kept, and only what is missing or different is changed.
# A WireGuard configuration that it didn't create is never touched. See SETUP.md.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
REMOTE_SCRIPT="$ROOT/devops/setup-wireguard-remote.sh"

SSH_USER="${SSH_USER:-root}"
WG_PORT="${WG_PORT:-80}"
CLIENT_SUBNET="${CLIENT_SUBNET:-10.0.0.0/24}"
TUNNEL_SUBNET="${TUNNEL_SUBNET:-10.1.0.0/24}"
CHECK_URL="${CHECK_URL:-https://1.1.1.1/cdn-cgi/trace}"
YES="${YES:-0}"
FORCE="${FORCE:-0}"

info() { echo "==> $*"; }
fail() { echo "ERROR: $*" >&2; exit 1; }
usage() { sed -n '2,19p' "$0" | sed 's/^# \{0,1\}//'; }

is_ipv4() {
    local octet='(25[0-5]|2[0-4][0-9]|1[0-9][0-9]|[1-9]?[0-9])'
    [[ "$1" =~ ^$octet\.$octet\.$octet\.$octet$ ]]
}

check_subnet() {
    is_ipv4 "${2%/*}" && [[ "$2" =~ /([89]|[12][0-9]|30)$ ]] || fail "$1 must look like 10.0.0.0/24 (/8 to /30): $2"
}

ACTION=setup
case "${1:-}" in
    setup | check | verify | remove) ACTION=$1; shift ;;
    -h | --help | help) usage; exit ;;
esac
[ $# -eq 2 ] || { usage >&2; exit 2; }
ENTRY_IP=$1
EXIT_IP=$2
is_ipv4 "$ENTRY_IP" || fail "Not an IPv4 address: $ENTRY_IP"
is_ipv4 "$EXIT_IP" || fail "Not an IPv4 address: $EXIT_IP"
[ "$ENTRY_IP" != "$EXIT_IP" ] || fail "The entry and the exit server must be different"
[[ "$SSH_USER" =~ ^[A-Za-z0-9_][A-Za-z0-9_.-]*$ ]] || fail "Invalid SSH_USER: $SSH_USER"
[[ "$WG_PORT" =~ ^[1-9][0-9]{0,4}$ ]] && [ "$WG_PORT" -le 65535 ] || fail "Invalid WG_PORT: $WG_PORT"
[[ "$CHECK_URL" =~ ^https?:// ]] || fail "Invalid CHECK_URL: $CHECK_URL"
check_subnet CLIENT_SUBNET "$CLIENT_SUBNET"
check_subnet TUNNEL_SUBNET "$TUNNEL_SUBNET"

# The servers get no access to the ssh agent, the display or the ports of this machine, whatever ~/.ssh/config says
SSH_BASE_OPTS=(-o ForwardAgent=no -o ForwardX11=no -o ClearAllForwardings=yes -o ConnectTimeout=15)
# The socket is in ~/.ssh with a short name, because of the length limit of socket paths (see deploy.sh)
SSH_OPTS=("${SSH_BASE_OPTS[@]}" -o ControlMaster=auto -o "ControlPath=$HOME/.ssh/wgset-%C" -o ControlPersist=60
    -o ServerAliveInterval=15)

address() { if [ "$1" = entry ]; then echo "$ENTRY_IP"; else echo "$EXIT_IP"; fi; }

# Runs an action of setup-wireguard-remote.sh as root on the entry or the exit server
remote() {
    # shellcheck disable=SC2034
    local ROLE=$1 ACTION=$2 PEER_KEY=${3:-} key
    {
        for key in ACTION ROLE PEER_KEY EXIT_IP WG_PORT CLIENT_SUBNET TUNNEL_SUBNET CHECK_URL; do
            printf '%s=%q\n' "$key" "${!key}"
        done
        cat "$REMOTE_SCRIPT"
    } | ssh "${SSH_OPTS[@]}" "$SSH_USER@$(address "$ROLE")" \
        'if [ "$(id -u)" -eq 0 ]; then bash -s; else sudo -n bash -s; fi'
}

# Questions of ssh (new host key, password) appear here, and the connection is then reused
connect() {
    local role
    for role in entry exit; do
        info "Connecting to the $role server $(address "$role")"
        ssh "${SSH_OPTS[@]}" "$SSH_USER@$(address "$role")" true || fail "Can't connect to $SSH_USER@$(address "$role")"
    done
}

disconnect() {
    local role
    for role in entry exit; do
        ssh "${SSH_OPTS[@]}" -O exit "$SSH_USER@$(address "$role")" 2> /dev/null || true
    done
}

confirm() {
    local answer
    [ "$YES" != 1 ] || return 0
    [ -t 0 ] || fail "Confirmation is needed: run it in a terminal, or with YES=1"
    read -r -p "$1 [y/N] " answer
    case "$answer" in y | Y | yes) ;; *) fail "Cancelled, nothing was changed" ;; esac
}

preflight() {
    info "Checking both servers"
    remote entry preflight
    remote exit preflight
}

# Public key of an interface from the output of the remote action "prepare"
key_of() {
    local key
    key=$(awk -v interface="$2" '$1 == interface { print $2 }' <<< "$1")
    [[ "$key" =~ ^[A-Za-z0-9+/]{43}=$ ]] || fail "The server didn't return the public key of $2"
    echo "$key"
}

# Prints why the two servers don't belong to the same setup, or nothing
mismatch() {
    local entry exit endpoint key peer
    # "|| exit", because bash turns off "set -e" in a command substitution
    entry=$(remote entry identify) || exit 1
    exit=$(remote exit identify) || exit 1
    endpoint=$(awk '$1 == "endpoint" { print $2 }' <<< "$entry")
    key=$(awk '$1 == "key" { print $2 }' <<< "$entry")
    peer=$(awk '$1 == "peer" { print $2 }' <<< "$exit")
    if [ -n "$endpoint" ] && [ "${endpoint%:*}" != "$EXIT_IP" ]; then
        echo "the entry server $ENTRY_IP uses another exit server, ${endpoint%:*}"
    elif [ -n "$peer" ] && [ "$peer" != "$key" ]; then
        echo "the exit server $EXIT_IP belongs to another entry server than $ENTRY_IP"
    fi
}

check_pair() {
    local reason
    reason=$(mismatch)
    [ -z "$reason" ] || fail "Nothing was changed: $reason"
}

verify() {
    local seen
    info "Testing the VPN"
    check_pair
    remote exit verify
    seen=$(remote entry verify)
    if [ "$seen" = "$EXIT_IP" ]; then
        info "Websites see the clients as $seen, the exit server"
    elif [ "$seen" = "$ENTRY_IP" ]; then
        fail "Websites see the clients as $seen: they use the internet of the entry server, not of the exit server"
    else
        echo "WARNING: websites see the clients as $seen, not as $EXIT_IP. Fine if the exit server has several IPs." >&2
    fi
}

setup() {
    local entry_keys exit_keys tunnel_key client_key exit_key role
    preflight
    echo "Clients ($CLIENT_SUBNET) -> $ENTRY_IP -> $EXIT_IP -> internet, UDP port $WG_PORT on both servers."
    confirm "Set up WireGuard on these servers?"

    info "Installing packages and creating keys"
    entry_keys=$(remote entry prepare)
    exit_keys=$(remote exit prepare)
    client_key=$(key_of "$entry_keys" wg0)
    tunnel_key=$(key_of "$entry_keys" wg1)
    exit_key=$(key_of "$exit_keys" wg0)

    info "Setting up the exit server"
    remote exit setup_exit "$tunnel_key"
    info "Setting up the tunnel between the servers"
    remote entry setup_tunnel "$exit_key"
    info "Setting up the interface for clients"
    remote entry setup_clients
    verify

    for role in entry exit; do
        ssh "${SSH_BASE_OPTS[@]}" -o ControlPath=none -o BatchMode=yes "$SSH_USER@$(address "$role")" true < /dev/null \
            || echo "WARNING: a new ssh connection to $(address "$role") failed: check it before closing other sessions" >&2
    done

    cat << DONE

Done. Settings for the app on the entry server (see devops/property/example.properties):

VPN_CONFIGURATION_FILE=/etc/wireguard/wg0.conf
VPN_INTERFACE=wg0
VPN_PORT=$WG_PORT
VPN_PUBLIC_KEY=$client_key
SERVER_PUBLIC_IP=$ENTRY_IP

Not tested: whether UDP port $WG_PORT of $ENTRY_IP is reachable from outside. If the provider has a firewall, allow it there.
DONE
}

remove() {
    local reason
    info "Checking both servers"
    reason=$(mismatch)
    if [ -n "$reason" ]; then
        [ "$FORCE" = 1 ] || fail "Nothing was changed: $reason. To remove both anyway, set FORCE=1"
        echo "WARNING: $reason" >&2
    fi
    echo "This removes the VPN from $ENTRY_IP and $EXIT_IP: all clients lose their connection."
    confirm "Remove it?"
    # The entry server last: it tells which exit server belongs to it, so an interrupted removal can be repeated
    remote exit remove
    remote entry remove
    info "Removed"
}

trap disconnect EXIT
connect
case "$ACTION" in
    setup) setup ;;
    check) preflight; info "Both servers are suitable, nothing was changed" ;;
    verify) verify ;;
    remove) remove ;;
esac
