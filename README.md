# WireGuard VPN configs

A small web app on the VPN entry node for managing WireGuard client configurations: list them (with each peer's last handshake and transfer), create one (its QR code and `.conf` download are shown once, at creation: private keys are not stored), delete them, and check that the DB, `wg0.conf` and the running interface agree. It replaces the former Telegram bot and keeps the bot's RocksDB storage, so configurations created from the bot are still listed and can be deleted.

---

## Architecture

```
Browser ──HTTPS──> Cloudflare Tunnel / reverse proxy ──HTTP──> WebServer (127.0.0.1:8080, JDK HttpServer)
                                                                  │  AuthService (session cookie, failed login lockout)
                                                                  ▼
                                                             VpnConfigService ──> PrincipalService ──> RocksDB (PrincipalDB)
                                                                  │
                                                                  ▼
                                                             VpnService ──> wg0.conf + wg set / wg show (WireGuardCli)
```

- **Storage**: the principal DB of the bot. Each principal (a former Telegram user, or `web`) holds a list of configurations `{name, publicKey, address, content}`: the client's public key, its address (e.g. `10.7.0.2`) and, in `content`, a placeholder without any key, for older versions (see [Private keys are not stored](#private-keys-are-not-stored)). The client's private key and the preshared key are never stored. New configurations are owned by the synthetic principal `web` (id `0`). The bot's other DBs (states, handlers) are no longer used and are left on disk untouched.
- **Peers**: every configuration has a block in `wg0.conf` between `# BEGIN_PEER <ownerId>_<name>` and `# END_PEER <ownerId>_<name>`, the same naming as the bot used. A new block is appended after one blank line (on a new line even if the file doesn't end with a newline, in the file's line endings, `\n` or `\r\n`); a removed block takes the blank line right before it along only when the block is followed by a blank line or the end of the file (in a run of blocks without blank lines between them, the blank line before the run stays); every other line is kept as it was, trailing newline included. All blocks with the peer's name are removed.
- **Editing `wg0.conf`** (`WireGuardConfigFile`):
  - **Markers are checked** before every change: every `# BEGIN_PEER <name>` must be closed by `# END_PEER <name>` with the same name before the next marker (no nesting, no unclosed block, no `END_PEER` without its `BEGIN_PEER`, no marker without a name). This is checked on the current file before it is changed, and on the new content before it is written: a broken file is never rewritten. An add is then refused and changes nothing; a delete still revokes the peer (see Failures). The error, in the log, names the line; fix the file by hand.
  - **Atomic replace**: the new content is written to a new file `wg0.conf.<random>.tmp` in the same directory, created with mode `0600` (exclusively, and written through the handle that created it), flushed to disk (`fsync`), then renamed over `wg0.conf` (and the directory is flushed too, where the OS supports it). So `wg0.conf` is always either the old or the new content, and ends up `0600`, owned by the service's user (root). The temporary file is deleted when anything fails before the rename; only a crash can leave a `wg0.conf.*.tmp` behind (delete it).
  - **Backup**: before each change, the current `wg0.conf` is kept as `wg0.conf.bak` (one backup, replaced by every change; mode `0600` like `wg0.conf`, since it holds the same keys, and written the same atomic way). If the backup can't be written, the change is refused: a change is never made without the backup of the content before it. Putting back the previous file after a failed add doesn't replace the backup, which already holds that content. To undo the last change by hand: `cp -p /etc/wireguard/wg0.conf.bak /etc/wireguard/wg0.conf`, then apply it to the running interface with `wg syncconf wg0 <(wg-quick strip wg0)` (other peers stay connected). This doesn't change the configurations listed by the app, and putting back the backup from before a delete gives the deleted peer VPN access again (the backup keeps that peer until the next change).
- **Applying changes**: a change goes both to `wg0.conf`, so that it survives a restart, and to the running interface with `wg set`, so the interface is never restarted and other users stay connected:
  - add: `wg set wg0 peer <public key> preshared-key <file> allowed-ips <ip>/32`. The preshared key is never put on a command line (command lines are logged and visible to other processes): it is written to a file created with mode `0600` next to `wg0.conf`, and deleted as soon as `wg` returns (only a crash in between can leave a `wg-psk-*.tmp` there; delete it);
  - delete: `wg set wg0 peer <public key> remove` for every public key in the peer's blocks in `wg0.conf` (all blocks of that name) and the configuration's stored public key, each once. So a peer the interface still has is removed even when its block is missing from `wg0.conf`, and removing a peer the interface doesn't have succeeds;
  - public keys, addresses and the interface name are validated before they go on a command line.
  - unlike `wg-quick up`, `wg set` adds no routes: client addresses must be inside the interface's subnet (`Address` in `[Interface]`, e.g. `10.7.0.1/24`), which is routed to the interface already. The allocation guarantees it (see Client addresses).
- **Client addresses** (`ClientAddressAllocator`): a new client gets the lowest free address of the server's subnet, read from `wg0.conf` on every add:
  - the subnet is the first IPv4 entry of `Address` in `[Interface]` (in file order, across `Address` lines; IPv6 entries are skipped), e.g. `10.7.0.0/24` from `Address = 10.7.0.1/24, fd00::1/64`. Keys and section names are read in any case and spacing, `#` starts a comment, entries are separated by commas and/or spaces. An add is refused, changing nothing, when there is no IPv4 `Address`, it isn't valid, or its subnet holds no client (`/31`, `/32`, or no prefix length);
  - never the network address, the broadcast address or any of the server's own addresses (every IPv4 `Address` entry of `[Interface]` inside the subnet, e.g. `10.7.0.2` in `Address = 10.7.0.1/24, 10.7.0.2/32`; only the first one defines the subnet);
  - an address is in use when an `AllowedIPs` entry of a `[Peer]` (any peer in the file, with or without `BEGIN_PEER` markers) is inside the subnet and smaller than it: a single address (`10.7.0.5/32` or `10.7.0.5`), or a range such as `10.7.0.4/30`, all of whose addresses are in use. An entry as wide as the subnet or wider but written with an address of the subnet (e.g. `10.7.0.5/24` or `10.7.0.5/16`, edited by hand) takes that one address. Other entries outside the subnet or covering all of it (`0.0.0.0/0`, `10.0.0.0/8`, `10.7.0.0/24`) and IPv6 entries are ignored: they are routes, not client addresses, and a client's `/32` is more specific than them. They no longer push the allocation out of the subnet. An `AllowedIPs` entry that isn't valid IPv4 or IPv6 refuses the add (the addresses in use can't be told), fix it by hand;
  - the running interface's peers count too: their allowed IPs (`wg show wg0 allowed-ips`, read on every add) take addresses by the same rules as `AllowedIPs` in the file. So a peer that only the running interface has (e.g. after `wg0.conf` was restored by hand) keeps its address: `wg set` would otherwise move it to the new peer, with its traffic. When the running interface can't be read (it is down, or `wg` is missing), the add is refused and nothing is changed (fail-closed): the addresses in use can't be told, and `wg set` would fail anyway;
  - gaps are filled: the address of a deleted configuration is given to the next new one. That is safe because a delete removes the peer from the running interface (`wg set ... remove`) and from `wg0.conf`; while its block is still in `wg0.conf` (e.g. a failed delete) or its peer is still on the interface, its address stays in use;
  - `VPN_MIN_CLIENT_IP`, when set and inside the subnet, is a lower bound: only addresses above it are given (gaps below it are not used). Outside the subnet it is ignored with a warning in the log. Unset (the default) means the whole subnet; `VPN_MIN_CLIENT_IP=10.7.0.1` with `Address = 10.7.0.1/24`, as in existing deployments, gives the same addresses as no bound, starting at `10.7.0.2`;
  - when no address is free, the add fails with "No free client address left in <subnet>" in the log: delete unused configurations, or move to a larger subnet by hand;
  - a client configuration has `Address = <ip>/32`: the server routes only that address to the client (`AllowedIPs = <ip>/32` in `wg0.conf`), and the client sends everything through the tunnel (`AllowedIPs = 0.0.0.0/0`), so it needs no route for the VPN subnet, which could also clash with a local network using the same range. Configurations created before keep their `/24`, which works the same way.
- **The interface must be up** for changes: an add first reads its peers (`wg show`), and `wg set` fails if it isn't up; then the change fails and nothing is changed. Bring it up (`systemctl start wg-quick@wg0`) and repeat. The app never brings the interface up or down.
- **Live status** (`WireGuardCli`): the configs list shows, for each configuration, the last handshake (relative, e.g. "3 min ago", or "never") and the transfer (received / sent by the server since the interface came up) of its peer, found by the configuration's stored public key. The list also shows the public key, shortened (the whole key in the tooltip). It helps to see which configurations are in use. It is read with `wg show wg0 latest-handshakes` and `wg show wg0 transfer` (and `allowed-ips` for adds and the consistency check), never with `wg show wg0 dump`: the dump prints the interface's private key and every preshared key, while these print only public keys, addresses, times and counters. Their output is parsed at once (public key, allowed IPs, handshake time, byte counts; no endpoints) and never logged nor put into an error message (`ExecUtils.execQuietly`; the command line is logged at debug level only, the exit code at warn). When the interface can't be read (it is down, `wg` is missing, the output is unexpected), the configs are still listed, without these columns, under a "Live status unavailable" note; the reason is in the log.
- **Consistency check** (`Reconciliation`), read-only: it reports, never fixes. It runs once at startup (logged as a warning listing every difference with names, public keys and addresses; one info line when everything agrees; a failure is logged and never stops the app) and on demand with "Check consistency" in the UI (`GET /api/reconcile`). It compares:
  - the configurations in the DB, with their stored public keys;
  - every `[Peer]` of `wg0.conf` (its block name, `PublicKey` and `AllowedIPs`), inside `BEGIN_PEER` blocks or not;
  - the running interface (`wg show wg0 allowed-ips`).

  A configuration is matched to `wg0.conf` by its public key, or, when no `[Peer]` has it, by its block name `<ownerId>_<name>`; to the interface by its public key or the keys of the `[Peer]`s it was matched to. Blocks with other names (e.g. legacy blocks without the owner prefix, such as `# BEGIN_PEER phone`) and `[Peer]`s outside blocks are matched by key only, since the app only ever changes blocks named `<ownerId>_<name>`; they are reported with the block name as it is (`42_laptop` is shown as owner `42`, name `laptop`). The differences:

  | Kind | Meaning |
  |------|---------|
  | Orphan peer | In `wg0.conf` and/or on the interface, but not in the DB |
  | Missing peer | In the DB, but not in `wg0.conf` and/or not on the interface |
  | Key mismatch | The block named after a configuration has another `PublicKey` than the one stored for it |
  | Block name mismatch | A configuration's key is in a block of another name (or outside blocks): deleting the configuration revokes the peer but leaves that `[Peer]` in `wg0.conf` |
  | Allowed IPs mismatch | The same public key has other `AllowedIPs` in `wg0.conf` than on the interface (compared as the interface holds them: `10.7.0.5` is `10.7.0.5/32`) |
  | Duplicate | Several blocks with the same name, or several `[Peer]`s with the same `PublicKey` |
  | Invalid peer | A `[Peer]` without a valid `PublicKey`, or a configuration in the DB without a valid public key (e.g. none could be derived from its stored configuration when private keys were removed): it is matched by its block name only, and a delete removes only the peer of that block |

  When `wg0.conf` or the interface can't be read, the other sources are still compared and the report says which one is unavailable. Fix differences by hand (see Editing `wg0.conf`), or delete unused configurations.
- **Keys**: client keys are generated in the JVM (`WireGuardKeys`): an X25519 key pair from the JDK and a 32 byte preshared key from `SecureRandom`, in the same base64 format as `wg genkey` / `wg pubkey` / `wg genpsk`. No process is started for them, so keys never show up in process arguments or command logs.
- **Concurrency**: changes are serialized by a lock in `VpnConfigService` (read-modify-write of both the DB and `wg0.conf`).
- **Failures**: a failure never restarts the interface or touches other peers.
  - Add: the peer is written to `wg0.conf`, then added to the interface. If `wg set` fails, the previous `wg0.conf` is put back (through the same atomic write) and the peer is removed from the interface in case it was added partly. When the configuration can't be saved in the DB, its peer is deleted again.
  - Delete: the peer is removed from the interface, then from `wg0.conf`, then the configuration from the DB. If the interface can't be changed, nothing is. If `wg0.conf` can't be written, the peer already has no access but would get it back on a restart of the interface: the delete fails, the configuration stays listed, and deleting it again finishes the job. So a failed delete can't leave a forgotten peer with VPN access. If `wg0.conf` can't be used at all (unreadable, broken markers anywhere in it, or an invalid `PublicKey` in the peer's block), the peer is still removed from the interface by the configuration's stored public key, but `wg0.conf` is left as it is and the delete fails: the configuration stays listed; fix `wg0.conf` by hand (see the error in the log) and delete again to finish. Without a stored key, nothing is changed.

### Private keys are not stored

A client configuration holds the client's private key (and the preshared key): anyone with a copy of it can connect as that client. So it is shown once, when it is created (the QR code and the `.conf` download in the web UI, with a "shown only once" notice; on iOS the button opens the system share sheet with the file, because browsers inside apps such as Telegram can't download it and would share a useless `blob:` link; the dialog closes only when that is confirmed, stays open when the session is lost, and the browser asks before leaving the page while it is open; the files written by the console client), and never stored. The DB keeps the name, the public key and the address, which is enough to list, check and delete the configuration. A leaked DB or backup made after the conversion can't be used to connect. The cost: a configuration can't be downloaded again; if a device lost it, delete the configuration and create a new one.

- **Conversion at startup** (`StoredConfigMigration`): records written by the bot or by earlier versions hold the whole client configuration. On every start of the app, before the web server starts, each record that isn't converted yet gets its public key derived from its `PrivateKey`, its address read from its `Address`, and its `content` replaced by a placeholder without any key (both `PrivateKey` and `PresharedKey` go). The log has one line with the count and the names of the converted configurations (never keys).
  - It is idempotent: a converted record is left as it is, so the following starts change nothing.
  - Crash-safe: all records of a principal are saved with one RocksDB write, so after a crash each principal is either all old or all new; the next start finishes the job. A principal that can't be saved is logged as an error and converted again on the next start; in the meantime its records keep working (their public key is derived from the private key).
  - A record whose public key can't be derived (no valid `PrivateKey`) isn't lost: it is kept with no public key, still without its secrets, logged as a warning, and reported by the consistency check as an invalid peer. Deleting it removes the peer of its block in `wg0.conf`.
  - Failures never keep the app from starting.
  - The console client doesn't convert (it runs with logging off, so the result would go unseen): the next start of the app does.
- **RocksDB files**: overwritten values stay in RocksDB's files (write-ahead log, table files) until they are compacted. After the conversion, on every start, the app flushes and compacts the whole principal DB, so that none of its files still holds a removed private key (a failure is logged as a warning). The file system may still keep the freed disk blocks; wipe the disk if that matters.
- **Backups still hold private keys**: `deploy.sh` archives the data directory to `$REMOTE_DIR/backups/data-<time>.tar.gz` before every deploy (the last 10 are kept), and the archives made before the first deploy of this version hold the stored private keys (the archive made by that deploy too, since it is taken before the new version starts). They are not deleted by the app (only rotated out by later deploys, which keep the last 10). To purge them once the new version has started and its log shows the conversion: `ssh <host> 'ls -l /opt/vpn-bot/backups/'`, then delete the archives made up to and including that deploy, e.g. `ssh <host> 'rm /opt/vpn-bot/backups/data-<time>.tar.gz'` (`shred -u` instead of `rm` where the file system allows overwriting in place). Copies of the DB or of those archives made elsewhere hold them too.
- **Rollback** (`deploy.sh rollback` to the previous jar, which doesn't touch the DB, or going back to the Telegram bot): the converted records stay readable by older versions, which read `{name, content}` and ignore the other fields. `content` is then the placeholder: a configuration that can't be used to connect, holding only the address, the public key in a comment, and a note that the private key isn't stored. So older versions:
  - still list every configuration with its address, and delete it by the keys in its `wg0.conf` block (they can't derive a public key from the placeholder: a peer missing from `wg0.conf` but still on the interface isn't removed by them);
  - show or send the placeholder instead of a configuration when asked to view or download one (the previous web app's "View", the bot's "View device configuration"): it doesn't work as a configuration and says so. Nothing is regenerated or overwritten;
  - write new configurations with their private keys again, and rewrite all records of a principal they change without the `publicKey` and `address` fields: the next start of this version converts them again, and finds the public key and address in the placeholder.
  - The private keys removed by the conversion are gone: a rollback doesn't bring them back. Only a DB backup made before the conversion has them.

### Web API

| Method | Path | Description |
|--------|------|-------------|
| `POST` | `/api/auth/login` | `{"username", "password"}` → `204` with the session cookie; `401` with `attemptsLeft`; `503` when locked |
| `POST` | `/api/auth/logout` | Ends the session |
| `GET` | `/api/configs` | `[{ownerId, owner, name, address, publicKey, live, lastHandshake, rxBytes, txBytes}]` (no private keys; `publicKey` is `null` when none is stored). `live`: whether the interface has the peer, `null` when unknown; `lastHandshake`: seconds since the epoch, `0` for never, `null` when unknown or not live; `rxBytes`/`txBytes`: received/sent by the server, `null` likewise. Header `X-Live-Status: available` or `unavailable` (the interface can't be read: every live field is `null`) |
| `POST` | `/api/configs` | `{"name"}` → `201` with `{ownerId, owner, name, address, publicKey, confFileName, conf, pngBase64}`: the client configuration with its private key and its QR code, the only time they are sent; `400` bad name, `409` duplicate |
| `GET` | `/api/configs/{ownerId}/{name}` | `410 Gone`: a configuration can't be shown again, its private key is not stored. If a device lost it, delete the configuration and create a new one |
| `DELETE` | `/api/configs/{ownerId}/{name}` | Removes the peer and the configuration |
| `GET` | `/api/reconcile` | The consistency check: `{vpnInterface, fileName, consistent, fileAvailable, liveAvailable, dbPeers, filePeers, livePeers, differences: [{kind, ownerId, owner, name, publicKey, message}]}` (`filePeers`/`livePeers` are `null` when unavailable; unknown fields are `null`). Read-only |
| `GET` | `/` | The web page (`src/main/resources/web`). Up to 900px wide (phones, iPad in portrait) the table is shown as cards |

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
| `VPN_INTERFACE` | `wg0` | Running interface changed with `wg set` (15 characters at most: letters, digits, `_=+.-`) |
| `VPN_PORT` | `80` | Endpoint port written to client configurations |
| `VPN_PUBLIC_KEY`, `SERVER_PUBLIC_IP` | | Server public key and address for client configurations |
| `VPN_MIN_CLIENT_IP` | (none) | Optional: client addresses are allocated above it, inside the subnet of `Address` in `wg0.conf` (ignored with a warning when outside it). Must be an IPv4 address when set |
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

Requires JDK 25 (Gradle picks it through the toolchain, whatever JVM runs Gradle) and Linux with `wg` (wireguard-tools) and the interface up for real changes.

```bash
./gradlew build        # tests + build/libs/wireguard-vpn.jar and wireguard-vpn-console.jar

java --enable-native-access=ALL-UNNAMED \
  "-Dinstance.conf=./devops/property/application.dev.properties" \
  -jar build/libs/wireguard-vpn.jar
# open http://127.0.0.1:8080
```

---

## Server setup

`devops/setup-wireguard.sh <entry IP> <exit IP>` sets up WireGuard on two fresh servers (clients → entry → exit → internet), tests it, and prints the `VPN_*` and `SERVER_PUBLIC_IP` settings for the env file. The app isn't deployed by it. It refuses servers whose WireGuard was set up in another way, so it can't be used on an existing entry node. See [SETUP.md](SETUP.md).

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
devops/deploy.sh rollback   # previous jar (see Rollback in Private keys are not stored)
devops/deploy.sh monitor    # install the health checks (see Monitoring)
```

The deploy runs these steps:

1. Runs the tests and builds `build/libs/wireguard-vpn.jar`.
2. Runs read-only checks on the server, before anything is stopped. It fails if:
   - Java 25+ is missing;
   - the env files are missing, or don't set `WEB_USERNAME`/`WEB_PASSWORD`;
   - the existing RocksDB isn't at `DATABASE_PATH` (this protects against starting with an empty DB because of a wrong path; `ALLOW_NEW_DB=1` overrides it);
   - another process may hold the DB, e.g. the old bot started by hand (`STOP_STRAY=1` stops it; `OLD_SERVICE=<unit>` stops and disables a bot that runs as a systemd unit).
3. Uploads the jar and checks its SHA-256. The Logback configuration is uploaded only if the server has none.
4. Writes the systemd unit, then stops the service gracefully (SIGTERM; Spring closes RocksDB) and archives the data directory to `$REMOTE_DIR/backups/data-<time>.tar.gz` (the last 10 are kept). Archives made before the private keys were removed from the DB still hold them: see Backups in [Private keys are not stored](#private-keys-are-not-stored).
5. Swaps the jar, keeping the previous one as `wireguard-vpn.jar.prev`, and starts the service. It then waits until the page answers, and shows the journal and log tail if it doesn't.

The service runs as root (it edits `/etc/wireguard`, where it also creates its temporary files and `wg0.conf.bak`, and runs `wg set` and `wg show`; it never runs `wg-quick`), like `vpn-bot.service`, with `WorkingDirectory=$REMOTE_DIR`, `Restart=on-failure` and `RestartPreventExitStatus=77`.

To go back to the bot: `systemctl disable --now wireguard-vpn && systemctl enable --now vpn-bot`.

---

## Monitoring

`devops/monitor.sh` runs on the server every minute (systemd timer `wireguard-vpn-monitor`) and pings one [Better Stack](https://betterstack.com) heartbeat per check, only while the check passes. When the pings stop, Better Stack sends an email, so a dead server is noticed too.

| Heartbeat | Setting | Pinged while |
|---|---|---|
| `vpn-server` | `HEARTBEAT_SERVER` | the server runs and can reach Better Stack (no other check) |
| `vpn-wireguard` | `HEARTBEAT_WIREGUARD` | `VPN_INTERFACE` and `EXIT_INTERFACE` (`wg1` by default) are both up |
| `vpn-exit` | `HEARTBEAT_EXIT` | `1.1.1.1` or `8.8.8.8` answers HTTPS through `EXIT_INTERFACE` |
| `vpn-web` | `HEARTBEAT_WEB` | the web page answers on the server itself (it doesn't after a lockout). A tunnel or proxy in front of it isn't checked |

Setup:

1. In Better Stack, open Heartbeats and create the four heartbeats: expected every 1 minute, grace period 3 minutes, email in the on-call escalation settings. The grace period covers short failures and the restart during a deploy.
2. Put their secret URLs in `devops/deploy.env`.
3. `devops/deploy.sh monitor-check` runs the checks once: it installs nothing and sends nothing to Better Stack.
4. `devops/deploy.sh monitor` installs them. It stops before installing when a check fails, since a heartbeat that was never pinged doesn't alert.

- Run `monitor` again after changing `monitor.sh`, the URLs, `VPN_INTERFACE`, `WEB_HOST` or `WEB_PORT`; a normal deploy doesn't touch the checks.
- The email says which heartbeat stopped, not why: the reason is in `devops/deploy.sh status`, or `journalctl -u wireguard-vpn-monitor` on the server.
- `devops/deploy.sh monitor-off` removes the checks. Pause the heartbeats in Better Stack first, or they will alert.
- The URLs are secrets (whoever has one can fake a healthy check). On the server they are in `$REMOTE_DIR/monitor/monitor.env`, mode `0600`.

---

## Publishing the page

The page carries WireGuard private keys (when a configuration is created), so it must only be served over HTTPS. Options:

1. **Cloudflare Tunnel + Cloudflare Access (recommended)**: `cloudflared` on the server opens an outbound tunnel. `vpn-admin.<your-domain>` → `http://127.0.0.1:8080`, with no inbound port and automatic TLS. Keep `WEB_HOST=127.0.0.1`. A free Cloudflare Access policy (e.g. email one-time code for your address) means strangers never reach the login, so they can't trigger the lockout.
2. **Caddy or nginx with Let's Encrypt** on the server, proxying to `127.0.0.1:8080`. The DNS record can be proxied through Cloudflare (orange cloud, "Full (strict)" TLS); firewall the origin to Cloudflare's IP ranges.
3. **Only over the VPN**: `WEB_HOST=10.7.0.1` (the server's WireGuard address). Nothing is public, but you need a working VPN device to manage configs.
4. **SSH tunnel**: `ssh -L 8080:127.0.0.1:8080 vpn-in`, then open `http://localhost:8080`. Zero exposure, no domain.

---

## Console client

`build/libs/wireguard-vpn-console.jar` creates a configuration without the web server, the same way the web UI does (owner `web`, only the name, public key and address are stored), and writes `<name>.conf` and `<name>.png` locally (mode `0600`): they are the only copy of the private key. When the `.conf` file can't be written, the configuration is deleted again, since it couldn't be shown again; when only the `.png` can't be, a warning is printed. RocksDB allows a single process, so stop the service first.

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
├── service/                # VpnService (wg0.conf, wg set, wg show), VpnConfigService (configs), Reconciliation (consistency check), StoredConfigMigration (stored private keys removal)
├── storage/                # RocksDB key-value storage
├── web/                    # WebServer, AuthService, FailedLoginCounter
└── utils/                  # IP allocation, peer blocks, wg0.conf writes, QR codes, key generation, wg commands and output parsing, process execution
src/main/resources/web/     # index.html, app.js, app.css
devops/                     # deploy.sh, deploy-remote.sh, monitor.sh, setup-wireguard.sh, setup-wireguard-remote.sh, test/ (Docker test of the setup), logback template, example properties
```
