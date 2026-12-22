package com.dskroba.vpn.utils;

import com.dskroba.vpn.exception.CustomException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WireGuardConfigFileTest {
    private static final Set<PosixFilePermission> OWNER_ONLY = PosixFilePermissions.fromString("rw-------");
    private static final String ORIGINAL = """
            [Interface]
            Address = 10.7.0.1/24

            # BEGIN_PEER 0_iphone
            [Peer]
            PublicKey = <iphone-key>
            # END_PEER 0_iphone
            """;
    private static final String CHANGED = """
            [Interface]
            Address = 10.7.0.1/24
            """;

    @TempDir
    Path directory;
    private Path file;
    private Path backup;
    private final List<Move> moves = new ArrayList<>();
    /**
     * Fail the move over this target, after the temporary file is written.
     */
    private Path failMoveTo;
    private WireGuardConfigFile configFile;

    @BeforeEach
    void setUp() throws IOException {
        file = directory.resolve("wg0.conf");
        backup = directory.resolve("wg0.conf.bak");
        Files.writeString(file, ORIGINAL);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
        configFile = new WireGuardConfigFile(file) {
            @Override
            protected void moveIntoPlace(Path temp, Path target) throws IOException {
                moves.add(new Move(temp, target, Files.readString(temp), Files.getPosixFilePermissions(temp)));
                if (target.equals(failMoveTo)) {
                    throw new IOException("Simulated failure");
                }
                super.moveIntoPlace(temp, target);
            }
        };
    }

    @Test
    void readsTheFile() {
        assertEquals(ORIGINAL, configFile.read());
        assertEquals(file, configFile.path());
        assertEquals(backup, configFile.backupPath());
    }

    @Test
    void writesThroughAnOwnerOnlyTemporaryFileNextToTheFile() throws IOException {
        configFile.write(CHANGED);

        assertEquals(CHANGED, Files.readString(file));
        assertEquals(OWNER_ONLY, Files.getPosixFilePermissions(file));
        assertEquals(2, moves.size());
        for (Move move : moves) {
            assertEquals(directory, move.temp().getParent(), "on the same file system as the file");
            assertTrue(move.temp().getFileName().toString().startsWith(move.target().getFileName() + "."),
                    move.temp().toString());
            assertTrue(move.temp().getFileName().toString().endsWith(".tmp"), move.temp().toString());
            assertEquals(OWNER_ONLY, move.permissions(), "0600 before any content is written");
        }
        assertEquals(new Move(moves.getLast().temp(), file, CHANGED, OWNER_ONLY), moves.getLast());
        assertEquals(List.of(file, backup), filesIn(directory), "no temporary file is left");
    }

    @Test
    void keepsThePreviousContentAsAnOwnerOnlyBackup() throws IOException {
        configFile.write(CHANGED);

        assertEquals(backup, moves.getFirst().target(), "the backup is written before the file is replaced");
        assertEquals(ORIGINAL, Files.readString(backup));
        assertEquals(OWNER_ONLY, Files.getPosixFilePermissions(backup));

        // a backup made by hand with other permissions is replaced too
        Files.setPosixFilePermissions(backup, PosixFilePermissions.fromString("rw-r--r--"));
        configFile.write(ORIGINAL);

        assertEquals(ORIGINAL, Files.readString(file));
        assertEquals(CHANGED, Files.readString(backup));
        assertEquals(OWNER_ONLY, Files.getPosixFilePermissions(backup));
    }

    @Test
    void restoreLeavesTheBackupAsItIs() throws IOException {
        configFile.write(CHANGED);

        configFile.restore(ORIGINAL);

        assertEquals(ORIGINAL, Files.readString(file));
        assertEquals(ORIGINAL, Files.readString(backup));
        assertEquals(OWNER_ONLY, Files.getPosixFilePermissions(file));
        assertEquals(List.of(file, backup), filesIn(directory));
    }

    @Test
    void writesAMissingFileWithoutBackup() throws IOException {
        Files.delete(file);

        configFile.write(CHANGED);

        assertEquals(CHANGED, Files.readString(file));
        assertEquals(List.of(file), filesIn(directory));
    }

    @Test
    void failedMoveDeletesTheTemporaryFileAndChangesNothing() throws IOException {
        failMoveTo = file;

        assertThrows(CustomException.class, () -> configFile.write(CHANGED));

        assertEquals(ORIGINAL, Files.readString(file));
        assertEquals(List.of(file, backup), filesIn(directory), "the temporary file is deleted");
        assertFalse(Files.exists(moves.getLast().temp()));
    }

    @Test
    void refusesToWriteWhenTheBackupCantBeWritten() throws IOException {
        failMoveTo = backup;

        assertThrows(CustomException.class, () -> configFile.write(CHANGED));

        assertEquals(ORIGINAL, Files.readString(file));
        assertEquals(1, moves.size(), "the file isn't replaced");
        assertEquals(List.of(file), filesIn(directory), "the temporary file is deleted");
    }

    @Test
    void refusesToWriteUnbalancedMarkers() throws IOException {
        for (String broken : new String[]{
                CHANGED + "# BEGIN_PEER 0_iphone\n[Peer]\n",
                CHANGED + "# END_PEER 0_iphone\n",
                ORIGINAL.replace("# END_PEER 0_iphone", "# END_PEER 0_laptop"),
                ORIGINAL.replace("[Peer]", "# BEGIN_PEER 0_laptop")}) {
            assertThrows(CustomException.class, () -> configFile.write(broken), broken);
            assertThrows(CustomException.class, () -> configFile.restore(broken), broken);
        }

        assertEquals(ORIGINAL, Files.readString(file));
        assertEquals(List.of(), moves);
        assertEquals(List.of(file), filesIn(directory));
    }

    @Test
    void refusesToReadAFileWithUnbalancedMarkers() throws IOException {
        Files.writeString(file, CHANGED + "# BEGIN_PEER 0_iphone\n[Peer]\n");

        CustomException e = assertThrows(CustomException.class, () -> configFile.read());

        assertTrue(e.getMessage().contains("fix it by hand"), e.getMessage());
    }

    @Test
    void refusesToReadAMissingOrNonUtf8File() throws IOException {
        Files.write(file, new byte[]{'[', (byte) 0xff, ']', '\n'});
        assertThrows(CustomException.class, () -> configFile.read());

        Files.delete(file);
        assertThrows(CustomException.class, () -> configFile.read());
    }

    @Test
    void keepsTheBytesAsWritten() throws IOException {
        String content = CHANGED.replace("\n", "\r\n") + "# ünïcode";

        configFile.write(content);

        assertEquals(content, Files.readString(file, StandardCharsets.UTF_8));
        assertEquals(content, configFile.read());
    }

    private static List<Path> filesIn(Path directory) throws IOException {
        try (Stream<Path> files = Files.list(directory)) {
            return files.sorted().toList();
        }
    }

    private record Move(Path temp, Path target, String content, Set<PosixFilePermission> permissions) {
    }
}
