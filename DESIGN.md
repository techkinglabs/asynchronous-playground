# Design notes

How the v2 application works, and why it works that way. Written for the
job interview this project was built for: every decision below is a
trade-off, and the alternatives that were rejected are as informative as
the ones that were chosen.

## Architecture

```
STDIN ──► Main (router thread) ──► worker-0 ──► H2 (conn 0)
   │                              ├─► worker-1 ──► H2 (conn 1)
   │                              └─► worker-7 ──► H2 (conn 7)
   └─► STATS() / EXIT(): global barrier over all workers
```

- **Main** only reads STDIN, parses, and routes. It contains no
  business logic.
- **Router**: `AsyncCommandProcessor.submit()` is the only place that
  assigns users to queues, and it does so at enqueue time. There is
  exactly one router thread (the STDIN reader), so assignment and
  enqueue happen in input order.
- **Workers**: one thread per queue (`queue.count`, default 8). A worker
  owns its queue and its JDBC connection and writes to the database
  synchronously. There is no separate DB-writer executor.
- **SessionService**: thread-safe in-memory domain state
  (`ConcurrentHashMap` + `AtomicLong`, per-user striped locks).
- **Repositories**: `ModificationRepository` / `SessionRepository`
  interfaces, with in-memory implementations for tests and JDBC
  implementations for H2.

## Why a single router thread?

The first v2 sketch assigned a queue when a `LOGIN` was *processed*.
That has a race: `LOGIN(jozef)` can still be sitting in queue 3 while
`DATA_MODIFY(jozef)` arrives. The router has no assignment yet, so the
modify is either sent to a random queue (and processed before the
login) or dropped as "not logged in". Both are wrong.

Assigning at enqueue time, in the single router thread, removes the
race entirely: assignment and enqueue are one ordered step, and every
later command for the same user finds the assignment already there.

## Why sticky assignment (never deleted on LOGOUT)?

Routing and login state are two different things and are kept apart:

- routing: `userId -> queue`, owned only by the router, never deleted;
- session: logged in / logged out, owned by `SessionService`, changed
  by workers.

If the assignment were deleted on `LOGOUT`, a re-login could land the
user on a different queue while the old queue still holds unprocessed
commands from the previous session. A stale `DATA_MODIFY` from the old
session could then be processed *after* the new `LOGIN` and counted
for the new session. Sticky assignment makes re-login return to the
same queue, so input order is preserved across sessions. The cost is
a map entry per distinct user id — negligible for this application.

## Why least-loaded by queue size + assigned users?

Queue size alone is instantaneous and noisy: a burst of logins all
sees the same empty queue and piles onto it (herd effect). The
assigned-user count is stable, so `load = queue.size() +
assignedUsers` balances both the backlog and the population. It is a
heuristic, not a correctness property — correctness comes from
stickiness, the pick only affects balance. A hot user (one user doing
1000 modifies while others do 1) cannot be fixed by any per-user
assignment, because that user's commands must stay on one queue to
preserve order.

## Why a global barrier for STATS() and EXIT()?

With N queues, a snapshot taken from one queue would be partial.
The router therefore sends a `Barrier` marker to every queue and
waits until every worker has drained everything ahead of the marker.
Only then is the snapshot taken (STATS) or shutdown completed
(EXIT). The barrier is a consistent cut because the router is a
single producer: no new user command can be submitted between the
marker being enqueued to queue 0 and to queue N-1.

The wait is bounded: markers are enqueued with a time-limited
`offer()` under one shared deadline
(`shutdown.timeout.seconds`), never with a blocking `put()` — a
stuck worker with a full queue would otherwise hang the router
forever before the timeout even started. The barrier wait itself
holds no lock: `submit()` is not synchronised (only the routing
decision is), so a shutdown hook can broadcast `EXIT()`
concurrently while the router waits for the barrier. If the barrier does not complete in time,
`STATS()` is not printed at all (an error goes to STDERR
instead): printing the partial snapshot as valid statistics
would contradict the consistency the barrier exists for. The
user can simply run `STATS()` again once the workers recover.
The same bounded `offer()` is used for the `EXIT()` broadcast:
a worker that never receives `EXIT()` is interrupted by
`awaitTermination()` instead of hanging shutdown.

## Shutdown: EXIT(), EOF, and SIGTERM / Ctrl+C

`EXIT()` and EOF drain the same way, but a signal does not go
through the main thread at all. The JVM shutdown hook must
therefore do the draining itself — and it must do it in the
right order, or it loses commands in two different ways:

1. A hook that merely enqueues `EXIT()` and returns lets the JVM
   halt with commands still queued, and with H2 connections never
   cleanly closed, so even already-written data can be lost from
   the MVStore buffer. The hook must wait for the workers and
   close the database.
2. A hook that closes STDIN immediately discards commands still
   sitting unread in the pipe, and commands the router submits
   after `EXIT()` was broadcast are dropped as "shutting down".

So the hook first only *signals* shutdown (`prepareShutdown()`),
gives the reader 500 ms to drain lines already available in
STDIN, and only then closes STDIN to unblock it if it is still
waiting for input. Then it joins the main thread briefly (500 ms,
not the 10 s worker timeout — closing `System.in` does not
reliably unblock a thread blocked in `readLine()` on a pipe on
Linux, so waiting longer would make every SIGTERM take 10 s).
Only if the main thread is still stuck after that does the hook
force the same drain-and-stop path itself. A reader that is
still alive at that point is blocked on an empty pipe with
nothing left to drain, so the JVM can safely halt it after
the hook returns.

The hook is registered before the database is initialised and
the workers are started: a hook registered only after startup
would not exist at all if the signal arrived during database
initialisation or state restore. The processor and the database
are therefore reached through holders that are filled in as
startup proceeds, and the hook null-checks them — if the
processor was never created, no command was ever read, so there
is nothing to drain.

`awaitTermination()` shares one timeout across all workers in
each phase (drain, then die after interrupt): joining each
worker for the full timeout in turn would multiply it by the
worker count, so shutdown takes at most two timeouts in total.

One more shutdown race is not in the hook at all: by default H2
registers its own shutdown hook that closes the database when
the VM starts shutting down. That hook runs concurrently with
ours, so on SIGTERM it closed the database while the workers
were still draining — their writes failed with "Database is
already closed" (90121) or "open in exclusive mode" (90135)
and the modifications were lost. `Database.fileUrl()` therefore
sets `DB_CLOSE_ON_EXIT=FALSE`; the explicit
`closeWorkerConnections()` after `awaitTermination()` is the
only close.

`awaitTermination()` reports whether the workers really stopped:
it returns `true` only if every worker terminated. If it returns
`false`, the connections are still closed, but loudly and
deliberately: a worker stuck in a JDBC call does not respond to
`interrupt()`, and not closing at all would leave non-daemon
workers hanging the JVM forever. Closing may fail the worker's
in-flight write (which `writeSafely()` logs), so the forced
shutdown is reported on STDERR as a warning instead of passing
as a clean one. Never closing on `false` would trade a possibly
lost write for a guaranteed hang.

One more shutdown deadlock was in the router itself:
`submit()` used to be `synchronized` while the blocking
`put()` ran inside it. A router blocked in `put()` on a full
queue (stuck worker) held the monitor, and the shutdown hook's
`requestShutdown()` needed that same monitor to broadcast
`EXIT()` — neither side could ever proceed, not even SIGTERM.
Now only the routing decision is synchronised (the routing
map); the blocking `put()` runs outside any lock, so the hook
can always broadcast `EXIT()` and the JVM can halt once the
hook returns, even while the router is still blocked in
`put()`. The one race this leaves — a command mid-submit when
shutdown starts landing behind the `EXIT()` marker — is
documented in `AsyncCommandProcessor.submit()`. It is a real
loss, not an ignored command: an ignored command is never
enqueued, while this one is enqueued and never processed. It
is acceptable only because shutdown was already in progress,
and it is now explicit: the worker that takes `EXIT()` drains
whatever is left behind the marker and logs it on STDERR, so
the loss is reported instead of silent. A worker that dies on
interrupt does the same ("stranded after interrupt"). Only a
worker that never responds to interrupt at all — stuck forever
in a non-interruptible call — leaves its queue unreported; the
JVM then halts with the hook. (A command whose `put()`
completes after that drain is still missed; that window is
one `put()` long.)

## Why one H2 database with N connections, not N databases?

Each worker needs its own JDBC `Connection` because a connection is
not thread-safe. Giving each worker its own *database file* would
also do that, but it fragments the data: `STATS()` would need to
aggregate across N files, a restart would need to restore from N
files, and a user migrating queues would split their history.
One database, N connections (thread confinement) gives the same
parallel writes with one file, one schema and one query for `STATS()`.

## STATS: who appears, and the database path

- `modificationsPerUser` is the union of users who have ever
  modified anything and users who are currently logged in (with
  `0` if they have not modified yet). That is what README promises
  (`anna=0, jozef=2`): a logged-in user with no modifications is
  listed, a logged-out user with no modifications is not.
- `db.path` is a plain relative path in the user's mind, so H2's
  rule that an implicitly relative path (`data/db`) is rejected
  (error 90011) is normalised away in `Database.fileUrl()`:
  a bare relative path becomes `./data/db`. Absolute, `~/`,
  `./` and `../` paths are left alone.

## Why not 8 processes instead of 8 threads?

Running the single-threaded v1 eight times (scale-out) is a valid
pattern for stateless services, but not here: STDIN is a single
stream that would need a splitter in front, login state lives in
each process's memory, and `STATS()` would need to aggregate across
processes. Threads share memory cheaply; processes would need IPC
for the same result, plus 8x JVM overhead.

## Limitations, stated honestly

- A hot user still saturates one queue; per-user ordering forbids
  splitting them.
- The load metric is a heuristic; it predicts neither future
  activity nor the cost difference between a `LOGIN` and a
  `DATA_MODIFY` (a DB write).
- H2's single file is the ultimate bottleneck: 8 workers write in
  parallel, but the file and disk are shared. The speed-up on piped
  input was not measured, so no speed-up figure is claimed here;
  for a human typing at a console it is effectively 0x.
- `snapshot()` is per-user atomic; global consistency comes from
  the barrier, not from the snapshot itself.
- The router is a single thread. It is not a bottleneck for STDIN
  (parsing is cheap), but it is a single point of failure: if it
  dies, nothing is routed.
