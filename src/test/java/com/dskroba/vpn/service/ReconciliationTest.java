package com.dskroba.vpn.service;

import com.dskroba.vpn.service.Reconciliation.DbPeer;
import com.dskroba.vpn.service.Reconciliation.Difference;
import com.dskroba.vpn.service.Reconciliation.Kind;
import com.dskroba.vpn.service.Reconciliation.Report;
import com.dskroba.vpn.utils.VpnUtils.ServerPeer;
import com.dskroba.vpn.utils.WireGuardKeys;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReconciliationTest {
    private final String iphone = key();
    private final String laptop = key();
    private final String other = key();

    @Test
    void agreeingSourcesHaveNoDifferences() {
        Report report = compare(
                List.of(db(0, "web", "iphone", iphone), db(42, "alice", "laptop", laptop)),
                List.of(block("0_iphone", iphone, "10.7.0.2/32"), block("42_laptop", laptop, "10.7.0.3")),
                live(iphone, List.of("10.7.0.2/32"), laptop, List.of("10.7.0.3/32")));

        assertEquals(List.of(), report.differences());
        assertTrue(report.consistent());
        assertEquals(2, report.dbPeers());
        assertEquals(2, report.filePeers());
        assertEquals(2, report.livePeers());
    }

    @Test
    void reportsPeersMissingFromTheFileOrTheInterface() {
        Report report = compare(
                List.of(db(0, "web", "iphone", iphone), db(0, "web", "laptop", laptop),
                        db(0, "web", "tablet", other)),
                List.of(block("0_laptop", laptop, "10.7.0.3/32"), block("0_tablet", other, "10.7.0.4/32")),
                live(iphone, List.of("10.7.0.2/32"), other, List.of("10.7.0.4/32")));

        assertEquals(List.of(
                        new Difference(Kind.MISSING_PEER, 0L, "web", "iphone", iphone,
                                "In the DB but not in wg0.conf"),
                        new Difference(Kind.MISSING_PEER, 0L, "web", "laptop", laptop,
                                "In the DB but not on wg0")),
                report.differences());
        assertFalse(report.consistent());
    }

    @Test
    void reportsAPeerMissingEverywhere() {
        Report report = compare(List.of(db(0, "web", "iphone", iphone)), List.of(), Map.of());

        assertEquals(List.of(new Difference(Kind.MISSING_PEER, 0L, "web", "iphone", iphone,
                "In the DB but not in wg0.conf and not on wg0")), report.differences());
    }

    @Test
    void reportsOrphansInTheFileAndOnTheInterface() {
        String legacy = key();
        String manual = key();
        String liveOnly = key();
        Report report = compare(List.of(),
                List.of(block("42_laptop", laptop, "10.7.0.3/32"), block("phone", legacy, "10.7.0.4/32"),
                        block(null, manual, "10.7.0.5/32")),
                live(legacy, List.of("10.7.0.4/32"), liveOnly, List.of("10.7.0.6/32")));

        assertEquals(List.of(
                new Difference(Kind.ORPHAN_PEER, 42L, null, "laptop", laptop,
                        "Block 42_laptop of wg0.conf (AllowedIPs [10.7.0.3/32]) is not in the DB, and is not on wg0"),
                new Difference(Kind.ORPHAN_PEER, null, null, "phone", legacy,
                        "Block phone of wg0.conf (AllowedIPs [10.7.0.4/32]) is not in the DB, and is on wg0"),
                new Difference(Kind.ORPHAN_PEER, null, null, null, manual,
                        "A [Peer] outside BEGIN_PEER blocks of wg0.conf (AllowedIPs [10.7.0.5/32]) is not in the "
                                + "DB, and is not on wg0"),
                new Difference(Kind.ORPHAN_PEER, null, null, null, liveOnly,
                        "Peer on wg0 (allowed IPs [10.7.0.6/32]) is not in the DB nor in wg0.conf")),
                report.differences());
    }

    @Test
    void matchesByNameWhenTheKeyDiffersOrIsUnknown() {
        Report report = compare(
                List.of(db(0, "web", "iphone", iphone), db(0, "web", "laptop", null)),
                List.of(block("0_iphone", other, "10.7.0.2/32"), block("0_laptop", laptop, "10.7.0.3/32")),
                live(other, List.of("10.7.0.2/32"), laptop, List.of("10.7.0.3/32")));

        // the laptop has no stored key: its block's key finds it on the interface, and the missing key is reported
        assertEquals(List.of(new Difference(Kind.KEY_MISMATCH, 0L, "web", "iphone", iphone,
                        "Block 0_iphone in wg0.conf has PublicKey " + other + ", but the stored config's key is "
                                + iphone),
                        new Difference(Kind.INVALID_PEER, 0L, "web", "laptop", null, NO_KEY_MESSAGE)),
                report.differences());
    }

    @Test
    void reportsAKeyInABlockOfAnotherName() {
        Report report = compare(List.of(db(0, "web", "iphone", iphone)),
                List.of(block("iphone", iphone, "10.7.0.2/32")),
                live(iphone, List.of("10.7.0.2/32")));

        assertEquals(List.of(new Difference(Kind.NAME_MISMATCH, 0L, "web", "iphone", iphone,
                "Its key is in block iphone of wg0.conf, not in block 0_iphone: deleting the config revokes the "
                        + "peer but leaves it in wg0.conf")), report.differences());
    }

    @Test
    void reportsDifferentAllowedIps() {
        Report report = compare(List.of(db(0, "web", "iphone", iphone), db(0, "web", "laptop", laptop)),
                List.of(block("0_iphone", iphone, "10.7.0.2/32", "FD00::2"),
                        block("0_laptop", laptop, "10.7.0.3/32")),
                live(iphone, List.of("fd00::2/128", "10.7.0.2/32"), laptop, List.of("10.7.0.9/32")));

        assertEquals(List.of(new Difference(Kind.ALLOWED_IPS_MISMATCH, 0L, null, "laptop", laptop,
                        "Block 0_laptop of wg0.conf has AllowedIPs [10.7.0.3/32], but on wg0 it has [10.7.0.9/32]")),
                report.differences());
    }

    @Test
    void normalizesAllowedIpsLikeTheInterface() {
        assertEquals(Set.of("10.7.0.5/32", "10.7.0.0/24", "fd00::5/128", "fd00::/64", "bad"),
                Reconciliation.normalize(List.of("10.7.0.5", "10.7.0.5/24", "FD00::5", "fd00::/64", "bad")));
    }

    @Test
    void reportsDuplicatesAndInvalidPeers() {
        Report report = compare(List.of(db(0, "web", "iphone", iphone)),
                List.of(block("0_iphone", iphone, "10.7.0.2/32"), block("0_iphone", iphone, "10.7.0.2/32"),
                        block("0_bad", "not-a-key", "10.7.0.3/32")),
                null);

        assertEquals(List.of(
                new Difference(Kind.INVALID_PEER, 0L, null, "bad", null,
                        "Block 0_bad of wg0.conf has no valid PublicKey"),
                new Difference(Kind.DUPLICATE, 0L, null, "iphone", null,
                        "wg0.conf has 2 [Peer] sections in blocks named 0_iphone"),
                new Difference(Kind.DUPLICATE, 0L, null, "iphone", iphone,
                        "wg0.conf has 2 [Peer] sections with this PublicKey: block 0_iphone, block 0_iphone"),
                new Difference(Kind.ORPHAN_PEER, 0L, null, "bad", null,
                        "Block 0_bad of wg0.conf (AllowedIPs [10.7.0.3/32]) is not in the DB")),
                report.differences());
    }

    @Test
    void comparesTheDbAndTheFileWhenTheInterfaceIsUnavailable() {
        Report report = compare(List.of(db(0, "web", "iphone", iphone), db(0, "web", "laptop", laptop)),
                List.of(block("0_iphone", iphone, "10.7.0.2/32")), null);

        assertFalse(report.liveAvailable());
        assertTrue(report.fileAvailable());
        assertNull(report.livePeers());
        assertFalse(report.consistent());
        assertEquals(List.of(new Difference(Kind.MISSING_PEER, 0L, "web", "laptop", laptop,
                "In the DB but not in wg0.conf")), report.differences());
    }

    @Test
    void comparesTheDbAndTheInterfaceWhenTheFileIsUnavailable() {
        Report report = compare(List.of(db(0, "web", "iphone", iphone), db(0, "web", "laptop", laptop)), null,
                live(iphone, List.of("10.7.0.2/32"), other, List.of("10.7.0.9/32")));

        assertFalse(report.fileAvailable());
        assertNull(report.filePeers());
        assertEquals(List.of(
                new Difference(Kind.MISSING_PEER, 0L, "web", "laptop", laptop, "In the DB but not on wg0"),
                new Difference(Kind.ORPHAN_PEER, null, null, null, other,
                        "Peer on wg0 (allowed IPs [10.7.0.9/32]) is not in the DB")),
                report.differences());
    }

    @Test
    void reportsAStoredConfigWithoutAKnownKey() {
        Report report = compare(List.of(db(0, "web", "iphone", null)), List.of(), Map.of());

        assertEquals(List.of(new Difference(Kind.MISSING_PEER, 0L, "web", "iphone", null,
                        "In the DB but not in wg0.conf and not on wg0 (its public key is unknown: the DB has none "
                                + "for it)"),
                        new Difference(Kind.INVALID_PEER, 0L, "web", "iphone", null, NO_KEY_MESSAGE.replace("laptop",
                                "iphone"))),
                report.differences());
    }

    private static final String NO_KEY_MESSAGE = "The DB has no valid public key for it: it is matched to wg0.conf by "
            + "block 0_laptop only, and deleting it removes only the peer of that block";

    private static Report compare(List<DbPeer> db, List<ServerPeer> file, Map<String, List<String>> live) {
        return Reconciliation.compare("wg0", "wg0.conf", db, file, live);
    }

    private static DbPeer db(long ownerId, String owner, String name, String publicKey) {
        return new DbPeer(ownerId, owner, name, ownerId + "_" + name, publicKey, null);
    }

    private static ServerPeer block(String name, String publicKey, String... allowedIps) {
        return new ServerPeer(name, publicKey, List.of(allowedIps));
    }

    private static Map<String, List<String>> live(Object... keysAndAllowedIps) {
        Map<String, List<String>> result = new LinkedHashMap<>();
        for (int i = 0; i < keysAndAllowedIps.length; i += 2) {
            @SuppressWarnings("unchecked")
            List<String> allowedIps = (List<String>) keysAndAllowedIps[i + 1];
            result.put((String) keysAndAllowedIps[i], allowedIps);
        }
        return result;
    }

    private static String key() {
        return WireGuardKeys.generate().publicKey();
    }
}
