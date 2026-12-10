package com.techkinglabs.playground.repository;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.Set;

/**
 * JDBC implementation of {@link SessionRepository} for H2.
 *
 * <p>Uses the calling thread's reused connection from
 * {@link Database#workerConnection()}; see
 * {@link JdbcModificationRepository} for the ownership rules.</p>
 */
public final class JdbcSessionRepository implements SessionRepository {

    private final Database database;

    public JdbcSessionRepository(Database database) {
        this.database = database;
    }

    @Override
    public void setLoggedIn(String userId, boolean loggedIn) {
        // H2 MERGE is an upsert: insert the row, or update it if present.
        try {
            Connection connection = database.workerConnection();
            try (PreparedStatement statement = connection.prepareStatement(
                    "MERGE INTO users (user_id, logged_in) KEY (user_id) VALUES (?, ?)")) {
                statement.setString(1, userId);
                statement.setBoolean(2, loggedIn);
                statement.executeUpdate();
            }
        } catch (SQLException e) {
            throw new IllegalStateException(
                    "Failed to persist login state for user " + userId, e);
        }
    }

    @Override
    public Set<String> loggedInUsers() {
        Set<String> users = new HashSet<>();
        try {
            Connection connection = database.workerConnection();
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT user_id FROM users WHERE logged_in = TRUE");
                 ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    users.add(result.getString(1));
                }
                return users;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to load logged-in users", e);
        }
    }
}
