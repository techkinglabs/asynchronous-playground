package com.techkinglabs.playground.repository;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.TreeMap;

/**
 * JDBC implementation of {@link ModificationRepository} for H2.
 *
 * <p>Uses the calling thread's reused connection from
 * {@link Database#workerConnection()}. The connection is owned by the
 * {@link Database} and is never closed here; only statements and result
 * sets are closed per call. In production each worker thread therefore
 * writes through exactly one connection.</p>
 */
public final class JdbcModificationRepository implements ModificationRepository {

    private final Database database;

    public JdbcModificationRepository(Database database) {
        this.database = database;
    }

    @Override
    public void recordModification(String userId, Instant createdAt) {
        try {
            Connection connection = database.workerConnection();
            try (PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO modifications (user_id, created_at) VALUES (?, ?)")) {
                statement.setString(1, userId);
                statement.setTimestamp(2, Timestamp.from(createdAt));
                statement.executeUpdate();
            }
        } catch (SQLException e) {
            throw new IllegalStateException(
                    "Failed to record modification for user " + userId, e);
        }
    }

    @Override
    public long totalCount() {
        try {
            Connection connection = database.workerConnection();
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT COUNT(*) FROM modifications");
                 ResultSet result = statement.executeQuery()) {
                return result.next() ? result.getLong(1) : 0;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to count modifications", e);
        }
    }

    @Override
    public long countForUser(String userId) {
        try {
            Connection connection = database.workerConnection();
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT COUNT(*) FROM modifications WHERE user_id = ?")) {
                statement.setString(1, userId);
                try (ResultSet result = statement.executeQuery()) {
                    return result.next() ? result.getLong(1) : 0;
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException(
                    "Failed to count modifications for user " + userId, e);
        }
    }

    @Override
    public Map<String, Long> countPerUser() {
        Map<String, Long> counts = new TreeMap<>();
        try {
            Connection connection = database.workerConnection();
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT user_id, COUNT(*) FROM modifications GROUP BY user_id");
                 ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    counts.put(result.getString(1), result.getLong(2));
                }
                return counts;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to count modifications per user", e);
        }
    }
}
