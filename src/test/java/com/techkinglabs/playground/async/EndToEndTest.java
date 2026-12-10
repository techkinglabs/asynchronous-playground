package com.techkinglabs.playground.async;

import com.techkinglabs.playground.Main;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end test of the real application: {@link Main#main} runs with
 * STDIN/STDOUT/STDERR redirected, commands are piped in, and the
 * process is run a second time against the same H2 file to verify
 * that state survives a restart.
 */
class EndToEndTest {

    private static String runMain(String input, String dbPath, ByteArrayOutputStream errBytes)
            throws InterruptedException {
        InputStream originalIn = System.in;
        PrintStream originalOut = System.out;
        PrintStream originalErr = System.err;
        ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
        System.setIn(new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)));
        System.setOut(new PrintStream(outBytes, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(errBytes, true, StandardCharsets.UTF_8));
        Thread app = new Thread(() -> {
            try {
                Main.main(new String[]{dbPath});
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }, "e2e-main");
        try {
            app.start();
            app.join(TimeUnit.SECONDS.toMillis(20));
            assertFalse(app.isAlive(), "application did not terminate");
            return outBytes.toString(StandardCharsets.UTF_8);
        } finally {
            System.setIn(originalIn);
            System.setOut(originalOut);
            System.setErr(originalErr);
        }
    }

    @Test
    void fullSessionAndRestartPersistence(@TempDir Path tempDir) throws InterruptedException {
        String dbPath = tempDir.resolve("playground").toString();
        ByteArrayOutputStream errBytes = new ByteArrayOutputStream();

        String firstRun = runMain(String.join("\n",
                "LOGIN(jozef)",
                "DATA_MODIFY(jozef)",
                "DATA_MODIFY(jozef)",
                "LOGIN(anna)",
                "DATA_MODIFY(anna)",
                "LOGIN(jozef)",       // duplicate: warning on STDERR
                "LOGOUT(ghost)",      // not logged in: warning on STDERR
                "BADCOMMAND",         // invalid: warning on STDERR
                "STATS()",
                "LOGOUT(jozef)",
                "STATS()",
                "EXIT()",
                ""), dbPath, errBytes);

        assertTrue(firstRun.contains("loggedInUsers: 2"), firstRun);
        assertTrue(firstRun.contains("totalModifications: 3"), firstRun);
        assertTrue(firstRun.contains("anna=1, jozef=2"), firstRun);
        assertTrue(firstRun.contains("loggedInUsers: 1"), firstRun);
        String err = errBytes.toString(StandardCharsets.UTF_8);
        assertTrue(err.contains("already logged in"), err);
        assertTrue(err.contains("not logged in"), err);
        assertTrue(err.contains("invalid command"), err);

        // Second run against the same database file: anna is still
        // logged in and the three modifications are still there.
        ByteArrayOutputStream errBytes2 = new ByteArrayOutputStream();
        String secondRun = runMain("STATS()\nEXIT()\n", dbPath, errBytes2);
        assertTrue(secondRun.contains("loggedInUsers: 1"), secondRun);
        assertTrue(secondRun.contains("totalModifications: 3"), secondRun);
        assertTrue(secondRun.contains("anna=1, jozef=2"), secondRun);
    }

    @Test
    void readmeExampleShowsZeroModificationsForLoggedInUser(@TempDir Path tempDir) throws InterruptedException {
        String dbPath = tempDir.resolve("playground").toString();
        ByteArrayOutputStream errBytes = new ByteArrayOutputStream();

        // Exactly the README example: anna is logged in but has not
        // modified anything yet, so STATS() must print anna=0.
        String out = runMain(String.join("\n",
                "LOGIN(jozef)",
                "DATA_MODIFY(jozef)",
                "DATA_MODIFY(jozef)",
                "LOGIN(anna)",
                "STATS()",
                "EXIT()",
                ""), dbPath, errBytes);

        assertTrue(out.contains("loggedInUsers: 2"), out);
        assertTrue(out.contains("totalModifications: 2"), out);
        assertTrue(out.contains("anna=0, jozef=2"), out);
    }

    @Test
    void reLoginOrderingAcrossLogout(@TempDir Path tempDir) throws InterruptedException {
        String dbPath = tempDir.resolve("playground").toString();
        ByteArrayOutputStream errBytes = new ByteArrayOutputStream();

        // LOGOUT then immediate re-LOGIN then DATA_MODIFY: the modify
        // must count for the new session, and the old session's logout
        // must not swallow it. With sticky routing this is the same
        // queue, so input order is preserved.
        String out = runMain(String.join("\n",
                "LOGIN(jozef)",
                "DATA_MODIFY(jozef)",
                "LOGOUT(jozef)",
                "LOGIN(jozef)",
                "DATA_MODIFY(jozef)",
                "DATA_MODIFY(jozef)",
                "STATS()",
                "EXIT()",
                ""), dbPath, errBytes);

        assertTrue(out.contains("loggedInUsers: 1"), out);
        assertTrue(out.contains("totalModifications: 3"), out);
        assertTrue(out.contains("jozef=3"), out);
    }
}
