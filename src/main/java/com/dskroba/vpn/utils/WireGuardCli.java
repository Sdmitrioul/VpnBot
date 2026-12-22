package com.dskroba.vpn.utils;

import com.dskroba.vpn.exception.CustomException;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Changes the peers of a running WireGuard interface with {@code wg set}, leaving the other peers connected.
 * <p>
 * Everything put into a command line is validated first, so a value can't be read as an option. The preshared key
 * never is: {@code wg} reads it from a file that only the owner can read, deleted as soon as {@code wg} returns,
 * because command lines are logged (see {@link ExecUtils#exec(String...)}) and visible to other processes.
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
    private static final Set<PosixFilePermission> OWNER_ONLY = PosixFilePermissions.fromString("rw-------");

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

    private static void requireKey(String key, String what) {
        if (!isValidKey(key)) {
            // never the value: it may be a secret
            throw new IllegalArgumentException(what + " is not a valid WireGuard key");
        }
    }

    private Path writeKeyFile(String presharedKey) {
        Path file;
        try {
            file = createOwnerOnlyFile();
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

    /**
     * Creates the file with owner-only permissions from the start: there is no moment when others could open it.
     */
    private Path createOwnerOnlyFile() throws IOException {
        if (keyFileDirectory.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            return Files.createTempFile(keyFileDirectory, "wg-psk-", ".tmp",
                    PosixFilePermissions.asFileAttribute(OWNER_ONLY));
        }
        // not POSIX (not a WireGuard server): restrict it as far as the file system allows
        Path file = Files.createTempFile(keyFileDirectory, "wg-psk-", ".tmp");
        File asFile = file.toFile();
        boolean restricted = asFile.setReadable(false, false) & asFile.setReadable(true, true)
                & asFile.setWritable(false, false) & asFile.setWritable(true, true)
                & asFile.setExecutable(false, false);
        if (!restricted) {
            log.warn("Unable to restrict the permissions of {}", file);
        }
        return file;
    }

    private static void deleteKeyFile(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException | RuntimeException e) {
            log.error("Unable to delete the preshared key file {}, delete it by hand", file, e);
        }
    }
}
