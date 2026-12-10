package com.techkinglabs.playground.service;

import java.util.Map;

/**
 * An immutable, point-in-time view of the application statistics.
 *
 * <p>{@code modificationsPerUser} contains an entry for every user that has
 * ever recorded a modification (including users who have since logged out),
 * sorted by user id so the output is deterministic.</p>
 */
public record StatisticsSnapshot(
        int loggedInUsers,
        long totalModifications,
        Map<String, Long> modificationsPerUser) {

    /** Render the snapshot exactly as {@code STATS()} prints it. */
    public String format() {
        StringBuilder out = new StringBuilder();
        out.append("STATS:\n");
        out.append("loggedInUsers: ").append(loggedInUsers).append('\n');
        out.append("totalModifications: ").append(totalModifications).append('\n');
        out.append("modificationsPerUser: ");
        if (modificationsPerUser.isEmpty()) {
            out.append("(none)");
        } else {
            boolean first = true;
            for (Map.Entry<String, Long> entry : modificationsPerUser.entrySet()) {
                if (!first) {
                    out.append(", ");
                }
                first = false;
                out.append(entry.getKey()).append('=').append(entry.getValue());
            }
        }
        return out.toString();
    }
}
