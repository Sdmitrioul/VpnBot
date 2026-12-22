package com.dskroba.vpn.utils;

import com.dskroba.vpn.utils.ExecUtils.CommandException;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
}
