package com.techkinglabs.playground.service;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Simulates concurrent user work: many threads modifying data for many
 * users at the same time. Verifies that no modification is lost and
 * that the logged-in count stays correct.
 */
class SessionServiceConcurrencyTest {

    @Test
    void concurrentModificationsAreNotLost() throws InterruptedException {
        int users = 20;
        int modificationsPerUser = 50;
        int threads = 10;

        SessionService service = new SessionService();
        for (int i = 0; i < users; i++) {
            assertTrue(service.login("user" + i));
        }

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        try {
            for (int t = 0; t < threads; t++) {
                pool.submit(() -> {
                    ready.countDown();
                    try {
                        // All threads start at the same moment.
                        start.await();
                        for (int i = 0; i < users; i++) {
                            for (int m = 0; m < modificationsPerUser / threads; m++) {
                                if (!service.recordModification("user" + i)) {
                                    throw new AssertionError(
                                            "modification lost for user" + i);
                                }
                            }
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        done.countDown();
                    }
                });
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            assertTrue(done.await(10, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }

        StatisticsSnapshot stats = service.snapshot();
        assertEquals(users, stats.loggedInUsers());
        assertEquals((long) users * modificationsPerUser, stats.totalModifications());
        for (int i = 0; i < users; i++) {
            assertEquals(modificationsPerUser,
                    stats.modificationsPerUser().get("user" + i));
        }
    }

    @Test
    void concurrentLoginOfSameUserSucceedsOnlyOnce() throws InterruptedException {
        int threads = 32;
        SessionService service = new SessionService();
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        List<Boolean> results = java.util.Collections.synchronizedList(new ArrayList<>());
        try {
            for (int t = 0; t < threads; t++) {
                pool.submit(() -> {
                    try {
                        start.await();
                        results.add(service.login("jozef"));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        done.countDown();
                    }
                });
            }
            start.countDown();
            assertTrue(done.await(5, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, results.stream().filter(Boolean::booleanValue).count());
        assertEquals(1, service.loggedInCount());
    }
}
