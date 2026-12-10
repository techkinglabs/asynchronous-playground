package com.techkinglabs.playground;

import com.techkinglabs.playground.async.AsyncCommandProcessor;
import com.techkinglabs.playground.command.Command;
import com.techkinglabs.playground.command.CommandParser;
import com.techkinglabs.playground.config.AppConfig;
import com.techkinglabs.playground.repository.Database;
import com.techkinglabs.playground.repository.JdbcModificationRepository;
import com.techkinglabs.playground.repository.JdbcSessionRepository;
import com.techkinglabs.playground.repository.ModificationRepository;
import com.techkinglabs.playground.repository.SessionRepository;
import com.techkinglabs.playground.service.SessionService;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Entry point. Only wires dependencies and starts the application;
 * it contains no business logic.
 *
 * <p>Usage: {@code java -jar asynchronous-playground-1.0.0.jar [db-base-path]}
 * The optional argument overrides {@code db.path} from
 * {@code application.properties} (default: {@code ./data/playground}).
 * Commands are read from STDIN, one per line; {@code STATS()} output
 * goes to STDOUT, warnings to STDERR.</p>
 *
 * <p>The STDIN reader thread is the router: it parses each line and
 * hands the command to the processor, which assigns it to a worker
 * queue. A JVM shutdown hook (SIGTERM / Ctrl+C) first signals the
 * reader to drain lines already available in STDIN, then — only if
 * the reader is still blocked — closes STDIN to unblock it, and
 * waits for the reader to finish the same drain-and-stop shutdown
 * as {@code EXIT()}. The hook itself must wait: after a hook
 * returns the JVM halts, so a hook that only enqueued {@code EXIT()}
 * would lose every command still queued behind it, and the H2 file
 * would never be flushed by a clean connection close. Closing STDIN
 * immediately would be just as lossy in the other direction: it
 * discards commands still sitting unread in the pipe.</p>
 */
public final class Main {

    private static final Logger LOG = Logger.getLogger(Main.class.getName());

    private Main() {
    }

    public static void main(String[] args) throws IOException, InterruptedException {
        AppConfig loaded = AppConfig.load();
        if (args.length > 0) {
            loaded = loaded.withDbPath(args[0]);
        }
        final AppConfig config = loaded;
        LOG.info(() -> "starting with " + config.queueCount() + " queues, db=" + config.dbPath());

        final Thread mainThread = Thread.currentThread();
        // Holders so the shutdown hook can be registered before the
        // processor and the database exist (see below); they are
        // filled in as startup proceeds.
        final AtomicReference<AsyncCommandProcessor> processorRef = new AtomicReference<>();
        final AtomicReference<Database> databaseRef = new AtomicReference<>();

        // Shutdown hook: signal the reader, give it a moment to drain
        // lines already available in STDIN, and only then close STDIN
        // to unblock it if it is still waiting for input. Then wait
        // briefly for the reader to finish its own drain-and-stop
        // shutdown (awaitTermination + closeWorkerConnections in the
        // finally block below). If the reader is stuck, fall back to
        // the same drain-and-stop path from the hook itself.
        //
        // The hook is registered BEFORE the database is initialised
        // and the workers are started, on purpose: a hook registered
        // only after startup would not exist at all if SIGTERM /
        // Ctrl+C arrived during database initialisation or state
        // restore, and the JVM would halt with no drain attempt.
        // The holders are therefore read fresh at each step and
        // null-checked — if the processor was never created, no
        // command was ever read, so there is nothing to drain.
        //
        // The second join is deliberately short (500 ms, not the
        // 10 s worker timeout): closing System.in does NOT reliably
        // unblock a thread blocked in readLine() on a pipe on Linux,
        // so waiting the full timeout here would make every SIGTERM
        // take 10 s. A reader that is still alive after that is
        // blocked on an empty pipe with nothing left to drain, so
        // the hook can safely drain the queues itself and let the
        // JVM halt the blocked reader.
        //
        // The hook MUST wait: once a shutdown hook returns, the JVM
        // halts, even if the main thread is still blocked in
        // readLine() and its finally block would never run. Enqueuing
        // EXIT() alone loses every command still queued, and an
        // unclosed H2 connection can lose already-written data that
        // the MVStore has not flushed yet.
        //
        // Logging here uses System.err directly, not java.util.logging:
        // LogManager installs its own shutdown hook that closes the
        // logging handlers, so a Logger call from this hook can be
        // silently lost depending on which hook runs first.
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            AsyncCommandProcessor processor = processorRef.get();
            if (processor != null) {
                processor.prepareShutdown();
            }
            try {
                mainThread.join(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (mainThread.isAlive()) {
                try {
                    System.in.close();
                } catch (IOException ignored) {
                    // The reader is ending anyway; nothing left to report to.
                }
                try {
                    mainThread.join(500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            processor = processorRef.get();
            Database database = databaseRef.get();
            if (mainThread.isAlive() && processor != null) {
                processor.requestShutdown();
                boolean terminated = false;
                try {
                    terminated = processor.awaitTermination();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    System.err.println("WARNING: shutdown hook interrupted while waiting for workers");
                } finally {
                    if (!terminated) {
                        System.err.println("WARNING: not all workers terminated within timeout; "
                                + "closing database connections anyway, in-flight writes may be lost");
                    }
                    if (database != null) {
                        database.closeWorkerConnections();
                    }
                }
            }
            System.err.println("shutdown hook complete");
        }, "shutdown-hook"));

        Database database = new Database(Database.fileUrl(config.dbPath()));
        databaseRef.set(database);
        database.initialize();

        ModificationRepository modifications = new JdbcModificationRepository(database);
        SessionRepository sessionStore = new JdbcSessionRepository(database);

        // Restore state from the previous run, if any.
        SessionService sessions = new SessionService(
                sessionStore.loggedInUsers(), modifications.countPerUser());

        AsyncCommandProcessor processor = new AsyncCommandProcessor(
                sessions, modifications, sessionStore, System.out, System.err, config);
        processorRef.set(processor);
        processor.start();

        // Declared outside the try: the finally block below needs it
        // even if the reader loop or the shutdown throws first.
        boolean terminated = false;
        try {
            // Router: read STDIN and nothing else. Parsing never throws,
            // invalid lines become Invalid commands and are logged by the
            // processor, so a bad line can never stop the application.
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
                String line;
                while (processor.isRunning() && (line = reader.readLine()) != null) {
                    Command command = CommandParser.parse(line);
                    processor.submit(command);
                    if (command instanceof Command.Exit) {
                        break;
                    }
                    if (processor.isShutdownRequested()) {
                        // SIGTERM / Ctrl+C arrived while reading: drain
                        // lines that are already available in STDIN
                        // (sent before the signal), then stop instead
                        // of blocking for input that may never come.
                        // Bounded so a writer that keeps sending after
                        // the signal cannot delay shutdown forever.
                        long deadline = System.nanoTime()
                                + TimeUnit.MILLISECONDS.toNanos(500);
                        while (reader.ready() && System.nanoTime() < deadline) {
                            String drained = reader.readLine();
                            if (drained == null) {
                                break;
                            }
                            processor.submit(CommandParser.parse(drained));
                        }
                        break;
                    }
                }
            } catch (IOException e) {
                // STDIN closed (e.g. by the shutdown hook) or unreadable:
                // shut down gracefully instead of crashing.
                LOG.log(Level.WARNING, "error reading STDIN, shutting down", e);
            }

            // EOF without EXIT(): shut down gracefully as well.
            if (processor.isRunning()) {
                processor.submit(new Command.Exit());
            }
            terminated = processor.awaitTermination();
        } finally {
            if (!terminated) {
                System.err.println("WARNING: not all workers terminated within timeout; "
                        + "closing database connections anyway, in-flight writes may be lost");
            }
            database.closeWorkerConnections();
            LOG.info("shutdown complete");
        }
    }
}
