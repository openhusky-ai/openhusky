# `openhusky-session`

Append-only tree-structured session log, non-destructive compaction, shared state folding, and deterministic projection for **OpenHusky** (pure Java 21 + Jackson; zero JDBC, zero Spring, zero `openhusky-core`).

## Core Concepts

- **Storage-level Header (`SessionHeader`)**: Tracks format `version` (`CURRENT_FORMAT_VERSION = 1`), `tenantId`, `principalId`, `agentId`, `sessionKey`, `parentSessionId`/`parentEntryId`, and arbitrary `metadata`.
- **Single Source of Truth (`SessionEntry`)**: Immutable append-only tree nodes with `(id, parentId, timestamp)`:
  - `MessageEntry` — lossless `openhusky-ai` `Message` (`ThinkingBlock`, `ImageBlock`, `ToolCallBlock`, `ToolResultBlock`, `TokenUsage`, `StopReason`)
  - `CompactionEntry` — non-destructive summary anchor with `firstKeptEntryId`
  - `StatePatchEntry` — durable shared domain/UI state delta (AG-UI `STATE_DELTA` semantics; `null` value deletes a key)
  - `ModelChangeEntry` — provider/model/reasoning-effort switch record
  - `SessionInfoEntry` — append-only title & metadata updates
  - `CustomEntry` — plugin/extension state or branch summary (`modelVisible = true` projects as `UserMessage`)
- **Pluggable Storage (`SessionStore`)**:
  - `InMemorySessionStore` — per-session `ReentrantLock` in-memory tree store
  - `JsonlSessionStore` — pure `java.nio.file` single-file `<baseDir>/<sessionId>.jsonl` store with atomic `create`/`fork`, format version gate, and optional `lenientTrailingLine` crash recovery
  - Optional sibling module `openhusky-session-sqlite` provides `SqliteSessionStore` (SQLite WAL + FTS5 `unicode61`)
- **Deterministic Projection (`SessionProjector`)**: `SessionProjector.project(branch)` computes `SessionProjection(messages, state, title, activeModel)` in a single pass; `SessionProjector.deriveMessages(branch)` delegates to it.

## Quickstart

```java
SessionStore store = JsonlSessionStore.open(Path.of("data/sessions"));
store.create(SessionHeader.builder("s1").tenantId("acme").principalId("user-42").build());
store.append("s1", new SessionEntry.MessageEntry("e1", null, Instant.now(), Message.UserMessage.of("Hello")));
store.append("s1", new SessionEntry.MessageEntry("e2", "e1", Instant.now(), Message.AssistantMessage.text("Hi!")));

SessionProjection projection = SessionProjector.project(store.getActiveBranch("s1"));
String forkedId = store.fork("s1", "e1", "s1-branch");
```

## Testing

```bash
./mvnw -B -ntp test -pl core/openhusky-session
```
