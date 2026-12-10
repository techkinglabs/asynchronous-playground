package com.techkinglabs.playground.repository;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Embedded H2 database, accessed through plain JDBC only.
 *
 * <p>A JDBC {@link Connection} is not thread-safe, so this class never
 * shares one: every call opens a fresh connection (try-with-resources)
 * and closes it again. In production only the single database-writer
 * thread calls the repositories, so writes are serialised as well;
 * in tests each call may come from any thread and is still safe.</p>
 */
public final class Database {

    private final String jdbcUrl;

    /**
     * @param jdbcUrl a full H2 JDBC URL, e.g.
     *                {@code jdbc:h2:file:./data/playground} or
     *                {@code jdbc:h2:mem:testdb;DB_CLOSE_DELAY=-1}
     */
    public Database(String jdbcUrl) {
        this.jdbcUrl = jdbcUrl;
    }

    /** Create the schema if it does not exist yet. */
    public void initialize() {
        try (Connection connection = connect();
             Statement statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS users (
                        user_id VARCHAR PRIMARY KEY,
                        logged_in BOOLEAN NOT NULL
                    )""");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS modifications (
                        id BIGINT AUTO_INCREMENT PRIMARY KEY,
                        user_id VARCHAR NOT NULL,
                        created_at TIMESTAMP NOT NULL
                    )""");
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to initialize database", e);
        }
    }

    /** Open a new connection. Callers must close it. */
    public Connection connect() throws SQLException {
        return DriverManager.getConnection(jdbcUrl);
    }

    /** Build the file-based JDBC URL for a base path without extension. */
    public static String fileUrl(String basePath) {
        return "jdbc:h2:file:" + basePath;
    }
}
