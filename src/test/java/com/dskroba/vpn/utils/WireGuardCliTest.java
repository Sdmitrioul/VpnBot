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
import java.util.stream.Stream;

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

    private static List<Path> filesIn(Path directory) throws IOException {
        try (Stream<Path> files = Files.list(directory)) {
            return files.toList();
        }
    }
}
