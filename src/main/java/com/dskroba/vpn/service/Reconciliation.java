package com.dskroba.vpn.service;

import com.dskroba.vpn.utils.Ipv4Cidr;
import com.dskroba.vpn.utils.VpnUtils.ServerPeer;
import com.dskroba.vpn.utils.WireGuardCli;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Compares the configurations stored in the DB, the peers of the server configuration file and the peers of the
 * running interface, and reports the differences. Read-only: nothing is fixed.
 * <p>
 * A stored configuration is matched to the file's {@code [Peer]} sections by its stored public key, or, when no
 * section has it, by its block name {@code <ownerId>_<name>}. It is matched to the running interface by its public
 * key, or by the keys of the sections it was matched to. Blocks named otherwise (e.g. legacy
 * blocks without the owner prefix, or {@code [Peer]} sections outside {@code BEGIN_PEER} blocks) are never matched by
 * name: the app would never change them, since it changes the blocks named {@code <ownerId>_<name>} only.
 */
public final class Reconciliation {
    private static final Pattern OWNER_PREFIX = Pattern.compile("([0-9]{1,18})_(.+)");

    public enum Kind {
        /**
         * In the file and/or on the running interface, but not in the DB.
         */
        ORPHAN_PEER,
        /**
         * In the DB, but not in the file and/or not on the running interface.
         */
        MISSING_PEER,
        /**
         * The block named after a stored configuration has another public key than the one derived from it.
         */
        KEY_MISMATCH,
        /**
         * A stored configuration's public key is in a section that isn't in its block: deleting the configuration
         * revokes the peer, but leaves that section in the file.
         */
        NAME_MISMATCH,
        /**
         * The same public key has other allowed IPs in the file than on the running interface.
         */
        ALLOWED_IPS_MISMATCH,
        /**
         * Several blocks with the same name, or several sections with the same public key, in the file.
         */
        DUPLICATE,
        /**
         * A section of the file without a valid public key, or a stored configuration without a public key.
         */
        INVALID_PEER
    }

    /**
     * A stored configuration.
     *
     * @param peerName  its block name, {@code <ownerId>_<name>}
     * @param publicKey its stored public key, {@code null} when there is none
     */
    public record DbPeer(long ownerId, String owner, String name, String peerName, String publicKey,
                         String address) {
    }

    /**
     * @param ownerId   the owner of the stored configuration, or the one in the block's name; {@code null} if none
     * @param owner     the owner's handle, for stored configurations
     * @param name      the configuration's name, or the block's name without the owner prefix, or the whole block
     *                  name when it has none; {@code null} for a peer without a block
     * @param publicKey {@code null} when unknown
     * @param message   what is different, for a person
     */
    public record Difference(Kind kind, Long ownerId, String owner, String name, String publicKey, String message) {
    }

    /**
     * @param filePeers {@code null} when the file can't be read
     * @param livePeers {@code null} when the running interface can't be read
     */
    public record Report(String vpnInterface, String fileName, boolean fileAvailable, boolean liveAvailable, int dbPeers,
                         Integer filePeers, Integer livePeers, List<Difference> differences) {
        public boolean consistent() {
            return fileAvailable && liveAvailable && differences.isEmpty();
        }
    }

    /**
     * @param fileName the server configuration file's name, for the messages, e.g. {@code wg0.conf}
     * @param file     {@code null} when the file can't be read: only the DB and the running interface are compared
     * @param live allowed IPs by public key, {@code null} when the running interface can't be read: only the DB and
     *             the file are compared
     */
    public static Report compare(String vpnInterface, String fileName, List<DbPeer> db, List<ServerPeer> file,
                                 Map<String, List<String>> live) {
        List<Difference> differences = new ArrayList<>();
        List<ServerPeer> filePeers = file == null ? List.of() : file;
        Map<String, List<String>> livePeers = live == null ? Map.of() : live;
        String where = "on " + vpnInterface;

        reportInvalidAndDuplicates(fileName, filePeers, differences);

        Set<ServerPeer> claimed = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<String> dbKeys = new HashSet<>();
        for (DbPeer record : db) {
            List<ServerPeer> matches = filePeers.stream()
                    .filter(peer -> record.publicKey() != null && record.publicKey().equals(peer.publicKey()))
                    .toList();
            boolean byName = matches.isEmpty();
            if (byName) {
                matches = filePeers.stream().filter(peer -> record.peerName().equals(peer.blockName())).toList();
            }
            claimed.addAll(matches);
            Set<String> keys = new LinkedHashSet<>();
            if (record.publicKey() != null) {
                keys.add(record.publicKey());
            }
            matches.stream().map(ServerPeer::publicKey).filter(WireGuardCli::isValidKey).forEach(keys::add);
            dbKeys.addAll(keys);

            List<String> missingFrom = new ArrayList<>();
            if (file != null && matches.isEmpty()) {
                missingFrom.add("in " + fileName);
            }
            if (live != null && keys.stream().noneMatch(livePeers::containsKey)) {
                missingFrom.add(where);
            }
            if (!missingFrom.isEmpty()) {
                differences.add(difference(Kind.MISSING_PEER, record, "In the DB but not " + String.join(" and not ",
                        missingFrom) + (keys.isEmpty() ? " (its public key is unknown: the DB has none for it)" : "")));
            }
            if (record.publicKey() == null) {
                differences.add(difference(Kind.INVALID_PEER, record, ("The DB has no valid public key for it: it is "
                        + "matched to %s by block %s only, and deleting it removes only the peer of that block")
                        .formatted(fileName, record.peerName())));
            }
            if (byName && record.publicKey() != null) {
                for (ServerPeer peer : matches) {
                    differences.add(difference(Kind.KEY_MISMATCH, record, ("Block %s in %s has PublicKey %s, "
                            + "but the stored config's key is %s").formatted(record.peerName(), fileName,
                            Objects.requireNonNullElse(peer.publicKey(), "(none)"), record.publicKey())));
                }
            }
            if (!byName) {
                for (ServerPeer peer : matches) {
                    if (!record.peerName().equals(peer.blockName())) {
                        differences.add(difference(Kind.NAME_MISMATCH, record, ("Its key is in %s of %s, not in "
                                + "block %s: deleting the config revokes the peer but leaves it in %s")
                                .formatted(section(peer), fileName, record.peerName(), fileName)));
                    }
                }
            }
        }

        Set<String> fileKeys = new HashSet<>();
        for (ServerPeer peer : filePeers) {
            if (WireGuardCli.isValidKey(peer.publicKey())) {
                fileKeys.add(peer.publicKey());
            }
            if (!claimed.contains(peer)) {
                String liveNote = live == null || !WireGuardCli.isValidKey(peer.publicKey()) ? ""
                        : livePeers.containsKey(peer.publicKey()) ? ", and is " + where : ", and is not " + where;
                differences.add(fileDifference(Kind.ORPHAN_PEER, peer,
                        "%s of %s (AllowedIPs %s) is not in the DB%s"
                                .formatted(capitalize(section(peer)), fileName, peer.allowedIps(), liveNote)));
            }
            if (WireGuardCli.isValidKey(peer.publicKey()) && livePeers.containsKey(peer.publicKey())) {
                Set<String> inFile = normalize(peer.allowedIps());
                Set<String> onInterface = normalize(livePeers.get(peer.publicKey()));
                if (!inFile.equals(onInterface)) {
                    differences.add(fileDifference(Kind.ALLOWED_IPS_MISMATCH, peer,
                            "%s of %s has AllowedIPs %s, but %s it has %s".formatted(capitalize(section(peer)),
                                    fileName, inFile, where, onInterface)));
                }
            }
        }
        livePeers.forEach((publicKey, allowedIps) -> {
            if (!dbKeys.contains(publicKey) && !fileKeys.contains(publicKey)) {
                differences.add(new Difference(Kind.ORPHAN_PEER, null, null, null, publicKey,
                        "Peer %s (allowed IPs %s) is not in the DB%s".formatted(where, allowedIps,
                                file == null ? "" : " nor in " + fileName)));
            }
        });
        return new Report(vpnInterface, fileName, file != null, live != null, db.size(),
                file == null ? null : file.size(), live == null ? null : live.size(), List.copyOf(differences));
    }

    private static void reportInvalidAndDuplicates(String fileName, List<ServerPeer> filePeers, List<Difference> differences) {
        Map<String, Integer> blockNames = new LinkedHashMap<>();
        Map<String, List<ServerPeer>> keys = new LinkedHashMap<>();
        for (ServerPeer peer : filePeers) {
            if (peer.blockName() != null) {
                blockNames.merge(peer.blockName(), 1, Integer::sum);
            }
            if (WireGuardCli.isValidKey(peer.publicKey())) {
                keys.computeIfAbsent(peer.publicKey(), key -> new ArrayList<>()).add(peer);
            } else {
                differences.add(fileDifference(Kind.INVALID_PEER, peer,
                        capitalize(section(peer)) + " of " + fileName + " has no valid PublicKey"));
            }
        }
        blockNames.forEach((name, count) -> {
            if (count > 1) {
                differences.add(blockDifference(Kind.DUPLICATE, name, null,
                        "%s has %d [Peer] sections in blocks named %s".formatted(fileName, count, name)));
            }
        });
        keys.forEach((publicKey, peers) -> {
            if (peers.size() > 1) {
                differences.add(blockDifference(Kind.DUPLICATE, peers.getFirst().blockName(), publicKey,
                        "%s has %d [Peer] sections with this PublicKey: %s".formatted(fileName, peers.size(),
                                String.join(", ", peers.stream().map(Reconciliation::section).toList()))));
            }
        });
    }

    /**
     * The allowed IPs as the running interface holds them, so that both sides compare: IPv4 entries as their network
     * address and prefix length ({@code 10.7.0.5} is {@code 10.7.0.5/32}, {@code 10.7.0.5/24} is
     * {@code 10.7.0.0/24}), IPv6 entries in lower case with {@code /128} added when they have no prefix length.
     */
    static Set<String> normalize(Collection<String> allowedIps) {
        Set<String> result = new TreeSet<>();
        for (String entry : allowedIps) {
            if (entry.indexOf(':') >= 0) {
                result.add(entry.toLowerCase(Locale.ROOT) + (entry.indexOf('/') < 0 ? "/128" : ""));
                continue;
            }
            try {
                Ipv4Cidr cidr = Ipv4Cidr.parse(entry);
                result.add(Ipv4Cidr.format(cidr.network()) + "/" + cidr.prefix());
            } catch (IllegalArgumentException e) {
                result.add(entry);
            }
        }
        return result;
    }

    private static String section(ServerPeer peer) {
        return peer.blockName() == null ? "a [Peer] outside BEGIN_PEER blocks" : "block " + peer.blockName();
    }

    private static String capitalize(String text) {
        return Character.toUpperCase(text.charAt(0)) + text.substring(1);
    }

    private static Difference difference(Kind kind, DbPeer record, String message) {
        return new Difference(kind, record.ownerId(), record.owner(), record.name(), record.publicKey(), message);
    }

    private static Difference fileDifference(Kind kind, ServerPeer peer, String message) {
        return blockDifference(kind, peer.blockName(),
                WireGuardCli.isValidKey(peer.publicKey()) ? peer.publicKey() : null, message);
    }

    /**
     * Splits {@code <ownerId>_<name>} the way {@link VpnConfigService} names blocks; a block name without that prefix
     * (a legacy block) is the name as it is, without an owner.
     */
    private static Difference blockDifference(Kind kind, String blockName, String publicKey, String message) {
        if (blockName == null) {
            return new Difference(kind, null, null, null, publicKey, message);
        }
        Matcher matcher = OWNER_PREFIX.matcher(blockName);
        if (matcher.matches()) {
            return new Difference(kind, Long.parseLong(matcher.group(1)), null, matcher.group(2), publicKey,
                    message);
        }
        return new Difference(kind, null, null, blockName, publicKey, message);
    }

    private Reconciliation() {
    }
}
