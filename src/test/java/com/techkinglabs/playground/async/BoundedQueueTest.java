package com.techkinglabs.playground.async;

import com.techkinglabs.playground.command.Command;
import com.techkinglabs.playground.config.AppConfig;
import com.techkinglabs.playground.repository.InMemorySessionRepository;
import com.techkinglabs.playground.repository.ModificationRepository;
import com.techkinglabs.playground.service.SessionService;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Bounded queues apply backpressure: when a queue is full the router
 * blocks instead of silently dropping a command.
 */
class BoundedQueueTest {

    /** A repository that blocks the worker until released. */
    private static final class BlockingRepository implements ModificationRepository {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicLong count = new AtomicLong();

        @Override
        public void recordModification(String userId, Instant createdAt) {
            entered.countDown();
            try {
                if (!release.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("blocking repo was never released");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while blocked", e);
            }
            count.incrementAndGet();
        }

        @Override
        public long totalCount() {
            return count.get();
        }

        @Override
        public long countForUser(String userId) {
            return count.get();
        }

        @Override
        public Map<String, Long> countPerUser() {
            return Map.of("jozef", count.get());
        }
    }

    @Test
    void submitBlocksWhenQueueIsFullInsteadOfDropping() throws Exception {
        Properties props = new Properties();
        props.setProperty("queue.count", "1");
        props.setProperty("queue.capacity", "2");
        AppConfig config = AppConfig.from(props, new Properties());

        BlockingRepository modifications = new BlockingRepository();
        AsyncCommandProcessor processor = new AsyncCommandProcessor(
                new SessionService(), modifications, new InMemorySessionRepository(),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                config);
        processor.start();

        processor.submit(new Command.Login("jozef"));
        // The first DATA_MODIFY goes to the same queue behind the LOGIN,
        // so ordering is preserved; the worker blocks inside the repo.
        processor.submit(new Command.DataModify("jozef")); // worker takes it, blocks
        assertTrue(modifications.entered.await(5, TimeUnit.SECONDS),
                "worker should have started the first modification");
        processor.submit(new Command.DataModify("jozef")); // queue size 1
        processor.submit(new Command.DataModify("jozef")); // queue size 2 = full

        // The next submit must block: the queue is full and the worker
        // is stuck in the repository.
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> blocked = pool.submit(
                    () -> processor.submit(new Command.DataModify("jozef")));
            assertThrows(TimeoutException.class,
                    () -> blocked.get(300, TimeUnit.MILLISECONDS),
                    "submit must block while the queue is full");
            modifications.release.countDown();
            blocked.get(5, TimeUnit.SECONDS); // now it must complete
        } finally {
            pool.shutdownNow();
        }

        processor.submit(new Command.Exit());
        processor.awaitTermination();
        assertEquals(4, modifications.totalCount(), "no command may be lost");
    }
}
