package com.dskroba.vpn.utils;

import com.dskroba.vpn.utils.ExecUtils.CommandException;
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
    public void secretPassesStdinAndReturnsOnlyStdout() {
        assertEquals("key\n", ExecUtils.execSecret("key\n", "sh", "-c", "cat; echo warning >&2"));
    }

    @Test
    public void secretFailureCarriesStderrButNotStdout() {
        CommandException e = assertThrows(CommandException.class,
                () -> ExecUtils.execSecret("secret-key", "sh", "-c", "cat; echo bad input >&2; exit 1"));
        assertTrue(e.getMessage().contains("bad input"), e.getMessage());
        assertFalse(e.getMessage().contains("secret-key"), e.getMessage());
    }

    @Test
    public void killsCommandAfterTimeout() {
        CommandException e = assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertThrows(CommandException.class,
                () -> ExecUtils.exec(List.of("sleep", "30"), null, false, Duration.ofMillis(200))));
        assertTrue(e.getMessage().contains("timed out"), e.getMessage());
    }

    @Test
    public void killsChildrenAfterTimeout() {
        // the child keeps the output pipe open: without killing it the output would never end
        CommandException e = assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertThrows(CommandException.class,
                () -> ExecUtils.exec(List.of("sh", "-c", "sleep 30; true"), null, false, Duration.ofMillis(200))));
        assertTrue(e.getMessage().contains("timed out"), e.getMessage());
    }
}
