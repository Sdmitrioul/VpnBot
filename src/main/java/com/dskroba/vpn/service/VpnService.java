package com.dskroba.vpn.service;

import com.dskroba.vpn.exception.CustomException;
import com.dskroba.vpn.type.VpnKeys;
import com.dskroba.vpn.type.VpnServerConfiguration;
import com.dskroba.vpn.utils.VpnUtils;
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
import java.util.Optional;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

import static com.dskroba.vpn.utils.ExecUtils.exec;
import static com.dskroba.vpn.utils.VpnUtils.*;

public class VpnService {
    private static final Logger log = LogManager.getLogger(VpnService.class);

    private final Lock updateLock = new ReentrantLock();
    private final Path mainConfigurationFile;
    private final VpnServerConfiguration serverConfiguration;

    public VpnService(String mainConfigurationFile, VpnServerConfiguration serverConfiguration) {
        this.mainConfigurationFile = Paths.get(mainConfigurationFile);
        this.serverConfiguration = serverConfiguration;
        log.info("Vpn configuration is {}", serverConfiguration);
    }

    public void deleteUserConfig(String userConfiguration) {
        updateLock.lock();
        try {
            removeUserFromVpnConfigurationFile(userConfiguration);
            reloadClients();
        } finally {
            updateLock.unlock();
        }
    }

    public UserConfiguration createUserConfiguration(String configurationName) {
        updateLock.lock();
        try {
            VpnKeys keys = WireGuardKeys.generate();
            String mainConfiguration = new String(readFile(mainConfigurationFile)
                    .orElseThrow(() -> new CustomException("Configuration file must be present!")));
            String clientIp = getNextPeerIp(mainConfiguration, serverConfiguration.minClientIp())
                    .orElseThrow(() -> new CustomException("There is too much users!"));
            String clientConfigFile = VpnUtils.generateUserConfig(keys, clientIp, serverConfiguration);
            byte[] png = VpnUtils.generateQrPng(clientConfigFile);
            String newPeerBlock = VpnUtils.generatePeerBlock(keys, configurationName, clientIp);
            updateMainConfigurationFile(mainConfiguration + newPeerBlock);
            try {
                reloadClients();
            } catch (RuntimeException e) {
                restoreMainConfigurationFile(mainConfiguration, configurationName, e);
                throw e;
            }
            return new UserConfiguration(clientConfigFile.getBytes(StandardCharsets.UTF_8), png);
        } finally {
            updateLock.unlock();
        }
    }

    /**
     * Restarts the interface. A failed {@code down} doesn't stop the {@code up}: the interface may already be down,
     * e.g. after an earlier {@code up} failed. A failed {@code up} throws, and the interface is then down.
     */
    private void reloadClients() {
        String vpnInterface = serverConfiguration.vpnInterface();
        try {
            exec("wg-quick", "down", vpnInterface);
        } catch (CustomException e) {
            log.warn("Unable to bring {} down, bringing it up anyway: {}", vpnInterface, e.getMessage());
        }
        exec("wg-quick", "up", vpnInterface);
    }

    /**
     * Puts back the server configuration from before a peer was added, so that the peer doesn't get VPN access
     * later without its client configuration being stored, and tries to bring the interface up with it.
     */
    private void restoreMainConfigurationFile(String previousContent, String configurationName, RuntimeException cause) {
        log.error("Unable to apply peer {}, restoring the previous server configuration", configurationName, cause);
        try {
            updateMainConfigurationFile(previousContent);
            reloadClients();
        } catch (RuntimeException e) {
            log.error("Unable to restore the previous server configuration, check {} and the interface",
                    mainConfigurationFile, e);
            cause.addSuppressed(e);
        }
    }

    private void removeUserFromVpnConfigurationFile(String userConfiguration) {
        var content = mainConfigurationFileContent();
        updateMainConfigurationFile(removePeerBlock(content, userConfiguration));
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
