package com.dskroba.vpn.service;

import com.dskroba.vpn.exception.CustomException;
import com.dskroba.vpn.principal.Principal;
import com.dskroba.vpn.principal.PrincipalData;
import com.dskroba.vpn.principal.PrincipalService;
import com.dskroba.vpn.principal.TelegramId;
import com.dskroba.vpn.type.UserVpnConfiguration;
import com.dskroba.vpn.utils.VpnUtils;
import com.dskroba.vpn.utils.WireGuardCli;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

import static com.dskroba.vpn.utils.VpnPrincipalConfigurationEncoder.configurationName;

/**
 * Device configurations stored in the principal DB. Every configuration has a peer block in the server configuration
 * file named {@code <ownerId>_<name>}, the same naming the Telegram bot used, so its configurations stay manageable.
 * New configurations are owned by {@link TelegramId#WEB}.
 */
public class VpnConfigService {
    public static final int MAX_NAME_LENGTH = 32;

    private static final Logger log = LogManager.getLogger(VpnConfigService.class);

    /**
     * Serializes changes: each one is a read-modify-write of both the principal and the server configuration file.
     */
    private final Lock updateLock = new ReentrantLock();
    private final PrincipalService principalService;
    private final VpnService vpnService;

    public VpnConfigService(PrincipalService principalService, VpnService vpnService) {
        this.principalService = principalService;
        this.vpnService = vpnService;
    }

    /**
     * The stored configurations, each with its peer's latest handshake and transfer on the running interface. When
     * the interface can't be read (e.g. it is down, or {@code wg} is missing), the configurations are still listed,
     * without them.
     */
    public ConfigList list() {
        Map<String, WireGuardCli.PeerActivity> activity;
        try {
            activity = vpnService.livePeerActivity();
        } catch (RuntimeException e) {
            log.warn("Live status of {} is unavailable: {}", vpnService.vpnInterface(), e.toString());
            activity = null;
        }
        Map<String, WireGuardCli.PeerActivity> live = activity;
        List<ListedConfig> configs = principalService.getAllPrincipals().stream()
                .flatMap(principal -> configurations(principal).stream()
                        .map(configuration -> new ListedConfig(summary(principal, configuration),
                                activity(live, configuration))))
                .sorted(Comparator.comparing((ListedConfig config) -> config.summary().owner(),
                                Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(config -> config.summary().name()))
                .toList();
        return new ConfigList(configs, live != null);
    }

    /**
     * @return {@code null} when the live state is unavailable or the configuration's public key can't be told,
     * {@link Activity#NOT_LIVE} when the interface doesn't have the peer
     */
    private static Activity activity(Map<String, WireGuardCli.PeerActivity> live, UserVpnConfiguration configuration) {
        if (live == null) {
            return null;
        }
        String publicKey = StoredConfigMigration.publicOnly(configuration).publicKey();
        if (publicKey == null) {
            return null;
        }
        WireGuardCli.PeerActivity peer = live.get(publicKey);
        return peer == null ? Activity.NOT_LIVE
                : new Activity(true, peer.latestHandshake(), peer.rxBytes(), peer.txBytes());
    }

    /**
     * Compares the stored configurations, the peers of the server configuration file and the peers of the running
     * interface ({@link Reconciliation}). Read-only. When the file or the interface can't be read, the others are
     * still compared and the report says so.
     */
    public Reconciliation.Report reconcile() {
        updateLock.lock();
        try {
            List<Reconciliation.DbPeer> db = principalService.getAllPrincipals().stream()
                    .flatMap(principal -> configurations(principal).stream()
                            .map(StoredConfigMigration::publicOnly)
                            .map(configuration -> new Reconciliation.DbPeer(principal.id(),
                                    principal.key().telegramHandle(), configuration.name(),
                                    configurationName(principal.key(), configuration.name()),
                                    configuration.publicKey(), configuration.address())))
                    .toList();
            List<VpnUtils.ServerPeer> file;
            try {
                file = vpnService.serverPeers();
            } catch (RuntimeException e) {
                log.warn("Unable to read the peers of {} for the consistency check: {}",
                        vpnService.configurationFile(), e.toString());
                file = null;
            }
            Map<String, List<String>> live;
            try {
                live = vpnService.liveAllowedIps();
            } catch (RuntimeException e) {
                log.warn("Live status of {} is unavailable for the consistency check: {}",
                        vpnService.vpnInterface(), e.toString());
                live = null;
            }
            Path fileName = vpnService.configurationFile().getFileName();
            return Reconciliation.compare(vpnService.vpnInterface(),
                    fileName == null ? vpnService.configurationFile().toString() : fileName.toString(),
                    db, file, live);
        } finally {
            updateLock.unlock();
        }
    }

    /**
     * Logs the {@link #reconcile()} report: a warning with every difference when there are any. Never throws, so that
     * the check can't keep the app from starting.
     */
    public void logReconciliation() {
        try {
            Reconciliation.Report report = reconcile();
            if (report.consistent()) {
                log.info("Consistency check: the DB ({} configs), {} and {} agree", report.dbPeers(),
                        report.fileName(), report.vpnInterface());
                return;
            }
            StringBuilder summary = new StringBuilder();
            if (!report.fileAvailable()) {
                summary.append("\n  ").append(report.fileName()).append(" is unavailable, see the log above");
            }
            if (!report.liveAvailable()) {
                summary.append("\n  live status of ").append(report.vpnInterface()).append(" is unavailable");
            }
            for (Reconciliation.Difference difference : report.differences()) {
                summary.append("\n  ").append(difference.kind());
                if (difference.name() != null) {
                    summary.append(' ').append(difference.ownerId() == null ? "" : difference.ownerId() + "_")
                            .append(difference.name());
                }
                if (difference.publicKey() != null) {
                    summary.append(" [").append(difference.publicKey()).append(']');
                }
                summary.append(": ").append(difference.message());
            }
            log.warn("Consistency check: {} difference(s) between the DB, {} and {}, nothing is changed:{}",
                    report.differences().size(), report.fileName(), report.vpnInterface(), summary);
        } catch (RuntimeException e) {
            log.warn("Consistency check failed", e);
        }
    }

    /**
     * Converts the stored configurations that still hold their private keys to name, public key and address
     * ({@link StoredConfigMigration}). Serialized with the other changes. Never throws, so that it can't keep the app
     * from starting: a failure is logged, the configurations keep working as they are, and it is tried again on the
     * next start.
     *
     * @return what was converted; not {@link StoredConfigMigration.Result#completed()} when the DB couldn't be read
     */
    public StoredConfigMigration.Result stripStoredPrivateKeys() {
        updateLock.lock();
        try {
            return StoredConfigMigration.run(principalService);
        } catch (RuntimeException e) {
            log.error("Unable to convert the stored configs, they keep their private keys until the next start: {}",
                    e.toString());
            return StoredConfigMigration.Result.FAILED;
        } finally {
            updateLock.unlock();
        }
    }

    /**
     * Adds a peer to the server configuration and stores the configuration's name, public key and address under
     * {@link TelegramId#WEB}. The client configuration, with its private key, is only returned: it is never stored,
     * so it can't be shown again.
     */
    public ConfigDetails create(String name) {
        validateName(name);
        updateLock.lock();
        try {
            Principal owner = Optional.ofNullable(principalService.getPrincipal(TelegramId.WEB.telegramId()))
                    .orElseGet(() -> Principal.builder(TelegramId.WEB).build());
            if (find(owner, name).isPresent()) {
                throw new ConfigException(ConfigException.Reason.DUPLICATE,
                        "Config '%s' already exists".formatted(name));
            }
            String peerName = configurationName(owner.key(), name);
            VpnService.UserConfiguration created = vpnService.createUserConfiguration(peerName);
            UserVpnConfiguration configuration = StoredConfigMigration.stored(name, created.publicKey(),
                    created.address());
            try {
                principalService.savePrincipal(owner.toBuilder().addVpnConfiguration(configuration).build());
            } catch (RuntimeException e) {
                log.error("Unable to save config '{}', removing peer {} from the server configuration", name, peerName, e);
                try {
                    vpnService.deleteUserConfig(peerName, peerPublicKeys(configuration));
                } catch (RuntimeException deleteFailure) {
                    log.error("Unable to remove peer {} of the unsaved config '{}', remove it by hand",
                            peerName, name, deleteFailure);
                    e.addSuppressed(deleteFailure);
                }
                throw e;
            }
            log.info("Config '{}' created, peer {}", name, peerName);
            return new ConfigDetails(summary(owner, configuration), created.file(), created.image());
        } finally {
            updateLock.unlock();
        }
    }

    /**
     * Removes the peer first: if that fails the config stays listed and can be deleted again, rather than
     * a forgotten peer keeping VPN access.
     */
    public void delete(long ownerId, String name) {
        updateLock.lock();
        try {
            Principal owner = principalService.getPrincipal(ownerId);
            UserVpnConfiguration configuration = Optional.ofNullable(owner)
                    .flatMap(principal -> find(principal, name))
                    .orElseThrow(() -> new ConfigException(ConfigException.Reason.NOT_FOUND,
                            "Config '%s' is not found".formatted(name)));
            String peerName = configurationName(owner.key(), name);
            vpnService.deleteUserConfig(peerName, peerPublicKeys(configuration));
            principalService.savePrincipal(owner.toBuilder().removeVpnConfiguration(name).build());
            log.info("Config '{}' of @{} deleted, peer {}", name, owner.key().telegramHandle(), peerName);
        } finally {
            updateLock.unlock();
        }
    }

    /**
     * The public key of a stored configuration's peer, so that the peer is removed from the interface even when its
     * block is missing from the server configuration file. The only place that knows where it comes from: the stored
     * public key ({@link StoredConfigMigration#publicOnly}; derived from the stored private key for a record that
     * wasn't converted yet).
     *
     * @return empty when it can't be told: the peer is then removed by the keys in the server configuration file only
     */
    static Set<String> peerPublicKeys(UserVpnConfiguration configuration) {
        String publicKey = StoredConfigMigration.publicOnly(configuration).publicKey();
        if (publicKey == null) {
            log.warn("Config '{}' has no valid stored public key, its peer is found in the server configuration only",
                    configuration.name());
            return Set.of();
        }
        return Set.of(publicKey);
    }

    private static void validateName(String name) {
        if (!VpnUtils.isValidConfigurationName(name)) {
            throw new ConfigException(ConfigException.Reason.INVALID,
                    "Name may contain only letters, digits, '_' or '-'");
        }
        if (name.length() > MAX_NAME_LENGTH) {
            throw new ConfigException(ConfigException.Reason.INVALID,
                    "Name must be at most %d characters".formatted(MAX_NAME_LENGTH));
        }
    }

    private static Optional<UserVpnConfiguration> find(Principal principal, String name) {
        return configurations(principal).stream()
                .filter(configuration -> Objects.equals(configuration.name(), name))
                .findFirst();
    }

    private static List<UserVpnConfiguration> configurations(Principal principal) {
        return Optional.ofNullable(principal.context())
                .map(PrincipalData::vpnConfigurations)
                .orElse(List.of())
                .stream()
                .filter(Objects::nonNull)
                .toList();
    }

    private static ConfigSummary summary(Principal principal, UserVpnConfiguration configuration) {
        UserVpnConfiguration publicOnly = StoredConfigMigration.publicOnly(configuration);
        return new ConfigSummary(principal.id(), principal.key().telegramHandle(), publicOnly.name(),
                publicOnly.address(), publicOnly.publicKey());
    }

    /**
     * @param address   the client's address, {@code null} when unknown
     * @param publicKey the client's public key, {@code null} when unknown
     */
    public record ConfigSummary(long ownerId, String owner, String name, String address, String publicKey) {
    }

    /**
     * @param liveAvailable whether the running interface could be read
     */
    public record ConfigList(List<ListedConfig> configs, boolean liveAvailable) {
    }

    /**
     * @param activity {@code null} when unknown: the running interface can't be read, or the configuration's public
     *                 key can't be told
     */
    public record ListedConfig(ConfigSummary summary, Activity activity) {
    }

    /**
     * @param live          whether the running interface has the peer
     * @param lastHandshake seconds since the epoch, {@code 0} when it never had one; {@code null} when not live
     */
    public record Activity(boolean live, Long lastHandshake, Long rxBytes, Long txBytes) {
        public static final Activity NOT_LIVE = new Activity(false, null, null, null);
    }

    /**
     * A configuration just created: the only time its client configuration, with the private key, is available.
     */
    public record ConfigDetails(ConfigSummary summary, byte[] conf, byte[] png) {
    }

    public static final class ConfigException extends CustomException {
        public enum Reason {INVALID, NOT_FOUND, DUPLICATE}

        private final Reason reason;

        public ConfigException(Reason reason, String message) {
            super(message);
            this.reason = reason;
        }

        public Reason reason() {
            return reason;
        }
    }
}
