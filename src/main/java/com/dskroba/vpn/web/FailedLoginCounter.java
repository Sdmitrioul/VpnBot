package com.dskroba.vpn.web;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Failed login counter kept in a file, so restarting the process doesn't give new attempts.
 * Deleting the file resets it.
 */
public final class FailedLoginCounter {
    private static final Logger log = LogManager.getLogger(FailedLoginCounter.class);

    private final Path file;
    private int value;

    /**
     * @param failClosedValue used when the file can't be read or parsed
     */
    public FailedLoginCounter(Path file, int failClosedValue) {
        this.file = file.toAbsolutePath();
        this.value = read(failClosedValue);
    }

    public synchronized int get() {
        return value;
    }

    public synchronized int increment() {
        value++;
        write();
        return value;
    }

    public synchronized int decrement() {
        if (value > 0) {
            value--;
            write();
        }
        return value;
    }

    public Path file() {
        return file;
    }

    private int read(int failClosedValue) {
        try {
            int stored = Integer.parseInt(Files.readString(file, StandardCharsets.UTF_8).strip());
            return Math.max(0, stored);
        } catch (NoSuchFileException e) {
            return 0;
        } catch (IOException | NumberFormatException e) {
            log.error("Unable to read failed login counter {}, treating it as {}", file, failClosedValue, e);
            return failClosedValue;
        }
    }

    /**
     * A failure is logged and the in-memory value is still used, so attempts are counted until the process stops.
     */
    private void write() {
        try {
            Path parent = file.getParent();
            Files.createDirectories(parent);
            Path temp = Files.createTempFile(parent, file.getFileName().toString(), ".tmp");
            Files.writeString(temp, Integer.toString(value), StandardCharsets.UTF_8);
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            log.error("Unable to save failed login counter {} = {}", file, value, e);
        }
    }
}
