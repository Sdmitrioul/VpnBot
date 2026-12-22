package com.dskroba.vpn.service;

import com.dskroba.vpn.principal.Principal;
import com.dskroba.vpn.principal.PrincipalConverter;
import com.dskroba.vpn.principal.PrincipalRepositoryDAO;
import com.dskroba.vpn.principal.PrincipalServiceImpl;
import com.dskroba.vpn.principal.TelegramId;
import com.dskroba.vpn.storage.LongConverter;
import com.dskroba.vpn.storage.PermanentStorage;
import com.dskroba.vpn.testing.Fakes;
import com.dskroba.vpn.testing.Fakes.FakeVpnService;
import com.dskroba.vpn.testing.Fakes.InMemoryPrincipalService;
import com.dskroba.vpn.testing.LogCapture;
import com.dskroba.vpn.type.UserVpnConfiguration;
import com.dskroba.vpn.type.VpnKeys;
import com.dskroba.vpn.utils.VpnUtils;
import com.dskroba.vpn.utils.WireGuardKeys;
import com.google.gson.Gson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StoredConfigMigrationTest {
    private static final TelegramId ALICE = new TelegramId(42L, "alice", 42L);
    private static final TelegramId BOB = new TelegramId(43L, "bob", 43L);

    private final InMemoryPrincipalService principals = new InMemoryPrincipalService();
    private final FakeVpnService vpn = new FakeVpnService();
    private final VpnConfigService service = new VpnConfigService(principals, vpn);

    @TempDir
    Path dir;

    @Test
    void convertsRecordsHoldingAPrivateKey() {
        VpnKeys laptop = WireGuardKeys.generate();
        VpnKeys iphone = WireGuardKeys.generate();
        String tabletKey = WireGuardKeys.generate().publicKey();
        save(ALICE, legacy("laptop", laptop, "10.7.0.5/24"));
        save(TelegramId.WEB, legacy("iphone", iphone, "10.7.0.2/32"),
                StoredConfigMigration.stored("tablet", tabletKey, "10.7.0.3"));

        StoredConfigMigration.Result result;
        String logged;
        try (LogCapture logs = new LogCapture()) {
            result = service.stripStoredPrivateKeys();
            logged = logs.text();
        }

        assertEquals(new StoredConfigMigration.Result(true, 2, 2, 0, 0), result);
        assertStored(ALICE, "laptop", laptop.publicKey(), "10.7.0.5");
        assertStored(TelegramId.WEB, "iphone", iphone.publicKey(), "10.7.0.2");
        assertStored(TelegramId.WEB, "tablet", tabletKey, "10.7.0.3");
        for (TelegramId owner : List.of(ALICE, TelegramId.WEB)) {
            String stored = Fakes.storedText(principals.getPrincipal(owner.telegramId()));
            for (VpnKeys keys : List.of(laptop, iphone)) {
                assertFalse(stored.contains(keys.privateKey()), stored);
                assertFalse(stored.contains(keys.presharedKey()), stored);
            }
            assertFalse(stored.contains("PrivateKey"), stored);
            assertFalse(stored.contains("PresharedKey"), stored);
        }
        assertTrue(logged.contains("INFO Stored configs converted to name, public key and address: 2, of which 2 "
                + "held a private or preshared key, now removed: 42_laptop, 0_iphone"), logged);
        assertNoSecrets(logged, laptop, iphone);
    }

    @Test
    void isIdempotent() {
        VpnKeys laptop = WireGuardKeys.generate();
        save(ALICE, legacy("laptop", laptop, "10.7.0.5/24"));
        service.stripStoredPrivateKeys();
        Principal converted = principals.getPrincipal(42);
        List<Long> saves = List.copyOf(principals.saved);

        StoredConfigMigration.Result again;
        try (LogCapture logs = new LogCapture()) {
            again = service.stripStoredPrivateKeys();
            assertEquals("", logs.text(), "nothing to log");
        }

        assertEquals(new StoredConfigMigration.Result(true, 0, 0, 0, 0), again);
        assertEquals(saves, principals.saved, "nothing saved again");
        assertSame(converted, principals.getPrincipal(42));
        UserVpnConfiguration record = config(ALICE, "laptop");
        assertTrue(sameRecord(record, StoredConfigMigration.publicOnly(record)));
    }

    @Test
    void keepsARecordWhoseKeyCantBeDerivedWithoutItsSecrets() {
        String psk = WireGuardKeys.generate().presharedKey();
        save(ALICE, UserVpnConfiguration.legacy("laptop", """
                        [Interface]
                        PrivateKey = not-a-key
                        Address = 10.7.0.7/24

                        [Peer]
                        PresharedKey = %s
                        """.formatted(psk).getBytes(StandardCharsets.UTF_8)),
                UserVpnConfiguration.legacy("phone", null));

        StoredConfigMigration.Result result;
        try (LogCapture logs = new LogCapture()) {
            result = service.stripStoredPrivateKeys();

            String logged = logs.text();
            assertTrue(logged.contains("WARN Config 42_laptop: no public key could be derived"), logged);
            assertTrue(logged.contains("WARN Config 42_phone: no public key could be derived"), logged);
            assertFalse(logged.contains("not-a-key"), logged);
            assertFalse(logged.contains(psk), logged);
        }

        assertEquals(new StoredConfigMigration.Result(true, 2, 1, 2, 0), result);
        assertStored(ALICE, "laptop", null, "10.7.0.7");
        assertStored(ALICE, "phone", null, null);
        String stored = Fakes.storedText(principals.getPrincipal(42));
        assertFalse(stored.contains("not-a-key"), stored);
        assertFalse(stored.contains(psk), stored);

        // listed, and reported by the consistency check
        assertEquals(List.of("laptop", "phone"), service.list().configs().stream()
                .map(config -> config.summary().name()).toList());
        List<Reconciliation.Difference> invalid = service.reconcile().differences().stream()
                .filter(difference -> difference.kind() == Reconciliation.Kind.INVALID_PEER)
                .toList();
        assertEquals(List.of("laptop", "phone"), invalid.stream().map(Reconciliation.Difference::name).toList());
    }

    @Test
    void finishesAPartlyConvertedDb() {
        VpnKeys laptop = WireGuardKeys.generate();
        VpnKeys phone = WireGuardKeys.generate();
        String iphone = WireGuardKeys.generate().publicKey();
        save(TelegramId.WEB, StoredConfigMigration.stored("iphone", iphone, "10.7.0.2"));
        save(ALICE, legacy("laptop", laptop, "10.7.0.5/24"));
        save(BOB, legacy("phone", phone, "10.7.0.6/24"));
        principals.saved.clear();
        principals.failOnSaveOf.add(43L);

        StoredConfigMigration.Result first;
        try (LogCapture logs = new LogCapture()) {
            first = service.stripStoredPrivateKeys();

            String logged = logs.text();
            assertTrue(logged.contains("ERROR Unable to save the converted configs of owner 43 (43_phone)"), logged);
            assertNoSecrets(logged, laptop, phone);
        }
        assertEquals(new StoredConfigMigration.Result(true, 1, 1, 0, 1), first);
        assertStored(ALICE, "laptop", laptop.publicKey(), "10.7.0.5");
        assertNull(config(BOB, "phone").publicKey(), "not converted: as it was");
        assertEquals(List.of(42L), principals.saved);
        // still usable while not converted: its public key is derived from its private key
        assertEquals(Set.of(phone.publicKey()), VpnConfigService.peerPublicKeys(config(BOB, "phone")));

        principals.failOnSaveOf.clear();
        StoredConfigMigration.Result second = service.stripStoredPrivateKeys();

        assertEquals(new StoredConfigMigration.Result(true, 1, 1, 0, 0), second);
        assertEquals(List.of(42L, 43L), principals.saved, "only the principal left is saved");
        assertStored(BOB, "phone", phone.publicKey(), "10.7.0.6");
        assertStored(TelegramId.WEB, "iphone", iphone, "10.7.0.2");
    }

    @Test
    void neverThrowsWhenTheDbCantBeRead() {
        principals.failOnGetAll = new IllegalStateException("RocksDB is closed");

        try (LogCapture logs = new LogCapture()) {
            assertEquals(StoredConfigMigration.Result.FAILED, service.stripStoredPrivateKeys());
            assertTrue(logs.text().contains("ERROR Unable to convert the stored configs"), logs.text());
        }
    }

    @Test
    void readsRecordsOfTheBotAndOfEarlierVersions() {
        String bot = """
                {"key":{"telegramId":42,"telegramHandle":"alice","chatId":42},
                 "context":{"vpnConfigurations":[{"name":"laptop","content":[65,100,100,114,101,115,115,32,61,32,49,48,46,55,46,48,46,53]}]}}
                """;
        UserVpnConfiguration record = new PrincipalConverter().parse(bot).context().vpnConfigurations().getFirst();

        assertEquals("laptop", record.name());
        assertEquals("Address = 10.7.0.5", new String(record.content(), StandardCharsets.UTF_8));
        assertNull(record.publicKey());
        assertNull(record.address());
        assertEquals("10.7.0.5", StoredConfigMigration.publicOnly(record).address());
    }

    @Test
    void storedRecordsRoundTrip() {
        String publicKey = WireGuardKeys.generate().publicKey();
        Principal principal = Principal.builder(ALICE)
                .addVpnConfiguration(StoredConfigMigration.stored("laptop", publicKey, "10.7.0.5"))
                .build();
        PrincipalConverter converter = new PrincipalConverter();

        UserVpnConfiguration parsed = converter.parse(converter.convertToString(principal)).context()
                .vpnConfigurations().getFirst();

        assertTrue(sameRecord(StoredConfigMigration.stored("laptop", publicKey, "10.7.0.5"), parsed));
    }

    /**
     * After a rollback, an older version of the app or the bot reads records as {@code {name, content}}: they get a
     * placeholder with the address and without any key. Rewriting a record drops the fields they don't know, and the
     * public key is still found in the placeholder.
     */
    @Test
    void olderVersionsReadAndRewriteConvertedRecords() {
        VpnKeys laptop = WireGuardKeys.generate();
        save(ALICE, legacy("laptop", laptop, "10.7.0.5/24"));
        service.stripStoredPrivateKeys();
        String stored = new PrincipalConverter().convertToString(principals.getPrincipal(42));

        Gson gson = new Gson();
        OldPrincipal old = gson.fromJson(stored, OldPrincipal.class);
        OldConfig oldConfig = old.context().vpnConfigurations().getFirst();
        String content = new String(oldConfig.content(), StandardCharsets.UTF_8);
        assertEquals("laptop", oldConfig.name());
        assertEquals("10.7.0.5", oldAddress(oldConfig.content()), "the address, as the previous version reads it");
        assertEquals(Optional.empty(), VpnUtils.clientPublicKey(content),
                "no private key: the previous version deletes the peer by its block in wg0.conf");
        assertFalse(content.contains("PrivateKey"), content);
        assertFalse(content.contains(laptop.privateKey()), content);
        assertTrue(content.contains("can't be used"), content);

        String rewritten = gson.toJson(old);
        assertFalse(rewritten.contains("publicKey"), "the older version drops what it doesn't know");
        UserVpnConfiguration reread = new PrincipalConverter().parse(rewritten).context().vpnConfigurations()
                .getFirst();
        UserVpnConfiguration recovered = StoredConfigMigration.publicOnly(reread);
        assertEquals(laptop.publicKey(), recovered.publicKey());
        assertEquals("10.7.0.5", recovered.address());
        assertEquals(Set.of(laptop.publicKey()), VpnConfigService.peerPublicKeys(reread));
    }

    @Test
    void placeholderHoldsNoKeyAndNoUsableConfig() {
        String publicKey = WireGuardKeys.generate().publicKey();
        String placeholder = new String(StoredConfigMigration.placeholder("10.7.0.5", publicKey),
                StandardCharsets.UTF_8);

        assertFalse(placeholder.contains("PrivateKey"), placeholder);
        assertFalse(placeholder.contains("[Peer]"), placeholder);
        assertEquals("10.7.0.5", StoredConfigMigration.address(placeholder.getBytes(StandardCharsets.UTF_8)));
        assertNull(StoredConfigMigration.address("[Interface]\nPrivateKey = x\n".getBytes(StandardCharsets.UTF_8)));
        assertNull(StoredConfigMigration.address(null));
        assertFalse(new String(StoredConfigMigration.placeholder(null, null), StandardCharsets.UTF_8)
                .contains("Address"));
    }

    @Test
    void ignoresAnInvalidStoredAddressOrKey() {
        UserVpnConfiguration odd = new UserVpnConfiguration("x", null, "not a key", "10.7.0.5\nPrivateKey = y");

        UserVpnConfiguration publicOnly = StoredConfigMigration.publicOnly(odd);

        assertNull(publicOnly.publicKey());
        assertNull(publicOnly.address());
        assertFalse(new String(publicOnly.content(), StandardCharsets.UTF_8).contains("PrivateKey"));
    }

    /**
     * With the real RocksDB storage and JSON: a record of the bot is converted and read back.
     */
    @Test
    void convertsRecordsInTheRocksDbStorage() {
        VpnKeys laptop = WireGuardKeys.generate();
        Path db = dir.resolve("principals");
        try (PermanentStorage<Long, Principal> storage = storage(db)) {
            storage.save(42L, Principal.builder(ALICE).addVpnConfiguration(legacy("laptop", laptop, "10.7.0.5/24"))
                    .build());
        }

        try (PermanentStorage<Long, Principal> storage = storage(db)) {
            VpnConfigService configService = new VpnConfigService(
                    new PrincipalServiceImpl(new PrincipalRepositoryDAO(storage)), vpn);
            assertEquals(1, configService.stripStoredPrivateKeys().converted());
            assertEquals(0, configService.stripStoredPrivateKeys().converted());
        }
        try (PermanentStorage<Long, Principal> storage = storage(db)) {
            Principal stored = storage.find(42L);
            UserVpnConfiguration record = stored.context().vpnConfigurations().getFirst();
            assertEquals(laptop.publicKey(), record.publicKey());
            assertEquals("10.7.0.5", record.address());
            String text = Fakes.storedText(stored);
            assertFalse(text.contains(laptop.privateKey()), text);
            assertFalse(text.contains(laptop.presharedKey()), text);
        }
    }

    private static PermanentStorage<Long, Principal> storage(Path db) {
        return new PermanentStorage<>(db.toFile(), LongConverter.INSTANCE, new PrincipalConverter());
    }

    private void save(TelegramId owner, UserVpnConfiguration... configurations) {
        Principal.Builder builder = Principal.builder(owner);
        for (UserVpnConfiguration configuration : configurations) {
            builder.addVpnConfiguration(configuration);
        }
        principals.savePrincipal(builder.build());
    }

    private UserVpnConfiguration config(TelegramId owner, String name) {
        return principals.getPrincipal(owner.telegramId()).context().vpnConfigurations().stream()
                .filter(configuration -> configuration.name().equals(name))
                .findFirst()
                .orElseThrow();
    }

    private void assertStored(TelegramId owner, String name, String publicKey, String address) {
        UserVpnConfiguration record = config(owner, name);
        assertEquals(publicKey, record.publicKey(), name);
        assertEquals(address, record.address(), name);
        assertArrayEquals(StoredConfigMigration.placeholder(address, publicKey), record.content(), name);
        assertFalse(StoredConfigMigration.hasSecret(record), name);
    }

    private static UserVpnConfiguration legacy(String name, VpnKeys keys, String address) {
        return UserVpnConfiguration.legacy(name, """
                [Interface]
                PrivateKey = %s
                Address = %s
                DNS = 8.8.8.8

                [Peer]
                PublicKey = serverKey
                PresharedKey = %s
                Endpoint = 1.2.3.4:51820
                AllowedIPs = 0.0.0.0/0
                """.formatted(keys.privateKey(), address, keys.presharedKey()).getBytes(StandardCharsets.UTF_8));
    }

    private static void assertNoSecrets(String text, VpnKeys... keys) {
        for (VpnKeys key : keys) {
            assertFalse(text.contains(key.privateKey()), "private key");
            assertFalse(text.contains(key.presharedKey()), "preshared key");
        }
    }

    private static boolean sameRecord(UserVpnConfiguration a, UserVpnConfiguration b) {
        return a.name().equals(b.name()) && Arrays.equals(a.content(), b.content())
                && Objects.equals(a.publicKey(), b.publicKey())
                && Objects.equals(a.address(), b.address());
    }

    /**
     * How the previous version reads the address of a stored config.
     */
    private static String oldAddress(byte[] conf) {
        Matcher matcher = Pattern.compile("(?m)^\\s*Address\\s*=\\s*([^\\s/,]+)")
                .matcher(new String(conf, StandardCharsets.UTF_8));
        return matcher.find() ? matcher.group(1) : null;
    }

    /**
     * The stored types as the previous versions and the bot have them.
     */
    private record OldConfig(String name, byte[] content) {
    }

    private record OldData(List<OldConfig> vpnConfigurations) {
    }

    private record OldPrincipal(TelegramId key, OldData context) {
    }
}
