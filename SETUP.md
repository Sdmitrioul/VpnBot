# WireGuard servers

```
clients ──> server A, entry ──────────────> server B, exit ──> internet
            wg0  10.0.0.1/24  clients       wg0  10.1.0.2/24
            wg1  10.1.0.1/24  tunnel to B
```

Websites see the IP of B. The app (see [README.md](README.md)) runs on A and manages the clients in its `wg0.conf`.

## Setup

Needed: two **fresh** servers with Ubuntu 22.04 or 24.04, and ssh access as root with a key.

```bash
devops/setup-wireguard.sh check <ip_A> <ip_B>    # optional: only check the servers, changes nothing
devops/setup-wireguard.sh <ip_A> <ip_B>          # set up both, test the VPN, print the settings for the app
devops/setup-wireguard.sh verify <ip_A> <ip_B>   # test again later, with a temporary client
devops/setup-wireguard.sh remove <ip_A> <ip_B>   # remove it
```

On the first connection ssh shows the host key of each server: compare it with the one in the provider's console.

If the provider has a firewall of its own, allow **UDP 80** to both servers there. The script can't do or check this for A: the test client runs on A itself. For B, it reports that there is no handshake.

Other settings (`SSH_USER`, `WG_PORT`, `CLIENT_SUBNET`, `TUNNEL_SUBNET`, `CHECK_URL`, `YES`, `FORCE`) are environment variables, see `devops/setup-wireguard.sh --help`. A repeated setup needs the same port and subnets as the first one, and is refused otherwise; `verify` and `remove` read them from the servers.

What to know:

- **It can be repeated**, e.g. after a failure: keys are kept, and an interface is restarted only if its configuration changed. `wg0.conf` on A is never rewritten once it exists, because the clients are in it.
- **It never touches a WireGuard configuration that it didn't create**, so it refuses a server that was set up by hand. It also refuses to connect a working A to another B (see [Replace B](#replace-b)), and `verify` and `remove` refuse two servers that don't belong together. If A was lost or reinstalled, `FORCE=1 devops/setup-wireguard.sh remove <ip_A> <ip_B>` still cleans up B, and everything on that A too.
- **No fallback**: when the tunnel to B is down, clients have no internet, and nothing of theirs leaves through A.
- **The servers don't trust each other**: B can't open connections to A or its clients, also while `wg0` is stopped. The script turns off ssh agent forwarding, whatever `~/.ssh/config` says.
- **Clients can't reach** each other, B itself, or the private networks and metadata service of B's provider. They can reach the services of A, like anybody on the internet, but past a provider firewall.
- **Firewall**: ufw is never turned on. If it's already on, the UDP port is allowed in it.
- **Other forwarding isn't restricted**: IP forwarding is on, so both servers also forward packets between their other interfaces, unless their firewall forbids it. Only packets with forged addresses of the VPN are dropped. Forwarding stays on after `remove`, until a reboot.
- **IPv6** isn't carried: a client with IPv6 at home uses it past the VPN, since the client configurations have only `AllowedIPs = 0.0.0.0/0`.
- **`remove`** keeps the `wg0.conf` of A and its backup by the app (`wg0.conf.bak`), if there is one, as `/etc/wireguard/wg0.conf.removed-<time>` and `wg0.conf.bak.removed-<time>`. They contain the server key and the clients: delete them if they aren't needed.

### Replace B

When B is gone for good, disconnect A from it (on A), and run the setup with the new B. The clients keep their configurations, and have no internet in between:

```bash
systemctl disable --now wg-quick@wg1 && rm /etc/wireguard/wg1.conf    # on A
devops/setup-wireguard.sh <ip_A> <ip_new_B>                           # with the same port and subnets as before
```

If the old B still runs, it keeps its configuration, which is of no use without the key deleted here.

`remove` needs both servers. To clean only A when B is gone, run on A: `systemctl disable --now wg-quick@wg0 wg-quick@wg1`, which also removes the firewall and routing rules. Then delete `wg1.conf` and `chain-rules.sh` in `/etc/wireguard`, `/etc/sysctl.d/99-wireguard-chain.conf`, `/etc/systemd/networkd.conf.d/50-wireguard-chain.conf`, the ufw rule if ufw is on, and `wg0.conf` and `wg0.conf.bak` (both contain the server key) if the clients aren't needed.

## What is on the servers

Forwarding is turned on in `/etc/sysctl.d/99-wireguard-chain.conf`. The interfaces are started at boot by `wg-quick@wg0` (both servers) and `wg-quick@wg1` (A). `/etc/wireguard/chain-rules.sh` holds the firewall and routing rules, with comments; it is run by the hooks in the configurations, and the rules stay as long as one of the interfaces exists. On A, `/etc/systemd/networkd.conf.d/50-wireguard-chain.conf` tells systemd-networkd to leave routes and routing rules of others alone: otherwise `netplan apply` would remove the routing rule for clients, and they would have no internet until `wg0` or `wg1` is restarted.

A, `/etc/wireguard/wg0.conf`:

```
[Interface]
Address = 10.0.0.1/24
ListenPort = 80
PrivateKey = <private key of A for wg0>
MTU = 1280
PreUp = /etc/wireguard/chain-rules.sh up entry 10.0.0.0/24
PostUp = /etc/wireguard/chain-rules.sh up entry 10.0.0.0/24
PostDown = /etc/wireguard/chain-rules.sh down entry 10.0.0.0/24
```

A, `/etc/wireguard/wg1.conf`:

```
[Interface]
Address = 10.1.0.1/24
PrivateKey = <private key of A for wg1>
Table = 51820
PreUp = /etc/wireguard/chain-rules.sh up entry 10.0.0.0/24
PostUp = /etc/wireguard/chain-rules.sh up entry 10.0.0.0/24
PostUp = sysctl -q -w net.ipv4.conf.wg1.rp_filter=2
PostDown = /etc/wireguard/chain-rules.sh down entry 10.0.0.0/24

[Peer]
PublicKey = <public key of B>
Endpoint = <ip_B>:80
AllowedIPs = 0.0.0.0/0
PersistentKeepalive = 25
```

`Table = 51820` makes `wg-quick` put the default route in a table of its own. Only client traffic uses this table (`ip rule: iif wg0 lookup 51820`), so ssh and other traffic of A isn't affected. Don't add the route by hand: `wg-quick` then fails with "File exists".

B, `/etc/wireguard/wg0.conf`:

```
[Interface]
Address = 10.1.0.2/24
ListenPort = 80
PrivateKey = <private key of B>
PreUp = /etc/wireguard/chain-rules.sh up exit 10.1.0.0/24
PostDown = /etc/wireguard/chain-rules.sh down exit 10.1.0.0/24

[Peer]
PublicKey = <public key of A for wg1>
AllowedIPs = 10.1.0.1/32
```

## Useful commands

```bash
wg show                                  # peers, last handshakes, transfer
systemctl restart wg-quick@wg1           # tunnel to B: clients lose the internet for a moment
systemctl restart wg-quick@wg0           # on A: disconnects all clients for a moment
journalctl -u wg-quick@wg0
iptables-save | grep WGCHAIN             # the rules of chain-rules.sh
```

To create keys by hand: `(umask 077; wg genkey > privatekey); wg pubkey < privatekey`.

## Test

`devops/test/setup-wireguard-test.sh [ubuntu:24.04|ubuntu:22.04]` runs the script against Docker containers: setup, traffic, isolation, tunnel down, systemd-networkd, repeated setup, failures, reboot, replacing B and removal. It needs Docker with WireGuard in its kernel, and doesn't use any real server.
