# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

A small web app that runs on a WireGuard entry node and manages client configurations (list, create, delete, consistency check). It replaced a Telegram bot and still uses the bot's RocksDB. `README.md` is the detailed behavior spec (file editing rules, address allocation, failure handling, web API, deployment): read the relevant section before changing behavior, and update it in the same change.

## Commands

JDK 25 is resolved through the Gradle toolchain. There is no linter.

```bash
./gradlew build                                   # tests + both jars in build/libs
./gradlew test
./gradlew test --tests '*VpnServiceTest'          # one class
./gradlew test --tests '*VpnServiceTest.methodName'
./gradlew bootJar                                 # wireguard-vpn.jar only
./gradlew consoleBootJar                          # wireguard-vpn-console.jar only

java --enable-native-access=ALL-UNNAMED \
  "-Dinstance.conf=./devops/property/application.dev.properties" \
  -jar build/libs/wireguard-vpn.jar               # http://127.0.0.1:8080
```

`application.dev.properties` is git-ignored; create it from `devops/property/example.properties`. Real add/delete needs Linux with `wg` and the interface up; tests don't, they use fakes.

`devops/deploy.sh [deploy|status|logs|unlock|rollback|monitor-check|monitor|monitor-off]` acts on the production server over SSH (`deploy-remote.sh` is the part that runs there; `monitor.sh` is the health check script that `monitor` installs with a systemd timer).

`devops/setup-wireguard.sh [setup|check|verify|remove] <entry IP> <exit IP>` sets up WireGuard on two fresh servers (`setup-wireguard-remote.sh` is the part that runs there), see `SETUP.md`. It is separate from `deploy.sh` and must never change a `wg0.conf` that it didn't create. Test it only with `devops/test/setup-wireguard-test.sh [base image]` (Docker).

## Architecture

```
web/WebServer (JDK HttpServer) + AuthService ─┐
console/VpnConsoleClient ─────────────────────┴─> VpnConfigService ─┬─> PrincipalService ─> RocksDB
                                                                    └─> VpnService ─┬─> WireGuardConfigFile (wg0.conf)
                                                                                    └─> WireGuardCli ─> CommandRunner (wg set / wg show)
```

- **Three sources of truth**: the DB, `wg0.conf` and the running interface. `VpnConfigService` coordinates the DB with the peer; `VpnService` coordinates the file with the interface. Most of the complexity is in the order of steps and the rollback on partial failure. `Reconciliation` compares all three and is strictly read-only.
- **Two entry points share the configuration classes**: `WireGuardVpnApp` scans the whole `com.dskroba.vpn` package; `VpnConsoleClient` starts only `DatabaseConfiguration`, `VpnConfiguration` and the principal beans. So web-only and startup work (migration, startup consistency check) belongs in `WebConfiguration`, not `VpnConfiguration`, and `VpnConsoleClient` must not have Spring stereotype annotations.
- **Startup order** (`WebConfiguration`): `StoredConfigMigration` and the DB compaction run before the web server starts, enforced by an otherwise unused parameter of the `webServer` bean. Neither they nor the consistency check may keep the app from starting.
- **Web layer**: no Spring MVC. `WebServer` routes by hand, uses Gson, and serves the plain HTML/JS/CSS page from `src/main/resources/web` (no build step; strict CSP, so no inline scripts).
- **Properties**: `utils/Configuration` loads the `-Dinstance.conf` files (separated by `;`) into system properties, `application.yaml` maps those env-style names to `application.*`, and the `property/` records bind them. A new property needs the yaml mapping, the record, `example.properties` and the README table.
- **Lockout**: the 3rd failed login (a persisted, global counter) exits the process with code 77, which the systemd unit doesn't restart on.

## Invariants

- **Secrets**: client private keys and preshared keys are never stored, logged, put in exception messages or passed on a command line. The client configuration is returned only once, by create. `CommandRunner.run` logs arguments and output; use `runQuietly` for output that is parsed. Never use `wg show <if> dump` (it prints private keys).
- **Never restart the interface** (no `wg-quick`): peers are changed with `wg set`, so other clients stay connected.
- **`wg0.conf` is written only through `WireGuardConfigFile`** (marker validation, backup, atomic replace, mode `0600`). Lines outside the changed peer block must be preserved exactly.
- **Delete must not leave a forgotten peer with access**: interface first, then file, then DB; on failure the configuration stays listed so the delete can be repeated.
- **Stored JSON format is fixed**: the field names of `Principal`, `TelegramId` and `UserVpnConfiguration` are the DB format, shared with the old bot and needed for rollback. Don't rename them, and keep new fields nullable. `UserVpnConfiguration.content` holds a key-free placeholder for older versions.
- **Peer blocks** are named `<ownerId>_<name>` (`# BEGIN_PEER` / `# END_PEER`). Configurations created here belong to `TelegramId.WEB` (id `0`).
- **RocksDB allows one process**: the app and the console client can't run at the same time on the same DB.

## Tests

JUnit 5 without a mocking library or Spring context. `testing/Fakes` has the in-memory `PrincipalService`, a `FakeVpnService`, and `RecordingCommandRunner`, which checks the exact `wg` arguments and simulates failures. `testing/LogCapture` is used to check that secrets are not logged.
