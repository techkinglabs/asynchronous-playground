package com.techkinglabs.playground.config;

import org.junit.jupiter.api.Test;

import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Configuration loading, defaults and validation. */
class AppConfigTest {

    @Test
    void defaultsAreSane() {
        AppConfig config = AppConfig.defaults();
        assertEquals(8, config.queueCount());
        assertEquals(1000, config.queueCapacity());
        assertEquals("./data/playground", config.dbPath());
        assertEquals(10, config.shutdownTimeoutSeconds());
    }

    @Test
    void filePropertiesAreApplied() {
        Properties fileProps = new Properties();
        fileProps.setProperty("queue.count", "4");
        fileProps.setProperty("queue.capacity", "10");
        fileProps.setProperty("db.path", "/tmp/x");
        fileProps.setProperty("shutdown.timeout.seconds", "5");

        AppConfig config = AppConfig.from(fileProps, new Properties());
        assertEquals(4, config.queueCount());
        assertEquals(10, config.queueCapacity());
        assertEquals("/tmp/x", config.dbPath());
        assertEquals(5, config.shutdownTimeoutSeconds());
    }

    @Test
    void overridesWinOverFileProperties() {
        Properties fileProps = new Properties();
        fileProps.setProperty("queue.count", "4");
        Properties overrides = new Properties();
        overrides.setProperty("queue.count", "2");

        assertEquals(2, AppConfig.from(fileProps, overrides).queueCount());
    }

    @Test
    void invalidValuesAreRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> AppConfig.from(props("queue.count", "0"), new Properties()));
        assertThrows(IllegalArgumentException.class,
                () -> AppConfig.from(props("queue.count", "65"), new Properties()));
        assertThrows(IllegalArgumentException.class,
                () -> AppConfig.from(props("queue.count", "abc"), new Properties()));
        assertThrows(IllegalArgumentException.class,
                () -> AppConfig.from(props("queue.capacity", "0"), new Properties()));
        assertThrows(IllegalArgumentException.class,
                () -> AppConfig.from(props("db.path", "   "), new Properties()));
    }

    @Test
    void withDbPathOverridesOnlyThePath() {
        AppConfig config = AppConfig.defaults().withDbPath("/tmp/other");
        assertEquals("/tmp/other", config.dbPath());
        assertEquals(8, config.queueCount());
        assertThrows(IllegalArgumentException.class, () -> AppConfig.defaults().withDbPath(" "));
    }

    private static Properties props(String key, String value) {
        Properties props = new Properties();
        props.setProperty(key, value);
        return props;
    }
}
