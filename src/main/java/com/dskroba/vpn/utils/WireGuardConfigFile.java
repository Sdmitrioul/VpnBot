package com.dskroba.vpn.utils;

import com.dskroba.vpn.exception.CustomException;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Objects;

/**
 * The WireGuard server configuration file ({@code wg0.conf}), read and replaced safely:
 * <ul>
 *     <li>content is read and written as UTF-8, and refused unless its peer blocks are balanced
 *     ({@link VpnUtils#validatePeerBlocks(String)}), so a broken file is neither changed nor written;</li>
 *     <li>a write goes to a new {@code 0600} temporary file next to the file, is flushed to disk, then atomically
 *     moved over the file, so the file is always either the old or the new content, never a partial one;</li>
 *     <li>before a change, the current file is kept as {@code <file>.bak} ({@code 0600}, written the same way).
 *     When it can't be, the file isn't changed.</li>
 * </ul>
 * Not thread safe: the caller serializes read-modify-write cycles.
 */
public class WireGuardConfigFile {
    private static final Logger log = LogManager.getLogger(WireGuardConfigFile.class);

    public static final String BACKUP_SUFFIX = ".bak";
    public static final String TEMP_SUFFIX = ".tmp";

    private final Path file;
    private final Path directory;
    private final Path backupFile;

    public WireGuardConfigFile(Path file) {
        this.file = Objects.requireNonNull(file, "file").toAbsolutePath().normalize();
        this.directory = Objects.requireNonNull(this.file.getParent(), "directory of " + file);
        this.backupFile = this.file.resolveSibling(this.file.getFileName() + BACKUP_SUFFIX);
    }

    public Path path() {
        return file;
    }

    public Path backupPath() {
        return backupFile;
    }

    /**
     * @throws CustomException when the file can't be read, isn't UTF-8, or its peer blocks are broken
     */
    public String read() {
        String content;
        try {
            content = Files.readString(file, StandardCharsets.UTF_8);
        } catch (NoSuchFileException e) {
            throw new CustomException("Configuration file " + file + " must be present", e);
        } catch (CharacterCodingException e) {
            throw new CustomException("Configuration file " + file + " is not UTF-8, fix it by hand", e);
        } catch (IOException e) {
            log.error("Unable to read {}", file, e);
            throw new CustomException("Unable to read configuration file " + file, e);
        }
        try {
            VpnUtils.validatePeerBlocks(content);
        } catch (CustomException e) {
            throw new CustomException("Configuration file " + file + " is not changed, fix it by hand: "
                    + e.getMessage(), e);
        }
        return content;
    }

    /**
     * Keeps the current file as the backup, then replaces the file with {@code content}.
     *
     * @throws CustomException when the content has broken peer blocks, or the backup or the file can't be
     *                         written: the file is not changed then
     */
    public void write(String content) {
        write(content, true);
    }

    /**
     * Puts back {@code content} read before a change that failed, leaving the backup as it is: it holds the content
     * from before that change already, while the current file holds the failed change.
     *
     * @throws CustomException like {@link #write(String)}
     */
    public void restore(String content) {
        write(content, false);
    }

    private void write(String content, boolean backUp) {
        try {
            VpnUtils.validatePeerBlocks(content);
        } catch (CustomException e) {
            throw new CustomException("Refusing to write " + file + ": " + e.getMessage(), e);
        }
        if (backUp) {
            backUp();
        }
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        try {
            replace(file, bytes);
        } catch (IOException | RuntimeException e) {
            log.error("Unable to write {}, it is not changed", file, e);
            throw new CustomException("Unable to write configuration file " + file, e);
        } finally {
            Arrays.fill(bytes, (byte) 0);
        }
    }

    private void backUp() {
        byte[] current;
        try {
            current = Files.readAllBytes(file);
        } catch (NoSuchFileException e) {
            log.warn("{} doesn't exist, nothing to back up", file);
            return;
        } catch (IOException | RuntimeException e) {
            log.error("Unable to read {} to back it up, it is not changed", file, e);
            throw new CustomException("Unable to back up configuration file " + file, e);
        }
        try {
            replace(backupFile, current);
        } catch (IOException | RuntimeException e) {
            log.error("Unable to write the backup {}, {} is not changed", backupFile, file, e);
            throw new CustomException("Unable to back up configuration file " + file + " to " + backupFile, e);
        } finally {
            Arrays.fill(current, (byte) 0);
        }
    }

    /**
     * Writes {@code content} to a new {@code 0600} file in the same directory as {@code target} (so the move is a
     * rename on one file system), flushes it to disk, then moves it over {@code target} atomically. The temporary file
     * is deleted when anything fails before the move.
     */
    private void replace(Path target, byte[] content) throws IOException {
        OwnerOnlyFiles.TempFile tempFile =
                OwnerOnlyFiles.createTempChannel(directory, target.getFileName() + ".", TEMP_SUFFIX);
        Path temp = tempFile.path();
        boolean moved = false;
        try {
            // written through the channel that created it, never reopened by name
            try (FileChannel channel = tempFile.channel()) {
                ByteBuffer buffer = ByteBuffer.wrap(content);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
            }
            moveIntoPlace(temp, target);
            moved = true;
        } finally {
            if (!moved) {
                deleteTempFile(temp);
            }
        }
        syncDirectory();
    }

    /**
     * Moves the written temporary file over the target. Overridden in tests to see the temporary file or to fail.
     */
    protected void moveIntoPlace(Path temp, Path target) throws IOException {
        Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    /**
     * Flushes the rename itself to disk, where the OS supports it (Linux, macOS). The file is replaced already, so a
     * failure is only logged: the rename may be lost if the machine crashes before the OS writes it out.
     */
    private void syncDirectory() {
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        } catch (IOException | RuntimeException e) {
            log.warn("Unable to sync directory {} after replacing a file in it", directory, e);
        }
    }

    private static void deleteTempFile(Path temp) {
        try {
            Files.deleteIfExists(temp);
        } catch (IOException | RuntimeException e) {
            log.error("Unable to delete the temporary file {}, delete it by hand", temp, e);
        }
    }
}
