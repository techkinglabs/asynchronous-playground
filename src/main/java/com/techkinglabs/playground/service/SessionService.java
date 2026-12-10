package com.techkinglabs.playground.service;

import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Thread-safe domain logic: who is logged in and how many modifications
 * each user has made.
 *
 * <p>State is kept in a {@link ConcurrentHashMap} of {@link AtomicLong}
 * counters. Correctness rule: every operation that touches one user
 * (login, logout, record a modification) is atomic <em>for that
 * user</em>. The check "is the user logged in?" and the increment that
 * follows it are performed under the same per-user striped lock, so a
 * modification can never be recorded in the gap between a
 * {@code LOGOUT} and the increment — the TOCTOU race a plain
 * {@code contains()} followed by {@code incrementAndGet()} would have.
 * Different users hash to different stripes and proceed concurrently;
 * only users colliding on the same stripe (64 stripes) ever wait on
 * each other, and a lock is never held while calling any other code,
 * so no deadlock is possible.</p>
 *
 * <p>{@link #snapshot()} reads each counter atomically. It is a
 * per-user consistent view; a globally consistent snapshot is provided
 * by the caller, which takes it only after the global queue barrier
 * (all workers drained) has run — in production that is exactly what
 * {@code STATS()} does, so the printed statistics never mix states
 * from different moments.</p>
 *
 * <p>The class has no I/O and no database dependency, which keeps it
 * unit-testable in isolation. Persistence is the caller's
 * responsibility: the async processor updates this service only
 * after the database write succeeded.</p>
 */
public final class SessionService {

    /** Striped per-user locks; one lock is never held while taking another. */
    private static final int STRIPES = 64;
    private final Object[] locks = new Object[STRIPES];

    /** Currently logged-in users. Backed by a concurrent set. */
    private final ConcurrentHashMap.KeySetView<String, Boolean> loggedIn =
            ConcurrentHashMap.newKeySet();

    /** Total modifications per user, including users logged out since. */
    private final ConcurrentHashMap<String, AtomicLong> modifications =
            new ConcurrentHashMap<>();

    /** Create an empty service. */
    public SessionService() {
        for (int i = 0; i < STRIPES; i++) {
            locks[i] = new Object();
        }
    }

    /**
     * Restore state previously loaded from the database, e.g. on startup.
     * Both arguments may be empty; they are copied, never retained.
     */
    public SessionService(Iterable<String> loggedInUsers,
                          Map<String, Long> modificationsPerUser) {
        this();
        loggedInUsers.forEach(loggedIn::add);
        modificationsPerUser.forEach(
                (user, count) -> modifications.put(user, new AtomicLong(count)));
    }

    private Object lockFor(String userId) {
        return locks[Math.floorMod(userId.hashCode(), STRIPES)];
    }

    /**
     * Log a user in.
     *
     * @return {@code true} if the user was newly logged in,
     *         {@code false} if the user was already logged in
     */
    public boolean login(String userId) {
        synchronized (lockFor(userId)) {
            return loggedIn.add(userId);
        }
    }

    /**
     * Log a user out.
     *
     * @return {@code true} if the user was logged in and is now logged out,
     *         {@code false} if the user was not logged in
     */
    public boolean logout(String userId) {
        synchronized (lockFor(userId)) {
            return loggedIn.remove(userId);
        }
    }

    /** Whether the user is currently logged in. */
    public boolean isLoggedIn(String userId) {
        return loggedIn.contains(userId);
    }

    /**
     * Record one data modification for a user.
     *
     * <p>The login check and the increment happen atomically under the
     * user's stripe lock: a concurrent {@code LOGOUT} for the same user
     * either happens entirely before this call (then it returns
     * {@code false}) or entirely after it (then the modification
     * counts).</p>
     *
     * @return {@code true} if the modification was recorded,
     *         {@code false} if the user is not logged in and the
     *         command must be ignored
     */
    public boolean recordModification(String userId) {
        synchronized (lockFor(userId)) {
            if (!loggedIn.contains(userId)) {
                return false;
            }
            modifications.computeIfAbsent(userId, ignored -> new AtomicLong())
                    .incrementAndGet();
            return true;
        }
    }

    /** Number of currently logged-in users. */
    public int loggedInCount() {
        return loggedIn.size();
    }

    /** Take an immutable snapshot of the current statistics. */
    public StatisticsSnapshot snapshot() {
        TreeMap<String, Long> perUser = new TreeMap<>();
        long total = 0;
        for (Map.Entry<String, AtomicLong> entry : modifications.entrySet()) {
            long count = entry.getValue().get();
            perUser.put(entry.getKey(), count);
            total += count;
        }
        // Every currently logged-in user appears, even with 0
        // modifications: README promises "anna=0, jozef=2" for a
        // logged-in anna who has not modified anything yet. Users
        // who logged out with 0 modifications do not appear — they
        // are neither logged in nor part of the modification history.
        // Users who logged out after modifying stay in the map above.
        for (String userId : loggedIn) {
            perUser.putIfAbsent(userId, 0L);
        }
        // Sorted AND unmodifiable: Map.copyOf() has unspecified (and
        // in practice salted, run-dependent) iteration order, which
        // would make STATS output non-deterministic. A TreeMap copy
        // keeps the documented sorted order.
        return new StatisticsSnapshot(loggedIn.size(), total,
                java.util.Collections.unmodifiableSortedMap(perUser));
    }
}
