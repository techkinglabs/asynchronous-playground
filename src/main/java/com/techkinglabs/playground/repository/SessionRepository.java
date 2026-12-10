package com.techkinglabs.playground.repository;

import java.util.Set;

/** Persistence for the logged-in state of users. */
public interface SessionRepository {

    /** Persist a login/logout change for a user. */
    void setLoggedIn(String userId, boolean loggedIn);

    /** All users currently stored as logged in. */
    Set<String> loggedInUsers();
}
