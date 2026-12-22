package com.dskroba.vpn.utils;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.File;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.StandardOpenOption;
import java.security.SecureRandom;
import java.util.EnumSet;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;

/**
 * Files that hold keys: readable and writable by their owner only.
 */
public final class OwnerOnlyFiles {
    private static final Logger log = LogManager.getLogger(OwnerOnlyFiles.class);

    private static final SecureRandom RANDOM = new SecureRandom();

    public static final Set<PosixFilePermission> OWNER_ONLY = PosixFilePermissions.fromString("rw-------");

    /**
     * Creates a new empty file in {@code directory} with mode {@code 0600} from the start, so there is no moment when
     * others could open it. The name is {@code prefix + <random> + suffix}.
     */
    public static Path createTempFile(Path directory, String prefix, String suffix) throws IOException {
        if (directory.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            return Files.createTempFile(directory, prefix, suffix, PosixFilePermissions.asFileAttribute(OWNER_ONLY));
        }
        // not POSIX (not a WireGuard server): restrict it as far as the file system allows
        Path file = Files.createTempFile(directory, prefix, suffix);
        restrict(file);
        return file;
    }

    /**
     * Like {@link #createTempFile}, but returns the file opened for writing by the same call that created it, so
     * the content goes to that file and not to whatever has its name later. {@code O_CREAT | O_EXCL}: an existing
     * file or link of that name is never opened.
     */
    public static TempFile createTempChannel(Path directory, String prefix, String suffix) throws IOException {
        boolean posix = directory.getFileSystem().supportedFileAttributeViews().contains("posix");
        Set<StandardOpenOption> options = EnumSet.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        for (int attempt = 0; ; attempt++) {
            Path file = directory.resolve(prefix + Long.toUnsignedString(RANDOM.nextLong()) + suffix);
            FileChannel channel;
            try {
                channel = posix
                        ? FileChannel.open(file, options, PosixFilePermissions.asFileAttribute(OWNER_ONLY))
                        : FileChannel.open(file, options);
            } catch (FileAlreadyExistsException e) {
                if (attempt < 100) {
                    continue;
                }
                throw e;
            }
            if (!posix) {
                restrict(file);
            }
            return new TempFile(file, channel);
        }
    }

    private static void restrict(Path file) {
        File asFile = file.toFile();
        boolean restricted = asFile.setReadable(false, false) & asFile.setReadable(true, true)
                & asFile.setWritable(false, false) & asFile.setWritable(true, true)
                & asFile.setExecutable(false, false);
        if (!restricted) {
            log.warn("Unable to restrict the permissions of {}", file);
        }
    }

    /**
     * A new file and the channel it was created with; the caller closes the channel.
     */
    public record TempFile(Path path, FileChannel channel) {
    }

    private OwnerOnlyFiles() {
    }
}
