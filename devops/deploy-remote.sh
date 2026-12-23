# Server side of deploy.sh: it is piped through ssh and runs as root (directly or with passwordless sudo).
# deploy.sh prepends the settings (REMOTE_DIR, SERVICE_NAME, ACTION, ...) as variable assignments.
# Not meant to be run by hand.
set -euo pipefail

JAR="$REMOTE_DIR/wireguard-vpn.jar"
UNIT_FILE="/etc/systemd/system/$SERVICE_NAME.service"
BACKUP_DIR="$REMOTE_DIR/backups"
LOCKOUT_EXIT_CODE=77
MONITOR_NAME="$SERVICE_NAME-monitor"
MONITOR_DIR="$REMOTE_DIR/monitor"

log() { echo "  [server] $*"; }
warn() { echo "  [server] WARNING: $*" >&2; }
die() { echo "  [server] ERROR: $*" >&2; exit 1; }

# Value of a key in the env files; a later file overrides an earlier one, as in the application
prop() {
    local key=$1 value="" file line
    local -a files
    IFS=';' read -r -a files <<< "$REMOTE_ENV_FILES"
    for file in "${files[@]}"; do
        [ -f "$file" ] || continue
        line=$(grep -E "^[[:space:]]*${key}[[:space:]]*[=:]" "$file" | tail -n 1 || true)
        if [ -n "$line" ]; then
            value=$(printf '%s' "${line#*[=:]}" | sed -e 's/^[[:space:]]*//' -e 's/[[:space:]]*$//')
        fi
    done
    printf '%s' "$value"
}

# Relative paths in the env files are relative to the working directory of the service
abs_path() {
    case "$1" in
        /*) printf '%s' "$1" ;;
        *) printf '%s/%s' "$REMOTE_DIR" "${1#./}" ;;
    esac
}

data_dir() { abs_path "$(prop DATABASE_PATH)"; }
principal_db() { printf '%s/%s' "$(data_dir)" "$(prop DATABASE_NAME_PRINCIPAL)"; }

lockout_file() {
    local file
    file=$(prop WEB_LOCKOUT_FILE)
    if [ -n "$file" ]; then abs_path "$file"; else printf '%s/web-login-failures' "$(data_dir)"; fi
}

java_bin() {
    if [ -n "$JAVA_BIN" ]; then printf '%s' "$JAVA_BIN"; else command -v java || true; fi
}

# Current application log: the newest logs/*.log (the file name comes from the logback configuration)
current_log() {
    ls -1t "$REMOTE_DIR"/logs/*.log 2> /dev/null | head -n 1 || true
}

service_pid() {
    systemctl show -p MainPID --value "$1" 2>/dev/null || echo 0
}

# Processes, other than our service and the old one being replaced, that may hold the RocksDB lock
stray_pids() {
    local own old
    own=$(service_pid "$SERVICE_NAME")
    old=0
    [ -n "$OLD_SERVICE" ] && old=$(service_pid "$OLD_SERVICE")
    pgrep -f -- '-Dinstance\.conf=|WireguardVpnBot[^ ]*\.jar|wireguard-vpn\.jar' \
        | grep -vx -e "$own" -e "$old" -e "$$" || true
}

health_url() {
    local host port
    host=$(prop WEB_HOST)
    port=$(prop WEB_PORT)
    case "$host" in ""|0.0.0.0|"::") host=127.0.0.1 ;; esac
    printf 'http://%s:%s/' "$host" "${port:-8080}"
}

# Waits until the service is active and answers HTTP; prints diagnostics and fails otherwise
wait_healthy() {
    local url state i
    url=$(health_url)
    for i in $(seq 1 40); do
        sleep 1
        state=$(systemctl show -p ActiveState --value "$SERVICE_NAME")
        case "$state" in
            failed|inactive)
                break ;;
            active)
                if ! command -v curl > /dev/null; then
                    [ "$i" -ge 10 ] && { log "Service is active (curl is missing, HTTP not checked)"; return 0; }
                elif curl -fsS -o /dev/null --max-time 3 "$url"; then
                    log "Service is up: $url answers"
                    return 0
                fi ;;
        esac
    done
    echo "  [server] Service did not become healthy (state: $state). Last journal lines:" >&2
    journalctl -u "$SERVICE_NAME" -n 30 --no-pager >&2 || true
    local file
    file=$(current_log)
    if [ -n "$file" ]; then
        echo "  [server] Last lines of $file:" >&2
        tail -n 30 "$file" >&2
    fi
    return 1
}

write_unit() {
    local java opts tmp
    java=$(java_bin)
    opts="$JAVA_OPTS --enable-native-access=ALL-UNNAMED"
    tmp=$(mktemp)
    cat > "$tmp" <<EOF
# Managed by devops/deploy.sh, changes are overwritten on deploy
[Unit]
Description=WireGuard VPN configs web UI
After=network-online.target wg-quick@wg0.service
Wants=network-online.target
StartLimitIntervalSec=300
StartLimitBurst=5

[Service]
Type=simple
User=root
WorkingDirectory=$REMOTE_DIR
ExecStart=$java $opts "-Dinstance.conf=$REMOTE_ENV_FILES" "-Dlogging.config=$REMOTE_LOG_CONFIG" -jar $JAR
# SIGTERM: Spring closes the web server and RocksDB; the JVM then exits with 143
SuccessExitStatus=143
TimeoutStopSec=30
Restart=on-failure
RestartSec=5
# Exit code after too many failed logins: stay stopped until unlocked (deploy.sh unlock)
RestartPreventExitStatus=$LOCKOUT_EXIT_CODE

[Install]
WantedBy=multi-user.target
EOF
    if ! cmp -s "$tmp" "$UNIT_FILE" 2> /dev/null; then
        install -m 0644 "$tmp" "$UNIT_FILE"
        log "Installed $UNIT_FILE"
    fi
    rm -f "$tmp"
    systemctl daemon-reload
    systemctl enable --quiet "$SERVICE_NAME"
}

stop_service() {
    if systemctl is-active --quiet "$1"; then
        log "Stopping $1 (waits until RocksDB is closed)"
        systemctl stop "$1"
    fi
}

stop_strays() {
    local pids pid i
    pids=$(stray_pids)
    [ -z "$pids" ] && return 0
    if [ "$STOP_STRAY" != 1 ]; then
        die "Other processes may hold the database: $(echo $pids). Stop them, or run with STOP_STRAY=1."
    fi
    log "Stopping stray processes: $(echo $pids)"
    kill -TERM $pids 2> /dev/null || true
    for i in $(seq 1 30); do
        sleep 1
        pids=$(stray_pids)
        [ -z "$pids" ] && return 0
    done
    die "Processes did not stop in 30s: $(echo $pids)"
}

backup_db() {
    local dir ts archive
    dir=$(data_dir)
    [ -d "$dir" ] || { log "No data directory $dir yet, nothing to back up"; return 0; }
    ts=$(date +%Y%m%d-%H%M%S)
    archive="$BACKUP_DIR/data-$ts.tar.gz"
    mkdir -p "$BACKUP_DIR"
    chmod 700 "$BACKUP_DIR"
    tar -czf "$archive" -C "$(dirname "$dir")" "$(basename "$dir")"
    chmod 600 "$archive"
    log "Database backed up (service stopped, so the copy is consistent): $archive"
    ls -1t "$BACKUP_DIR"/data-*.tar.gz | tail -n +$((BACKUPS_TO_KEEP + 1)) | xargs -r rm -f
}

preflight() {
    local java version file db password username lockout count pids
    [ -d "$REMOTE_DIR" ] || die "$REMOTE_DIR does not exist"
    command -v systemctl > /dev/null || die "systemd is required"

    local -a files
    IFS=';' read -r -a files <<< "$REMOTE_ENV_FILES"
    for file in "${files[@]}"; do
        [ -f "$file" ] || die "Env file $file does not exist (REMOTE_ENV_FILES)"
    done

    java=$(java_bin)
    [ -n "$java" ] && [ -x "$java" ] || die "java is not found; install Java 25+ or set JAVA_BIN"
    version=$("$java" -version 2>&1 | head -n 1 | sed -E 's/.*version "([0-9]+).*/\1/')
    [[ "$version" =~ ^[0-9]+$ ]] && [ "$version" -ge 25 ] || die "Java 25+ is required, $java is: $("$java" -version 2>&1 | head -n 1)"

    username=$(prop WEB_USERNAME)
    password=$(prop WEB_PASSWORD)
    [ -n "$username" ] || die "WEB_USERNAME is not set in $REMOTE_ENV_FILES"
    [ "${#password}" -ge 12 ] || die "WEB_PASSWORD is missing or shorter than 12 characters in $REMOTE_ENV_FILES"

    file=$(prop VPN_CONFIGURATION_FILE)
    [ -f "$file" ] || die "VPN_CONFIGURATION_FILE '$file' does not exist"

    [ -n "$(prop DATABASE_PATH)" ] && [ -n "$(prop DATABASE_NAME_PRINCIPAL)" ] \
        || die "DATABASE_PATH and DATABASE_NAME_PRINCIPAL must be set in $REMOTE_ENV_FILES"
    db=$(principal_db)
    if [ -f "$db/CURRENT" ]; then
        log "Existing database: $db ($(du -sh "$db" | cut -f1))"
    elif [ "$ALLOW_NEW_DB" = 1 ]; then
        warn "No database at $db, a new empty one will be created (ALLOW_NEW_DB=1)"
    else
        die "No RocksDB at $db: check DATABASE_PATH (relative paths resolve against $REMOTE_DIR). Set ALLOW_NEW_DB=1 to start with an empty one."
    fi

    pids=$(stray_pids)
    if [ -n "$pids" ]; then
        echo "  [server] Processes that may hold the database:" >&2
        ps -o pid=,args= -p "$(echo $pids | tr ' ' ',')" >&2 || true
        [ "$STOP_STRAY" = 1 ] || die "Stop them (e.g. the old bot), set OLD_SERVICE if it is a systemd unit, or run with STOP_STRAY=1."
        warn "They will be stopped (STOP_STRAY=1)"
    fi
    if [ -n "$OLD_SERVICE" ] && [ "$OLD_SERVICE" != "$SERVICE_NAME" ] && systemctl is-active --quiet "$OLD_SERVICE"; then
        log "Old service $OLD_SERVICE is running, it will be stopped and disabled"
    fi

    lockout=$(lockout_file)
    if [ -f "$lockout" ]; then
        count=$(cat "$lockout" 2> /dev/null || echo "?")
        if [[ "$count" =~ ^[0-9]+$ ]] && [ "$count" -lt 3 ]; then
            log "Failed login counter: $count ($lockout)"
        else
            warn "Locked after failed logins ($lockout = $count): the service won't start. Run 'deploy.sh unlock' after checking the logs."
        fi
    fi
    log "Preflight OK: java $version, env $REMOTE_ENV_FILES"
}

activate() {
    local uploaded="$UPLOAD_DIR/wireguard-vpn.jar" actual
    [ -f "$uploaded" ] || die "Uploaded jar $uploaded is missing"
    actual=$(sha256sum "$uploaded" | cut -d' ' -f1)
    [ "$actual" = "$EXPECTED_SHA256" ] || die "Uploaded jar checksum mismatch"

    install -m 0644 "$uploaded" "$JAR.new"
    if [ ! -f "$REMOTE_LOG_CONFIG" ]; then
        install -m 0644 "$UPLOAD_DIR/logback-spring.xml" "$REMOTE_LOG_CONFIG"
        log "Installed log configuration $REMOTE_LOG_CONFIG"
    else
        log "Keeping log configuration $REMOTE_LOG_CONFIG"
    fi
    write_unit

    if [ -n "$OLD_SERVICE" ] && [ "$OLD_SERVICE" != "$SERVICE_NAME" ] && systemctl list-unit-files "$OLD_SERVICE.service" > /dev/null 2>&1; then
        stop_service "$OLD_SERVICE"
        systemctl disable --quiet "$OLD_SERVICE" 2> /dev/null || true
    fi
    stop_service "$SERVICE_NAME"
    stop_strays
    backup_db

    [ -f "$JAR" ] && cp -p "$JAR" "$JAR.prev"
    mv -f "$JAR.new" "$JAR"
    log "Starting $SERVICE_NAME"
    systemctl reset-failed "$SERVICE_NAME" 2> /dev/null || true
    systemctl start "$SERVICE_NAME"
    wait_healthy || die "Deploy failed. The previous jar is $JAR.prev: run 'deploy.sh rollback'."
}

rollback() {
    [ -f "$JAR.prev" ] || die "No previous jar $JAR.prev"
    stop_service "$SERVICE_NAME"
    mv -f "$JAR" "$JAR.failed"
    mv -f "$JAR.prev" "$JAR"
    log "Restored the previous jar (the failed one is $JAR.failed)"
    systemctl reset-failed "$SERVICE_NAME" 2> /dev/null || true
    systemctl start "$SERVICE_NAME"
    wait_healthy || die "Rollback did not start either"
}

unlock() {
    local lockout
    lockout=$(lockout_file)
    if [ -f "$lockout" ]; then
        log "Failed login counter was $(cat "$lockout"), removing $lockout"
        rm -f "$lockout"
    else
        log "Not locked ($lockout does not exist)"
    fi
    systemctl reset-failed "$SERVICE_NAME" 2> /dev/null || true
    if ! systemctl is-active --quiet "$SERVICE_NAME"; then
        systemctl start "$SERVICE_NAME"
        wait_healthy || die "Service did not start"
    fi
}

# Writes monitor.sh and its settings to a directory. The settings hold the heartbeat URLs: mode 0600
write_monitor() {
    local dir=$1 interface key
    interface=$(prop VPN_INTERFACE)
    (
        umask 077
        printf '%s' "$MONITOR_SCRIPT" | base64 -d > "$dir/monitor.sh"
        {
            printf 'VPN_INTERFACE=%q\n' "${interface:-wg0}"
            printf 'EXIT_INTERFACE=%q\n' "$EXIT_INTERFACE"
            printf 'WEB_URL=%q\n' "$(health_url)"
            printf 'WEB_SERVICE=%q\n' "$SERVICE_NAME"
            for key in HEARTBEAT_SERVER HEARTBEAT_WIREGUARD HEARTBEAT_EXIT HEARTBEAT_WEB; do
                printf '%s=%q\n' "$key" "${!key:-}"
            done
        } > "$dir/monitor.env"
    )
}

# Runs the checks once from a temporary directory, without sending heartbeats
monitor_check() {
    local dir result=0 tool
    for tool in curl ip wg base64; do
        command -v "$tool" > /dev/null || die "$tool is required for the health checks"
    done
    dir=$(mktemp -d)
    write_monitor "$dir"
    bash "$dir/monitor.sh" "$dir/monitor.env" --dry-run | sed 's/^/  [server] /' || result=1
    rm -rf "$dir"
    return "$result"
}

monitor() {
    # A heartbeat that was never pinged stays pending and doesn't alert, so start only from a working state
    monitor_check || die "Nothing was installed: fix the failing checks first"

    install -d -m 0700 "$MONITOR_DIR"
    write_monitor "$MONITOR_DIR"
    cat > "/etc/systemd/system/$MONITOR_NAME.service" <<EOF
# Managed by devops/deploy.sh monitor
[Unit]
Description=VPN server health checks (Better Stack heartbeats)

[Service]
Type=oneshot
ExecStart=/usr/bin/env bash $MONITOR_DIR/monitor.sh $MONITOR_DIR/monitor.env
TimeoutStartSec=55
# Only failures reach the journal, not a start and a finish line every minute
SyslogLevel=warning
LogLevelMax=warning
EOF
    cat > "/etc/systemd/system/$MONITOR_NAME.timer" <<EOF
# Managed by devops/deploy.sh monitor
[Unit]
Description=VPN server health checks, every minute

[Timer]
OnCalendar=minutely
AccuracySec=5s

[Install]
WantedBy=timers.target
EOF
    systemctl daemon-reload
    if ! systemctl start "$MONITOR_NAME.service"; then
        journalctl -u "$MONITOR_NAME.service" -n 10 --no-pager >&2 || true
        die "The first run failed (see above): fix it and run 'deploy.sh monitor' again"
    fi
    systemctl enable --quiet "$MONITOR_NAME.timer"
    systemctl restart "$MONITOR_NAME.timer"
    log "All four heartbeats were sent; $MONITOR_NAME.timer repeats them every minute"
}

monitor_off() {
    systemctl disable --now --quiet "$MONITOR_NAME.timer" 2> /dev/null || true
    rm -f "/etc/systemd/system/$MONITOR_NAME.timer" "/etc/systemd/system/$MONITOR_NAME.service"
    rm -rf "$MONITOR_DIR"
    systemctl daemon-reload
    log "Health checks removed"
}

status() {
    local lockout file
    systemctl status "$SERVICE_NAME" --no-pager -l 2>&1 | head -n 12 || true
    lockout=$(lockout_file)
    echo
    if [ -f "$lockout" ]; then echo "Failed login counter: $(cat "$lockout") / 3 ($lockout)"; else echo "Failed login counter: 0 / 3"; fi
    echo "Backups: $(ls -1 "$BACKUP_DIR"/data-*.tar.gz 2> /dev/null | wc -l) in $BACKUP_DIR"
    if systemctl is-active --quiet "$MONITOR_NAME.timer"; then
        echo "Health checks: every minute, last result: $(systemctl show -p Result --value "$MONITOR_NAME.service")"
        journalctl -u "$MONITOR_NAME.service" --since "-1 day" -n 5 --no-pager -q 2> /dev/null || true
    else
        echo "Health checks: not running (deploy.sh monitor)"
    fi
    file=$(current_log)
    if [ -n "$file" ]; then
        echo
        echo "$file:"
        tail -n 15 "$file"
    fi
}

case "$ACTION" in
    preflight) preflight ;;
    activate) activate ;;
    rollback) rollback ;;
    unlock) unlock ;;
    status) status ;;
    monitor-check) monitor_check || die "Some checks failed" ;;
    monitor) monitor ;;
    monitor-off) monitor_off ;;
    *) die "Unknown action $ACTION" ;;
esac
