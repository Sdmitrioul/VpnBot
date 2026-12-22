package com.dskroba.vpn.utils;

import com.dskroba.vpn.exception.CustomException;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Changes the peers of a running WireGuard interface with {@code wg set}, leaving the other peers connected.
 * <p>
 * Everything put into a command line is validated first, so a value can't be read as an option. The preshared key
 * never is: {@code wg} reads it from a file that only the owner can read, deleted as soon as {@code wg} returns,
 * because command lines are logged (see {@link ExecUtils#exec(String...)}) and visible to other processes.
 * <p>
 * The live state is read with {@code wg show <interface> allowed-ips}, {@code latest-handshakes} and
 * {@code transfer}, which print public keys, addresses and counters only. Never with {@code wg show <interface> dump}:
 * it prints the interface's private key and every preshared key. Their output is parsed at once and not logged
 * ({@link CommandRunner#runQuietly}).
 */
public class WireGuardCli {
    private static final Logger log = LogManager.getLogger(WireGuardCli.class);

    /**
     * What {@code wg-quick} accepts (at most 15 characters, the kernel's limit), without a leading {@code -}.
     */
    private static final Pattern INTERFACE_NAME = Pattern.compile("[A-Za-z0-9_=+.][A-Za-z0-9_=+.-]{0,14}");
    /**
     * Base64 of exactly 32 bytes: 42 characters, one whose two low bits are zero and the padding.
     */
    private static final Pattern KEY = Pattern.compile("[A-Za-z0-9+/]{42}[AEIMQUYcgkosw048]=");
    private static final String OCTET = "(?:25[0-5]|2[0-4][0-9]|1[0-9][0-9]|[1-9]?[0-9])";
    private static final Pattern IPV4 = Pattern.compile("(?:" + OCTET + "\\.){3}" + OCTET);
    private static final Pattern FIELD_SEPARATOR = Pattern.compile("[\\s,]+");
    private static final Pattern LINE_TERMINATOR = Pattern.compile("\\r?\\n");
    private static final Pattern NUMBER = Pattern.compile("[0-9]{1,18}");
    /**
     * What {@code wg show <interface> allowed-ips} prints for a peer without allowed IPs.
     */
    private static final String NONE = "(none)";
    private static final Pattern IPV6_CIDR = Pattern.compile("[0-9A-Fa-f:.]*:[0-9A-Fa-f:.]*(?:/(?:12[0-8]|1[01][0-9]|[1-9]?[0-9]))?");

    private final String vpnInterface;
    private final Path keyFileDirectory;
    private final CommandRunner runner;

    /**
     * @param keyFileDirectory where the preshared key files are created for the moment {@code wg} runs,
     *                         e.g. {@code /etc/wireguard}, which already holds the keys
     */
    public WireGuardCli(String vpnInterface, Path keyFileDirectory, CommandRunner runner) {
        if (!isValidInterfaceName(vpnInterface)) {
            throw new IllegalArgumentException("Invalid WireGuard interface name: " + vpnInterface);
        }
        this.vpnInterface = vpnInterface;
        this.keyFileDirectory = Objects.requireNonNull(keyFileDirectory, "keyFileDirectory");
        this.runner = Objects.requireNonNull(runner, "runner");
    }

    /**
     * Adds a peer, or updates it when its public key is already there:
     * {@code wg set <interface> peer <publicKey> preshared-key <file> allowed-ips <ip>/32}.
     */
    public void addPeer(String publicKey, String presharedKey, String ip) {
        requireKey(publicKey, "Public key");
        requireKey(presharedKey, "Preshared key");
        if (!isValidIpv4(ip)) {
            throw new IllegalArgumentException("Invalid IPv4 address: " + ip);
        }
        Path keyFile = writeKeyFile(presharedKey);
        try {
            runner.run(List.of("wg", "set", vpnInterface,
                    "peer", publicKey,
                    "preshared-key", keyFile.toString(),
                    "allowed-ips", ip + "/32"));
        } finally {
            deleteKeyFile(keyFile);
        }
    }

    /**
     * Removes a peer: {@code wg set <interface> peer <publicKey> remove}. Succeeds when the interface has no such peer.
     */
    public void removePeer(String publicKey) {
        requireKey(publicKey, "Public key");
        runner.run(List.of("wg", "set", vpnInterface, "peer", publicKey, "remove"));
    }

    /**
     * The allowed IPs of every peer of the running interface, by public key, as {@code wg} prints them (e.g.
     * {@code 10.7.0.2/32}, IPv6 entries too): {@code wg show <interface> allowed-ips}.
     *
     * @throws ExecUtils.CommandException when {@code wg} fails, e.g. the interface is down
     * @throws CustomException            when its output can't be parsed
     */
    public Map<String, List<String>> liveAllowedIps() {
        return parseAllowedIps(show("allowed-ips"));
    }

    /**
     * The latest handshake and the transfer of every peer of the running interface, by public key:
     * {@code wg show <interface> latest-handshakes} and {@code wg show <interface> transfer}. A peer is in the result
     * when the first command printed it (a peer added between the two commands has zero transfer).
     *
     * @throws ExecUtils.CommandException when {@code wg} fails, e.g. the interface is down
     * @throws CustomException            when its output can't be parsed
     */
    public Map<String, PeerActivity> livePeerActivity() {
        Map<String, Long> handshakes = parseLatestHandshakes(show("latest-handshakes"));
        Map<String, long[]> transfer = parseTransfer(show("transfer"));
        Map<String, PeerActivity> result = new LinkedHashMap<>();
        handshakes.forEach((publicKey, handshake) -> {
            long[] bytes = transfer.getOrDefault(publicKey, new long[2]);
            result.put(publicKey, new PeerActivity(handshake, bytes[0], bytes[1]));
        });
        return result;
    }

    private String show(String field) {
        return runner.runQuietly(List.of("wg", "show", vpnInterface, field));
    }

    /**
     * Parses {@code wg show <interface> allowed-ips}: per line a public key, then its allowed IPs separated by
     * spaces or tabs (commas accepted too), or {@code (none)} alone. Any other entry (e.g. a key or a port, as in the
     * {@code dump} format, whose first line starts with the private key) fails the parsing.
     */
    static Map<String, List<String>> parseAllowedIps(String output) {
        Map<String, List<String>> result = new LinkedHashMap<>();
        forEachLine(output, "allowed-ips", fields -> {
            if (fields.length < 2) {
                return false;
            }
            List<String> allowedIps = Arrays.asList(fields).subList(1, fields.length);
            if (allowedIps.equals(List.of(NONE))) {
                result.put(fields[0], List.of());
                return true;
            }
            if (!allowedIps.stream().allMatch(WireGuardCli::isAllowedIp)) {
                return false;
            }
            result.put(fields[0], List.copyOf(allowedIps));
            return true;
        });
        return result;
    }

    /**
     * @return whether it is an IPv4 address with an optional prefix length, or something shaped like an IPv6 one
     * (hex digits, colons and dots, with an optional prefix length): never a key, a port or a word
     */
    private static boolean isAllowedIp(String entry) {
        try {
            Ipv4Cidr.parse(entry);
            return true;
        } catch (IllegalArgumentException e) {
            return IPV6_CIDR.matcher(entry).matches();
        }
    }

    /**
     * Parses {@code wg show <interface> latest-handshakes}: per line a public key and the time of its latest
     * handshake in seconds since the epoch, {@code 0} when it never had one.
     */
    static Map<String, Long> parseLatestHandshakes(String output) {
        Map<String, Long> result = new LinkedHashMap<>();
        forEachLine(output, "latest-handshakes", fields -> {
            if (fields.length != 2 || !NUMBER.matcher(fields[1]).matches()) {
                return false;
            }
            result.put(fields[0], Long.parseLong(fields[1]));
            return true;
        });
        return result;
    }

    /**
     * Parses {@code wg show <interface> transfer}: per line a public key, the bytes received and the bytes sent.
     */
    static Map<String, long[]> parseTransfer(String output) {
        Map<String, long[]> result = new LinkedHashMap<>();
        forEachLine(output, "transfer", fields -> {
            if (fields.length != 3 || !NUMBER.matcher(fields[1]).matches() || !NUMBER.matcher(fields[2]).matches()) {
                return false;
            }
            result.put(fields[0], new long[]{Long.parseLong(fields[1]), Long.parseLong(fields[2])});
            return true;
        });
        return result;
    }

    /**
     * Splits every non-blank line into fields, the first one a public key.
     *
     * @throws CustomException naming the line, never its content, when a line has no valid public key first or
     *                         {@code parser} returns {@code false}
     */
    private static void forEachLine(String output, String field, Predicate<String[]> parser) {
        String[] lines = LINE_TERMINATOR.split(output == null ? "" : output, -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].strip();
            if (line.isEmpty()) {
                continue;
            }
            String[] fields = FIELD_SEPARATOR.split(line);
            if (!isValidKey(fields[0]) || !parser.test(fields)) {
                throw new CustomException("Unexpected output of wg show %s on line %d".formatted(field, i + 1));
            }
        }
    }

    public String vpnInterface() {
        return vpnInterface;
    }

    public static boolean isValidInterfaceName(String name) {
        return name != null && INTERFACE_NAME.matcher(name).matches() && !name.equals(".") && !name.equals("..");
    }

    /**
     * @return whether it is a base64 WireGuard key ({@code wg genkey}, {@code wg pubkey}, {@code wg genpsk} format)
     */
    public static boolean isValidKey(String key) {
        return key != null && KEY.matcher(key).matches();
    }

    /**
     * @return whether it is a dotted-quad IPv4 address, without leading zeros
     */
    public static boolean isValidIpv4(String ip) {
        return ip != null && IPV4.matcher(ip).matches();
    }

    /**
     * @param latestHandshake seconds since the epoch, {@code 0} when the peer never had a handshake
     */
    public record PeerActivity(long latestHandshake, long rxBytes, long txBytes) {
    }

    private static void requireKey(String key, String what) {
        if (!isValidKey(key)) {
            // never the value: it may be a secret
            throw new IllegalArgumentException(what + " is not a valid WireGuard key");
        }
    }

    private Path writeKeyFile(String presharedKey) {
        Path file;
        try {
            file = OwnerOnlyFiles.createTempFile(keyFileDirectory, "wg-psk-", ".tmp");
        } catch (IOException | RuntimeException e) {
            throw new CustomException("Unable to create a preshared key file in " + keyFileDirectory, e);
        }
        try {
            Files.writeString(file, presharedKey + "\n", StandardCharsets.US_ASCII);
            return file;
        } catch (IOException | RuntimeException e) {
            deleteKeyFile(file);
            throw new CustomException("Unable to write the preshared key file " + file, e);
        }
    }

    private static void deleteKeyFile(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException | RuntimeException e) {
            log.error("Unable to delete the preshared key file {}, delete it by hand", file, e);
        }
    }
}
