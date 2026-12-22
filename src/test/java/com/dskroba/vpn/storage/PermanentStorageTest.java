package com.dskroba.vpn.storage;

import com.dskroba.vpn.utils.WireGuardKeys;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link PermanentStorage#compact()}: an overwritten value is in none of the DB's files afterwards, whether it was
 * still in the write-ahead log or already in a table file. The values are plain text here, so that a file holding
 * one can be told by searching it.
 */
class PermanentStorageTest {
    private static final ValueConverter<String> TEXT = new ValueConverter<>() {
        @Override
        public String parse(String value) {
            return value;
        }

        @Override
        public String convertToString(String value) {
            return value;
        }
    };

    @TempDir
    Path dir;

    @Test
    void compactionDropsAnOverwrittenValueFromTheWriteAheadLog() throws IOException {
        String secret = WireGuardKeys.generate().privateKey();
        try (PermanentStorage<Long, String> storage = storage()) {
            storage.save(1L, "old " + secret);
            storage.save(1L, "new");
            assertTrue(filesContain(secret), "control: the old value is in the files");

            storage.compact();

            assertFalse(filesContain(secret));
            assertEquals("new", storage.find(1L));
        }
        assertFalse(filesContain(secret));
    }

    @Test
    void compactionDropsAnOverwrittenValueFromTheTableFiles() throws IOException {
        String secret = WireGuardKeys.generate().privateKey();
        try (PermanentStorage<Long, String> storage = storage()) {
            storage.save(1L, "old " + secret);
            storage.save(2L, "other");
        }
        try (PermanentStorage<Long, String> storage = storage()) {
            // reopening moved the log into a table file
            assertTrue(filesContain(secret), "control: the old value is in the files");
            storage.save(1L, "new");

            storage.compact();

            assertFalse(filesContain(secret));
            assertEquals("new", storage.find(1L));
            assertEquals("other", storage.find(2L));
        }
        try (PermanentStorage<Long, String> storage = storage()) {
            assertEquals("new", storage.find(1L));
        }
        assertFalse(filesContain(secret));
    }

    private PermanentStorage<Long, String> storage() {
        return new PermanentStorage<>(dir.resolve("db").toFile(), LongConverter.INSTANCE, TEXT);
    }

    private boolean filesContain(String text) throws IOException {
        byte[] needle = text.getBytes(StandardCharsets.US_ASCII);
        try (Stream<Path> files = Files.walk(dir)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                byte[] content = Files.readAllBytes(file);
                for (int i = 0; i + needle.length <= content.length; i++) {
                    if (Arrays.equals(content, i, i + needle.length, needle, 0, needle.length)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }
}
