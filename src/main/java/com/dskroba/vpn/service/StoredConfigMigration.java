package com.dskroba.vpn.service;

import com.dskroba.vpn.principal.Principal;
import com.dskroba.vpn.principal.PrincipalData;
import com.dskroba.vpn.principal.PrincipalService;
import com.dskroba.vpn.type.UserVpnConfiguration;
import com.dskroba.vpn.utils.VpnUtils;
import com.dskroba.vpn.utils.WireGuardCli;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.dskroba.vpn.utils.VpnPrincipalConfigurationEncoder.configurationName;

/**
 * Converts stored configurations to their public form: name, public key and address, and a {@link #placeholder}
 * without any key as {@code content}. Records written by the Telegram bot and by earlier versions of the app hold the
 * whole client configuration, with its {@code PrivateKey} (and {@code PresharedKey}): anyone with a copy of the DB
 * could connect as that client.
 * <p>
 * The conversion of a record ({@link #publicOnly}) is a pure function and idempotent: converting a converted record
 * gives the same record. {@link #run} saves every principal that has a record to convert, each with one write: after
 * a crash, each principal is either all old or all new, and running it again finishes the job.
 */
public final class StoredConfigMigration {
    private static final Logger log = LogManager.getLogger(StoredConfigMigration.class);

    /**
     * The first {@code Address} of a client configuration, without its prefix length.
     */
    private static final Pattern ADDRESS_PATTERN = Pattern.compile("(?m)^\\s*Address\\s*=\\s*([^\\s/,#]+)");
    private static final String CLIENT_PUBLIC_KEY = "ClientPublicKey";
    /**
     * The public key line of a {@link #placeholder}.
     */
    private static final Pattern PLACEHOLDER_PUBLIC_KEY =
            Pattern.compile("(?m)^#\\s*" + CLIENT_PUBLIC_KEY + "\\s*=\\s*(\\S+)\\s*$");
    /**
     * A line with a secret: the client's private key, or the preshared key.
     */
    private static final Pattern SECRET_LINE = Pattern.compile("(?mi)^\\s*(PrivateKey|PresharedKey)\\s*=");

    /**
     * The public form of a stored configuration, for storing and for every use of it: its public key is the stored
     * one, or else derived from the stored {@code PrivateKey} (a record not converted yet), or else the one in the
     * stored {@link #placeholder} (a converted record rewritten by an older version after a rollback, which drops the
     * fields it doesn't know); its address is the stored one, or else the one in the stored configuration or
     * placeholder. Nothing is logged.
     *
     * @return a record with {@code publicKey} {@code null} when there is no valid one, and {@code address}
     * {@code null} when there is no valid IPv4 one; never with a secret
     */
    public static UserVpnConfiguration publicOnly(UserVpnConfiguration configuration) {
        String publicKey = configuration.publicKey();
        if (!WireGuardCli.isValidKey(publicKey)) {
            publicKey = derivePublicKey(configuration.content());
        }
        if (publicKey == null) {
            publicKey = placeholderPublicKey(configuration.content());
        }
        String address = configuration.address() != null ? configuration.address() : address(configuration.content());
        if (!WireGuardCli.isValidIpv4(address)) {
            address = null;
        }
        return stored(configuration.name(), publicKey, address);
    }

    /**
     * A record in the stored format.
     */
    public static UserVpnConfiguration stored(String name, String publicKey, String address) {
        return new UserVpnConfiguration(name, placeholder(address, publicKey), publicKey, address);
    }

    /**
     * What is stored as {@code content}: a client configuration without any secret, with the address only (and the
     * public key in a comment), and a note that it can't be used. Kept so that an older version of the app or the
     * Telegram bot, after a rollback, still lists the configuration with its address and doesn't fail on a missing
     * {@code content}; what they show or send as "the configuration" is then this placeholder. The public key is in
     * it so that it isn't lost when an older version rewrites the record without the fields it doesn't know.
     */
    static byte[] placeholder(String address, String publicKey) {
        StringBuilder placeholder = new StringBuilder("""
                # The private key of this configuration is not stored: it was shown once, when it was created.
                # This file can't be used to connect.
                # If the device lost its configuration, delete it and create a new one.
                """);
        if (publicKey != null) {
            placeholder.append("# " + CLIENT_PUBLIC_KEY + " = ").append(publicKey).append('\n');
        }
        placeholder.append("[Interface]\n");
        if (address != null) {
            placeholder.append("Address = ").append(address).append('\n');
        }
        return placeholder.toString().getBytes(StandardCharsets.UTF_8);
    }

    /**
     * @return whether the stored configuration holds a private key or a preshared key
     */
    static boolean hasSecret(UserVpnConfiguration configuration) {
        return configuration.content() != null
                && SECRET_LINE.matcher(new String(configuration.content(), StandardCharsets.UTF_8)).find();
    }

    /**
     * Converts every stored configuration that isn't in the stored format yet ({@link #publicOnly}). A configuration
     * whose public key can't be derived is kept, without its secrets and with no public key, and logged as a warning:
     * the consistency check reports it, and deleting it removes its peer by its block in the server configuration
     * file. Logs counts and configuration names, never keys.
     * <p>
     * The caller serializes it with the other changes to the DB.
     *
     * @return what was converted; a principal that can't be saved is logged and counted, and the others are still
     * converted
     */
    static Result run(PrincipalService principalService) {
        List<String> converted = new ArrayList<>();
        List<String> withoutPublicKey = new ArrayList<>();
        int stripped = 0;
        int failedPrincipals = 0;
        for (Principal principal : principalService.getAllPrincipals()) {
            List<UserVpnConfiguration> configurations = principal.context() == null ? null
                    : principal.context().vpnConfigurations();
            if (configurations == null) {
                continue;
            }
            List<UserVpnConfiguration> result = new ArrayList<>(configurations.size());
            List<String> principalConverted = new ArrayList<>();
            List<String> principalWithoutKey = new ArrayList<>();
            int principalStripped = 0;
            for (UserVpnConfiguration configuration : configurations) {
                if (configuration == null) {
                    result.add(null);
                    continue;
                }
                UserVpnConfiguration publicOnly = publicOnly(configuration);
                result.add(publicOnly);
                if (sameRecord(configuration, publicOnly)) {
                    continue;
                }
                String peerName = configurationName(principal.key(), configuration.name());
                principalConverted.add(peerName);
                if (hasSecret(configuration)) {
                    principalStripped++;
                }
                if (publicOnly.publicKey() == null) {
                    principalWithoutKey.add(peerName);
                }
            }
            if (principalConverted.isEmpty()) {
                continue;
            }
            try {
                principalService.savePrincipal(new Principal(principal.key(),
                        new PrincipalData(Collections.unmodifiableList(result))));
            } catch (RuntimeException e) {
                failedPrincipals++;
                log.error("Unable to save the converted configs of owner {} ({}), they keep their private keys "
                                + "until the next start: {}", principal.id(), String.join(", ", principalConverted),
                        e.toString());
                continue;
            }
            converted.addAll(principalConverted);
            withoutPublicKey.addAll(principalWithoutKey);
            stripped += principalStripped;
        }
        for (String peerName : withoutPublicKey) {
            log.warn("Config {}: no public key could be derived from its stored config (it has no valid PrivateKey). "
                    + "It is kept, without its secrets, and its peer is found by its block in the server "
                    + "configuration only: see \"Check consistency\"", peerName);
        }
        if (!converted.isEmpty()) {
            log.info("Stored configs converted to name, public key and address: {}, of which {} held a private or "
                            + "preshared key, now removed: {}", converted.size(), stripped,
                    String.join(", ", converted));
        }
        if (failedPrincipals > 0) {
            log.error("{} owner(s) couldn't be saved, their configs still hold their private keys: they are "
                    + "converted again on the next start", failedPrincipals);
        }
        return new Result(true, converted.size(), stripped, withoutPublicKey.size(), failedPrincipals);
    }

    /**
     * @return the address of a client configuration, without its prefix length; {@code null} when it can't be found
     */
    static String address(byte[] conf) {
        if (conf == null) {
            return null;
        }
        Matcher matcher = ADDRESS_PATTERN.matcher(new String(conf, StandardCharsets.UTF_8));
        return matcher.find() ? matcher.group(1) : null;
    }

    private static String derivePublicKey(byte[] content) {
        if (content == null) {
            return null;
        }
        try {
            return VpnUtils.clientPublicKey(new String(content, StandardCharsets.UTF_8)).orElse(null);
        } catch (RuntimeException e) {
            // never logged: it is about the private key
            return null;
        }
    }

    /**
     * @return the public key of a {@link #placeholder}, {@code null} when it has none or it isn't valid
     */
    private static String placeholderPublicKey(byte[] content) {
        if (content == null) {
            return null;
        }
        Matcher matcher = PLACEHOLDER_PUBLIC_KEY.matcher(new String(content, StandardCharsets.UTF_8));
        return matcher.find() && WireGuardCli.isValidKey(matcher.group(1)) ? matcher.group(1) : null;
    }

    private static boolean sameRecord(UserVpnConfiguration a, UserVpnConfiguration b) {
        return Objects.equals(a.name(), b.name()) && Arrays.equals(a.content(), b.content())
                && Objects.equals(a.publicKey(), b.publicKey()) && Objects.equals(a.address(), b.address());
    }

    /**
     * @param completed        whether every stored configuration was read: {@code false} when the DB couldn't be read
     * @param converted        configurations converted and saved
     * @param stripped         of them, those that held a private or preshared key
     * @param withoutPublicKey of them, those whose public key couldn't be derived
     * @param failedPrincipals owners whose configurations couldn't be saved
     */
    public record Result(boolean completed, int converted, int stripped, int withoutPublicKey, int failedPrincipals) {
        static final Result FAILED = new Result(false, 0, 0, 0, 0);
    }

    private StoredConfigMigration() {
    }
}
