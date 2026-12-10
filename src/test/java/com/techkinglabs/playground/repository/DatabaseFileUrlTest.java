package com.techkinglabs.playground.repository;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DatabaseFileUrlTest {

    @Test
    void bareRelativePathIsNormalisedToExplicitRelative() {
        // H2 rejects "jdbc:h2:file:data/db" with error 90011.
        assertEquals("jdbc:h2:file:./data/db;DB_CLOSE_ON_EXIT=FALSE", Database.fileUrl("data/db"));
        assertEquals("jdbc:h2:file:./playground;DB_CLOSE_ON_EXIT=FALSE", Database.fileUrl("playground"));
    }

    @Test
    void explicitRelativePathsAreLeftAlone() {
        assertEquals("jdbc:h2:file:./data/playground;DB_CLOSE_ON_EXIT=FALSE", Database.fileUrl("./data/playground"));
        assertEquals("jdbc:h2:file:../data/db;DB_CLOSE_ON_EXIT=FALSE", Database.fileUrl("../data/db"));
    }

    @Test
    void absoluteAndHomePathsAreLeftAlone() {
        assertEquals("jdbc:h2:file:/tmp/x/db;DB_CLOSE_ON_EXIT=FALSE", Database.fileUrl("/tmp/x/db"));
        assertEquals("jdbc:h2:file:~/db;DB_CLOSE_ON_EXIT=FALSE", Database.fileUrl("~/db"));
    }

    @Test
    void fileUrlDisablesH2AutomaticCloseOnVmShutdown() {
        // Without this, H2's own shutdown hook closes the database
        // while the workers are still draining on SIGTERM (90121).
        assertEquals("jdbc:h2:file:./data/db;DB_CLOSE_ON_EXIT=FALSE", Database.fileUrl("data/db"));
    }
}
