package com.techkinglabs.playground.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SessionServiceTest {

    @Test
    void loginAndLogout() {
        SessionService service = new SessionService();
        assertTrue(service.login("jozef"));
        assertTrue(service.isLoggedIn("jozef"));
        assertEquals(1, service.loggedInCount());

        assertTrue(service.logout("jozef"));
        assertFalse(service.isLoggedIn("jozef"));
        assertEquals(0, service.loggedInCount());
    }

    @Test
    void duplicateLoginIsRejected() {
        SessionService service = new SessionService();
        assertTrue(service.login("jozef"));
        assertFalse(service.login("jozef"));
        assertEquals(1, service.loggedInCount());
    }

    @Test
    void logoutOfNonLoggedInUserIsRejected() {
        SessionService service = new SessionService();
        assertFalse(service.logout("ghost"));
        assertFalse(service.logout("ghost"));
    }

    @Test
    void dataModifyIgnoredWhenNotLoggedIn() {
        SessionService service = new SessionService();
        assertFalse(service.recordModification("jozef"));
        assertEquals(0, service.snapshot().totalModifications());
        assertTrue(service.snapshot().modificationsPerUser().isEmpty());
    }

    @Test
    void multipleModificationsForSameUserAreCounted() {
        SessionService service = new SessionService();
        service.login("jozef");
        assertTrue(service.recordModification("jozef"));
        assertTrue(service.recordModification("jozef"));
        assertTrue(service.recordModification("jozef"));

        StatisticsSnapshot stats = service.snapshot();
        assertEquals(3, stats.totalModifications());
        assertEquals(3, stats.modificationsPerUser().get("jozef"));
    }

    @Test
    void statsCountLoggedInUsersAndModificationsPerUser() {
        SessionService service = new SessionService();
        service.login("jozef");
        service.login("anna");
        service.recordModification("jozef");
        service.recordModification("jozef");
        service.recordModification("anna");
        service.logout("anna");

        StatisticsSnapshot stats = service.snapshot();
        assertEquals(1, stats.loggedInUsers());
        assertEquals(3, stats.totalModifications());
        assertEquals(2, stats.modificationsPerUser().get("jozef"));
        // Modifications survive logout: they are history, not current state.
        assertEquals(1, stats.modificationsPerUser().get("anna"));
    }

    @Test
    void userIdsAreCaseSensitive() {
        SessionService service = new SessionService();
        assertTrue(service.login("Jozef"));
        assertFalse(service.isLoggedIn("jozef"));
        assertFalse(service.recordModification("jozef"));
        assertTrue(service.recordModification("Jozef"));
        assertEquals(1, service.loggedInCount());
    }

    @Test
    void loggedInUserWithNoModificationsAppearsAsZero() {
        SessionService service = new SessionService();
        service.login("jozef");
        service.recordModification("jozef");
        service.recordModification("jozef");
        service.login("anna");

        StatisticsSnapshot stats = service.snapshot();
        assertEquals(2, stats.loggedInUsers());
        assertEquals(2, stats.totalModifications());
        // README example: a logged-in user with no modifications yet
        // is listed as anna=0, not omitted.
        assertEquals(0L, stats.modificationsPerUser().get("anna"));
        assertEquals(2L, stats.modificationsPerUser().get("jozef"));
    }

    @Test
    void loggedOutUserWithNoModificationsDoesNotAppear() {
        SessionService service = new SessionService();
        service.login("anna");
        assertTrue(service.logout("anna"));
        service.login("jozef");
        service.recordModification("jozef");

        StatisticsSnapshot stats = service.snapshot();
        assertEquals(1, stats.loggedInUsers());
        assertEquals(1, stats.totalModifications());
        assertFalse(stats.modificationsPerUser().containsKey("anna"));
        assertEquals(1L, stats.modificationsPerUser().get("jozef"));
    }

    @Test
    void restoredStateIsUsed() {
        SessionService service = new SessionService(
                java.util.List.of("jozef"), java.util.Map.of("jozef", 5L));
        assertTrue(service.isLoggedIn("jozef"));
        assertEquals(5, service.snapshot().totalModifications());
        assertTrue(service.recordModification("jozef"));
        assertEquals(6, service.snapshot().totalModifications());
    }
}
