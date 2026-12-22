package com.dskroba.vpn.service;

import com.dskroba.vpn.exception.CustomException;
import com.dskroba.vpn.type.VpnKeys;
import com.dskroba.vpn.type.VpnServerConfiguration;
import com.dskroba.vpn.utils.CommandRunner;
import com.dskroba.vpn.utils.VpnUtils;
import com.dskroba.vpn.utils.WireGuardCli;
import com.dskroba.vpn.utils.WireGuardKeys;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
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
        this.mainConfigurationFile = Paths.get(mainConfigurationFile);
        this.serverConfiguration = serverConfiguration;
        // the preshared key file goes next to the server configuration, which holds the same key
        this.wireGuard = new WireGuardCli(serverConfiguration.vpnInterface(),
                this.mainConfigurationFile.toAbsolutePath().getParent(), commandRunner);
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
     *
     * @throws CustomException when a block of the peer is broken or has an invalid key: nothing is changed
     */
    public void deleteUserConfig(String userConfiguration, Collection<String> knownPublicKeys) {
        updateLock.lock();
        try {
            String content = mainConfigurationFileContent();
            List<String> fileKeys = VpnUtils.peerPublicKeys(content, userConfiguration);
            for (String publicKey : fileKeys) {
                if (!WireGuardCli.isValidKey(publicKey)) {
                    throw new CustomException("Peer %s in %s has an invalid PublicKey, remove it by hand"
                            .formatted(userConfiguration, mainConfigurationFile));
                }
            }
            for (String publicKey : knownPublicKeys) {
                if (!WireGuardCli.isValidKey(publicKey)) {
                    throw new CustomException("Invalid public key given for peer " + userConfiguration);
                }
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
     * Writes the peer to the file, then adds it to the interface. If the interface can't be changed, the previous
     * file is put back and the peer removed from the interface in case it was added partly.
     */
    public UserConfiguration createUserConfiguration(String configurationName) {
        updateLock.lock();
        try {
            VpnKeys keys = WireGuardKeys.generate();
            String mainConfiguration = mainConfigurationFileContent();
            String clientIp = getNextPeerIp(mainConfiguration, serverConfiguration.minClientIp())
                    .orElseThrow(() -> new CustomException("There is too much users!"));
            String clientConfigFile = VpnUtils.generateUserConfig(keys, clientIp, serverConfiguration);
            byte[] png = VpnUtils.generateQrPng(clientConfigFile);
            String newPeerBlock = VpnUtils.generatePeerBlock(keys, configurationName, clientIp);
            updateMainConfigurationFile(mainConfiguration + newPeerBlock);
            try {
                wireGuard.addPeer(keys.publicKey(), keys.presharedKey(), clientIp);
            } catch (RuntimeException e) {
                rollBackAddedPeer(mainConfiguration, configurationName, keys.publicKey(), e);
                throw e;
            }
            log.info("Peer {} added to {} with {}/32", configurationName, wireGuard.vpnInterface(), clientIp);
            return new UserConfiguration(clientConfigFile.getBytes(StandardCharsets.UTF_8), png);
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
            updateMainConfigurationFile(previousContent);
        } catch (RuntimeException e) {
            log.error("Unable to restore the previous server configuration, remove peer {} from {} by hand",
                    configurationName, mainConfigurationFile, e);
            cause.addSuppressed(e);
        }
    }

    private void updateMainConfigurationFile(String content) {
        try {
            Path tempFile = Files.createTempFile("wg-config", ".tmp");
            Files.writeString(tempFile, content);
            Files.move(tempFile, mainConfigurationFile,
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            log.error("Error saving new file: {}", mainConfigurationFile, e);
            throw new CustomException("Error saving new file", e);
        }
    }

    private String mainConfigurationFileContent() {
        return new String(readFile(mainConfigurationFile)
                .orElseThrow(() -> new CustomException("Configuration file must be present!")));
    }

    private static Optional<byte[]> readFile(Path file) {
        try {
            return Optional.of(Files.readAllBytes(file));
        } catch (FileNotFoundException e) {
            log.error("Unable to find file: {}", file, e);
        } catch (IOException e) {
            log.error("IO exception reading: {}", file, e);
        }
        return Optional.empty();
    }

    public record UserConfiguration(byte[] file, byte[] image) {
    }
}
