#!/usr/bin/env bash
# Health checks of the VPN server, run every minute by a systemd timer (installed by deploy.sh monitor).
# Each check has its own Better Stack heartbeat, which is pinged only while the check passes: when the pings stop
# (a failing check, or a dead server), Better Stack sends the alert. Failures are written to the journal.
#
#   monitor.sh <settings file>            run the checks and ping the heartbeats
#   monitor.sh <settings file> --dry-run  run the checks and print the results, without pinging
#
# The heartbeat URLs are secrets: they are never printed or passed on a command line.
set -uo pipefail

# Written by deploy-remote.sh: VPN_INTERFACE EXIT_INTERFACE WEB_URL WEB_SERVICE HEARTBEAT_*
# shellcheck source=/dev/null
. "$1" || exit 2
DRY_RUN=0
[ "${2:-}" = --dry-run ] && DRY_RUN=1
FAILED=0

# The checks print the reason when they fail

check_server() { :; }

check_wireguard() {
    local interface
    for interface in "$VPN_INTERFACE" "$EXIT_INTERFACE"; do
        if [ -z "$(ip -o link show dev "$interface" up 2> /dev/null)" ]; then
            echo "$interface is missing or down"
            return 1
        fi
        if ! wg show "$interface" listen-port > /dev/null 2>&1; then
            echo "$interface is not a working WireGuard interface"
            return 1
        fi
    done
}

# Addresses instead of names, so that the check doesn't depend on DNS; two of them, so that it doesn't depend on one site
check_exit() {
    local url
    for url in https://1.1.1.1/cdn-cgi/trace https://8.8.8.8/; do
        curl -sS -o /dev/null --max-time 5 --noproxy '*' --interface "if!$EXIT_INTERFACE" "$url" 2> /dev/null && return 0
    done
    echo "the internet is not reachable through $EXIT_INTERFACE"
    return 1
}

check_web() {
    curl -fsS -o /dev/null --max-time 5 --noproxy '*' "$WEB_URL" 2> /dev/null && return 0
    if [ "$(systemctl show -p ExecMainStatus --value "$WEB_SERVICE" 2> /dev/null)" = 77 ]; then
        echo "locked after failed logins, see deploy.sh unlock"
    else
        echo "$WEB_URL does not answer"
    fi
    return 1
}

ping_heartbeat() {
    printf 'url = "%s"\n' "$1" | curl -fsS -o /dev/null --max-time 8 -K -
}

run() {
    local name=$1 check=$2 url=$3 reason
    if ! reason=$("$check"); then
        echo "FAIL $name: $reason"
        FAILED=1
    elif [ "$DRY_RUN" = 1 ]; then
        echo "OK   $name"
    elif ! ping_heartbeat "$url"; then
        echo "FAIL $name: the check passed, but its heartbeat could not be sent"
        FAILED=1
    fi
}

run vpn-server check_server "${HEARTBEAT_SERVER:-}"
run vpn-wireguard check_wireguard "${HEARTBEAT_WIREGUARD:-}"
run vpn-exit check_exit "${HEARTBEAT_EXIT:-}"
run vpn-web check_web "${HEARTBEAT_WEB:-}"
exit "$FAILED"
