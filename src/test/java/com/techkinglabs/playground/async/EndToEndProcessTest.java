package com.techkinglabs.playground.async;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Real-process tests: the application is launched as a separate JVM
 * via {@link ProcessBuilder}, so a SIGTERM can be sent to it exactly
 * as a user pressing Ctrl+C / a supervisor would.
 *
 * <p>These tests cannot run in-process: {@code System.exit()} or a
 * signal would kill the test JVM itself, and the shutdown hook under
 * test only runs on JVM shutdown.</p>
 */
class EndToEndProcessTest {

    private static String javaExecutable() {
        return Path.of(System.getProperty("java.home"), "bin", "java").toString();
    }

    private static ProcessBuilder appBuilder(Path workDir, Path outFile, Path errFile,
                                             String dbPath, String... extraArgs) {
        ProcessBuilder pb = new ProcessBuilder();
        pb.command().add(javaExecutable());
        for (String arg : extraArgs) {
            pb.command().add(arg);
        }
        pb.command().add("-cp");
        pb.command().add(System.getProperty("java.class.path"));
        pb.command().add("com.techkinglabs.playground.Main");
        pb.command().add(dbPath);
        pb.directory(workDir.toFile());
        pb.redirectOutput(outFile.toFile());
        pb.redirectError(errFile.toFile());
        return pb;
    }

    private static void waitForStartup(Path errFile) throws Exception {
        long deadline = System.currentTimeMillis() + 20_000;
        while (System.currentTimeMillis() < deadline) {
            if (Files.exists(errFile)
                    && Files.readString(errFile, StandardCharsets.UTF_8)
                            .contains("starting with")) {
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("application did not start in time, err="
                + (Files.exists(errFile) ? Files.readString(errFile) : "(no err file)"));
    }

    private static String readFile(Path file) throws Exception {
        return Files.exists(file) ? Files.readString(file, StandardCharsets.UTF_8) : "";
    }

    @Test
    void sigtermDrainsQueuedCommandsInsteadOfLosingThem(@TempDir Path tempDir) throws Exception {
        Path dbPath = tempDir.resolve("playground");
        Path outFile = tempDir.resolve("out.txt");
        Path errFile = tempDir.resolve("err.txt");

        // One queue, small capacity: 1000 modifies cannot be drained
        // in the time it takes to feed them, so at SIGTERM time a
        // large backlog is still queued. Without a hook that waits,
        // those commands are lost (and the H2 file is never flushed).
        Process app = appBuilder(tempDir, outFile, errFile, dbPath.toString(),
                "-Dqueue.count=1", "-Dqueue.capacity=100").start();
        try {
            waitForStartup(errFile);
            // "starting with" is logged before the database is
            // initialised, the workers are started and the shutdown
            // hook is registered. Feeding (and SIGTERM-ing) before
            // that point would race startup itself: commands would
            // sit unread in the pipe and the hook would not exist
            // yet. Give the application a second to become ready.
            Thread.sleep(1000);
            OutputStream in = app.getOutputStream();
            for (int u = 1; u <= 20; u++) {
                in.write(("LOGIN(user" + u + ")\n").getBytes(StandardCharsets.UTF_8));
            }
            for (int i = 0; i < 1000; i++) {
                in.write(("DATA_MODIFY(user" + (i % 20 + 1) + ")\n")
                        .getBytes(StandardCharsets.UTF_8));
            }
            in.flush();
            // Router has had a moment to enqueue; workers are still
            // draining the backlog. Do NOT close stdin first: closing
            // it would trigger the graceful EOF path and mask the bug.
            Thread.sleep(200);
            app.destroy(); // SIGTERM, as Ctrl+C / a supervisor sends it
            assertTrue(app.waitFor(20, TimeUnit.SECONDS), "application did not exit after SIGTERM");
            System.out.println("SIGTERM child exitValue=" + app.exitValue()
                    + " dbSize=" + (Files.exists(dbPath.resolveSibling("playground.mv.db"))
                            ? Files.size(dbPath.resolveSibling("playground.mv.db")) : -1)
                    + " dbPath=" + dbPath);
        } finally {
            if (app.isAlive()) {
                app.destroyForcibly();
            }
        }

        // Restart against the same database file: every modification
        // fed before SIGTERM must have survived.
        Path out2 = tempDir.resolve("out2.txt");
        Path err2 = tempDir.resolve("err2.txt");
        Process check = appBuilder(tempDir, out2, err2, dbPath.toString()).start();
        try (OutputStream in = check.getOutputStream()) {
            in.write("STATS()\nEXIT()\n".getBytes(StandardCharsets.UTF_8));
            in.flush();
        }
        assertTrue(check.waitFor(20, TimeUnit.SECONDS), "restart did not exit");
        String out = readFile(out2);
        System.out.println("SIGTERM test diagnostics: err1=" + readFile(errFile)
                + " | out1=" + readFile(outFile)
                + " | err2=" + readFile(err2)
                + " | dbFiles=" + (Files.exists(tempDir)
                        ? Files.list(tempDir).map(p -> p.getFileName().toString()).toList()
                        : "no tempDir")
                + " | trace=" + readFile(tempDir.resolve("playground.trace.db")));
        assertTrue(out.contains("loggedInUsers: 20"), out);
        assertTrue(out.contains("totalModifications: 1000"), out);
    }

    @Test
    void relativeDbPathWithoutDotSlashStartsUp(@TempDir Path tempDir) throws Exception {
        // db.path=data/db (no ./) used to crash at startup with H2
        // error 90011. Run with the temp dir as working directory so
        // the relative path resolves there.
        Path outFile = tempDir.resolve("out.txt");
        Path errFile = tempDir.resolve("err.txt");
        Process app = appBuilder(tempDir, outFile, errFile, "data/db").start();
        try (OutputStream in = app.getOutputStream()) {
            in.write("LOGIN(jozef)\nDATA_MODIFY(jozef)\nSTATS()\nEXIT()\n"
                    .getBytes(StandardCharsets.UTF_8));
            in.flush();
        }
        assertTrue(app.waitFor(20, TimeUnit.SECONDS), "application did not exit");
        assertFalse(readFile(errFile).contains("90011"),
                "H2 rejected the relative path: " + readFile(errFile));
        String out = readFile(outFile);
        assertTrue(out.contains("loggedInUsers: 1"), out);
        assertTrue(out.contains("totalModifications: 1"), out);
        assertTrue(Files.exists(tempDir.resolve("data").resolve("db.mv.db")),
                "database file was not created under data/");
    }
}
