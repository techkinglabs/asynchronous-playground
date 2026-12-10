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

## Supported commands

| Command | Meaning |
|---|---|
| `LOGIN(user_id)` | Log in a user. A user who is already logged in cannot log in again (ignored, warning on STDERR). |
| `LOGOUT(user_id)` | Log out a user. A user who is not logged in cannot be logged out (ignored, warning on STDERR). |
| `DATA_MODIFY(user_id)` | Record one data modification for a logged-in user. Ignored when the user is not logged in. Multiple commands produce multiple entries. |
| `STATS()` | Print the number of currently logged-in users, the total number of modifications, and modifications per user. |
| `EXIT()` | Drain the queue, wait for pending database writes, then terminate gracefully. |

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

Producer-consumer, no frameworks:

- **Main** — only wires dependencies and starts the application. No business logic.
- **command** — `Command` is a sealed interface with records
  (`Login`, `Logout`, `DataModify`, `Stats`, `Exit`, `Invalid`).
  `CommandParser` is a pure function `String -> Command` with no I/O.
- **service** — `SessionService` is the thread-safe domain logic. State lives
  in a `ConcurrentHashMap` plus `AtomicLong` counters; there is no
  `synchronized` block over the whole map.
- **repository** — `ModificationRepository` / `SessionRepository` interfaces,
  with in-memory implementations for tests and JDBC implementations for H2.
- **async** — `AsyncCommandProcessor` owns the `LinkedBlockingQueue`,
  a single dispatcher thread (preserves per-user ordering, e.g. `LOGIN`
  before `DATA_MODIFY`) and a single-threaded database writer.
  Database writes are submitted via `CompletableFuture` and never block
  the dispatcher, except `STATS()` and `EXIT()`, which wait for pending
  writes first.

### Why a single dispatcher + a single database writer?

A JDBC `Connection` is not thread-safe, and two commands for the same user
must not overtake each other. One dispatcher guarantees ordering, one
database writer serialises persistence, and the in-memory state is still
fully thread-safe on its own, so it can be used and tested concurrently.

### Persistence

H2 embedded, file-based, accessed through plain JDBC only (no ORM).
Tables:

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
when not logged in, multiple modifications), JDBC repositories against
H2, the async processor end-to-end, and a concurrency test simulating
many users and commands from several threads with `CountDownLatch` and
an `ExecutorService`, verifying that no modification is lost.
