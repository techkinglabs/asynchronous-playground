package com.techkinglabs.playground.repository;

import java.time.Instant;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/** Thread-safe in-memory {@link ModificationRepository}, used in tests. */
public final class InMemoryModificationRepository implements ModificationRepository {

    private final ConcurrentHashMap<String, AtomicLong> counts = new ConcurrentHashMap<>();

    @Override
    public void recordModification(String userId, Instant createdAt) {
        counts.computeIfAbsent(userId, ignored -> new AtomicLong()).incrementAndGet();
    }

    @Override
    public long totalCount() {
        return counts.values().stream().mapToLong(AtomicLong::get).sum();
    }

    @Override
    public long countForUser(String userId) {
        AtomicLong count = counts.get(userId);
        return count == null ? 0 : count.get();
    }

    @Override
    public Map<String, Long> countPerUser() {
        Map<String, Long> copy = new TreeMap<>();
        counts.forEach((user, count) -> copy.put(user, count.get()));
        return copy;
    }
}
