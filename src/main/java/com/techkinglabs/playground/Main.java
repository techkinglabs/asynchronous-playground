package com.techkinglabs.playground;

import com.techkinglabs.playground.async.AsyncCommandProcessor;
import com.techkinglabs.playground.command.Command;
import com.techkinglabs.playground.command.CommandParser;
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

/**
 * Entry point. Only wires dependencies and starts the application;
 * it contains no business logic.
 *
 * <p>Usage: {@code java -jar asynchronous-playground-1.0.0.jar [db-base-path]}
 * The optional argument is the H2 database base path without extension
 * (default: {@code ./data/playground}). Commands are read from STDIN,
 * one per line; {@code STATS()} output goes to STDOUT, warnings to STDERR.</p>
 */
public final class Main {

    private Main() {
    }

    public static void main(String[] args) throws IOException, InterruptedException {
        String dbBasePath = args.length > 0 ? args[0] : "./data/playground";

        Database database = new Database(Database.fileUrl(dbBasePath));
        database.initialize();

        ModificationRepository modifications = new JdbcModificationRepository(database);
        SessionRepository sessionStore = new JdbcSessionRepository(database);

        // Restore state from the previous run, if any.
        SessionService sessions = new SessionService(
                sessionStore.loggedInUsers(), modifications.countPerUser());

        AsyncCommandProcessor processor = new AsyncCommandProcessor(
                sessions, modifications, sessionStore, System.out, System.err);
        processor.start();

        // Producer: read STDIN and nothing else. Parsing never throws,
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
        }

        // EOF without EXIT(): shut down gracefully as well.
        if (processor.isRunning()) {
            processor.submit(new Command.Exit());
        }
        processor.awaitTermination();
    }
}
