package com.techkinglabs.playground.async;

import com.techkinglabs.playground.command.Command;
import com.techkinglabs.playground.config.AppConfig;
import com.techkinglabs.playground.repository.InMemoryModificationRepository;
import com.techkinglabs.playground.repository.InMemorySessionRepository;
import com.techkinglabs.playground.repository.ModificationRepository;
import com.techkinglabs.playground.repository.SessionRepository;
import com.techkinglabs.playground.service.SessionService;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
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

    /** A session repository whose every write fails, simulating a dead database. */
    private static final class FailingSessionRepository implements SessionRepository {
        @Override
        public void setLoggedIn(String userId, boolean loggedIn) {
            throw new RuntimeException("simulated database failure");
        }

        @Override
        public Set<String> loggedInUsers() {
            return Set.of();
        }
    }

    /** A modification repository whose every write fails. */
    private static final class FailingModificationRepository implements ModificationRepository {
        @Override
        public void recordModification(String userId, Instant createdAt) {
            throw new RuntimeException("simulated database failure");
        }

        @Override
        public long totalCount() {
            return 0;
        }

        @Override
        public long countForUser(String userId) {
            return 0;
        }

        @Override
        public Map<String, Long> countPerUser() {
            return Map.of();
        }
    }

    private AsyncCommandProcessor processorWith(SessionService sessions,
                                                ModificationRepository modifications,
                                                SessionRepository sessionStore,
                                                ByteArrayOutputStream outBytes,
                                                ByteArrayOutputStream errBytes) {
        AsyncCommandProcessor processor = new AsyncCommandProcessor(
                sessions, modifications, sessionStore,
                new PrintStream(outBytes, true, StandardCharsets.UTF_8),
                new PrintStream(errBytes, true, StandardCharsets.UTF_8));
        processor.start();
        return processor;
    }

    @Test
    void failedLoginWriteDoesNotLogUserIn() throws InterruptedException {
        ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
        ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
        SessionService sessions = new SessionService();
        AsyncCommandProcessor processor = processorWith(sessions,
                new InMemoryModificationRepository(), new FailingSessionRepository(),
                outBytes, errBytes);

        processor.submit(new Command.Login("jozef"));
        // The app must keep running after the failed write: the
        // following modify is ignored (the user never logged in)
        // and STATS still prints.
        processor.submit(new Command.DataModify("jozef"));
        processor.submit(new Command.Stats());
        processor.submit(new Command.Exit());
        processor.awaitTermination();

        assertFalse(sessions.isLoggedIn("jozef"),
                "a login whose database write failed must not appear in memory");
        String out = outBytes.toString(StandardCharsets.UTF_8);
        assertTrue(out.contains("loggedInUsers: 0"), out);
        assertTrue(out.contains("totalModifications: 0"), out);
        assertTrue(errBytes.toString(StandardCharsets.UTF_8).contains("database write failed"));
    }

    @Test
    void failedLogoutWriteKeepsUserLoggedIn() throws InterruptedException {
        ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
        ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
        SessionService sessions = new SessionService(List.of("jozef"), Map.of());
        AsyncCommandProcessor processor = processorWith(sessions,
                new InMemoryModificationRepository(), new FailingSessionRepository(),
                outBytes, errBytes);

        processor.submit(new Command.Logout("jozef"));
        processor.submit(new Command.Stats());
        processor.submit(new Command.Exit());
        processor.awaitTermination();

        assertTrue(sessions.isLoggedIn("jozef"),
                "a logout whose database write failed must not remove the user from memory");
        String out = outBytes.toString(StandardCharsets.UTF_8);
        assertTrue(out.contains("loggedInUsers: 1"), out);
        assertTrue(errBytes.toString(StandardCharsets.UTF_8).contains("database write failed"));
    }

    @Test
    void failedModificationWriteIsNotCounted() throws InterruptedException {
        ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
        ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
        SessionService sessions = new SessionService(List.of("jozef"), Map.of());
        AsyncCommandProcessor processor = processorWith(sessions,
                new FailingModificationRepository(), new InMemorySessionRepository(),
                outBytes, errBytes);

        processor.submit(new Command.DataModify("jozef"));
        processor.submit(new Command.Stats());
        processor.submit(new Command.Exit());
        processor.awaitTermination();

        assertEquals(0, sessions.snapshot().totalModifications(),
                "a modification whose database write failed must not be counted in memory");
        assertTrue(sessions.isLoggedIn("jozef"), "the user must stay logged in");
        String out = outBytes.toString(StandardCharsets.UTF_8);
        assertTrue(out.contains("totalModifications: 0"), out);
        assertTrue(errBytes.toString(StandardCharsets.UTF_8).contains("database write failed"));
    }

    /** A repository that blocks every worker in recordModification until released or interrupted. */
    private static final class StuckRepository implements ModificationRepository {
        final CountDownLatch entered;
        final CountDownLatch release = new CountDownLatch(1);

        StuckRepository(int workers) {
            entered = new CountDownLatch(workers);
        }

        @Override
        public void recordModification(String userId, Instant createdAt) {
            entered.countDown();
            try {
                // Blocked until the test releases it — or until the
                // interrupt from awaitTermination() arrives.
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                // Return normally: the worker then takes EXIT (or is
                // interrupted out of take()) and dies cleanly.
            }
        }

        @Override
        public long totalCount() {
            return 0;
        }

        @Override
        public long countForUser(String userId) {
            return 0;
        }

        @Override
        public Map<String, Long> countPerUser() {
            return Map.of();
        }
    }

    /** A repository that blocks until released, ignoring interrupts: its worker never stops on its own. */
    private static final class UnstoppableRepository implements ModificationRepository {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        @Override
        public void recordModification(String userId, Instant createdAt) {
            entered.countDown();
            while (release.getCount() > 0) {
                try {
                    release.await();
                } catch (InterruptedException ignored) {
                    // Deliberately ignored: interrupts must not stop
                    // this worker — only release() may.
                }
            }
        }

        @Override
        public long totalCount() {
            return 0;
        }

        @Override
        public long countForUser(String userId) {
            return 0;
        }

        @Override
        public Map<String, Long> countPerUser() {
            return Map.of();
        }
    }

    @Test
    void awaitTerminationSharesOneTimeoutAcrossWorkers() throws Exception {
        Properties props = new Properties();
        props.setProperty("queue.count", "8");
        props.setProperty("queue.capacity", "100");
        props.setProperty("shutdown.timeout.seconds", "1");
        AppConfig config = AppConfig.from(props, new Properties());

        StuckRepository modifications = new StuckRepository(8);
        AsyncCommandProcessor processor = new AsyncCommandProcessor(
                new SessionService(), modifications, new InMemorySessionRepository(),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                config);
        processor.start();
        // One user per queue (least-loaded spreads them), so all
        // 8 workers get stuck in the repository.
        for (int i = 1; i <= 8; i++) {
            processor.submit(new Command.Login("user" + i));
            processor.submit(new Command.DataModify("user" + i));
        }
        assertTrue(modifications.entered.await(5, TimeUnit.SECONDS),
                "all 8 workers should be stuck in the repository");
        processor.requestShutdown();
        // Joining each worker for the full timeout in turn would
        // take 8 x 1 s to drain plus 8 x 1 s after the interrupt;
        // the shared deadline must finish in about 2 s.
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            processor.awaitTermination();
            return null;
        });
    }

    private AsyncCommandProcessor processorWithConfig(SessionService sessions,
                                                      ModificationRepository modifications,
                                                      SessionRepository sessionStore,
                                                      ByteArrayOutputStream outBytes,
                                                      ByteArrayOutputStream errBytes,
                                                      Properties props) {
        AppConfig config = AppConfig.from(props, new Properties());
        AsyncCommandProcessor processor = new AsyncCommandProcessor(
                sessions, modifications, sessionStore,
                new PrintStream(outBytes, true, StandardCharsets.UTF_8),
                new PrintStream(errBytes, true, StandardCharsets.UTF_8),
                config);
        processor.start();
        return processor;
    }

    @Test
    void statsBarrierTimeoutDoesNotPrintPartialStatistics() throws Exception {
        Properties props = new Properties();
        props.setProperty("queue.count", "1");
        props.setProperty("queue.capacity", "100");
        props.setProperty("shutdown.timeout.seconds", "1");
        ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
        ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
        StuckRepository modifications = new StuckRepository(1);
        AsyncCommandProcessor processor = processorWithConfig(new SessionService(),
                modifications, new InMemorySessionRepository(), outBytes, errBytes, props);

        processor.submit(new Command.Login("jozef"));
        processor.submit(new Command.DataModify("jozef")); // worker gets stuck here
        assertTrue(modifications.entered.await(5, TimeUnit.SECONDS),
                "worker should be stuck in the repository");
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            processor.submit(new Command.Stats());
            return null;
        });

        assertFalse(outBytes.toString(StandardCharsets.UTF_8).contains("STATS:"),
                "a timed-out barrier must not print partial statistics as valid STATS");
        assertTrue(errBytes.toString(StandardCharsets.UTF_8).contains("statistics not printed"));

        processor.submit(new Command.Exit());
        assertTrue(processor.awaitTermination(), "workers should stop after the interrupt");
    }

    @Test
    void statsBarrierDoesNotBlockForeverOnFullQueue() throws Exception {
        Properties props = new Properties();
        props.setProperty("queue.count", "1");
        props.setProperty("queue.capacity", "2");
        props.setProperty("shutdown.timeout.seconds", "1");
        ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
        ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
        StuckRepository modifications = new StuckRepository(1);
        AsyncCommandProcessor processor = processorWithConfig(new SessionService(),
                modifications, new InMemorySessionRepository(), outBytes, errBytes, props);

        processor.submit(new Command.Login("jozef"));
        processor.submit(new Command.DataModify("jozef")); // worker gets stuck here
        assertTrue(modifications.entered.await(5, TimeUnit.SECONDS),
                "worker should be stuck in the repository");
        processor.submit(new Command.DataModify("jozef")); // queue size 1
        processor.submit(new Command.DataModify("jozef")); // queue size 2 = full
        // A blocking put() of the barrier marker would hang here
        // forever; the time-limited offer must give up after 1 s.
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            processor.submit(new Command.Stats());
            return null;
        });

        assertFalse(outBytes.toString(StandardCharsets.UTF_8).contains("STATS:"),
                "a barrier that could not be enqueued must not print partial statistics");
        assertTrue(errBytes.toString(StandardCharsets.UTF_8).contains("statistics not printed"));

        modifications.release.countDown(); // let the worker drain the queue
        processor.submit(new Command.Exit());
        assertTrue(processor.awaitTermination(), "workers should stop once released");
    }

    @Test
    void awaitTerminationReturnsFalseWhenWorkerNeverStops() throws Exception {
        Properties props = new Properties();
        props.setProperty("queue.count", "1");
        props.setProperty("queue.capacity", "100");
        props.setProperty("shutdown.timeout.seconds", "1");
        ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
        ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
        UnstoppableRepository modifications = new UnstoppableRepository();
        AsyncCommandProcessor processor = processorWithConfig(new SessionService(),
                modifications, new InMemorySessionRepository(), outBytes, errBytes, props);

        processor.submit(new Command.Login("jozef"));
        processor.submit(new Command.DataModify("jozef")); // worker never comes back
        assertTrue(modifications.entered.await(5, TimeUnit.SECONDS),
                "worker should be stuck in the repository");
        // The worker ignores interrupts, so both phases time out
        // (about 2 s) and awaitTermination must say so.
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            assertFalse(processor.awaitTermination());
            return null;
        });
        // Clean up: release the worker and let it die on EXIT, so
        // the test leaves no thread behind. The boolean above
        // already proved the worker would not stop on its own.
        modifications.release.countDown();
        processor.submit(new Command.Exit());
        assertTrue(processor.awaitTermination());
    }

    @Test
    void awaitTerminationReturnsTrueWhenWorkersStop() throws InterruptedException {
        AsyncCommandProcessor processor = processorWith(new SessionService(),
                new InMemoryModificationRepository(), new InMemorySessionRepository(),
                new ByteArrayOutputStream(), new ByteArrayOutputStream());
        processor.submit(new Command.Exit());
        assertTrue(processor.awaitTermination());
    }

    @Test
    void requestShutdownSucceedsWhileProducerBlockedInPut() throws Exception {
        Properties props = new Properties();
        props.setProperty("queue.count", "1");
        props.setProperty("queue.capacity", "2");
        props.setProperty("shutdown.timeout.seconds", "1");
        ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
        ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
        StuckRepository modifications = new StuckRepository(1);
        AsyncCommandProcessor processor = processorWithConfig(new SessionService(),
                modifications, new InMemorySessionRepository(), outBytes, errBytes, props);

        processor.submit(new Command.Login("jozef"));
        processor.submit(new Command.DataModify("jozef")); // worker gets stuck here
        assertTrue(modifications.entered.await(5, TimeUnit.SECONDS),
                "worker should be stuck in the repository");
        processor.submit(new Command.DataModify("jozef")); // queue size 1
        processor.submit(new Command.DataModify("jozef")); // queue size 2 = full

        // A producer blocked in put() on the full queue, holding no
        // lock any more, must not block shutdown: requestShutdown()
        // (what the shutdown hook calls) has to return even while
        // the producer is stuck. With submit() synchronised, the
        // hook would wait for the producer's monitor forever.
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> blocked = pool.submit(
                    () -> processor.submit(new Command.DataModify("jozef")));
            assertThrows(TimeoutException.class,
                    () -> blocked.get(300, TimeUnit.MILLISECONDS),
                    "submit must block while the queue is full");
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                processor.requestShutdown();
                return null;
            });
            modifications.release.countDown(); // let the worker drain the queue
            blocked.get(5, TimeUnit.SECONDS); // producer unblocks once a slot frees
            assertTrue(processor.awaitTermination(), "workers should stop after the interrupt");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void forcedShutdownReportsStrandedCommands() throws Exception {
        Properties props = new Properties();
        props.setProperty("queue.count", "1");
        props.setProperty("queue.capacity", "2");
        props.setProperty("shutdown.timeout.seconds", "1");
        ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
        ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
        StuckRepository modifications = new StuckRepository(1);
        AsyncCommandProcessor processor = processorWithConfig(new SessionService(),
                modifications, new InMemorySessionRepository(), outBytes, errBytes, props);

        processor.submit(new Command.Login("jozef"));
        processor.submit(new Command.DataModify("jozef")); // worker gets stuck here
        assertTrue(modifications.entered.await(5, TimeUnit.SECONDS),
                "worker should be stuck in the repository");
        processor.submit(new Command.DataModify("jozef")); // queue size 1
        processor.submit(new Command.DataModify("jozef")); // queue size 2 = full

        // EXIT cannot be placed: the queue is full and the worker
        // is stuck, so the offer times out and the worker is
        // interrupted by awaitTermination(). The interrupt releases
        // the stuck repository (it returns and re-sets the flag),
        // take() then throws, and the worker must report the two
        // commands still queued instead of dying silently. No
        // release() call: the interrupt is the release.
        processor.submit(new Command.Exit());
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            assertTrue(processor.awaitTermination());
            return null;
        });
        assertTrue(errBytes.toString().contains("2 command(s) stranded after interrupt"),
                "forced shutdown must report the stranded commands, got: " + errBytes);
    }

    @Test
    void drainStrandedReturnsQueuedCommands() {
        BlockingQueue<Command> queue = new LinkedBlockingQueue<>();
        queue.add(new Command.DataModify("jozef"));
        queue.add(new Command.Login("anna"));
        assertEquals(List.of(new Command.DataModify("jozef"), new Command.Login("anna")),
                AsyncCommandProcessor.drainStranded(queue));
        assertTrue(queue.isEmpty());
        assertTrue(AsyncCommandProcessor.drainStranded(queue).isEmpty());
    }

    @Test
    void cleanShutdownReportsNoStrandedCommands() throws InterruptedException {
        ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
        AsyncCommandProcessor processor = processorWith(new SessionService(),
                new InMemoryModificationRepository(), new InMemorySessionRepository(),
                new ByteArrayOutputStream(), errBytes);
        processor.submit(new Command.Login("jozef"));
        processor.submit(new Command.DataModify("jozef"));
        processor.submit(new Command.Exit());
        assertTrue(processor.awaitTermination());
        assertFalse(errBytes.toString().contains("stranded behind EXIT"),
                "a clean shutdown must not report stranded commands");
    }
}
