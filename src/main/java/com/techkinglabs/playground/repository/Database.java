package com.techkinglabs.playground.repository;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Embedded H2 database, accessed through plain JDBC only.
 *
 * <p>A JDBC {@link Connection} is not thread-safe, so this class never
 * shares one between threads. Each thread gets its own connection,
 * created lazily and reused for the lifetime of the thread:</p>
 *
 * <ul>
 *   <li>{@link #workerConnection()} — the calling thread's reused
 *       connection. This is what the repositories use, so each worker
 *       thread writes through exactly one connection and never pays
 *       the cost of opening a new one per write (the v1 behaviour).</li>
 *   <li>{@link #newConnection()} — a fresh connection the caller owns
 *       and must close. Used for one-off work such as schema setup and
 *       the startup state load on the main thread.</li>
 * </ul>
 *
 * <p>Call {@link #closeWorkerConnections()} once at shutdown to close
 * every thread-local connection.</p>
 */
public final class Database {

    private final String jdbcUrl;

    /** One reused connection per thread; tracked so shutdown can close them. */
    private final ThreadLocal<Connection> workerConnection = new ThreadLocal<>();

    /** All connections handed out by {@link #workerConnection()}. */
    private final List<Connection> tracked =
            Collections.synchronizedList(new ArrayList<>());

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
        try (Connection connection = newConnection();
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

    /**
     * The calling thread's reused connection, creating it on first use.
     * The connection stays owned by this {@code Database}: callers must
     * not close it; use {@link #closeWorkerConnections()} at shutdown.
     * Statements and result sets created from it must still be closed.
     */
    public Connection workerConnection() throws SQLException {
        Connection connection = workerConnection.get();
        if (connection == null || connection.isClosed()) {
            connection = DriverManager.getConnection(jdbcUrl);
            workerConnection.set(connection);
            tracked.add(connection);
        }
        return connection;
    }

    /** Open a new connection. Callers must close it (try-with-resources). */
    public Connection newConnection() throws SQLException {
        return DriverManager.getConnection(jdbcUrl);
    }

    /** Backwards-compatible alias for {@link #newConnection()}. */
    public Connection connect() throws SQLException {
        return newConnection();
    }

    /** Close every thread-local worker connection handed out so far. */
    public void closeWorkerConnections() {
        List<Connection> toClose;
        synchronized (tracked) {
            toClose = new ArrayList<>(tracked);
            tracked.clear();
        }
        for (Connection connection : toClose) {
            try {
                connection.close();
            } catch (SQLException ignored) {
                // Shutdown is best-effort; there is nothing left to report to.
            }
        }
    }

    /**
     * Build the file-based JDBC URL for a base path without extension.
     *
     * <p>H2 rejects an implicitly relative path such as {@code data/db}
     * (error 90011: "A file path that is implicitly relative to the
     * current working directory is not allowed"). It accepts an
     * explicitly relative path ({@code ./data/db}, {@code ../db}), an
     * absolute path, or {@code ~/name}. A bare relative path is
     * therefore normalised to {@code ./<path>} here, so
     * {@code db.path=data/db} and {@code db.path=./data/db} mean the
     * same thing and neither crashes the application at startup.</p>
     *
     * <p>{@code DB_CLOSE_ON_EXIT=FALSE} is essential, not cosmetic.
     * By default H2 registers its own shutdown hook that closes the
     * database when the VM starts shutting down. That hook runs
     * concurrently with ours, so on SIGTERM / Ctrl+C it closes the
     * database while the workers are still draining the queues:
     * their writes then fail with "Database is already closed"
     * (90121) or "open in exclusive mode" (90135) and the
     * modifications are lost. Disabling the automatic close makes
     * the explicit {@link #closeWorkerConnections()} after
     * {@code awaitTermination()} the only close, so no write can
     * race with a shutdown close.</p>
     */
    public static String fileUrl(String basePath) {
        String path = basePath.trim();
        boolean explicit = path.startsWith("./") || path.startsWith("../")
                || path.startsWith("/") || path.startsWith("~")
                || path.startsWith("\\")
                || path.matches("^[A-Za-z]:.*");
        if (!explicit) {
            path = "./" + path;
        }
        return "jdbc:h2:file:" + path + ";DB_CLOSE_ON_EXIT=FALSE";
    }
}
