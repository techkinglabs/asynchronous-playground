package com.techkinglabs.playground.repository;

import java.time.Instant;
import java.util.Map;

/** Persistence for data-modification entries. One row per command. */
public interface ModificationRepository {

    /** Persist one modification entry for a user. */
    void recordModification(String userId, Instant createdAt);

    /** Total number of modification entries. */
    long totalCount();

    /** Number of modification entries for one user. */
    long countForUser(String userId);

    /** Modification entries per user. */
    Map<String, Long> countPerUser();
}
