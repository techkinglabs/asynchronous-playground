package com.techkinglabs.playground.command;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure parser: {@code String -> Command}.
 *
 * <p>Has no I/O and no mutable state, so it is trivially thread-safe and
 * easy to unit test. It never throws for user input; anything it cannot
 * understand becomes an {@link Command.Invalid}.</p>
 *
 * <p>Accepted forms (command names are case-sensitive, upper-case only):</p>
 * <pre>
 *   LOGIN(user_id)  LOGOUT(user_id)  DATA_MODIFY(user_id)
 *   STATS()         EXIT()
 * </pre>
 * <p>{@code user_id} is any non-empty string without spaces or parentheses
 * and is case-sensitive: {@code Jozef} and {@code jozef} are different users.</p>
 */
public final class CommandParser {

    private static final Pattern WITH_USER = Pattern.compile(
            "^(LOGIN|LOGOUT|DATA_MODIFY)\\(\\s*([^\\s()]+)\\s*\\)$");
    private static final Pattern NO_ARG = Pattern.compile(
            "^(STATS|EXIT)\\(\\s*\\)$");

    private CommandParser() {
        // Utility class: only static parsing.
    }

    /** Parse one input line. Never returns {@code null} and never throws. */
    public static Command parse(String line) {
        if (line == null) {
            return new Command.Invalid("", "null line");
        }
        String trimmed = line.trim();
        if (trimmed.isEmpty()) {
            return new Command.Invalid(line, "empty line");
        }

        Matcher withUser = WITH_USER.matcher(trimmed);
        if (withUser.matches()) {
            String userId = withUser.group(2);
            return switch (withUser.group(1)) {
                case "LOGIN" -> new Command.Login(userId);
                case "LOGOUT" -> new Command.Logout(userId);
                case "DATA_MODIFY" -> new Command.DataModify(userId);
                default -> new Command.Invalid(line, "unknown command");
            };
        }

        Matcher noArg = NO_ARG.matcher(trimmed);
        if (noArg.matches()) {
            return switch (noArg.group(1)) {
                case "STATS" -> new Command.Stats();
                case "EXIT" -> new Command.Exit();
                default -> new Command.Invalid(line, "unknown command");
            };
        }

        return new Command.Invalid(line, "unrecognised command format");
    }
}
