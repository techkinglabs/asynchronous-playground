package com.techkinglabs.playground.async;

import com.techkinglabs.playground.command.Command;
import com.techkinglabs.playground.config.AppConfig;
import com.techkinglabs.playground.repository.ModificationRepository;
import com.techkinglabs.playground.repository.SessionRepository;
import com.techkinglabs.playground.service.SessionService;

import java.io.PrintStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/**
 * Producer-consumer processing of commands with a dynamic queue
 * load balancer.
 *
 * <h2>Design</h2>
 * <p>The calling thread (in production: the STDIN reader in
 * {@code Main}) is the <b>router</b>: {@link #submit(Command)} is the
 * only place that assigns users to queues, and it does so at enqueue
 * time. Because there is exactly one router, the assignment and the
 * enqueue happen in input order, so a {@code LOGIN} can never be
 * overtaken by a {@code DATA_MODIFY} for the same user.</p>
 *
 * <p>Assignment is <b>sticky</b>: once a user is assigned to a queue
 * they stay there for the lifetime of the process. Routing is kept
 * separate from login state — {@code LOGOUT} never deletes the
 * assignment — so a re-login after a logout goes back to the same
 * queue and cross-session ordering is preserved. A user that migrates
 * queues between sessions could otherwise have a stale
 * {@code DATA_MODIFY} from the old session processed after the new
 * {@code LOGIN}.</p>
 *
 * <p>On first sight of a user the router picks the least-loaded queue.
 * Load is {@code queue.size() + assignedUsers}, not queue size alone:
 * queue size is an instantaneous, noisy figure (a burst of logins
 * would all see the same empty queue and pile onto it — the herd
 * effect), while the assigned-user count is stable. The metric is a
 * heuristic for balancing, not a correctness property: correctness
 * comes from stickiness, not from the pick.</p>
 *
 * <p>Each of the {@code N} queues has its own worker thread, which
 * writes to the database synchronously through its own JDBC
 * connection (thread confinement — see {@code Database}). There is
 * no separate DB-writer executor: a worker <em>is</em> its queue's
 * database writer.</p>
 *
 * <p>{@code STATS()} and {@code EXIT()} are global barriers. The
 * router sends a {@link Command.Barrier} marker to every queue and
 * waits — at most {@code shutdown.timeout.seconds} in total — until
 * every worker has drained everything ahead of the marker; only
 * then is the snapshot taken (for {@code STATS()}) or shutdown
 * completed (for {@code EXIT()}). If the barrier does not complete
 * in time, {@code STATS()} is not printed at all (and an error is
 * logged to {@code STDERR}) instead of printing partial
 * statistics, so printed statistics are never partial or stale.
 * Markers are enqueued with a time-limited {@code offer()} under
 * one shared deadline, never with a blocking {@code put()}: a
 * stuck worker with a full queue must not hang the router
 * forever before the timeout even starts.</p>
 *
 * <p>Queues are bounded ({@code queue.capacity}); {@link #submit}
 * blocks when a queue is full instead of silently dropping a command.
 * Invalid input and ignored commands are reported on {@code STDERR}
 * via {@code java.util.logging} and never stop the workers.
 * {@code STDOUT} is reserved for statistics.</p>
 */
public final class AsyncCommandProcessor {

    private final SessionService sessions;
    private final ModificationRepository modifications;
    private final SessionRepository sessionStore;
    private final PrintStream out;
    private final Logger log;

    private final int queueCount;
    private final int queueCapacity;
    private final int shutdownTimeoutSeconds;

    private final List<BlockingQueue<Command>> queues = new ArrayList<>();
    private final List<Thread> workers = new ArrayList<>();

    /**
     * userId -&gt; queue index. Written only by the router thread
     * (inside synchronised {@link #route}), never deleted.
     */
    private final ConcurrentHashMap<String, Integer> routing = new ConcurrentHashMap<>();

    /** Assigned users per queue; router-only, updated with the routing map. */
    private final int[] assignedCounts;

    private volatile boolean running = true;
    private final AtomicBoolean shutdownRequested = new AtomicBoolean(false);
    /** Guard so EXIT() is broadcast to the queues exactly once. */
    private final AtomicBoolean exitSent = new AtomicBoolean(false);

    /** Default configuration: 8 queues, capacity 1000, 10s shutdown timeout. */
    public AsyncCommandProcessor(SessionService sessions,
                                 ModificationRepository modifications,
                                 SessionRepository sessionStore,
                                 PrintStream out,
                                 PrintStream err) {
        this(sessions, modifications, sessionStore, out, err, AppConfig.defaults());
    }

    public AsyncCommandProcessor(SessionService sessions,
                                 ModificationRepository modifications,
                                 SessionRepository sessionStore,
                                 PrintStream out,
                                 PrintStream err,
                                 AppConfig config) {
        this.sessions = sessions;
        this.modifications = modifications;
        this.sessionStore = sessionStore;
        this.out = out;
        this.queueCount = config.queueCount();
        this.queueCapacity = config.queueCapacity();
        this.shutdownTimeoutSeconds = config.shutdownTimeoutSeconds();
        this.assignedCounts = new int[queueCount];
        for (int i = 0; i < queueCount; i++) {
            queues.add(new LinkedBlockingQueue<>(queueCapacity));
        }
        this.log = loggerFor(err);
    }

    /**
     * A per-instance logger writing to the given stream, so tests can
     * capture warnings and production output still goes to STDERR.
     * A shared static logger would accumulate handlers across
     * instances; the identity-based name avoids that.
     */
    private static Logger loggerFor(PrintStream err) {
        Logger logger = Logger.getLogger(
                AsyncCommandProcessor.class.getName() + "@" + System.identityHashCode(err));
        logger.setUseParentHandlers(false);
        logger.setLevel(Level.ALL);
        Handler handler = new Handler() {
            @Override
            public synchronized void publish(LogRecord record) {
                if (!isLoggable(record)) {
                    return;
                }
                err.println(record.getLevel() + ": " + record.getMessage());
                err.flush();
            }

            @Override
            public void flush() {
                err.flush();
            }

            @Override
            public void close() {
                // The stream is owned by the caller; never close it here.
            }
        };
        handler.setLevel(Level.ALL);
        logger.addHandler(handler);
        return logger;
    }

    /** Start all worker threads. */
    public void start() {
        for (int i = 0; i < queueCount; i++) {
            final int index = i;
            Thread worker = new Thread(() -> workerLoop(index), "worker-" + index);
            workers.add(worker);
            worker.start();
        }
    }

    /** Number of worker queues. */
    public int queueCount() {
        return queueCount;
    }

    /** Capacity of each worker queue. */
    public int queueCapacity() {
        return queueCapacity;
    }

    /** Queue currently assigned to a user, or -1 if not yet assigned. */
    public int assignedQueue(String userId) {
        Integer index = routing.get(userId);
        return index == null ? -1 : index;
    }

    /** Current size of each worker queue (approximate, for tests/metrics). */
    public int[] queueSizes() {
        int[] sizes = new int[queueCount];
        for (int i = 0; i < queueCount; i++) {
            sizes[i] = queues.get(i).size();
        }
        return sizes;
    }

    /**
     * Route a command to its queue and enqueue it. This method is the
     * single router: callers must use one producer thread (in
     * production the STDIN reader).
     *
     * <p>Only the routing decision is synchronised (see
     * {@link #route}); the blocking {@code put()} happens outside
     * any lock. Holding a lock across a blocking queue operation
     * would deadlock shutdown: a router blocked in {@code put()}
     * on a full queue (stuck worker) holds the monitor, and the
     * shutdown hook's {@code requestShutdown()} needs that same
     * monitor to broadcast {@code EXIT()} — neither side can ever
     * proceed. With the lock split, the hook can always broadcast
     * {@code EXIT()} and the JVM can halt once the hook returns,
     * even while the router is still blocked in {@code put()}.</p>
     *
     * <p>Enqueueing blocks while the target queue is full (backpressure)
     * and never drops a command. {@code STATS()} waits for the global
     * barrier before printing; {@code EXIT()} is broadcast to every
     * queue.</p>
     *
     * <p>One documented race remains: a command that is already
     * mid-submit when shutdown starts can land behind the
     * {@code EXIT()} marker in its queue and never be processed.
     * That is <b>not</b> equivalent to the "command ignored,
     * processor is shutting down" case: an ignored command is
     * never enqueued, while this one is enqueued and then lost
     * — and until recently nobody found out. It is a real loss
     * of an in-flight command, acceptable only because shutdown
     * was already in progress (an emergency shutdown may lose
     * a command that was racing it), and it is now explicit
     * instead of silent: the worker that takes {@code EXIT()}
     * drains whatever is left behind the marker and logs it on
     * STDERR (see {@link #workerLoop}). Fully preventing it
     * would require holding a lock across the blocking
     * {@code put()} — which deadlocks shutdown again — or an
     * atomic "put if not closed", which {@link BlockingQueue}
     * does not offer.</p>
     */
    public void submit(Command command) {
        if (!running && !(command instanceof Command.Exit)) {
            log.warning("command ignored, processor is shutting down: " + command);
            return;
        }
        try {
            switch (command) {
                case Command.Login login -> enqueueTo(route(login.userId()), login);
                case Command.Logout logout -> enqueueTo(route(logout.userId()), logout);
                case Command.DataModify modify -> enqueueTo(route(modify.userId()), modify);
                // Invalid lines have no user; queue 0 logs them in order.
                case Command.Invalid invalid -> enqueueTo(0, invalid);
                case Command.Stats ignored -> printStatsAfterBarrier();
                case Command.Exit ignored -> broadcastExit();
                case Command.Barrier barrier -> enqueueTo(0, barrier);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while submitting command", e);
        }
    }

    /**
     * Idempotent shutdown request, e.g. from a JVM shutdown hook.
     * Broadcasts {@code EXIT()} to every queue if not already done.
     */
    public void requestShutdown() {
        shutdownRequested.set(true);
        submit(new Command.Exit());
    }

    /**
     * Signal that shutdown was requested, without broadcasting
     * {@code EXIT()} yet. The router (STDIN reader) uses this to
     * drain lines that are already available in STDIN before it
     * submits {@code EXIT()} itself: a hook that broadcast EXIT
     * immediately and closed STDIN would discard commands still
     * sitting unread in the pipe, and commands the router submits
     * afterwards would be dropped as "shutting down".
     */
    public void prepareShutdown() {
        shutdownRequested.set(true);
    }

    /** Whether shutdown was requested (by {@link #prepareShutdown} or {@link #requestShutdown}). */
    public boolean isShutdownRequested() {
        return shutdownRequested.get();
    }

    /** Whether the processor is still accepting and dispatching commands. */
    public boolean isRunning() {
        return running;
    }

    /**
     * Wait until all worker threads have finished.
     *
     * <p>The timeout is shared by all workers within each phase: one
     * deadline for draining, then — after interrupting the workers
     * still alive — one deadline for them to die. Waiting per worker
     * would multiply the timeout by the worker count (8 workers x
     * 10 s x 2 phases = 160 s for a configured 10 s timeout), so
     * the total wait here is at most two timeouts, not one per
     * worker.</p>
     *
     * @return {@code true} if every worker terminated, {@code false}
     *         if at least one is still alive after both phases.
     *         Callers must handle {@code false} explicitly: closing
     *         the database under a still-running worker can fail
     *         its in-flight write, but not closing at all would
     *         leave non-daemon workers hanging the JVM forever.
     *         The intended policy is to log the forced shutdown
     *         loudly and close anyway — see {@code Main}.
     */
    public boolean awaitTermination() throws InterruptedException {
        joinAll(System.nanoTime() + TimeUnit.SECONDS.toNanos(shutdownTimeoutSeconds));
        for (Thread worker : workers) {
            if (worker.isAlive()) {
                worker.interrupt();
            }
        }
        joinAll(System.nanoTime() + TimeUnit.SECONDS.toNanos(shutdownTimeoutSeconds));
        for (Thread worker : workers) {
            if (worker.isAlive()) {
                return false;
            }
        }
        return true;
    }

    /** Join every worker until the shared deadline, then give up on the rest. */
    private void joinAll(long deadlineNanos) throws InterruptedException {
        for (Thread worker : workers) {
            long remaining = deadlineNanos - System.nanoTime();
            if (remaining <= 0) {
                return;
            }
            // Two-arg join: toMillis() alone would truncate a
            // sub-millisecond remainder to 0, and join(0) waits
            // forever instead of returning.
            worker.join(remaining / 1_000_000, (int) (remaining % 1_000_000));
        }
    }

    /**
     * Sticky assignment, created only here, in the router, at enqueue
     * time. Picks the least-loaded queue by
     * {@code queue.size() + assignedUsers}; ties go to the lowest index.
     *
     * <p>Synchronised: this is the only place that touches the
     * routing map and the assigned-user counts, and it is also the
     * only lock {@link #submit} needs — the blocking {@code put()}
     * that follows it runs outside this lock (see {@link #submit}).</p>
     */
    private synchronized int route(String userId) {
        Integer existing = routing.get(userId);
        if (existing != null) {
            return existing;
        }
        int best = 0;
        int bestLoad = Integer.MAX_VALUE;
        for (int i = 0; i < queueCount; i++) {
            int load = queues.get(i).size() + assignedCounts[i];
            if (load < bestLoad) {
                bestLoad = load;
                best = i;
            }
        }
        routing.put(userId, best);
        assignedCounts[best]++;
        return best;
    }

    private void enqueueTo(int queueIndex, Command command) throws InterruptedException {
        queues.get(queueIndex).put(command);
    }

    /** Send a barrier to every queue, wait for all workers to drain, then print. */
    private void printStatsAfterBarrier() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(shutdownTimeoutSeconds);
        CountDownLatch drained = new CountDownLatch(queueCount);
        boolean allEnqueued = true;
        for (int i = 0; i < queueCount; i++) {
            long remaining = deadline - System.nanoTime();
            // Time-limited offer, never a blocking put: with a stuck
            // worker and a full queue, put() would block forever and
            // the await() timeout below would never even start.
            // Markers already enqueued before a failure are harmless:
            // the workers process them later and count down a latch
            // nobody waits on any more.
            if (remaining <= 0
                    || !queues.get(i).offer(new Command.Barrier(drained),
                            remaining, TimeUnit.NANOSECONDS)) {
                allEnqueued = false;
                break;
            }
        }
        boolean allDrained = false;
        if (allEnqueued) {
            long remaining = deadline - System.nanoTime();
            if (remaining > 0) {
                allDrained = drained.await(remaining, TimeUnit.NANOSECONDS);
            }
        }
        if (!allDrained) {
            // Never print a partial snapshot as valid STATS: the
            // user can run STATS() again once the workers recover.
            log.warning("STATS barrier timed out; statistics not printed");
            return;
        }
        out.println(sessions.snapshot().format());
        out.flush();
    }

    private void broadcastExit() throws InterruptedException {
        if (!exitSent.compareAndSet(false, true)) {
            return;
        }
        running = false;
        // Same time-limited offer as the barrier: a blocking put()
        // here could hang shutdown forever on a stuck worker with
        // a full queue. A worker that never receives EXIT is
        // interrupted by awaitTermination() instead.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(shutdownTimeoutSeconds);
        for (int i = 0; i < queueCount; i++) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0
                    || !queues.get(i).offer(new Command.Exit(),
                            remaining, TimeUnit.NANOSECONDS)) {
                log.warning("could not enqueue EXIT to queue " + i
                        + " within timeout; worker will be interrupted during shutdown");
            }
        }
    }

    private void workerLoop(int index) {
        BlockingQueue<Command> queue = queues.get(index);
        try {
            while (true) {
                Command command = queue.take();
                dispatch(command);
                if (command instanceof Command.Exit) {
                    reportStrandedCommands(index, queue, "behind EXIT()");
                    break;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warning("worker-" + index + " interrupted, shutting down");
            reportStrandedCommands(index, queue, "after interrupt");
        }
    }

    /**
     * Report commands stranded in the queue. Everything ahead of
     * {@code EXIT()} was already processed (FIFO), so whatever is
     * still queued when the worker takes {@code EXIT()} was
     * enqueued while shutdown was already in progress and will
     * never be processed. The same holds for a worker dying on
     * interrupt: without this call a forced shutdown would lose
     * queued commands without naming how many. Drain and log
     * them on STDERR instead of losing them silently.
     *
     * <p>{@code where} says how the commands got stranded —
     * "behind EXIT()" on the normal path, "after interrupt"
     * on the forced path — because on the forced path
     * {@code EXIT()} was often never placed at all (its
     * {@code offer()} timed out on the full queue).</p>
     *
     * <p>A command whose {@code put()} completes after this
     * drain is still missed; that window is one {@code put()}
     * long and cannot be closed without holding a lock across
     * {@code put()}, which would deadlock shutdown again.</p>
     */
    private void reportStrandedCommands(int index, BlockingQueue<Command> queue, String where) {
        List<Command> stranded = drainStranded(queue);
        if (!stranded.isEmpty()) {
            log.warning("worker-" + index + " shutting down with "
                    + stranded.size() + " command(s) stranded " + where
                    + ", they will not be processed: " + stranded);
        }
    }

    /** Drain whatever is still queued (package-private for tests). */
    static List<Command> drainStranded(BlockingQueue<Command> queue) {
        List<Command> stranded = new ArrayList<>();
        queue.drainTo(stranded);
        return stranded;
    }

    /**
     * Dispatch one command on a worker thread.
     *
     * <p>Ordering rule: the database write goes first, the in-memory
     * {@link SessionService} is updated only if the write succeeded.
     * The other way round would leave memory and the database
     * diverged whenever a write fails — the user would look logged
     * in (or the modification counted) in this run, but a restart
     * restoring state from the database would show the opposite.</p>
     *
     * <p>The check-then-act in the branches below
     * ({@code isLoggedIn} followed by {@code login} /
     * {@code logout} / {@code recordModification}) is safe only
     * because of sticky routing: commands for one user are always
     * assigned to the same queue, so only this worker ever dispatches
     * commands for that user, and no other worker can change this
     * user's login state between the check and the update. If
     * routing ever stopped being sticky, this would have to become
     * a single atomic operation again.</p>
     */
    private void dispatch(Command command) {
        switch (command) {
            case Command.Login login -> {
                if (sessions.isLoggedIn(login.userId())) {
                    log.warning("user already logged in: " + login.userId());
                } else if (writeSafely(() -> sessionStore.setLoggedIn(login.userId(), true))) {
                    sessions.login(login.userId());
                }
            }
            case Command.Logout logout -> {
                if (!sessions.isLoggedIn(logout.userId())) {
                    log.warning("user not logged in, cannot log out: " + logout.userId());
                } else if (writeSafely(() -> sessionStore.setLoggedIn(logout.userId(), false))) {
                    sessions.logout(logout.userId());
                }
            }
            case Command.DataModify modify -> {
                if (!sessions.isLoggedIn(modify.userId())) {
                    log.warning("DATA_MODIFY ignored, user not logged in: " + modify.userId());
                } else if (writeSafely(() ->
                        modifications.recordModification(modify.userId(), Instant.now()))) {
                    // The database write succeeded, so this must
                    // succeed too: sticky routing guarantees no other
                    // worker can log this user out in between. If it
                    // ever returns false, the database holds a
                    // modification the in-memory state does not
                    // count — say so loudly instead of hiding it.
                    if (!sessions.recordModification(modify.userId())) {
                        log.warning("DATA_MODIFY recorded in database but user is "
                                + "no longer logged in, not counted in memory: "
                                + modify.userId());
                    }
                }
            }
            case Command.Stats ignored ->
                    // The router prints STATS after the barrier; a worker
                    // must never see one. Log and ignore defensively.
                    log.warning("unexpected STATS command reached a worker; ignored");
            case Command.Exit ignored -> {
                // Handled by the worker loop; nothing to do here.
            }
            case Command.Invalid invalid -> log.warning(
                    "invalid command ignored: '" + invalid.rawLine()
                            + "' (" + invalid.reason() + ")");
            case Command.Barrier barrier -> barrier.done().countDown();
        }
    }

    /**
     * Run a database write in the worker thread. A failed write must
     * not kill the worker or the app; it is logged and the worker
     * moves on to the next command.
     *
     * @return {@code true} if the write succeeded, {@code false} if
     *         it failed — the caller must not update in-memory state
     *         after a failed write, or memory and the database
     *         would diverge
     */
    private boolean writeSafely(Runnable write) {
        try {
            write.run();
            return true;
        } catch (RuntimeException e) {
            log.warning("database write failed: " + e.getMessage());
            return false;
        }
    }
}
