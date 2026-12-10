package com.techkinglabs.playground.async;

import com.techkinglabs.playground.command.Command;
import com.techkinglabs.playground.config.AppConfig;
import com.techkinglabs.playground.repository.InMemoryModificationRepository;
import com.techkinglabs.playground.repository.InMemorySessionRepository;
import com.techkinglabs.playground.service.SessionService;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The STATS barrier: statistics are taken only after every worker has
 * drained everything submitted before the STATS command, so they are
 * never partial or stale — even with commands spread over many queues.
 */
class StatsBarrierTest {

    private static AsyncCommandProcessor processor(ByteArrayOutputStream outBytes) {
        Properties props = new Properties();
        props.setProperty("queue.count", "4");
        props.setProperty("queue.capacity", "1000");
        AppConfig config = AppConfig.from(props, new Properties());
        return new AsyncCommandProcessor(
                new SessionService(),
                new InMemoryModificationRepository(),
                new InMemorySessionRepository(),
                new PrintStream(outBytes, true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                config);
    }

    @Test
    void statsAfterModificationsAcrossQueuesIsExact() throws InterruptedException {
        ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
        AsyncCommandProcessor processor = processor(outBytes);
        processor.start();

        for (int u = 0; u < 8; u++) {
            processor.submit(new Command.Login("user" + u));
            for (int m = 0; m < 10; m++) {
                processor.submit(new Command.DataModify("user" + u));
            }
        }
        processor.submit(new Command.Stats());

        // More work after the first STATS: the second STATS must see it.
        for (int m = 0; m < 20; m++) {
            processor.submit(new Command.DataModify("user0"));
        }
        processor.submit(new Command.Stats());
        processor.submit(new Command.Exit());
        processor.awaitTermination();

        String out = outBytes.toString(StandardCharsets.UTF_8);
        String[] blocks = out.split("STATS:");
        // blocks[0] is empty, blocks[1] and blocks[2] are the two snapshots.
        assertTrue(blocks.length >= 3, "expected two STATS blocks, got: " + out);
        assertTrue(blocks[1].contains("loggedInUsers: 8"), blocks[1]);
        assertTrue(blocks[1].contains("totalModifications: 80"), blocks[1]);
        assertTrue(blocks[2].contains("loggedInUsers: 8"), blocks[2]);
        assertTrue(blocks[2].contains("totalModifications: 100"), blocks[2]);
        assertTrue(blocks[2].contains("user0=30"), blocks[2]);
    }

    @Test
    void statsWithNoUsersIsNotStale() throws InterruptedException {
        ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
        AsyncCommandProcessor processor = processor(outBytes);
        processor.start();
        processor.submit(new Command.Stats());
        processor.submit(new Command.Exit());
        processor.awaitTermination();

        String out = outBytes.toString(StandardCharsets.UTF_8);
        assertTrue(out.contains("loggedInUsers: 0"), out);
        assertTrue(out.contains("totalModifications: 0"), out);
    }
}
