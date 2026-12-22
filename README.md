# WireGuard VPN configs

A small web app on the VPN entry node for managing WireGuard client configurations: list them, create one (with a QR code and a `.conf` download), and delete them. It replaces the former Telegram bot and keeps the bot's RocksDB storage, so configurations created from the bot are still listed and can be deleted.

---

## Architecture

```
Browser ──HTTPS──> Cloudflare Tunnel / reverse proxy ──HTTP──> WebServer (127.0.0.1:8080, JDK HttpServer)
                                                                  │  AuthService (session cookie, failed login lockout)
                                                                  ▼
                                                             VpnConfigService ──> PrincipalService ──> RocksDB (PrincipalDB)
                                                                  │
                                                                  ▼
                                                             VpnService ──> wg0.conf + wg-quick
```

- **Storage**: the principal DB of the bot. Each principal (a former Telegram user, or `web`) holds a list of `{name, content}` configurations. New configurations are owned by the synthetic principal `web` (id `0`). The bot's other DBs (states, handlers) are no longer used and are left on disk untouched.
- **Peers**: every configuration has a block in `wg0.conf` between `# BEGIN_PEER <ownerId>_<name>` and `# END_PEER <ownerId>_<name>`, the same naming as the bot used.
- **Keys**: client keys are generated in the JVM (`WireGuardKeys`): an X25519 key pair from the JDK and a 32 byte preshared key from `SecureRandom`, in the same base64 format as `wg genkey` / `wg pubkey` / `wg genpsk`. No process is started for them, so keys never show up in process arguments or command logs.
- **Concurrency**: changes are serialized by a lock in `VpnConfigService` (read-modify-write of both the DB and `wg0.conf`). When a configuration can't be saved, its peer is removed again. A delete removes the peer first, so a failure can't leave a forgotten peer with VPN access.

### Web API

| Method | Path | Description |
|--------|------|-------------|
| `POST` | `/api/auth/login` | `{"username", "password"}` → `204` with the session cookie; `401` with `attemptsLeft`; `503` when locked |
| `POST` | `/api/auth/logout` | Ends the session |
| `GET` | `/api/configs` | `[{ownerId, owner, name, address}]` (no private keys) |
| `POST` | `/api/configs` | `{"name"}` → `201` with `{..., confFileName, conf, pngBase64}`; `400` bad name, `409` duplicate |
| `GET` | `/api/configs/{ownerId}/{name}` | The configuration with its QR code |
| `DELETE` | `/api/configs/{ownerId}/{name}` | Removes the peer and the configuration |
| `GET` | `/` | The web page (`src/main/resources/web`) |

- The session is a random token in an `HttpOnly; SameSite=Strict` cookie (`Secure` when the request came through HTTPS, based on `X-Forwarded-Proto`), valid for `WEB_SESSION_TTL` (12h by default). Sessions are kept in memory, so a restart logs everyone out.
- `POST` and `DELETE` need an `X-Requested-With` header. Another site can't send it without a CORS preflight that is never allowed, so it can't make a visitor's browser create or delete configs, or burn login attempts.
- Responses carry a strict CSP (no inline scripts), `no-store`, `nosniff` and `DENY` framing headers.

### Failed login lockout

- Every wrong username or password increments a global counter, whoever sends it. A successful login decrements it by one (never below zero).
- On the **3rd** failure the app refuses every request, drops all sessions and exits with code **77**. The systemd unit doesn't restart on that code.
- The counter is stored in `WEB_LOCKOUT_FILE` (default `${DATABASE_PATH}/web-login-failures`), so a restart doesn't give new attempts. While it is at 3, the app refuses to start (exit code 77) and logs the file to delete.
- To unlock: `devops/deploy.sh unlock`, or delete the file on the server and `systemctl start wireguard-vpn`.

> Anyone who can reach the login page can lock the app with three requests. Put it behind Cloudflare Access, the VPN, or an SSH tunnel (see below) so that only you can reach it.

---

## Configuration

Properties are read from the files given in `-Dinstance.conf` (separated by `;`). See `devops/property/example.properties`.

| Property | Default | Description |
|----------|---------|-------------|
| `VPN_CONFIGURATION_FILE` | | Server configuration, e.g. `/etc/wireguard/wg0.conf` |
| `VPN_INTERFACE` | `wg0` | Interface restarted after a change |
| `VPN_PORT` | `80` | Endpoint port written to client configurations |
| `VPN_PUBLIC_KEY`, `SERVER_PUBLIC_IP` | | Server public key and address for client configurations |
| `VPN_MIN_CLIENT_IP` | `10.7.0.1` | Client addresses are allocated after it |
| `DNS_SERVERS` | `8.8.8.8, 8.8.4.4` | DNS in client configurations |
| `DATABASE_PATH`, `DATABASE_NAME_PRINCIPAL` | | RocksDB location: the same values the bot used |
| `WEB_USERNAME`, `WEB_PASSWORD` | | Login; the password must be at least 12 characters |
| `WEB_HOST` | `127.0.0.1` | Bind address; `0.0.0.0` to listen on all interfaces |
| `WEB_PORT` | `8080` | |
| `WEB_LOCKOUT_FILE` | `${DATABASE_PATH}/web-login-failures` | Failed login counter |
| `WEB_SESSION_TTL` | `12h` | Session lifetime |

Telegram properties (`TELEGRAM_*`, `DATABASE_NAME_PRINCIPAL_STATE`, `DATABASE_NAME_PRINCIPAL_HANDLERS`) left in an env file are ignored.

Logging uses Logback through Spring Boot. Pass a configuration with `-Dlogging.config` (on the server: `/opt/vpn-bot/logback-spring.xml`, rolling `logs/*.log` relative to the working directory; `devops/logs/logback-spring.xml` is a template of it). Without it, logs go to the console.

---

## Build and run locally

Requires JDK 25 (Gradle picks it through the toolchain, whatever JVM runs Gradle) and Linux with `wg-quick` for real changes.

```bash
./gradlew build        # tests + build/libs/wireguard-vpn.jar and wireguard-vpn-console.jar

java --enable-native-access=ALL-UNNAMED \
  "-Dinstance.conf=./devops/property/application.dev.properties" \
  -jar build/libs/wireguard-vpn.jar
# open http://127.0.0.1:8080
```

---

## Deploy

`devops/deploy.sh` builds the jar, uploads it with `scp` and runs it as the systemd service `wireguard-vpn`. It reuses the bot's server setup as is:

| | Server path (default) |
|---|---|
| Working directory | `/opt/vpn-bot` |
| Env file | `/opt/vpn-bot/config/vpn-bot.properties` |
| Logback configuration | `/opt/vpn-bot/logback-spring.xml` (uploaded from the template only if missing) |
| RocksDB | `DATABASE_PATH` from the env file (`/opt/vpn-bot/data/db`) |
| Jar | `/opt/vpn-bot/wireguard-vpn.jar` (the old `WireguardVpnBot-*.jar` files are left alone) |
| Old unit | `vpn-bot.service` is stopped and disabled (`OLD_SERVICE`) |

```bash
cp devops/deploy.env.example devops/deploy.env   # set DEPLOY_HOST
# on the server, add WEB_USERNAME and WEB_PASSWORD (12+ characters) to config/vpn-bot.properties
devops/deploy.sh            # deploy
devops/deploy.sh status     # service state, failed login counter, last log lines
devops/deploy.sh logs       # follow the newest logs/*.log
devops/deploy.sh unlock     # after a lockout
devops/deploy.sh rollback   # previous jar
```

The deploy runs these steps:

1. Runs the tests and builds `build/libs/wireguard-vpn.jar`.
2. Runs read-only checks on the server, before anything is stopped. It fails if:
   - Java 25+ is missing;
   - the env files are missing, or don't set `WEB_USERNAME`/`WEB_PASSWORD`;
   - the existing RocksDB isn't at `DATABASE_PATH` (this protects against starting with an empty DB because of a wrong path; `ALLOW_NEW_DB=1` overrides it);
   - another process may hold the DB, e.g. the old bot started by hand (`STOP_STRAY=1` stops it; `OLD_SERVICE=<unit>` stops and disables a bot that runs as a systemd unit).
3. Uploads the jar and checks its SHA-256. The Logback configuration is uploaded only if the server has none.
4. Writes the systemd unit, then stops the service gracefully (SIGTERM; Spring closes RocksDB) and archives the data directory to `$REMOTE_DIR/backups/data-<time>.tar.gz` (the last 10 are kept).
5. Swaps the jar, keeping the previous one as `wireguard-vpn.jar.prev`, and starts the service. It then waits until the page answers, and shows the journal and log tail if it doesn't.

The service runs as root (it edits `/etc/wireguard` and runs `wg-quick`), like `vpn-bot.service`, with `WorkingDirectory=$REMOTE_DIR`, `Restart=on-failure` and `RestartPreventExitStatus=77`.

To go back to the bot: `systemctl disable --now wireguard-vpn && systemctl enable --now vpn-bot`.

---

## Publishing the page

The page carries WireGuard private keys, so it must only be served over HTTPS. Options:

1. **Cloudflare Tunnel + Cloudflare Access (recommended)**: `cloudflared` on the server opens an outbound tunnel. `vpn-admin.<your-domain>` → `http://127.0.0.1:8080`, with no inbound port and automatic TLS. Keep `WEB_HOST=127.0.0.1`. A free Cloudflare Access policy (e.g. email one-time code for your address) means strangers never reach the login, so they can't trigger the lockout.
2. **Caddy or nginx with Let's Encrypt** on the server, proxying to `127.0.0.1:8080`. The DNS record can be proxied through Cloudflare (orange cloud, "Full (strict)" TLS); firewall the origin to Cloudflare's IP ranges.
3. **Only over the VPN**: `WEB_HOST=10.7.0.1` (the server's WireGuard address). Nothing is public, but you need a working VPN device to manage configs.
4. **SSH tunnel**: `ssh -L 8080:127.0.0.1:8080 vpn-in`, then open `http://localhost:8080`. Zero exposure, no domain.

---

## Console client

`build/libs/wireguard-vpn-console.jar` creates a configuration without the web server, the same way the web UI does (owner `web`), and writes `<name>.conf` and `<name>.png` locally. RocksDB allows a single process, so stop the service first.

```bash
java -Dinstance.conf=/opt/vpn-bot/config/vpn-bot.properties \
  -jar wireguard-vpn-console.jar <config-name> [--out <dir>]
```

---

## Project structure

```
src/main/java/com/dskroba/vpn/
├── WireGuardVpnApp.java    # entry point, lockout exit code
├── configuration/          # Spring configuration: DB, VPN, web
├── console/                # console client
├── principal/              # principal entity, repository, service (RocksDB JSON)
├── property/               # @ConfigurationProperties records
├── service/                # VpnService (wg0.conf, wg-quick), VpnConfigService (configs)
├── storage/                # RocksDB key-value storage
├── web/                    # WebServer, AuthService, FailedLoginCounter
└── utils/                  # IP allocation, peer blocks, QR codes, key generation, process execution
src/main/resources/web/     # index.html, app.js, app.css
devops/                     # deploy.sh, deploy-remote.sh, logback template, example properties
```
