package com.techkinglabs.playground.async;

import com.techkinglabs.playground.command.Command;
import com.techkinglabs.playground.repository.ModificationRepository;
import com.techkinglabs.playground.repository.SessionRepository;
import com.techkinglabs.playground.service.SessionService;

import java.io.PrintStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Producer-consumer processing of commands.
 *
 * <p>The main thread (the producer) only reads STDIN and offers commands
 * to the queue; it never touches state or the database. One dispatcher
 * thread takes commands from the queue in arrival order, so a
 * {@code LOGIN} can never be overtaken by a {@code DATA_MODIFY} for the
 * same user. Database writes are submitted to a single-threaded writer
 * via {@link CompletableFuture} and do not block the dispatcher —
 * except for {@code STATS()} and {@code EXIT()}, which first wait for
 * all pending writes, so statistics are never stale and {@code EXIT()}
 * never loses a write.</p>
 *
 * <p>Invalid input and ignored commands are reported on {@code STDERR}
 * and never stop the loop. {@code STDOUT} is reserved for statistics.</p>
 */
public final class AsyncCommandProcessor {

    private final BlockingQueue<Command> queue = new LinkedBlockingQueue<>();
    private final SessionService sessions;
    private final ModificationRepository modifications;
    private final SessionRepository sessionStore;
    private final PrintStream out;
    private final PrintStream err;

    /** Single-threaded writer: serialises all database access. */
    private final ExecutorService dbWriter =
            Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "db-writer");
                thread.setDaemon(true);
                return thread;
            });

    /** Futures of writes submitted by the dispatcher; dispatcher-owned. */
    private final List<CompletableFuture<?>> pendingWrites = new ArrayList<>();

    private final Thread dispatcher = new Thread(this::dispatchLoop, "dispatcher");
    private volatile boolean running = true;

    public AsyncCommandProcessor(SessionService sessions,
                                 ModificationRepository modifications,
                                 SessionRepository sessionStore,
                                 PrintStream out,
                                 PrintStream err) {
        this.sessions = sessions;
        this.modifications = modifications;
        this.sessionStore = sessionStore;
        this.out = out;
        this.err = err;
    }

    /** Start the dispatcher thread. */
    public void start() {
        dispatcher.start();
    }

    /** Offer a command to the queue. Never blocks the caller for long. */
    public void submit(Command command) {
        queue.offer(command);
    }

    /** Request shutdown and wait until the dispatcher has finished. */
    public void awaitTermination() throws InterruptedException {
        dispatcher.join();
    }

    /** Whether the processor is still accepting and dispatching commands. */
    public boolean isRunning() {
        return running;
    }

    private void dispatchLoop() {
        try {
            while (running) {
                Command command = queue.take();
                dispatch(command);
                if (command instanceof Command.Exit) {
                    break;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            err.println("WARNING: dispatcher interrupted, shutting down");
        } finally {
            shutdownDbWriter();
        }
    }

    private void dispatch(Command command) {
        switch (command) {
            case Command.Login login -> {
                if (sessions.login(login.userId())) {
                    submitDbWrite(() -> sessionStore.setLoggedIn(login.userId(), true));
                } else {
                    err.println("WARNING: user already logged in: " + login.userId());
                }
            }
            case Command.Logout logout -> {
                if (sessions.logout(logout.userId())) {
                    submitDbWrite(() -> sessionStore.setLoggedIn(logout.userId(), false));
                } else {
                    err.println("WARNING: user not logged in, cannot log out: " + logout.userId());
                }
            }
            case Command.DataModify modify -> {
                if (sessions.recordModification(modify.userId())) {
                    Instant now = Instant.now();
                    submitDbWrite(() -> modifications.recordModification(modify.userId(), now));
                } else {
                    err.println("WARNING: DATA_MODIFY ignored, user not logged in: "
                            + modify.userId());
                }
            }
            case Command.Stats ignored -> {
                awaitPendingWrites();
                out.println(sessions.snapshot().format());
                out.flush();
            }
            case Command.Exit ignored -> {
                awaitPendingWrites();
                running = false;
            }
            case Command.Invalid invalid -> err.println(
                    "WARNING: invalid command ignored: '" + invalid.rawLine()
                            + "' (" + invalid.reason() + ")");
        }
    }

    /** Submit a database write to the single writer thread. */
    private void submitDbWrite(Runnable write) {
        CompletableFuture<?> future = CompletableFuture.runAsync(() -> {
            try {
                write.run();
            } catch (RuntimeException e) {
                // A failed write must not kill the dispatcher or the app.
                err.println("WARNING: database write failed: " + e.getMessage());
            }
        }, dbWriter);
        pendingWrites.add(future);
    }

    /** Wait for all writes submitted so far. Called only by the dispatcher. */
    private void awaitPendingWrites() {
        if (pendingWrites.isEmpty()) {
            return;
        }
        List<CompletableFuture<?>> writes = new ArrayList<>(pendingWrites);
        pendingWrites.clear();
        try {
            CompletableFuture.allOf(writes.toArray(CompletableFuture[]::new)).join();
        } catch (RuntimeException e) {
            err.println("WARNING: waiting for database writes failed: " + e.getMessage());
        }
    }

    private void shutdownDbWriter() {
        dbWriter.shutdown();
        try {
            if (!dbWriter.awaitTermination(10, TimeUnit.SECONDS)) {
                dbWriter.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            dbWriter.shutdownNow();
        }
    }
}
