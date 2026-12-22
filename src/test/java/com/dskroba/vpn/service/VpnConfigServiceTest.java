package com.dskroba.vpn.service;

import com.dskroba.vpn.principal.Principal;
import com.dskroba.vpn.principal.PrincipalConverter;
import com.dskroba.vpn.principal.TelegramId;
import com.dskroba.vpn.service.VpnConfigService.ConfigException;
import com.dskroba.vpn.testing.Fakes.FakeVpnService;
import com.dskroba.vpn.testing.Fakes.InMemoryPrincipalService;
import com.dskroba.vpn.type.UserVpnConfiguration;
import com.dskroba.vpn.type.VpnKeys;
import com.dskroba.vpn.exception.CustomException;
import com.dskroba.vpn.testing.LogCapture;
import com.dskroba.vpn.utils.ExecUtils;
import com.dskroba.vpn.utils.VpnUtils;
import com.dskroba.vpn.utils.WireGuardCli;
import com.dskroba.vpn.utils.WireGuardKeys;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VpnConfigServiceTest {
    private final InMemoryPrincipalService principals = new InMemoryPrincipalService();
    private final FakeVpnService vpn = new FakeVpnService();
    private final VpnConfigService service = new VpnConfigService(principals, vpn);

    @Test
    void createsConfigUnderWebOwner() {
        VpnConfigService.ConfigDetails created = service.create("iphone");

        assertEquals(List.of("0_iphone"), vpn.peers);
        assertEquals(new VpnConfigService.ConfigSummary(0, "web", "iphone", "10.7.0.2"), created.summary());
        Principal web = principals.getPrincipal(0);
        assertEquals(TelegramId.WEB, web.key());
        assertArrayEquals(created.conf(), web.context().vpnConfigurations().getFirst().content());
    }

    @Test
    void listsConfigsOfAllOwnersIncludingTelegramOnes() {
        principals.savePrincipal(telegramPrincipal(42L, "alice", "laptop", "10.7.0.9"));
        service.create("iphone");

        assertEquals(List.of(
                new VpnConfigService.ConfigSummary(42, "alice", "laptop", "10.7.0.9"),
                new VpnConfigService.ConfigSummary(0, "web", "iphone", "10.7.0.2")), summaries());
    }

    @Test
    void readsPrincipalsStoredByTheTelegramBot() {
        // JSON shape written by the bot: byte[] content is a number array
        String stored = """
                {"key":{"telegramId":42,"telegramHandle":"alice","chatId":42},
                 "context":{"vpnConfigurations":[{"name":"laptop","content":[65,100,100,114,101,115,115,32,61,32,49,48,46,55,46,48,46,53]}]}}
                """;
        principals.savePrincipal(new PrincipalConverter().parse(stored));

        assertEquals(List.of(new VpnConfigService.ConfigSummary(42, "alice", "laptop", "10.7.0.5")), summaries());
    }

    @Test
    void rejectsInvalidAndDuplicateNames() {
        service.create("iphone");

        assertReason(ConfigException.Reason.DUPLICATE, () -> service.create("iphone"));
        assertReason(ConfigException.Reason.INVALID, () -> service.create("bad name"));
        assertReason(ConfigException.Reason.INVALID, () -> service.create("../etc"));
        assertReason(ConfigException.Reason.INVALID, () -> service.create(""));
        assertReason(ConfigException.Reason.INVALID, () -> service.create(null));
        assertReason(ConfigException.Reason.INVALID, () -> service.create("x".repeat(VpnConfigService.MAX_NAME_LENGTH + 1)));
        assertEquals(List.of("0_iphone"), vpn.peers);
    }

    @Test
    void sameNameIsAllowedForDifferentOwners() {
        principals.savePrincipal(telegramPrincipal(42L, "alice", "iphone", "10.7.0.9"));

        service.create("iphone");

        assertEquals(2, summaries().size());
    }

    @Test
    void removesPeerWhenConfigCantBeSaved() {
        RuntimeException failure = new RuntimeException("disk is full");
        principals.failOnSave = failure;

        assertSame(failure, assertThrows(RuntimeException.class, () -> service.create("iphone")));
        assertEquals(List.of(), vpn.peers);
        assertEquals(List.of("0_iphone"), vpn.deleted);
        assertEquals(List.of(Set.of(vpn.publicKeys.get("0_iphone"))), vpn.deletedKeys);
    }

    @Test
    void keepsTheSaveFailureWhenThePeerCantBeRemovedEither() {
        RuntimeException failure = new RuntimeException("disk is full");
        RuntimeException deleteFailure = new RuntimeException("wg failed");
        principals.failOnSave = failure;
        vpn.failOnDelete = deleteFailure;

        RuntimeException e = assertThrows(RuntimeException.class, () -> service.create("iphone"));

        assertSame(failure, e);
        assertArrayEquals(new Throwable[]{deleteFailure}, e.getSuppressed());
    }

    @Test
    void deletePassesThePublicKeyOfTheStoredConfig() {
        service.create("iphone");
        principals.savePrincipal(telegramPrincipal(42L, "alice", "laptop", "10.7.0.9"));

        service.delete(0, "iphone");
        service.delete(42, "laptop");

        assertEquals(List.of("0_iphone", "42_laptop"), vpn.deleted);
        // the laptop's stored PrivateKey isn't a key: its peer is found in the server configuration only
        assertEquals(List.of(Set.of(vpn.publicKeys.get("0_iphone")), Set.of()), vpn.deletedKeys);
    }

    @Test
    void peerPublicKeyOfStoredConfigs() {
        VpnKeys keys = WireGuardKeys.generate();
        byte[] conf = "[Interface]\nPrivateKey = %s\nAddress = 10.7.0.2/24\n".formatted(keys.privateKey())
                .getBytes(StandardCharsets.UTF_8);

        assertEquals(Set.of(keys.publicKey()), VpnConfigService.peerPublicKeys(new UserVpnConfiguration("a", conf)));
        assertEquals(Set.of(), VpnConfigService.peerPublicKeys(new UserVpnConfiguration("a", null)));
        assertEquals(Set.of(), VpnConfigService.peerPublicKeys(new UserVpnConfiguration("a",
                "[Interface]\nAddress = 10.7.0.2/24\n".getBytes(StandardCharsets.UTF_8))));
    }

    @Test
    void getsConfigWithQrCode() {
        principals.savePrincipal(telegramPrincipal(42L, "alice", "laptop", "10.7.0.9"));

        VpnConfigService.ConfigDetails details = service.get(42, "laptop");

        assertEquals("10.7.0.9", details.summary().address());
        assertTrue(details.png().length > 100, "QR PNG is generated from the stored conf");
        assertReason(ConfigException.Reason.NOT_FOUND, () -> service.get(42, "phone"));
        assertReason(ConfigException.Reason.NOT_FOUND, () -> service.get(7, "laptop"));
    }

    @Test
    void deletesPeerAndConfigOfAnyOwner() {
        principals.savePrincipal(telegramPrincipal(42L, "alice", "laptop", "10.7.0.9"));
        service.create("iphone");

        service.delete(42, "laptop");

        assertEquals(List.of("42_laptop"), vpn.deleted);
        assertEquals(List.of("iphone"), summaries().stream().map(VpnConfigService.ConfigSummary::name).toList());
        assertReason(ConfigException.Reason.NOT_FOUND, () -> service.delete(42, "laptop"));
    }

    @Test
    void addressIsNullWhenMissing() {
        assertNull(VpnConfigService.address("[Interface]\nPrivateKey = x\n".getBytes(StandardCharsets.UTF_8)));
        assertNull(VpnConfigService.address(null));
    }

    @Test
    void listsTheLiveActivityOfEachConfig() {
        service.create("iphone");
        service.create("laptop");
        principals.savePrincipal(telegramPrincipal(42L, "alice", "old", "10.7.0.9"));
        vpn.liveActivity.put(vpn.publicKeys.get("0_iphone"), new WireGuardCli.PeerActivity(1766400000L, 100, 200));

        VpnConfigService.ConfigList list = service.list();

        assertTrue(list.liveAvailable());
        assertEquals(List.of("old", "iphone", "laptop"),
                list.configs().stream().map(config -> config.summary().name()).toList());
        assertNull(list.configs().get(0).activity(), "no valid PrivateKey stored: its peer can't be told");
        assertEquals(new VpnConfigService.Activity(true, 1766400000L, 100L, 200L), list.configs().get(1).activity());
        assertEquals(VpnConfigService.Activity.NOT_LIVE, list.configs().get(2).activity());
    }

    @Test
    void listsConfigsWithoutLiveActivityWhenTheInterfaceCantBeRead() {
        service.create("iphone");
        vpn.liveFailure = new ExecUtils.CommandException("Command exited with code 1: [wg, show, wg0, transfer]");

        VpnConfigService.ConfigList list = service.list();

        assertFalse(list.liveAvailable());
        assertEquals(1, list.configs().size());
        assertNull(list.configs().getFirst().activity());
    }

    @Test
    void reconcilesTheDbTheFileAndTheInterface() {
        service.create("iphone");
        service.create("laptop");
        String iphone = vpn.publicKeys.get("0_iphone");
        String laptop = vpn.publicKeys.get("0_laptop");
        String legacy = WireGuardKeys.generate().publicKey();
        vpn.serverPeers.add(new VpnUtils.ServerPeer("0_iphone", iphone, List.of("10.7.0.2/32")));
        vpn.serverPeers.add(new VpnUtils.ServerPeer("phone", legacy, List.of("10.7.0.4/32")));
        vpn.liveAllowedIps.put(iphone, List.of("10.7.0.2/32"));
        vpn.liveAllowedIps.put(laptop, List.of("10.7.0.3/32"));

        Reconciliation.Report report = service.reconcile();

        assertEquals("wg0", report.vpnInterface());
        assertEquals("wg0.conf", report.fileName());
        assertEquals(List.of(Reconciliation.Kind.MISSING_PEER, Reconciliation.Kind.ORPHAN_PEER),
                report.differences().stream().map(Reconciliation.Difference::kind).toList());
        assertEquals("laptop", report.differences().get(0).name());
        assertEquals("phone", report.differences().get(1).name());
        assertNull(report.differences().get(1).ownerId(), "a legacy block has no owner");
    }

    @Test
    void reconciliationGoesOnWithoutTheFileOrTheInterface() {
        service.create("iphone");
        vpn.fileFailure = new CustomException("END_PEER 0_x on line 7 has no BEGIN_PEER before it");
        vpn.liveFailure = new ExecUtils.CommandException("Command exited with code 1: [wg, show, wg0, allowed-ips]");

        Reconciliation.Report report = service.reconcile();

        assertFalse(report.fileAvailable());
        assertFalse(report.liveAvailable());
        assertEquals(List.of(), report.differences(), "nothing to compare the DB with");
        assertFalse(report.consistent());
    }

    @Test
    void startupCheckLogsTheDifferencesAndNeverThrows() {
        VpnConfigService.ConfigDetails created = service.create("iphone");
        String privateKey = privateKey(created.conf());
        try (LogCapture logs = new LogCapture()) {
            service.logReconciliation();

            String text = logs.text();
            assertTrue(text.contains("WARN Consistency check: 1 difference(s)"), text);
            assertTrue(text.contains("MISSING_PEER 0_iphone [" + vpn.publicKeys.get("0_iphone") + "]"), text);
            assertFalse(text.contains(privateKey), "no private key in the logs");
        }

        principals.failOnGetAll = new IllegalStateException("RocksDB is closed");
        try (LogCapture logs = new LogCapture()) {
            service.logReconciliation();

            assertTrue(logs.text().contains("WARN Consistency check failed"), logs.text());
        }
    }

    @Test
    void startupCheckLogsAConsistentStateAtInfo() {
        service.create("iphone");
        String iphone = vpn.publicKeys.get("0_iphone");
        vpn.serverPeers.add(new VpnUtils.ServerPeer("0_iphone", iphone, List.of("10.7.0.2/32")));
        vpn.liveAllowedIps.put(iphone, List.of("10.7.0.2/32"));
        try (LogCapture logs = new LogCapture()) {
            service.logReconciliation();

            assertTrue(logs.text().contains("INFO Consistency check: the DB (1 configs), wg0.conf and wg0 agree"),
                    logs.text());
            assertFalse(logs.text().contains("WARN"), logs.text());
        }
    }

    private static String privateKey(byte[] conf) {
        Matcher matcher = Pattern.compile("PrivateKey = (\\S+)").matcher(new String(conf, StandardCharsets.UTF_8));
        assertTrue(matcher.find());
        return matcher.group(1);
    }

    private static Principal telegramPrincipal(long id, String handle, String configName, String address) {
        byte[] conf = "[Interface]\nPrivateKey = k\nAddress = %s/24\n".formatted(address).getBytes(StandardCharsets.UTF_8);
        return Principal.builder(new TelegramId(id, handle, id))
                .addVpnConfiguration(new UserVpnConfiguration(configName, conf))
                .build();
    }

    private static void assertReason(ConfigException.Reason reason, Runnable action) {
        assertEquals(reason, assertThrows(ConfigException.class, action::run).reason());
    }

    private List<VpnConfigService.ConfigSummary> summaries() {
        return service.list().configs().stream().map(VpnConfigService.ListedConfig::summary).toList();
    }
}
