package com.dskroba.vpn.utils;

import java.util.List;

/**
 * Runs an external command without a shell. A seam over {@link ExecUtils} so tests can check the exact arguments
 * instead of running the command.
 */
@FunctionalInterface
public interface CommandRunner {
    /**
     * Runs {@link ExecUtils#exec(String...)}: arguments and output are logged, so they must not carry secrets.
     */
    CommandRunner EXEC = command -> ExecUtils.exec(command.toArray(String[]::new));

    /**
     * @return the command's output
     * @throws ExecUtils.CommandException when it can't be started, exits with a non-zero code or times out
     */
    String run(List<String> command);
}
