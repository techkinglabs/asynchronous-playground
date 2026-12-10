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
 * queue. A JVM shutdown hook (SIGTERM / Ctrl+C) closes STDIN, which
 * unblocks the reader, and requests the same drain-and-stop shutdown
 * as {@code EXIT()}.</p>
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

        Database database = new Database(Database.fileUrl(config.dbPath()));
        database.initialize();

        ModificationRepository modifications = new JdbcModificationRepository(database);
        SessionRepository sessionStore = new JdbcSessionRepository(database);

        // Restore state from the previous run, if any.
        SessionService sessions = new SessionService(
                sessionStore.loggedInUsers(), modifications.countPerUser());

        AsyncCommandProcessor processor = new AsyncCommandProcessor(
                sessions, modifications, sessionStore, System.out, System.err, config);
        processor.start();

        // Shutdown hook: unblock the STDIN reader and drain the queues,
        // exactly like EXIT() does. Idempotent with the main flow.
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                System.in.close();
            } catch (IOException ignored) {
                // The reader is ending anyway; nothing left to report to.
            }
            processor.requestShutdown();
        }, "shutdown-hook"));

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
            processor.awaitTermination();
        } finally {
            database.closeWorkerConnections();
            LOG.info("shutdown complete");
        }
    }
}
