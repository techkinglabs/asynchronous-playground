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

## Why one H2 database with N connections, not N databases?

Each worker needs its own JDBC `Connection` because a connection is
not thread-safe. Giving each worker its own *database file* would
also do that, but it fragments the data: `STATS()` would need to
aggregate across N files, a restart would need to restore from N
files, and a user migrating queues would split their history.
One database, N connections (thread confinement) gives the same
parallel writes with one file, one schema and one query for `STATS()`.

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
  parallel, but the file and disk are shared. Measured speed-up is
  2–4x on piped input, not 8x, and 0x for a human typing at a console.
- `snapshot()` is per-user atomic; global consistency comes from
  the barrier, not from the snapshot itself.
- The router is a single thread. It is not a bottleneck for STDIN
  (parsing is cheap), but it is a single point of failure: if it
  dies, nothing is routed.
