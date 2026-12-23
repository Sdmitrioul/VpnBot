#!/usr/bin/env bash
# Builds the application and deploys it to the VPN server as a systemd service.
#
#   devops/deploy.sh [deploy]   build, test, upload the jar, back up the DB, restart the service
#   devops/deploy.sh status     service state, failed login counter, last log lines
#   devops/deploy.sh logs       follow the application log
#   devops/deploy.sh unlock     reset the failed login counter and start the service after a lockout
#   devops/deploy.sh rollback   go back to the previously deployed jar
#   devops/deploy.sh monitor-check   run the health checks once, without installing them or sending heartbeats
#   devops/deploy.sh monitor         install or update the health checks (Better Stack heartbeats, every minute)
#   devops/deploy.sh monitor-off     remove them (pause the heartbeats in Better Stack first)
#
# Settings: devops/deploy.env (see devops/deploy.env.example); environment variables override it,
# e.g. STOP_STRAY=1 devops/deploy.sh
#
# The server keeps its env file(s), log configuration and RocksDB data as they are: the deploy only replaces
# the jar. The service is stopped gracefully (RocksDB is closed) and the data directory is archived to
# $REMOTE_DIR/backups before the new jar starts. Needs root on the server, or passwordless sudo.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

SETTINGS="DEPLOY_HOST REMOTE_DIR REMOTE_ENV_FILES REMOTE_LOG_CONFIG SERVICE_NAME OLD_SERVICE JAVA_BIN JAVA_OPTS
BACKUPS_TO_KEEP ALLOW_NEW_DB STOP_STRAY SKIP_TESTS EXIT_INTERFACE
HEARTBEAT_SERVER HEARTBEAT_WIREGUARD HEARTBEAT_EXIT HEARTBEAT_WEB"

# Environment variables win over devops/deploy.env
for key in $SETTINGS; do
    if [ -n "${!key+x}" ]; then eval "OVERRIDE_$key=\${$key}"; fi
done
if [ -f devops/deploy.env ]; then
    # shellcheck source=/dev/null
    . devops/deploy.env
fi
for key in $SETTINGS; do
    override="OVERRIDE_$key"
    if [ -n "${!override+x}" ]; then eval "$key=\${$override}"; fi
done

DEPLOY_HOST="${DEPLOY_HOST:-}"
REMOTE_DIR="${REMOTE_DIR:-/opt/vpn-bot}"
REMOTE_ENV_FILES="${REMOTE_ENV_FILES:-$REMOTE_DIR/config/vpn-bot.properties}"
REMOTE_LOG_CONFIG="${REMOTE_LOG_CONFIG:-$REMOTE_DIR/logback-spring.xml}"
SERVICE_NAME="${SERVICE_NAME:-wireguard-vpn}"
OLD_SERVICE="${OLD_SERVICE-vpn-bot}"
JAVA_BIN="${JAVA_BIN:-}"
JAVA_OPTS="${JAVA_OPTS:--Xms64m -Xmx256m}"
BACKUPS_TO_KEEP="${BACKUPS_TO_KEEP:-10}"
ALLOW_NEW_DB="${ALLOW_NEW_DB:-0}"
STOP_STRAY="${STOP_STRAY:-0}"
SKIP_TESTS="${SKIP_TESTS:-0}"
EXIT_INTERFACE="${EXIT_INTERFACE:-wg1}"

JAR="build/libs/wireguard-vpn.jar"
LOG_CONFIG="devops/logs/logback-spring.xml"
ACTION="${1:-deploy}"

info() { echo "==> $*"; }
fail() { echo "ERROR: $*" >&2; exit 1; }

[ -n "$DEPLOY_HOST" ] || fail "DEPLOY_HOST is not set: copy devops/deploy.env.example to devops/deploy.env"

# Unix socket paths are limited to 104 bytes on macOS: $TMPDIR (/var/folders/...) plus the 40-char %C hash
# is too long, so the socket goes in ~/.ssh with a short name
SSH_CONTROL="$HOME/.ssh/wgvpn-%C"
SSH_OPTS=(-o ControlMaster=auto -o "ControlPath=$SSH_CONTROL" -o ControlPersist=60 -o ServerAliveInterval=15)

# Runs an action of deploy-remote.sh on the server as root, with the settings prepended as variables
remote() {
    local action=$1
    {
        for key in REMOTE_DIR REMOTE_ENV_FILES REMOTE_LOG_CONFIG SERVICE_NAME OLD_SERVICE JAVA_BIN JAVA_OPTS \
            BACKUPS_TO_KEEP ALLOW_NEW_DB STOP_STRAY UPLOAD_DIR EXPECTED_SHA256 \
            EXIT_INTERFACE MONITOR_SCRIPT ${HEARTBEATS:-}; do
            printf '%s=%q\n' "$key" "${!key:-}"
        done
        printf 'ACTION=%q\n' "$action"
        cat devops/deploy-remote.sh
    } | ssh "${SSH_OPTS[@]}" "$DEPLOY_HOST" \
        'if [ "$(id -u)" -eq 0 ]; then bash -s; else sudo -n bash -s; fi'
}

build() {
    if [ "$SKIP_TESTS" = 1 ]; then
        info "Building $JAR (tests skipped)"
        ./gradlew --quiet clean bootJar
    else
        info "Testing and building $JAR"
        ./gradlew --quiet clean test bootJar
    fi
    [ -f "$JAR" ] || fail "$JAR was not built"
}

deploy() {
    build
    info "Checking $DEPLOY_HOST"
    remote preflight

    UPLOAD_DIR=$(ssh "${SSH_OPTS[@]}" "$DEPLOY_HOST" 'mktemp -d /tmp/wireguard-vpn-deploy.XXXXXX')
    EXPECTED_SHA256=$(shasum -a 256 "$JAR" | cut -d' ' -f1)
    # shellcheck disable=SC2064
    trap "ssh ${SSH_OPTS[*]} '$DEPLOY_HOST' 'rm -rf $UPLOAD_DIR' || true" EXIT
    info "Uploading $(du -h "$JAR" | cut -f1) jar to $DEPLOY_HOST:$UPLOAD_DIR"
    scp -q "${SSH_OPTS[@]}" "$JAR" "$LOG_CONFIG" "$DEPLOY_HOST:$UPLOAD_DIR/"

    info "Installing and restarting $SERVICE_NAME"
    remote activate
    info "Deployed to $DEPLOY_HOST"
}

# The script goes through the same ssh input as deploy-remote.sh, so nothing has to be uploaded first
monitor_check() {
    MONITOR_SCRIPT=$(base64 < devops/monitor.sh | tr -d '\n')
    remote monitor-check
}

monitor() {
    local key url seen=" "
    local pattern='^https://[a-z0-9.-]+\.(betterstack|betteruptime)\.com/api/v1/heartbeat/[A-Za-z0-9_-]+$'
    HEARTBEATS="HEARTBEAT_SERVER HEARTBEAT_WIREGUARD HEARTBEAT_EXIT HEARTBEAT_WEB"
    for key in $HEARTBEATS; do
        url="${!key:-}"
        [ -n "$url" ] || fail "$key is not set in devops/deploy.env"
        # The value is a secret, so it isn't printed
        [[ "$url" =~ $pattern ]] || fail "$key is not a Better Stack heartbeat URL (https://.../api/v1/heartbeat/<token>)"
        case "$seen" in *" $url "*) fail "$key has the same URL as another heartbeat" ;; esac
        seen="$seen$url "
    done
    MONITOR_SCRIPT=$(base64 < devops/monitor.sh | tr -d '\n')
    info "Installing the health checks on $DEPLOY_HOST"
    remote monitor
}

case "$ACTION" in
    deploy) deploy ;;
    status) remote status ;;
    unlock) remote unlock ;;
    rollback) remote rollback ;;
    monitor-check) monitor_check ;;
    monitor) monitor ;;
    monitor-off) remote monitor-off ;;
    logs)
        ssh -t "${SSH_OPTS[@]}" "$DEPLOY_HOST" \
            "S=; [ \"\$(id -u)\" -eq 0 ] || S=sudo; \$S tail -n 100 -F \"\$(ls -1t '$REMOTE_DIR'/logs/*.log | head -n 1)\"" ;;
    -h|--help|help) sed -n '2,18p' "$0" | sed 's/^# \{0,1\}//' ;;
    *) fail "Unknown command '$ACTION', see devops/deploy.sh --help" ;;
esac
