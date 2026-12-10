# asynchronous-playground

Java application without using any application framework. It reads commands
from STDIN and processes them asynchronously into an embedded H2 database.

## Requirements

- Java 25 LTS
- Maven 3.9+

## Build and test

```bash
mvn test
mvn package
```

## Run

```bash
java -jar target/asynchronous-playground-1.0.0.jar
```

The database file defaults to `./data/playground`. Pass a different base
path as the first argument, e.g.:

```bash
java -jar target/asynchronous-playground-1.0.0.jar ./data/my-playground
```

Type commands, one per line. `STDOUT` is reserved for `STATS()` output,
warnings and errors go to `STDERR`, so the application stays scriptable.
`EXIT()`, EOF on STDIN, and Ctrl+C / SIGTERM all drain the queues and
wait for pending database writes before terminating.

## Configuration

`src/main/resources/application.properties`, overridable with JVM system
properties (`-Dqueue.count=4`) and with the first command-line argument
for `db.path`:

| Key | Default | Meaning |
|---|---|---|
| `queue.count` | `8` | Number of worker queues (and worker threads). |
| `queue.capacity` | `1000` | Capacity of each worker queue. The router blocks when a queue is full (backpressure) instead of dropping commands. |
| `db.path` | `./data/playground` | H2 database base path, without extension. |
| `shutdown.timeout.seconds` | `10` | Seconds to wait for the STATS barrier and for worker shutdown. |

## Supported commands

| Command | Meaning |
|---|---|
| `LOGIN(user_id)` | Log in a user. A user who is already logged in cannot log in again (ignored, warning on STDERR). |
| `LOGOUT(user_id)` | Log out a user. A user who is not logged in cannot be logged out (ignored, warning on STDERR). |
| `DATA_MODIFY(user_id)` | Record one data modification for a logged-in user. Ignored when the user is not logged in. Multiple commands produce multiple entries. |
| `STATS()` | Print the number of currently logged-in users, the total number of modifications, and modifications per user. If the barrier does not complete within the timeout, nothing is printed and an error goes to STDERR instead of partial statistics. |
| `EXIT()` | Drain all queues, wait for pending database writes, then terminate gracefully. |

`user_id` is any non-empty string without spaces and is case-sensitive
(`Jozef` and `jozef` are different users). Invalid commands are logged to
`STDERR` and never stop or block the application.

### Example session

```
LOGIN(jozef)
DATA_MODIFY(jozef)
DATA_MODIFY(jozef)
LOGIN(anna)
STATS()
EXIT()
```

`STATS()` prints:

```
STATS:
loggedInUsers: 2
totalModifications: 2
modificationsPerUser: anna=0, jozef=2
```

## Architecture

Producer-consumer with a dynamic queue load balancer, no frameworks:

- **Main** — only wires dependencies and starts the application. No business logic.
- **config** — `AppConfig` loads `application.properties` with plain
  `java.util.Properties` and validates every value.
- **command** — `Command` is a sealed interface with records
  (`Login`, `Logout`, `DataModify`, `Stats`, `Exit`, `Invalid`, plus
  the internal `Barrier` marker). `CommandParser` is a pure function
  `String -> Command` with no I/O.
- **service** — `SessionService` is the thread-safe domain logic. State lives
  in a `ConcurrentHashMap` plus `AtomicLong` counters; login, logout
  and record-modification are atomic per user under a striped lock,
  so a modification can never slip in between a `LOGOUT` check and
  its increment.
- **repository** — `ModificationRepository` / `SessionRepository` interfaces,
  with in-memory implementations for tests and JDBC implementations for H2.
- **async** — `AsyncCommandProcessor` is the router + workers. The STDIN
  reader thread routes each command at enqueue time to one of N
  bounded queues; each queue has its own worker thread. Routing is
  sticky (a user stays on the same queue for the lifetime of the
  process, across logouts and re-logins), and new users are assigned
  to the least-loaded queue by `queue.size() + assignedUsers`.
  `STATS()` and `EXIT()` are global barriers: the router sends a
  marker to every queue and waits — at most
  `shutdown.timeout.seconds` in total — until all workers have
  drained everything ahead of it. If the barrier does not complete
  in time, `STATS()` is not printed and an error goes to STDERR.

### Why a router + N queues, and why sticky?

A JDBC `Connection` is not thread-safe, and two commands for the same user
must not overtake each other. One queue per user-group preserves
ordering while different users run in parallel. The router must assign
at enqueue time — assigning at processing time would let a
`DATA_MODIFY` arrive before its `LOGIN` has been assigned — and the
assignment must be sticky, otherwise a re-login could move a user to
another queue while the old queue still holds commands from the
previous session. See `DESIGN.md` for the full trade-off discussion,
including why this uses one H2 database with one connection per
worker instead of N databases, and why not N processes.

### Persistence

H2 embedded, file-based, accessed through plain JDBC only (no ORM).
Each worker thread owns and reuses exactly one connection
(thread confinement); the connection is never shared and never opened
fresh per write. Tables:

```sql
users(user_id VARCHAR PRIMARY KEY, logged_in BOOLEAN NOT NULL)
modifications(id BIGINT AUTO_INCREMENT PRIMARY KEY,
              user_id VARCHAR NOT NULL,
              created_at TIMESTAMP NOT NULL)
```

On startup the application restores the logged-in users and the
modification counts from the database.

## Tests

```bash
mvn test
```

Covered: command parsing (including invalid input), `SessionService`
(duplicate login, logout of a non-logged-in user, modification ignored
when not logged in, multiple modifications), the atomicity fix
(modifications counted exactly when accepted under concurrent
login/logout), JDBC repositories against H2, router behaviour (sticky
assignment, least-loaded pick, re-login ordering), the STATS barrier
across queues, bounded-queue backpressure, configuration validation,
the async processor end-to-end, a concurrency test simulating many
users and commands from several threads, and a real end-to-end test
that pipes commands into `Main` and runs it twice against the same
H2 file to verify restart persistence.
