package com.dskroba.vpn.service;

import com.dskroba.vpn.exception.CustomException;
import com.dskroba.vpn.type.VpnKeys;
import com.dskroba.vpn.type.VpnServerConfiguration;
import com.dskroba.vpn.utils.ClientAddressAllocator;
import com.dskroba.vpn.utils.CommandRunner;
import com.dskroba.vpn.utils.VpnUtils;
import com.dskroba.vpn.utils.WireGuardCli;
import com.dskroba.vpn.utils.WireGuardConfigFile;
import com.dskroba.vpn.utils.WireGuardKeys;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

import static com.dskroba.vpn.utils.VpnUtils.*;

/**
 * Adds and removes peers of the WireGuard server: in its configuration file, so that they survive a restart, and on
 * the running interface with {@code wg set}, so that the other peers stay connected.
 * <p>
 * The interface must be up: when {@code wg} fails (e.g. the interface doesn't exist), the change fails and leaves
 * both the file and the interface as they were.
 */
public class VpnService {
    private static final Logger log = LogManager.getLogger(VpnService.class);

    private final Lock updateLock = new ReentrantLock();
    private final Path mainConfigurationFile;
    private final WireGuardConfigFile configurationFile;
    private final VpnServerConfiguration serverConfiguration;
    private final WireGuardCli wireGuard;

    public VpnService(String mainConfigurationFile, VpnServerConfiguration serverConfiguration) {
        this(mainConfigurationFile, serverConfiguration, CommandRunner.EXEC);
    }

    /**
     * @param commandRunner runs {@code wg}
     */
    public VpnService(String mainConfigurationFile, VpnServerConfiguration serverConfiguration,
                      CommandRunner commandRunner) {
        this.configurationFile = new WireGuardConfigFile(Paths.get(mainConfigurationFile));
        this.mainConfigurationFile = configurationFile.path();
        this.serverConfiguration = serverConfiguration;
        // the preshared key file goes next to the server configuration, which holds the same key
        this.wireGuard = new WireGuardCli(serverConfiguration.vpnInterface(),
                this.mainConfigurationFile.getParent(), commandRunner);
        log.info("Vpn configuration is {}", serverConfiguration);
    }

    /**
     * Removes the peer from the interface first, then from the file. If the interface can't be changed, nothing is.
     * If the file can't be written, the peer has no VPN access already but would get it back when the interface is
     * restarted: this throws, so that the caller keeps its configuration and the delete can be repeated
     * (removing a peer the interface doesn't have succeeds).
     * <p>
     * Every public key of the peer's blocks in the file is removed from the interface, and so are the
     * {@code knownPublicKeys} (e.g. derived from the stored client configuration), each once: the interface may have
     * a peer the file no longer has, e.g. after the file was restored by hand.
     * <p>
     * When the file can't be used (it can't be read, its peer blocks are broken, or a block of the peer has an
     * invalid key), it isn't changed, but the peer still loses VPN access: the {@code knownPublicKeys} are removed from
     * the interface, then this throws, so that the delete is repeated once the file is fixed by hand.
     *
     * @throws CustomException when a known public key is invalid (nothing is changed), or the file can't be used
     */
    public void deleteUserConfig(String userConfiguration, Collection<String> knownPublicKeys) {
        updateLock.lock();
        try {
            for (String publicKey : knownPublicKeys) {
                if (!WireGuardCli.isValidKey(publicKey)) {
                    throw new CustomException("Invalid public key given for peer " + userConfiguration);
                }
            }
            String content;
            List<String> fileKeys;
            try {
                content = mainConfigurationFileContent();
                fileKeys = filePublicKeys(content, userConfiguration);
            } catch (CustomException fileProblem) {
                throw revokeByKnownKeysOnly(userConfiguration, knownPublicKeys, fileProblem);
            }
            Set<String> publicKeys = new LinkedHashSet<>(fileKeys);
            publicKeys.addAll(knownPublicKeys);
            if (publicKeys.isEmpty()) {
                log.warn("Peer {} is not in {} and its public key is unknown, nothing to remove",
                        userConfiguration, mainConfigurationFile);
                return;
            }
            if (fileKeys.isEmpty()) {
                log.warn("Peer {} is not in {}, removing it from {} by its known public key",
                        userConfiguration, mainConfigurationFile, wireGuard.vpnInterface());
            }
            for (String publicKey : publicKeys) {
                wireGuard.removePeer(publicKey);
            }
            log.info("Peer {} removed from {}", userConfiguration, wireGuard.vpnInterface());
            if (fileKeys.isEmpty()) {
                return;
            }
            try {
                updateMainConfigurationFile(removePeerBlock(content, userConfiguration));
            } catch (RuntimeException e) {
                log.error("Peer {} is removed from {} but is still in {}: it gets VPN access again when the "
                                + "interface is restarted, delete it again",
                        userConfiguration, wireGuard.vpnInterface(), mainConfigurationFile, e);
                throw e;
            }
        } finally {
            updateLock.unlock();
        }
    }

    /**
     * @throws CustomException when a block of the peer is broken or has an invalid key
     */
    private List<String> filePublicKeys(String content, String userConfiguration) {
        List<String> fileKeys = VpnUtils.peerPublicKeys(content, userConfiguration);
        for (String publicKey : fileKeys) {
            if (!WireGuardCli.isValidKey(publicKey)) {
                throw new CustomException("Peer %s in %s has an invalid PublicKey, remove it by hand"
                        .formatted(userConfiguration, mainConfigurationFile));
            }
        }
        return fileKeys;
    }

    /**
     * Removes the peer from the interface by the keys known outside the file, which can't be used: an unrelated block
     * broken by hand must not keep a leaked configuration from being revoked. The file is never rewritten then.
     *
     * @return the exception to throw: the delete isn't finished until the file is fixed and the delete repeated
     */
    private CustomException revokeByKnownKeysOnly(String userConfiguration, Collection<String> knownPublicKeys,
                                                  CustomException fileProblem) {
        if (knownPublicKeys.isEmpty()) {
            log.error("Peer {} is not removed: {} can't be used and the peer's public key is unknown, "
                    + "fix the file by hand and delete again", userConfiguration, mainConfigurationFile, fileProblem);
            return new CustomException("Peer %s is not removed: %s can't be used, fix it by hand and delete again"
                    .formatted(userConfiguration, mainConfigurationFile), fileProblem);
        }
        try {
            for (String publicKey : new LinkedHashSet<>(knownPublicKeys)) {
                wireGuard.removePeer(publicKey);
            }
        } catch (RuntimeException e) {
            e.addSuppressed(fileProblem);
            throw e;
        }
        log.error("Peer {} is removed from {} by its known public key, but {} can't be used and is not changed: "
                        + "fix the file by hand and delete again to finish",
                userConfiguration, wireGuard.vpnInterface(), mainConfigurationFile, fileProblem);
        return new CustomException(("Peer %s is removed from %s, but %s can't be changed: fix it by hand and delete "
                + "again to finish").formatted(userConfiguration, wireGuard.vpnInterface(), mainConfigurationFile),
                fileProblem);
    }

    /**
     * Allocates the lowest free address of the server's subnet ({@link ClientAddressAllocator#nextClientIp}), taken
     * by neither the file nor the running interface, writes the peer to the file, then adds it to the interface. If
     * the interface can't be changed, the previous file is put back and the peer removed from the interface in case
     * it was added partly.
     * <p>
     * When the running interface's peers can't be read, the add is refused and nothing is changed: an address taken
     * by a peer that only the interface has can't be told then, and {@code wg set} would move it to the new peer
     * (with its traffic). Besides, {@code wg set} fails too when the interface is down.
     */
    public UserConfiguration createUserConfiguration(String configurationName) {
        updateLock.lock();
        try {
            VpnKeys keys = WireGuardKeys.generate();
            String mainConfiguration = mainConfigurationFileContent();
            List<String> liveAllowedIps;
            try {
                liveAllowedIps = wireGuard.liveAllowedIps().values().stream().flatMap(List::stream).toList();
            } catch (RuntimeException e) {
                throw new CustomException(("Unable to read the peers of %s, the add is refused: is the interface "
                        + "up?").formatted(wireGuard.vpnInterface()), e);
            }
            String clientIp = ClientAddressAllocator.nextClientIp(mainConfiguration, serverConfiguration.minClientIp(),
                    liveAllowedIps);
            String clientConfigFile = VpnUtils.generateUserConfig(keys, clientIp, serverConfiguration);
            byte[] png = VpnUtils.generateQrPng(clientConfigFile);
            String newPeerBlock = VpnUtils.generatePeerBlock(keys, configurationName, clientIp);
            updateMainConfigurationFile(VpnUtils.appendPeerBlock(mainConfiguration, newPeerBlock));
            try {
                wireGuard.addPeer(keys.publicKey(), keys.presharedKey(), clientIp);
            } catch (RuntimeException e) {
                rollBackAddedPeer(mainConfiguration, configurationName, keys.publicKey(), e);
                throw e;
            }
            log.info("Peer {} added to {} with {}/32", configurationName, wireGuard.vpnInterface(), clientIp);
            return new UserConfiguration(clientConfigFile.getBytes(StandardCharsets.UTF_8), png, keys.publicKey(),
                    clientIp);
        } finally {
            updateLock.unlock();
        }
    }

    /**
     * Makes sure that a peer which couldn't be added doesn't get VPN access, now or after a restart, without its
     * client configuration being stored. Both steps are tried whatever the other one does.
     */
    private void rollBackAddedPeer(String previousContent, String configurationName, String publicKey,
                                   RuntimeException cause) {
        log.error("Unable to add peer {} to {}, restoring the previous server configuration",
                configurationName, wireGuard.vpnInterface(), cause);
        try {
            wireGuard.removePeer(publicKey);
        } catch (RuntimeException e) {
            log.error("Unable to remove peer {} from {}, check it with: wg show {}",
                    configurationName, wireGuard.vpnInterface(), wireGuard.vpnInterface(), e);
            cause.addSuppressed(e);
        }
        try {
            // the backup already holds previousContent: it isn't replaced by the failed change
            configurationFile.restore(previousContent);
        } catch (RuntimeException e) {
            log.error("Unable to restore the previous server configuration, remove peer {} from {} by hand",
                    configurationName, mainConfigurationFile, e);
            cause.addSuppressed(e);
        }
    }

    /**
     * The {@code [Peer]} sections of the server configuration file (public keys and allowed IPs only).
     *
     * @throws CustomException when the file can't be read or its peer blocks are broken
     */
    public List<VpnUtils.ServerPeer> serverPeers() {
        return VpnUtils.serverPeers(mainConfigurationFileContent());
    }

    /**
     * The allowed IPs of every peer of the running interface, by public key.
     *
     * @throws CustomException when they can't be read, e.g. the interface is down or {@code wg} is missing
     */
    public Map<String, List<String>> liveAllowedIps() {
        return wireGuard.liveAllowedIps();
    }

    /**
     * The latest handshake and transfer of every peer of the running interface, by public key.
     *
     * @throws CustomException when they can't be read, e.g. the interface is down or {@code wg} is missing
     */
    public Map<String, WireGuardCli.PeerActivity> livePeerActivity() {
        return wireGuard.livePeerActivity();
    }

    public String vpnInterface() {
        return wireGuard.vpnInterface();
    }

    public Path configurationFile() {
        return mainConfigurationFile;
    }

    /**
     * Keeps the current file as {@code <file>.bak}, then replaces it atomically.
     *
     * @throws CustomException when the content's peer blocks are broken, or the backup or the file can't be written:
     *                         the file is not changed then
     */
    private void updateMainConfigurationFile(String content) {
        configurationFile.write(content);
    }

    /**
     * @throws CustomException when the file can't be read or its peer blocks are broken: no change is made to a
     *                         file that is broken already
     */
    private String mainConfigurationFileContent() {
        return configurationFile.read();
    }

    /**
     * A new client configuration. Only {@code publicKey} and {@code address} are meant to be stored: {@code file} and
     * {@code image} carry the client's private key and are shown once.
     *
     * @param file      the client configuration, with its private key
     * @param image     its QR code, PNG
     * @param publicKey the client's public key
     * @param address   the client's address, without prefix length, e.g. {@code 10.7.0.2}
     */
    public record UserConfiguration(byte[] file, byte[] image, String publicKey, String address) {
    }
}
