package com.techkinglabs.playground.async;

import com.techkinglabs.playground.command.Command;
import com.techkinglabs.playground.repository.InMemoryModificationRepository;
import com.techkinglabs.playground.repository.InMemorySessionRepository;
import com.techkinglabs.playground.service.SessionService;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** End-to-end test of the async processor with in-memory repositories. */
class AsyncCommandProcessorTest {

    @Test
    void processesCommandsInOrderAndPrintsStats() throws InterruptedException {
        ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
        ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
        SessionService sessions = new SessionService();
        InMemoryModificationRepository modifications = new InMemoryModificationRepository();
        InMemorySessionRepository sessionStore = new InMemorySessionRepository();

        AsyncCommandProcessor processor = new AsyncCommandProcessor(
                sessions, modifications, sessionStore,
                new PrintStream(outBytes, true, StandardCharsets.UTF_8),
                new PrintStream(errBytes, true, StandardCharsets.UTF_8));
        processor.start();
        processor.submit(new Command.Login("jozef"));
        processor.submit(new Command.DataModify("jozef"));
        processor.submit(new Command.DataModify("jozef"));
        processor.submit(new Command.Login("anna"));
        processor.submit(new Command.Stats());
        processor.submit(new Command.Exit());

        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
            processor.awaitTermination();
            return null;
        });

        String out = outBytes.toString(StandardCharsets.UTF_8);
        assertTrue(out.contains("loggedInUsers: 2"), out);
        assertTrue(out.contains("totalModifications: 2"), out);
        assertTrue(out.contains("jozef=2"), out);
        assertEquals(2, modifications.totalCount());
        assertEquals(2, sessionStore.loggedInUsers().size());
    }

    @Test
    void invalidCommandsAndIgnoredCommandsDoNotStopTheApp() throws InterruptedException {
        ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
        ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
        SessionService sessions = new SessionService();

        AsyncCommandProcessor processor = new AsyncCommandProcessor(
                sessions,
                new InMemoryModificationRepository(),
                new InMemorySessionRepository(),
                new PrintStream(outBytes, true, StandardCharsets.UTF_8),
                new PrintStream(errBytes, true, StandardCharsets.UTF_8));
        processor.start();
        processor.submit(new Command.Invalid("GARBAGE", "unrecognised command format"));
        processor.submit(new Command.Login("jozef"));
        processor.submit(new Command.Login("jozef")); // duplicate
        processor.submit(new Command.Logout("ghost")); // not logged in
        processor.submit(new Command.DataModify("ghost")); // ignored
        processor.submit(new Command.DataModify("jozef"));
        processor.submit(new Command.Stats());
        processor.submit(new Command.Exit());

        processor.awaitTermination();

        String out = outBytes.toString(StandardCharsets.UTF_8);
        assertTrue(out.contains("loggedInUsers: 1"), out);
        assertTrue(out.contains("totalModifications: 1"), out);
        String err = errBytes.toString(StandardCharsets.UTF_8);
        assertTrue(err.contains("invalid command"), err);
        assertTrue(err.contains("already logged in"), err);
        assertTrue(err.contains("not logged in"), err);
    }
}
