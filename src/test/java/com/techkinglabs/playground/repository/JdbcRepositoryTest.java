package com.techkinglabs.playground.repository;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** JDBC repositories against a fresh in-memory H2 database per test. */
class JdbcRepositoryTest {

    private Database database;
    private JdbcModificationRepository modifications;
    private JdbcSessionRepository sessions;

    @BeforeEach
    void setUp() {
        // A unique in-memory database per test: no shared state.
        String name = "testdb-" + UUID.randomUUID();
        database = new Database("jdbc:h2:mem:" + name + ";DB_CLOSE_DELAY=-1");
        database.initialize();
        modifications = new JdbcModificationRepository(database);
        sessions = new JdbcSessionRepository(database);
    }

    @AfterEach
    void tearDown() {
        database.closeWorkerConnections();
    }

    @Test
    void modificationEntriesArePersistedAndCounted() {
        Instant now = Instant.now();
        modifications.recordModification("jozef", now);
        modifications.recordModification("jozef", now);
        modifications.recordModification("anna", now);

        assertEquals(3, modifications.totalCount());
        assertEquals(2, modifications.countForUser("jozef"));
        assertEquals(1, modifications.countForUser("anna"));
        assertEquals(0, modifications.countForUser("ghost"));
        assertEquals(Map.of("anna", 1L, "jozef", 2L), modifications.countPerUser());
    }

    @Test
    void loginStateIsPersistedAndRestored() {
        sessions.setLoggedIn("jozef", true);
        sessions.setLoggedIn("anna", true);
        sessions.setLoggedIn("anna", false);

        assertEquals(Set.of("jozef"), sessions.loggedInUsers());

        sessions.setLoggedIn("jozef", false);
        assertTrue(sessions.loggedInUsers().isEmpty());
    }

    @Test
    void emptyDatabaseReturnsEmptyCounts() {
        assertEquals(0, modifications.totalCount());
        assertTrue(modifications.countPerUser().isEmpty());
        assertTrue(sessions.loggedInUsers().isEmpty());
    }
}
