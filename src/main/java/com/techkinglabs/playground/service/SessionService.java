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
 * counters. Each operation is atomic on its own key, and no method ever
 * synchronizes on the whole map, so different users can be processed
 * concurrently without blocking each other. The class has no I/O and no
 * database dependency, which keeps it unit-testable in isolation.</p>
 *
 * <p>Persistence is the caller's responsibility: the async processor
 * persists a change only after this service has accepted it.</p>
 */
public final class SessionService {

    /** Currently logged-in users. Backed by a concurrent set. */
    private final ConcurrentHashMap.KeySetView<String, Boolean> loggedIn =
            ConcurrentHashMap.newKeySet();

    /** Total modifications per user, including users logged out since. */
    private final ConcurrentHashMap<String, AtomicLong> modifications =
            new ConcurrentHashMap<>();

    /** Create an empty service. */
    public SessionService() {
    }

    /**
     * Restore state previously loaded from the database, e.g. on startup.
     * Both arguments may be empty; they are copied, never retained.
     */
    public SessionService(Iterable<String> loggedInUsers,
                          Map<String, Long> modificationsPerUser) {
        loggedInUsers.forEach(loggedIn::add);
        modificationsPerUser.forEach(
                (user, count) -> modifications.put(user, new AtomicLong(count)));
    }

    /**
     * Log a user in.
     *
     * @return {@code true} if the user was newly logged in,
     *         {@code false} if the user was already logged in
     */
    public boolean login(String userId) {
        return loggedIn.add(userId);
    }

    /**
     * Log a user out.
     *
     * @return {@code true} if the user was logged in and is now logged out,
     *         {@code false} if the user was not logged in
     */
    public boolean logout(String userId) {
        return loggedIn.remove(userId);
    }

    /** Whether the user is currently logged in. */
    public boolean isLoggedIn(String userId) {
        return loggedIn.contains(userId);
    }

    /**
     * Record one data modification for a user.
     *
     * @return {@code true} if the modification was recorded,
     *         {@code false} if the user is not logged in and the
     *         command must be ignored
     */
    public boolean recordModification(String userId) {
        if (!loggedIn.contains(userId)) {
            return false;
        }
        modifications.computeIfAbsent(userId, ignored -> new AtomicLong())
                .incrementAndGet();
        return true;
    }

    /** Number of currently logged-in users. */
    public int loggedInCount() {
        return loggedIn.size();
    }

    /** Take an immutable snapshot of the current statistics. */
    public StatisticsSnapshot snapshot() {
        Map<String, Long> perUser = new TreeMap<>();
        long total = 0;
        for (Map.Entry<String, AtomicLong> entry : modifications.entrySet()) {
            long count = entry.getValue().get();
            perUser.put(entry.getKey(), count);
            total += count;
        }
        // Copy the set size, not the set: the snapshot must not change
        // under the caller.
        return new StatisticsSnapshot(loggedIn.size(), total, Map.copyOf(perUser));
    }
}
