package com.dskroba.vpn.utils;

import java.util.List;

/**
 * Runs an external command without a shell. A seam over {@link ExecUtils} so tests can check the exact arguments
 * instead of running the command.
 */
public interface CommandRunner {
    /**
     * Runs commands with {@link ExecUtils}.
     */
    CommandRunner EXEC = new CommandRunner() {
        @Override
        public String run(List<String> command) {
            return ExecUtils.exec(command.toArray(String[]::new));
        }

        @Override
        public String runQuietly(List<String> command) {
            return ExecUtils.execQuietly(command.toArray(String[]::new));
        }
    };

    /**
     * Runs {@link ExecUtils#exec(String...)}: arguments and output are logged, so they must not carry secrets.
     *
     * @return the command's output
     * @throws ExecUtils.CommandException when it can't be started, exits with a non-zero code or times out
     */
    String run(List<String> command);

    /**
     * Runs {@link ExecUtils#execQuietly(String...)}: the output is neither logged nor put into the exception, for
     * output that is parsed rather than read by a person. Arguments are logged, so they must not carry secrets.
     *
     * @return the command's output
     * @throws ExecUtils.CommandException when it can't be started, exits with a non-zero code or times out
     */
    String runQuietly(List<String> command);
}
