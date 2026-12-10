package com.techkinglabs.playground.repository;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Thread-safe in-memory {@link SessionRepository}, used in tests. */
public final class InMemorySessionRepository implements SessionRepository {

    private final ConcurrentHashMap.KeySetView<String, Boolean> loggedIn =
            ConcurrentHashMap.newKeySet();

    @Override
    public void setLoggedIn(String userId, boolean loggedIn) {
        if (loggedIn) {
            this.loggedIn.add(userId);
        } else {
            this.loggedIn.remove(userId);
        }
    }

    @Override
    public Set<String> loggedInUsers() {
        return Set.copyOf(loggedIn);
    }
}
