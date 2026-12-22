package com.dskroba.vpn.utils;

import com.dskroba.vpn.exception.CustomException;
import com.dskroba.vpn.testing.Fakes.RecordingCommandRunner;
import com.dskroba.vpn.type.VpnKeys;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WireGuardCliTest {
    @TempDir
    Path directory;
    private final RecordingCommandRunner runner = new RecordingCommandRunner();
    private final VpnKeys keys = WireGuardKeys.generate();

    @Test
    void addsPeerWithThePresharedKeyInAnOwnerOnlyFile() throws IOException {
        new WireGuardCli("wg0", directory, runner).addPeer(keys.publicKey(), keys.presharedKey(), "10.7.0.2");

        List<String> command = runner.last();
        Path keyFile = Path.of(command.get(6));
        assertEquals(List.of("wg", "set", "wg0", "peer", keys.publicKey(), "preshared-key", keyFile.toString(),
                "allowed-ips", "10.7.0.2/32"), command);
        for (String argument : command) {
            assertFalse(argument.contains(keys.presharedKey()), "the preshared key is passed in a file only");
        }
        RecordingCommandRunner.KeyFile seen = runner.keyFiles.getFirst();
        assertEquals(keys.presharedKey() + "\n", seen.content());
        assertEquals(PosixFilePermissions.fromString("rw-------"), seen.permissions());
        assertEquals(directory, keyFile.getParent());
        assertTrue(keyFile.getFileName().toString().startsWith("wg-psk-"));
        assertEquals(List.of(), filesIn(directory), "deleted after wg ran");
    }

    @Test
    void deletesTheKeyFileWhenWgFails() throws IOException {
        runner.failWhen = command -> true;

        assertThrows(ExecUtils.CommandException.class, () -> new WireGuardCli("wg0", directory, runner)
                .addPeer(keys.publicKey(), keys.presharedKey(), "10.7.0.2"));

        assertEquals(1, runner.keyFiles.size());
        assertEquals(List.of(), filesIn(directory));
    }

    @Test
    void doesNotRunWgWithoutTheKeyFile() {
        WireGuardCli wg = new WireGuardCli("wg0", directory.resolve("missing"), runner);

        CustomException e = assertThrows(CustomException.class,
                () -> wg.addPeer(keys.publicKey(), keys.presharedKey(), "10.7.0.2"));

        assertFalse(e.getMessage().contains(keys.presharedKey()));
        assertEquals(List.of(), runner.commands);
    }

    @Test
    void removesPeer() {
        new WireGuardCli("wg1", directory, runner).removePeer(keys.publicKey());

        assertEquals(List.of("wg", "set", "wg1", "peer", keys.publicKey(), "remove"), runner.last());
    }

    @Test
    void rejectsArgumentsThatAreNotKeysOrAddresses() throws IOException {
        WireGuardCli wg = new WireGuardCli("wg0", directory, runner);
        String key = keys.publicKey();
        String psk = keys.presharedKey();

        for (String invalid : new String[]{null, "", "--help", key.substring(1), key + "A", key.replace('=', 'A'),
                "-" + key.substring(1), key.substring(0, 42) + "B=", key + "\n", " " + key.substring(1)}) {
            assertThrows(IllegalArgumentException.class, () -> wg.removePeer(invalid), String.valueOf(invalid));
            assertThrows(IllegalArgumentException.class, () -> wg.addPeer(invalid, psk, "10.7.0.2"));
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> wg.addPeer(key, invalid, "10.7.0.2"));
            assertFalse(invalid != null && !invalid.isBlank() && e.getMessage().contains(invalid),
                    "an invalid key isn't put in the message");
        }
        for (String invalid : new String[]{null, "", "10.7.0.256", "10.7.0", "10.7.0.2/32", "010.7.0.2", "10.7.0.2 ",
                "-10.7.0.2", "10.7.0.2,0.0.0.0/0", "example.com", "::1"}) {
            assertThrows(IllegalArgumentException.class, () -> wg.addPeer(key, psk, invalid), String.valueOf(invalid));
        }
        assertEquals(List.of(), runner.commands);
        assertEquals(List.of(), filesIn(directory));
    }

    @Test
    void validatesInterfaceNames() {
        for (String valid : new String[]{"wg0", "wg-vpn_1", "a.b", "x".repeat(15)}) {
            assertTrue(WireGuardCli.isValidInterfaceName(valid), valid);
        }
        for (String invalid : new String[]{null, "", "-wg0", "wg 0", "wg0;", "wg/0", ".", "..", "x".repeat(16), "wg0\n"}) {
            assertFalse(WireGuardCli.isValidInterfaceName(invalid), String.valueOf(invalid));
            assertThrows(IllegalArgumentException.class, () -> new WireGuardCli(invalid, directory, runner));
        }
    }

    @Test
    void acceptsGeneratedKeysAndAddresses() {
        for (int i = 0; i < 100; i++) {
            VpnKeys generated = WireGuardKeys.generate();
            assertTrue(WireGuardCli.isValidKey(generated.publicKey()));
            assertTrue(WireGuardCli.isValidKey(generated.privateKey()));
            assertTrue(WireGuardCli.isValidKey(generated.presharedKey()));
        }
        for (String ip : new String[]{"0.0.0.0", "10.7.0.2", "255.255.255.255", "192.168.100.10"}) {
            assertTrue(WireGuardCli.isValidIpv4(ip), ip);
        }
    }

    @Test
    void parsesAllowedIps() {
        String a = WireGuardKeys.generate().publicKey();
        String b = WireGuardKeys.generate().publicKey();
        String c = WireGuardKeys.generate().publicKey();
        String output = a + "\t10.7.0.2/32\n"
                + b + "\t10.7.0.3/32 10.7.1.0/24\tfd00::3/128\n"
                + c + "\t(none)\n";

        Map<String, List<String>> parsed = WireGuardCli.parseAllowedIps(output);

        assertEquals(List.of(a, b, c), List.copyOf(parsed.keySet()));
        assertEquals(List.of("10.7.0.2/32"), parsed.get(a));
        assertEquals(List.of("10.7.0.3/32", "10.7.1.0/24", "fd00::3/128"), parsed.get(b));
        assertEquals(List.of(), parsed.get(c), "(none)");
        assertEquals(Map.of(), WireGuardCli.parseAllowedIps(""), "an interface without peers");
        assertEquals(List.of("10.7.0.2/32", "10.7.0.4/32"),
                WireGuardCli.parseAllowedIps(a + "\t10.7.0.2/32,10.7.0.4/32\r\n").get(a), "commas, CRLF");
    }

    @Test
    void parsesLatestHandshakesAndTransfer() {
        String a = WireGuardKeys.generate().publicKey();
        String b = WireGuardKeys.generate().publicKey();

        Map<String, Long> handshakes = WireGuardCli.parseLatestHandshakes(a + "\t1766400000\n" + b + "\t0\n");
        assertEquals(Map.of(a, 1766400000L, b, 0L), handshakes, "0 means never");

        Map<String, long[]> transfer = WireGuardCli.parseTransfer(a + "\t1024\t2048\n" + b + "\t0\t0\n");
        assertArrayEquals(new long[]{1024, 2048}, transfer.get(a));
        assertArrayEquals(new long[]{0, 0}, transfer.get(b));
    }

    @Test
    void readsTheLiveStateQuietlyWithoutCommandsThatPrintSecrets() {
        String a = WireGuardKeys.generate().publicKey();
        String b = WireGuardKeys.generate().publicKey();
        runner.quietOutput = command -> switch (command.getLast()) {
            case "allowed-ips" -> a + "\t10.7.0.2/32\n" + b + "\t(none)\n";
            case "latest-handshakes" -> a + "\t1766400000\n" + b + "\t0\n";
            case "transfer" -> a + "\t10\t20\n";
            default -> throw new AssertionError(command);
        };
        WireGuardCli wg = new WireGuardCli("wg1", directory, runner);

        assertEquals(Map.of(a, List.of("10.7.0.2/32"), b, List.of()), wg.liveAllowedIps());
        assertEquals(Map.of(a, new WireGuardCli.PeerActivity(1766400000L, 10, 20),
                b, new WireGuardCli.PeerActivity(0, 0, 0)), wg.livePeerActivity(), "b: no transfer line");

        assertEquals(List.of(List.of("wg", "show", "wg1", "allowed-ips"),
                List.of("wg", "show", "wg1", "latest-handshakes"),
                List.of("wg", "show", "wg1", "transfer")), runner.quietCommands);
        assertEquals(List.of(), runner.commands, "nothing is run with its output logged");
    }

    @Test
    void unexpectedOutputFailsWithoutRepeatingIt() {
        String secret = WireGuardKeys.generate().privateKey();
        String key = WireGuardKeys.generate().publicKey();
        // e.g. the dump format: the interface's private key first, then a peer's preshared key
        String[] outputs = {
                secret + "\t" + key + "\t51820\toff\n",
                key + "\t" + secret + "\t(none)\t10.7.0.2/32\t0\t0\t0\toff\n",
                "garbage " + secret + "\n",
                key + "\n"};
        for (String output : outputs) {
            for (Function<String, ?> parser : List.<Function<String, ?>>of(WireGuardCli::parseAllowedIps,
                    WireGuardCli::parseLatestHandshakes, WireGuardCli::parseTransfer)) {
                CustomException e = assertThrows(CustomException.class, () -> parser.apply(output));
                assertFalse(e.getMessage().contains(secret), e.getMessage());
            }
        }
        for (String output : new String[]{key + "\t10.7.0.2/32 " + secret + "\n", key + "\t(none) 10.7.0.2/32\n",
                key + "\t10.7.0.2/33\n", key + "\toff\n", key + "\tfd00::1/129\n"}) {
            assertThrows(CustomException.class, () -> WireGuardCli.parseAllowedIps(output), output);
        }
        assertEquals(List.of("fd00::1/64", "::/0", "::ffff:10.7.0.2/128", "0.0.0.0/0", "10.7.0.2"),
                WireGuardCli.parseAllowedIps(key + "\tfd00::1/64 ::/0 ::ffff:10.7.0.2/128 0.0.0.0/0 10.7.0.2\n")
                        .get(key));
        CustomException e = assertThrows(CustomException.class,
                () -> WireGuardCli.parseAllowedIps("x" + secret + "\t10.7.0.2/32\n"));
        assertFalse(e.getMessage().contains(secret), e.getMessage());
        assertTrue(e.getMessage().contains("line 1"), e.getMessage());
        assertThrows(CustomException.class, () -> WireGuardCli.parseAllowedIps(key + "\n"), "no allowed IPs field");
    }

    @Test
    void liveStateFailsWhenWgFails() {
        runner.failQuietlyWhen = command -> true;
        WireGuardCli wg = new WireGuardCli("wg0", directory, runner);

        assertThrows(ExecUtils.CommandException.class, wg::liveAllowedIps);
        assertThrows(ExecUtils.CommandException.class, wg::livePeerActivity);
    }

    private static List<Path> filesIn(Path directory) throws IOException {
        try (Stream<Path> files = Files.list(directory)) {
            return files.toList();
        }
    }
}
