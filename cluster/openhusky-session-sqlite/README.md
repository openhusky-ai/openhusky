# `openhusky-session-sqlite`

Optional SQLite + FTS5 persistence backend (`SqliteSessionStore`) for `openhusky-session` (depends only on `openhusky-session` and `org.xerial:sqlite-jdbc`; zero Spring, zero HikariCP, zero `openhusky-core`).

## Features

- **SQLite WAL Mode**: `SqliteSessionStore.open(Path)` configures `journal_mode=WAL`, `synchronous=NORMAL`, `busy_timeout=5000`, and `foreign_keys=ON`.
- **External `DataSource` Support**: `SqliteSessionStore.fromDataSource(DataSource)` integrates cleanly with any external connection pool (e.g., HikariCP).
- **Schema Version Gate**: Enforces `PRAGMA user_version = 1`; databases with `user_version > 1` fail fast with `SessionFormatException`.
- **Transactional FTS5 Search**: Maintains `sessions`, `session_entries` (`ON DELETE CASCADE`), and `session_entries_fts` (`unicode61`) in a single transaction across `append`, `fork`, and `delete`.

## Quickstart

```java
try (SqliteSessionStore store = SqliteSessionStore.open(Path.of("data/sessions.db"))) {
    store.append("s1", new SessionEntry.MessageEntry("e1", null, Instant.now(), Message.UserMessage.of("Find running shoes")));
    List<SessionSummary> hits = store.list(SessionQuery.builder().textQuery("running").build());
}
```

## Testing

```bash
./mvnw -B -ntp test -pl cluster/openhusky-session-sqlite
```
