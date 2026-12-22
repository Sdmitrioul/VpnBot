package com.dskroba.vpn.utils;

import com.dskroba.vpn.exception.CustomException;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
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
     * Runs a command whose output may be logged, e.g. {@code wg-quick up wg0}.
     *
     * @return its standard output and standard error, merged
     */
    public static String exec(String... command) {
        return exec(List.of(command), null, false, DEFAULT_TIMEOUT);
    }

    /**
     * Runs a command that reads or prints secrets, e.g. {@code wg genkey}. Neither its input nor its standard output
     * is logged or put in an exception; its standard error is, when it fails.
     *
     * @param stdin written to the command's standard input, {@code null} for none
     * @return its standard output
     */
    public static String execSecret(String stdin, String... command) {
        return exec(List.of(command), stdin, true, DEFAULT_TIMEOUT);
    }

    static String exec(List<String> command, String stdin, boolean secret, Duration timeout) {
        long id = value.getAndIncrement();
        log.info("Command id-{} to execute {}", id, command);
        Process process;
        try {
            process = new ProcessBuilder(command).redirectErrorStream(!secret).start();
        } catch (IOException e) {
            log.error("Command id-{} failed to start: {}", id, command, e);
            throw new CommandException("Command failed to start: " + command, e);
        }
        try {
            CompletableFuture<String> stdout = readAsync(process.getInputStream());
            CompletableFuture<String> stderr = secret ? readAsync(process.getErrorStream()) : null;
            writeStdin(process, stdin);

            if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
                log.error("Command id-{} timed out after {}: {}", id, timeout, command);
                throw new CommandException("Command timed out after %s: %s".formatted(timeout, command));
            }
            int exitCode = process.exitValue();
            String output = await(stdout);
            String errors = stderr == null ? output : await(stderr);
            if (exitCode != 0) {
                log.error("Command id-{} exited with code {}: {}, output: {}", id, exitCode, command, errors);
                throw new CommandException("Command exited with code %d: %s: %s"
                        .formatted(exitCode, command, errors.strip()));
            }
            if (secret) {
                log.info("Command id-{} succeeded, output hidden", id);
            } else {
                log.info("Command id-{} succeeded, output: {}", id, output);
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

    private static void writeStdin(Process process, String stdin) throws IOException {
        try (OutputStream input = process.getOutputStream()) {
            if (stdin != null) {
                input.write(stdin.getBytes(StandardCharsets.UTF_8));
            }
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
