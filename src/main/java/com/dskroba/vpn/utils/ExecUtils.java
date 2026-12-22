package com.dskroba.vpn.utils;

import com.dskroba.vpn.exception.CustomException;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Runs external commands without a shell: arguments are passed as they are, never parsed.
 * A command fails with {@link CommandException} when it exits with a non-zero code or runs longer than its timeout.
 */
public final class ExecUtils {
    private static final Logger log = LogManager.getLogger(ExecUtils.class);
    private static final AtomicLong value = new AtomicLong(0);

    static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(30);
    /**
     * How long to wait for the output after the process has exited: a child it started may still hold the pipe.
     */
    private static final Duration OUTPUT_DRAIN_TIMEOUT = Duration.ofSeconds(5);

    /**
     * Runs a command, e.g. {@code wg set wg0 peer <public key> remove}. Its arguments and output are logged,
     * so they must not carry secrets.
     *
     * @return its standard output and standard error, merged
     */
    public static String exec(String... command) {
        return exec(List.of(command), DEFAULT_TIMEOUT);
    }

    /**
     * Runs a command whose output is never logged nor put into an exception message, e.g. a {@code wg show} whose
     * output is parsed: only its arguments (logged at debug level) and its exit code are. Its arguments must not carry
     * secrets.
     *
     * @return its standard output and standard error, merged
     */
    public static String execQuietly(String... command) {
        return exec(List.of(command), DEFAULT_TIMEOUT, false);
    }

    static String exec(List<String> command, Duration timeout) {
        return exec(command, timeout, true);
    }

    static String exec(List<String> command, Duration timeout, boolean logOutput) {
        long id = value.getAndIncrement();
        if (logOutput) {
            log.info("Command id-{} to execute {}", id, command);
        } else {
            log.debug("Command id-{} to execute {}", id, command);
        }
        Process process;
        try {
            process = new ProcessBuilder(command).redirectErrorStream(true).start();
        } catch (IOException e) {
            log.error("Command id-{} failed to start: {}", id, command, e);
            throw new CommandException("Command failed to start: " + command, e);
        }
        try {
            CompletableFuture<String> stdout = readAsync(process.getInputStream());
            // nothing is written to it: closing it lets a command that reads its input go on
            process.getOutputStream().close();

            if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
                log.error("Command id-{} timed out after {}: {}", id, timeout, command);
                throw new CommandException("Command timed out after %s: %s".formatted(timeout, command));
            }
            int exitCode = process.exitValue();
            String output = await(stdout);
            if (exitCode != 0) {
                if (!logOutput) {
                    log.warn("Command id-{} exited with code {}: {} (output not logged)", id, exitCode, command);
                    throw new CommandException("Command exited with code %d: %s".formatted(exitCode, command));
                }
                log.error("Command id-{} exited with code {}: {}, output: {}", id, exitCode, command, output);
                throw new CommandException("Command exited with code %d: %s: %s"
                        .formatted(exitCode, command, output.strip()));
            }
            if (logOutput) {
                log.info("Command id-{} succeeded, output: {}", id, output);
            } else {
                log.debug("Command id-{} succeeded", id);
            }
            return output;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            throw new CommandException("Interrupted while running: " + command, e);
        } catch (IOException e) {
            process.destroyForcibly();
            log.error("Command id-{} I/O failed: {}", id, command, e);
            throw new CommandException("Command I/O failed: " + command, e);
        }
    }

    private static CompletableFuture<String> readAsync(InputStream stream) {
        return CompletableFuture.supplyAsync(() -> {
            try (stream) {
                return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }, Thread.ofVirtual()::start);
    }

    private static String await(CompletableFuture<String> output) throws InterruptedException, IOException {
        try {
            return output.get(OUTPUT_DRAIN_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (ExecutionException e) {
            throw new IOException("Unable to read command output", e.getCause());
        } catch (TimeoutException e) {
            throw new IOException("Command output is still open after the command exited");
        }
    }

    public static final class CommandException extends CustomException {
        public CommandException(String message) {
            super(message);
        }

        public CommandException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private ExecUtils() {
    }
}
