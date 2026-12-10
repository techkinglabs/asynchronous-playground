package com.techkinglabs.playground.async;

import com.techkinglabs.playground.command.Command;
import com.techkinglabs.playground.config.AppConfig;
import com.techkinglabs.playground.repository.InMemoryModificationRepository;
import com.techkinglabs.playground.repository.InMemorySessionRepository;
import com.techkinglabs.playground.service.SessionService;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Properties;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Router behaviour: sticky assignment, least-loaded pick, and re-login
 * returning to the same queue.
 */
class RouterTest {

    private static AppConfig config(int queues, int capacity) {
        Properties props = new Properties();
        props.setProperty("queue.count", String.valueOf(queues));
        props.setProperty("queue.capacity", String.valueOf(capacity));
        return AppConfig.from(props, new Properties());
    }

    private static AsyncCommandProcessor processor(int queues, int capacity) {
        return new AsyncCommandProcessor(
                new SessionService(),
                new InMemoryModificationRepository(),
                new InMemorySessionRepository(),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                config(queues, capacity));
    }

    @Test
    void assignmentIsStickyAcrossLogoutAndRelogin() throws InterruptedException {
        AsyncCommandProcessor processor = processor(4, 100);
        processor.start();
        processor.submit(new Command.Login("jozef"));
        int firstQueue = processor.assignedQueue("jozef");
        assertTrue(firstQueue >= 0 && firstQueue < 4, "jozef must be assigned");

        processor.submit(new Command.Logout("jozef"));
        processor.submit(new Command.Login("jozef"));
        assertEquals(firstQueue, processor.assignedQueue("jozef"),
                "re-login must return to the same queue, otherwise ordering "
                        + "across sessions is lost");
        processor.submit(new Command.Exit());
        processor.awaitTermination();
    }

    @Test
    void leastLoadedPickSpreadsNewUsersAcrossQueues() throws InterruptedException {
        AsyncCommandProcessor processor = processor(4, 100);
        // Submit BEFORE starting the workers: with no worker draining
        // the queues, queue sizes are fully determined by the router,
        // so the pick sequence is deterministic. (Once workers run,
        // sizes change as they drain, which is intended — the metric
        // is a heuristic, not a fixed round-robin.)
        // Empty queues: the pick is queue.size() + assignedUsers, so the
        // first four users land on queues 0, 1, 2, 3 in order, the next
        // four wrap around to 0, 1, 2, 3.
        for (int i = 0; i < 8; i++) {
            processor.submit(new Command.Login("user" + i));
        }
        for (int i = 0; i < 8; i++) {
            assertEquals(i % 4, processor.assignedQueue("user" + i),
                    "user" + i + " should be on queue " + (i % 4));
        }
        Set<Integer> used = new HashSet<>();
        for (int i = 0; i < 8; i++) {
            used.add(processor.assignedQueue("user" + i));
        }
        assertEquals(4, used.size(), "all four queues must be used");
        processor.start();
        processor.submit(new Command.Exit());
        processor.awaitTermination();
    }

    @Test
    void unknownUserGetsAnAssignmentAndIsEvaluatedByTheWorker() throws InterruptedException {
        SessionService sessions = new SessionService();
        InMemoryModificationRepository modifications = new InMemoryModificationRepository();
        AsyncCommandProcessor p2 = new AsyncCommandProcessor(
                sessions, modifications, new InMemorySessionRepository(),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                config(4, 100));
        p2.start();
        // DATA_MODIFY for a user that never logged in: the router must
        // still assign them (never drop the command); the worker ignores it.
        p2.submit(new Command.DataModify("ghost"));
        assertTrue(p2.assignedQueue("ghost") >= 0, "ghost must be assigned a queue");
        p2.submit(new Command.Exit());
        p2.awaitTermination();
        assertEquals(0, modifications.totalCount(), "ghost modification must be ignored");
        assertEquals(0, sessions.loggedInCount());
    }
}
