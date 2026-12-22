package com.dskroba.vpn.utils;

import com.dskroba.vpn.utils.ExecUtils.CommandException;
import com.dskroba.vpn.testing.LogCapture;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExecUtilsTest {
    @Test
    public void returnsOutputWithErrorsMerged() {
        assertEquals("out\nerr\n", ExecUtils.exec("sh", "-c", "echo out; echo err >&2"));
    }

    @Test
    public void passesArgumentsWithoutShell() {
        assertEquals("a && echo b; $HOME\n", ExecUtils.exec("echo", "a && echo b; $HOME"));
    }

    @Test
    public void failsOnNonZeroExitCode() {
        CommandException e = assertThrows(CommandException.class,
                () -> ExecUtils.exec("sh", "-c", "echo broken config; exit 3"));
        assertTrue(e.getMessage().contains("code 3"), e.getMessage());
        assertTrue(e.getMessage().contains("broken config"), e.getMessage());
    }

    @Test
    public void failsWhenCommandIsMissing() {
        assertThrows(CommandException.class, () -> ExecUtils.exec("/nonexistent/command"));
    }

    @Test
    public void closesStandardInput() {
        // a command reading its input would otherwise wait for it until the timeout
        assertEquals("done\n", assertTimeoutPreemptively(Duration.ofSeconds(10),
                () -> ExecUtils.exec(List.of("sh", "-c", "cat; echo done"), Duration.ofSeconds(5))));
    }

    @Test
    public void killsCommandAfterTimeout() {
        CommandException e = assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertThrows(CommandException.class,
                () -> ExecUtils.exec(List.of("sleep", "30"), Duration.ofMillis(200))));
        assertTrue(e.getMessage().contains("timed out"), e.getMessage());
    }

    @Test
    public void killsChildrenAfterTimeout() {
        // the child keeps the output pipe open: without killing it the output would never end
        CommandException e = assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertThrows(CommandException.class,
                () -> ExecUtils.exec(List.of("sh", "-c", "sleep 30; true"), Duration.ofMillis(200))));
        assertTrue(e.getMessage().contains("timed out"), e.getMessage());
    }

    @Test
    public void quietlyRunCommandsKeepTheirOutputOutOfLogsAndErrors() {
        // the output joins two arguments: it is in the output but not in the arguments, which are logged
        String first = "secret-";
        String second = "value-" + System.nanoTime();
        String secret = first + second;
        try (LogCapture logs = new LogCapture()) {
            assertEquals(secret + "\n", ExecUtils.execQuietly("sh", "-c", "echo \"$0$1\"", first, second));

            CommandException e = assertThrows(CommandException.class, () -> ExecUtils.execQuietly(
                    "sh", "-c", "echo \"$0$1\"; echo \"$0$1\" >&2; exit 4", first, second));
            assertTrue(e.getMessage().contains("code 4"), e.getMessage());
            assertFalse(e.getMessage().contains(secret), e.getMessage());

            assertFalse(logs.events().isEmpty(), "the commands are logged");
            assertFalse(logs.text().contains(secret), logs.text());
        }
        try (LogCapture logs = new LogCapture()) {
            ExecUtils.exec("sh", "-c", "echo \"$0$1\"", first, second);
            assertTrue(logs.text().contains(secret), "exec logs the output, so the capture works: " + logs.text());
        }
    }
}
