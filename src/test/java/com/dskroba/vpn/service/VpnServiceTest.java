package com.dskroba.vpn.service;

import com.dskroba.vpn.exception.CustomException;
import com.dskroba.vpn.testing.Fakes.RecordingCommandRunner;
import com.dskroba.vpn.type.VpnServerConfiguration;
import com.dskroba.vpn.utils.ExecUtils.CommandException;
import com.dskroba.vpn.utils.VpnUtils;
import com.dskroba.vpn.utils.WireGuardCli;
import com.dskroba.vpn.utils.WireGuardKeys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

class VpnServiceTest {
    private static final String SERVER_CONFIGURATION = """
            [Interface]
            Address = 10.7.0.1/24
            PrivateKey = <server-private-key>
            ListenPort = 51820
            """;
    private static final Pattern PRESHARED_KEY = Pattern.compile("PresharedKey = (\\S+)");

    @TempDir
    Path directory;
    private Path configurationFile;
    private final RecordingCommandRunner wg = new RecordingCommandRunner();
    private VpnService service;

    @BeforeEach
    void setUp() throws IOException {
        configurationFile = directory.resolve("wg0.conf");
        Files.writeString(configurationFile, SERVER_CONFIGURATION);
        service = new VpnService(configurationFile.toString(),
                new VpnServerConfiguration("1.2.3.4", 51820, "serverKey", "8.8.8.8", "wg0", "10.7.0.1"), wg);
    }

    @Test
    void addsPeerToTheRunningInterfaceAndTheFile() throws IOException {
        VpnService.UserConfiguration created = service.createUserConfiguration("0_iphone");

        String content = Files.readString(configurationFile);
        assertTrue(content.startsWith(SERVER_CONFIGURATION), content);
        String publicKey = VpnUtils.peerPublicKeys(content, "0_iphone").getFirst();
        String presharedKey = presharedKey(content);
        assertTrue(new String(created.file(), StandardCharsets.UTF_8).contains("Address = 10.7.0.2/32"));

        // only wg set: no wg-quick down/up, so the other peers stay connected
        assertEquals(1, wg.commands.size());
        List<String> command = wg.last();
        Path keyFile = Path.of(command.get(6));
        assertEquals(List.of("wg", "set", "wg0", "peer", publicKey, "preshared-key", keyFile.toString(),
                "allowed-ips", "10.7.0.2/32"), command);
        assertNoPresharedKeyIn(command, presharedKey);

        RecordingCommandRunner.KeyFile seen = wg.keyFiles.getFirst();
        assertEquals(presharedKey + "\n", seen.content());
        assertEquals(PosixFilePermissions.fromString("rw-------"), seen.permissions());
        assertEquals(directory, keyFile.getParent(), "created next to the server configuration");
        assertFalse(Files.exists(keyFile), "deleted after wg ran");
        assertEquals(List.of(configurationFile, backupFile()), filesIn(directory));
        assertEquals(SERVER_CONFIGURATION, Files.readString(backupFile()));
        assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(backupFile()));
        assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(configurationFile));
    }

    @Test
    void addsPeersWithTheNextAddresses() throws IOException {
        service.createUserConfiguration("0_iphone");
        service.createUserConfiguration("0_laptop");

        assertEquals("10.7.0.3/32", wg.last().get(8));
        String content = Files.readString(configurationFile);
        assertEquals(1, VpnUtils.peerPublicKeys(content, "0_iphone").size());
        assertEquals(1, VpnUtils.peerPublicKeys(content, "0_laptop").size());
    }

    @Test
    void failedAddRestoresTheFileAndRemovesThePeer() throws IOException {
        wg.failWhen = command -> command.contains("preshared-key");

        CommandException e = assertThrows(CommandException.class, () -> service.createUserConfiguration("0_iphone"));

        assertEquals(0, e.getSuppressed().length);
        assertEquals(SERVER_CONFIGURATION, Files.readString(configurationFile));
        assertEquals(2, wg.commands.size());
        String publicKey = wg.commands.getFirst().get(4);
        assertEquals(List.of("wg", "set", "wg0", "peer", publicKey, "remove"), wg.last());
        assertEquals(List.of(configurationFile, backupFile()), filesIn(directory), "the key file is deleted");
        assertEquals(SERVER_CONFIGURATION, Files.readString(backupFile()), "the failed change isn't backed up");
    }

    @Test
    void failedAddRestoresTheFileEvenIfThePeerCantBeRemoved() throws IOException {
        wg.failWhen = command -> true;

        CommandException e = assertThrows(CommandException.class, () -> service.createUserConfiguration("0_iphone"));

        assertEquals(1, e.getSuppressed().length);
        assertEquals(SERVER_CONFIGURATION, Files.readString(configurationFile));
        assertEquals(List.of(configurationFile, backupFile()), filesIn(directory));
        assertEquals(SERVER_CONFIGURATION, Files.readString(backupFile()));
    }

    @Test
    void deletesPeerFromTheRunningInterfaceAndTheFile() throws IOException {
        service.createUserConfiguration("0_iphone");
        service.createUserConfiguration("0_laptop");
        String before = Files.readString(configurationFile);
        String iphoneKey = VpnUtils.peerPublicKeys(before, "0_iphone").getFirst();
        String laptopKey = VpnUtils.peerPublicKeys(before, "0_laptop").getFirst();

        service.deleteUserConfig("0_iphone", Set.of());

        assertEquals(List.of("wg", "set", "wg0", "peer", iphoneKey, "remove"), wg.last());
        String after = Files.readString(configurationFile);
        assertEquals(List.of(), VpnUtils.peerPublicKeys(after, "0_iphone"));
        assertEquals(List.of(laptopKey), VpnUtils.peerPublicKeys(after, "0_laptop"));
        assertEquals(before, Files.readString(backupFile()));

        service.deleteUserConfig("0_laptop", Set.of());

        assertEquals(SERVER_CONFIGURATION, Files.readString(configurationFile), "no blank lines are left behind");
    }

    @Test
    void addedPeerStartsOnItsOwnLine() throws IOException {
        for (String original : new String[]{SERVER_CONFIGURATION.stripTrailing(),
                SERVER_CONFIGURATION.replace("\n", "\r\n")}) {
            Files.writeString(configurationFile, original);

            service.createUserConfiguration("0_iphone");

            String content = Files.readString(configurationFile);
            VpnUtils.validatePeerBlocks(content);
            String separator = original.contains("\r\n") ? "\r\n" : "\n";
            assertTrue(content.startsWith(original.stripTrailing() + separator + separator
                    + "# BEGIN_PEER 0_iphone" + separator), content);
            assertTrue(content.endsWith("# END_PEER 0_iphone" + separator), content);

            service.deleteUserConfig("0_iphone", Set.of());

            assertEquals(original.stripTrailing() + separator, Files.readString(configurationFile));
        }
    }

    @Test
    void refusesToChangeAFileWithUnbalancedMarkers() throws IOException {
        String broken = SERVER_CONFIGURATION + """

                # BEGIN_PEER 0_laptop
                [Peer]
                PublicKey = AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=
                AllowedIPs = 10.7.0.2/32
                # END_PEER 0_tablet
                """;
        Files.writeString(configurationFile, broken);

        assertThrows(CustomException.class, () -> service.createUserConfiguration("0_iphone"));

        assertEquals(List.of(), wg.commands, "an add is refused");
        assertThrows(CustomException.class, () -> service.deleteUserConfig("0_iphone", Set.of()));
        assertEquals(List.of(), wg.commands, "without a known key, nothing can be removed");
        assertEquals(broken, Files.readString(configurationFile));
        assertEquals(List.of(configurationFile), filesIn(directory), "no backup or temporary file");
    }

    @Test
    void deleteRevokesByTheKnownKeyWhenTheFileIsBroken() throws IOException {
        String knownKey = WireGuardKeys.generate().publicKey();
        String broken = SERVER_CONFIGURATION + """

                # BEGIN_PEER 0_iphone
                [Peer]
                PublicKey = %s
                AllowedIPs = 10.7.0.2/32
                # END_PEER 0_iphone

                # BEGIN_PEER 0_laptop
                [Peer]
                PublicKey = AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=
                AllowedIPs = 10.7.0.3/32
                """.formatted(knownKey);
        Files.writeString(configurationFile, broken);

        CustomException e = assertThrows(CustomException.class,
                () -> service.deleteUserConfig("0_iphone", Set.of(knownKey)));

        assertTrue(e.getMessage().contains("fix it by hand"), e.getMessage());
        assertEquals(List.of(List.of("wg", "set", "wg0", "peer", knownKey, "remove")), wg.commands,
                "the peer loses VPN access although the file can't be changed");
        assertEquals(broken, Files.readString(configurationFile), "a broken file is never rewritten");
        assertEquals(List.of(configurationFile), filesIn(directory));

        // once the file is fixed, deleting again finishes the job
        Files.writeString(configurationFile, broken + "# END_PEER 0_laptop\n");
        wg.commands.clear();

        service.deleteUserConfig("0_iphone", Set.of(knownKey));

        assertEquals(List.of(List.of("wg", "set", "wg0", "peer", knownKey, "remove")), wg.commands);
        assertEquals(List.of(), VpnUtils.peerPublicKeys(Files.readString(configurationFile), "0_iphone"));
    }

    @Test
    void failedLiveRevocationWithABrokenFileKeepsBothProblems() throws IOException {
        String knownKey = WireGuardKeys.generate().publicKey();
        String broken = SERVER_CONFIGURATION + "# END_PEER 0_laptop\n";
        Files.writeString(configurationFile, broken);
        wg.failWhen = command -> true;

        CommandException e = assertThrows(CommandException.class,
                () -> service.deleteUserConfig("0_iphone", Set.of(knownKey)));

        assertEquals(1, e.getSuppressed().length);
        assertEquals(broken, Files.readString(configurationFile));
    }

    @Test
    void failedLiveRemovalChangesNothing() throws IOException {
        service.createUserConfiguration("0_iphone");
        String before = Files.readString(configurationFile);
        wg.failWhen = command -> command.contains("remove");

        assertThrows(CommandException.class, () -> service.deleteUserConfig("0_iphone", Set.of()));

        assertEquals(before, Files.readString(configurationFile), "the peer stays, so the delete can be repeated");
    }

    @Test
    void peerIsRemovedFromTheInterfaceEvenIfTheFileCantBeWritten() throws IOException {
        service.createUserConfiguration("0_iphone");
        String before = Files.readString(configurationFile);
        String publicKey = VpnUtils.peerPublicKeys(before, "0_iphone").getFirst();
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("r-x------"));
        try {
            assumeFalse(Files.isWritable(directory), "runs as root");

            assertThrows(CustomException.class, () -> service.deleteUserConfig("0_iphone", Set.of()));

            assertEquals(List.of("wg", "set", "wg0", "peer", publicKey, "remove"), wg.last());
            assertEquals(before, Files.readString(configurationFile));
        } finally {
            Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
        }

        // removing a peer the interface no longer has succeeds, so the delete can be repeated
        service.deleteUserConfig("0_iphone", Set.of());

        assertEquals(List.of("wg", "set", "wg0", "peer", publicKey, "remove"), wg.last());
        assertEquals(List.of(), VpnUtils.peerPublicKeys(Files.readString(configurationFile), "0_iphone"));
    }

    @Test
    void deletingAMissingPeerDoesNothing() throws IOException {
        service.deleteUserConfig("0_iphone", Set.of());

        assertEquals(List.of(), wg.commands);
        assertEquals(SERVER_CONFIGURATION, Files.readString(configurationFile));
    }

    @Test
    void removesAPeerMissingFromTheFileByItsKnownKey() throws IOException {
        String knownKey = WireGuardKeys.generate().publicKey();

        service.deleteUserConfig("0_iphone", Set.of(knownKey));

        assertEquals(List.of(List.of("wg", "set", "wg0", "peer", knownKey, "remove")), wg.commands);
        assertEquals(SERVER_CONFIGURATION, Files.readString(configurationFile));
    }

    @Test
    void removesTheKnownKeyAndTheKeysInTheFileEachOnce() throws IOException {
        service.createUserConfiguration("0_iphone");
        String fileKey = VpnUtils.peerPublicKeys(Files.readString(configurationFile), "0_iphone").getFirst();
        String otherKey = WireGuardKeys.generate().publicKey();
        wg.commands.clear();

        service.deleteUserConfig("0_iphone", Set.of(fileKey));

        assertEquals(List.of(List.of("wg", "set", "wg0", "peer", fileKey, "remove")), wg.commands);

        service.createUserConfiguration("0_iphone");
        String newFileKey = VpnUtils.peerPublicKeys(Files.readString(configurationFile), "0_iphone").getFirst();
        wg.commands.clear();

        service.deleteUserConfig("0_iphone", Set.of(otherKey));

        assertEquals(List.of(
                List.of("wg", "set", "wg0", "peer", newFileKey, "remove"),
                List.of("wg", "set", "wg0", "peer", otherKey, "remove")), wg.commands);
        assertEquals(SERVER_CONFIGURATION, Files.readString(configurationFile));
    }

    @Test
    void removesEveryBlockWithTheSameName() throws IOException {
        String first = WireGuardKeys.generate().publicKey();
        String second = WireGuardKeys.generate().publicKey();
        String laptop = WireGuardKeys.generate().publicKey();
        Files.writeString(configurationFile, SERVER_CONFIGURATION + """
                
                # BEGIN_PEER 0_iphone
                [Peer]
                PublicKey = %s
                AllowedIPs = 10.7.0.2/32
                # END_PEER 0_iphone
                
                # BEGIN_PEER 0_laptop
                [Peer]
                PublicKey = %s
                AllowedIPs = 10.7.0.3/32
                # END_PEER 0_laptop
                
                # BEGIN_PEER 0_iphone
                [Peer]
                PublicKey = %s
                AllowedIPs = 10.7.0.4/32
                # END_PEER 0_iphone
                """.formatted(first, laptop, second));

        service.deleteUserConfig("0_iphone", Set.of());

        assertEquals(List.of(
                List.of("wg", "set", "wg0", "peer", first, "remove"),
                List.of("wg", "set", "wg0", "peer", second, "remove")), wg.commands);
        String after = Files.readString(configurationFile);
        assertEquals(List.of(), VpnUtils.peerPublicKeys(after, "0_iphone"));
        assertEquals(List.of(laptop), VpnUtils.peerPublicKeys(after, "0_laptop"));
        assertFalse(after.contains("10.7.0.2") || after.contains("10.7.0.4"), after);
    }

    @Test
    void refusesToDeleteFromABrokenBlock() throws IOException {
        String broken = SERVER_CONFIGURATION + """

                # BEGIN_PEER 0_iphone
                [Peer]
                PublicKey = AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=
                AllowedIPs = 10.7.0.2/32
                """;
        Files.writeString(configurationFile, broken);

        assertThrows(CustomException.class, () -> service.deleteUserConfig("0_iphone", Set.of()));

        assertEquals(List.of(), wg.commands);
        assertEquals(broken, Files.readString(configurationFile));
    }

    @Test
    void refusesToPassAnInvalidPublicKeyToWg() throws IOException {
        String injected = SERVER_CONFIGURATION + """

                # BEGIN_PEER 0_iphone
                [Peer]
                PublicKey = --help
                AllowedIPs = 10.7.0.2/32
                # END_PEER 0_iphone
                """;
        Files.writeString(configurationFile, injected);

        assertThrows(CustomException.class, () -> service.deleteUserConfig("0_iphone", Set.of()));

        assertEquals(List.of(), wg.commands);
        assertEquals(injected, Files.readString(configurationFile));
    }

    @Test
    void allocatesInsideTheServerSubnetOnly() throws IOException {
        Files.writeString(configurationFile, SERVER_CONFIGURATION + """

                # BEGIN_PEER 0_router
                [Peer]
                PublicKey = AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=
                AllowedIPs = 10.7.0.2/32, 192.168.1.0/24, 0.0.0.0/0, fd00::2/128
                # END_PEER 0_router

                # BEGIN_PEER 0_laptop
                [Peer]
                PublicKey = BAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=
                AllowedIPs = 10.7.0.4/32
                # END_PEER 0_laptop
                """);

        VpnService.UserConfiguration created = service.createUserConfiguration("0_iphone");

        assertEquals("10.7.0.3/32", wg.last().get(8), "the gap, not past the out of subnet entries");
        assertTrue(new String(created.file(), StandardCharsets.UTF_8).contains("Address = 10.7.0.3/32"));
        assertTrue(Files.readString(configurationFile).contains("AllowedIPs = 10.7.0.3/32"));
    }

    @Test
    void reusesTheAddressOfADeletedPeer() throws IOException {
        service.createUserConfiguration("0_iphone");
        service.createUserConfiguration("0_laptop");
        service.deleteUserConfig("0_iphone", Set.of());

        service.createUserConfiguration("0_tablet");

        assertEquals("10.7.0.2/32", wg.last().get(8));
    }

    @Test
    void refusesToAddWhenTheSubnetIsFull() throws IOException {
        String full = SERVER_CONFIGURATION.replace("10.7.0.1/24", "10.7.0.1/30") + """

                # BEGIN_PEER 0_laptop
                [Peer]
                PublicKey = AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=
                AllowedIPs = 10.7.0.2/32
                # END_PEER 0_laptop
                """;
        Files.writeString(configurationFile, full);

        CustomException e = assertThrows(CustomException.class, () -> service.createUserConfiguration("0_iphone"));

        assertTrue(e.getMessage().contains("No free client address left in 10.7.0.0/30"), e.getMessage());
        assertEquals(List.of(), wg.commands);
        assertEquals(full, Files.readString(configurationFile));
        assertEquals(List.of(configurationFile), filesIn(directory), "no backup or temporary file");
    }

    @Test
    void refusesToAddWithoutAServerAddress() throws IOException {
        String noAddress = SERVER_CONFIGURATION.replace("Address = 10.7.0.1/24\n", "");
        Files.writeString(configurationFile, noAddress);

        CustomException e = assertThrows(CustomException.class, () -> service.createUserConfiguration("0_iphone"));

        assertTrue(e.getMessage().contains("no IPv4 Address"), e.getMessage());
        assertEquals(List.of(), wg.commands);
        assertEquals(noAddress, Files.readString(configurationFile));
    }

    @Test
    void addressesOfPeersOnlyOnTheRunningInterfaceAreNotGiven() throws IOException {
        // a peer that wg0.conf no longer has, still on the interface: wg set would move its address to the new peer
        String livePeer = WireGuardKeys.generate().publicKey();
        wg.quietOutput = command -> command.equals(List.of("wg", "show", "wg0", "allowed-ips"))
                ? livePeer + "\t10.7.0.2/32\n" : "";

        service.createUserConfiguration("0_iphone");

        assertEquals(List.of(List.of("wg", "show", "wg0", "allowed-ips")), wg.quietCommands);
        assertEquals("10.7.0.3/32", wg.last().get(8));
        assertTrue(Files.readString(configurationFile).contains("AllowedIPs = 10.7.0.3/32"));
    }

    @Test
    void refusesToAddWhenTheRunningInterfaceCantBeRead() throws IOException {
        wg.failQuietlyWhen = command -> true;

        CustomException e = assertThrows(CustomException.class, () -> service.createUserConfiguration("0_iphone"));

        assertTrue(e.getMessage().contains("Unable to read the peers of wg0"), e.getMessage());
        assertEquals(List.of(), wg.commands);
        assertEquals(SERVER_CONFIGURATION, Files.readString(configurationFile));
        assertEquals(List.of(configurationFile), filesIn(directory), "no backup or temporary file");
    }

    @Test
    void readsTheFilePeersAndTheLiveState() throws IOException {
        service.createUserConfiguration("0_iphone");
        String publicKey = VpnUtils.peerPublicKeys(Files.readString(configurationFile), "0_iphone").getFirst();
        wg.quietOutput = command -> switch (command.getLast()) {
            case "allowed-ips" -> publicKey + "\t10.7.0.2/32\n";
            case "latest-handshakes" -> publicKey + "\t0\n";
            case "transfer" -> publicKey + "\t1\t2\n";
            default -> throw new AssertionError(command);
        };

        assertEquals(List.of(new VpnUtils.ServerPeer("0_iphone", publicKey, List.of("10.7.0.2/32"))),
                service.serverPeers());
        assertEquals(Map.of(publicKey, List.of("10.7.0.2/32")), service.liveAllowedIps());
        assertEquals(Map.of(publicKey, new WireGuardCli.PeerActivity(0, 1, 2)),
                service.livePeerActivity());
    }

    @Test
    void allocatesAboveTheMinimumClientAddress() {
        VpnService bounded = new VpnService(configurationFile.toString(),
                new VpnServerConfiguration("1.2.3.4", 51820, "serverKey", "8.8.8.8", "wg0", "10.7.0.99"), wg);

        bounded.createUserConfiguration("0_iphone");

        assertEquals("10.7.0.100/32", wg.last().get(8));
    }

    @Test
    void minimumClientAddressIsOptionalAndValidated() {
        assertEquals(null, new VpnServerConfiguration("1.2.3.4", 51820, "k", "8.8.8.8", "wg0", null).minClientIp());
        assertEquals(null, new VpnServerConfiguration("1.2.3.4", 51820, "k", "8.8.8.8", "wg0", " ").minClientIp());
        assertEquals("10.7.0.1",
                new VpnServerConfiguration("1.2.3.4", 51820, "k", "8.8.8.8", "wg0", " 10.7.0.1 ").minClientIp());
        for (String invalid : new String[]{"10.7.0", "10.7.0.256", "10.7.0.1/24", "localhost"}) {
            assertThrows(IllegalArgumentException.class,
                    () -> new VpnServerConfiguration("1.2.3.4", 51820, "k", "8.8.8.8", "wg0", invalid), invalid);
        }
    }

    @Test
    void rejectsAnInvalidInterfaceName() {
        for (String name : new String[]{"-h", "wg0 up", "", "a-very-long-interface", "..", "wg0\n"}) {
            assertThrows(IllegalArgumentException.class, () -> new VpnService(configurationFile.toString(),
                    new VpnServerConfiguration("1.2.3.4", 51820, "serverKey", "8.8.8.8", name, "10.7.0.1"), wg), name);
        }
    }

    private static String presharedKey(String content) {
        Matcher matcher = PRESHARED_KEY.matcher(content);
        assertTrue(matcher.find());
        return matcher.group(1);
    }

    private static void assertNoPresharedKeyIn(List<String> command, String presharedKey) {
        for (String argument : command) {
            assertFalse(argument.contains(presharedKey), "the preshared key is passed in a file only");
        }
    }

    private Path backupFile() {
        return directory.resolve("wg0.conf.bak");
    }

    private static List<Path> filesIn(Path directory) throws IOException {
        try (Stream<Path> files = Files.list(directory)) {
            return files.sorted().toList();
        }
    }
}
