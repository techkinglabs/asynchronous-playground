package com.techkinglabs.playground.service;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The atomicity fix: a modification is counted if and only if the
 * login check that precedes it saw the user logged in, even when
 * login/logout and modifications for the <em>same</em> user race each
 * other from many threads. A check-then-increment without a lock would
 * count modifications that raced a LOGOUT.
 */
class SessionServiceAtomicityTest {

    @Test
    void modificationsAreCountedExactlyWhenAccepted() throws InterruptedException {
        SessionService service = new SessionService();
        int threads = 8;
        int iterationsPerThread = 1000;
        AtomicLong accepted = new AtomicLong();

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        try {
            for (int t = 0; t < threads; t++) {
                final int threadIndex = t;
                pool.submit(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < iterationsPerThread; i++) {
                            // Threads take turns churning the same user.
                            switch ((i + threadIndex) % 3) {
                                case 0 -> service.login("victim");
                                case 1 -> service.logout("victim");
                                case 2 -> {
                                    if (service.recordModification("victim")) {
                                        accepted.incrementAndGet();
                                    }
                                }
                                default -> throw new IllegalStateException();
                            }
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        done.countDown();
                    }
                });
            }
            start.countDown();
            assertTrue(done.await(15, TimeUnit.SECONDS), "threads did not finish");
        } finally {
            pool.shutdownNow();
        }

        // Every accepted modification incremented the counter exactly
        // once, and no rejected one did.
        assertEquals(accepted.get(), service.snapshot().totalModifications(),
                "counter must equal the number of accepted modifications");
    }

    @Test
    void logoutBetweenCheckAndIncrementCannotCreateAPhantomModification()
            throws InterruptedException {
        SessionService service = new SessionService();
        assertTrue(service.login("jozef"));

        // One thread records modifications in a tight loop while another
        // logs the user out and back in again. The invariant is the
        // same: counted == accepted, at every moment.
        AtomicLong accepted = new AtomicLong();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch done = new CountDownLatch(2);
        try {
            pool.submit(() -> {
                try {
                    for (int i = 0; i < 5000; i++) {
                        if (service.recordModification("jozef")) {
                            accepted.incrementAndGet();
                        }
                    }
                } finally {
                    done.countDown();
                }
            });
            pool.submit(() -> {
                try {
                    for (int i = 0; i < 1000; i++) {
                        service.logout("jozef");
                        service.login("jozef");
                    }
                } finally {
                    done.countDown();
                }
            });
            assertTrue(done.await(15, TimeUnit.SECONDS), "threads did not finish");
        } finally {
            pool.shutdownNow();
        }
        assertEquals(accepted.get(), service.snapshot().totalModifications());
    }
}
