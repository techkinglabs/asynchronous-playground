package com.techkinglabs.playground.config;

import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;

/**
 * Application configuration, loaded with plain {@link Properties} only
 * (no framework). Resolution order, highest first:
 *
 * <ol>
 *   <li>JVM system properties, e.g. {@code -Dqueue.count=4}</li>
 *   <li>{@code application.properties} on the classpath</li>
 *   <li>Built-in defaults</li>
 * </ol>
 *
 * <p>The first command-line argument still overrides {@code db.path},
 * for backwards compatibility with v1.</p>
 */
public final class AppConfig {

    public static final String KEY_QUEUE_COUNT = "queue.count";
    public static final String KEY_QUEUE_CAPACITY = "queue.capacity";
    public static final String KEY_DB_PATH = "db.path";
    public static final String KEY_SHUTDOWN_TIMEOUT = "shutdown.timeout.seconds";

    private final int queueCount;
    private final int queueCapacity;
    private final String dbPath;
    private final int shutdownTimeoutSeconds;

    private AppConfig(int queueCount, int queueCapacity, String dbPath,
                      int shutdownTimeoutSeconds) {
        this.queueCount = queueCount;
        this.queueCapacity = queueCapacity;
        this.dbPath = dbPath;
        this.shutdownTimeoutSeconds = shutdownTimeoutSeconds;
    }

    /** Built-in defaults, with no properties file: 8 queues, capacity 1000. */
    public static AppConfig defaults() {
        return from(new Properties(), new Properties());
    }

    /** Load configuration from the classpath, falling back to defaults. */
    public static AppConfig load() {
        Properties props = new Properties();
        try (InputStream in = AppConfig.class.getResourceAsStream("/application.properties")) {
            if (in != null) {
                props.load(in);
            }
        } catch (IOException e) {
            throw new IllegalStateException("Failed to load application.properties", e);
        }
        return from(props, System.getProperties());
    }

    /** Build a config from explicit properties (used by tests). */
    public static AppConfig from(Properties fileProps, Properties overrides) {
        int queueCount = intValue(KEY_QUEUE_COUNT, fileProps, overrides, 8, 1, 64);
        int queueCapacity = intValue(KEY_QUEUE_CAPACITY, fileProps, overrides, 1000, 1, 100_000);
        int shutdownTimeout = intValue(KEY_SHUTDOWN_TIMEOUT, fileProps, overrides, 10, 1, 300);
        String dbPath = stringValue(KEY_DB_PATH, fileProps, overrides, "./data/playground");
        if (dbPath.isBlank()) {
            throw new IllegalArgumentException("db.path must not be blank");
        }
        return new AppConfig(queueCount, queueCapacity, dbPath, shutdownTimeout);
    }

    /** Copy of this config with a different database path. */
    public AppConfig withDbPath(String dbPath) {
        if (dbPath == null || dbPath.isBlank()) {
            throw new IllegalArgumentException("db.path must not be blank");
        }
        return new AppConfig(queueCount, queueCapacity, dbPath, shutdownTimeoutSeconds);
    }

    private static int intValue(String key, Properties fileProps, Properties overrides,
                                int defaultValue, int min, int max) {
        String raw = overrides.getProperty(key, fileProps.getProperty(key));
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        int value;
        try {
            value = Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(
                    "Invalid integer for " + key + ": '" + raw + "'", e);
        }
        if (value < min || value > max) {
            throw new IllegalArgumentException(
                    key + " must be between " + min + " and " + max + ", was " + value);
        }
        return value;
    }

    private static String stringValue(String key, Properties fileProps, Properties overrides,
                                      String defaultValue) {
        String raw = overrides.getProperty(key, fileProps.getProperty(key));
        return raw == null ? defaultValue : raw.trim();
    }

    /** Number of worker queues (and worker threads). Default 8. */
    public int queueCount() {
        return queueCount;
    }

    /** Capacity of each worker queue. Default 1000. */
    public int queueCapacity() {
        return queueCapacity;
    }

    /** H2 database base path, without extension. */
    public String dbPath() {
        return dbPath;
    }

    /** Seconds to wait for workers and the database to shut down. Default 10. */
    public int shutdownTimeoutSeconds() {
        return shutdownTimeoutSeconds;
    }
}
