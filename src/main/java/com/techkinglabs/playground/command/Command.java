package com.techkinglabs.playground.command;

import java.util.concurrent.CountDownLatch;

/**
 * A single instruction read from STDIN.
 *
 * <p>Sealed so the compiler can check that every place handling commands
 * covers all cases, and records so commands are immutable value objects
 * that can safely be passed between threads through the queue.</p>
 */
public sealed interface Command
        permits Command.Login, Command.Logout, Command.DataModify,
                Command.Stats, Command.Exit, Command.Invalid, Command.Barrier {

    /** Log a user in. */
    record Login(String userId) implements Command {}

    /** Log a user out. */
    record Logout(String userId) implements Command {}

    /** Record one data modification for a logged-in user. */
    record DataModify(String userId) implements Command {}

    /** Print application statistics. */
    record Stats() implements Command {}

    /** Terminate the application gracefully. */
    record Exit() implements Command {}

    /**
     * A line that could not be parsed. Carried as a command instead of
     * throwing, so that invalid input can never stop or block the app:
     * the processor simply logs it and moves on.
     */
    record Invalid(String rawLine, String reason) implements Command {}

    /**
     * Internal barrier marker, never produced by the parser. The router
     * sends one to every worker queue for {@code STATS()}: a worker
     * counts the latch down only after it has processed every command
     * ahead of the marker in its own queue, so the router can wait until
     * all queues are drained before taking the snapshot.
     */
    record Barrier(CountDownLatch done) implements Command {}
}
