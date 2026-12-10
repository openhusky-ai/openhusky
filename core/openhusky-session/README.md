# `openhusky-session`

Append-only tree-structured session log, non-destructive compaction, deeply frozen shared state folding, same-session profile handoff records, and deterministic projection for **OpenHusky** (pure Java 17+ + Jackson; zero JDBC, zero Spring, zero `openhusky-core`).

## Maven Coordinates

```xml
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-session</artifactId>
    <version>0.7.0</version>
</dependency>
```

*(Transitively included by `openhusky-core`. Version managed by `dev.openhusky:openhusky-bom:0.7.0`.)*

## Core Concepts

- **Storage-level Header (`SessionHeader`)**: Tracks format `version` (`CURRENT_FORMAT_VERSION = 1`), `tenantId`, `principalId`, `agentId`, `sessionKey`, `parentSessionId`/`parentEntryId`, and arbitrary `metadata`.
- **Single Source of Truth (`SessionEntry`)**: Immutable append-only tree nodes with `(id, parentId, timestamp)`:
  - `MessageEntry` — lossless `openhusky-ai` `Message` (`ThinkingBlock`, `ImageBlock`, `DocumentBlock`, `ToolCallBlock`, `ToolResultBlock`, `TokenUsage`, `StopReason`)
  - `CompactionEntry` — non-destructive summary anchor with `firstKeptEntryId`
  - `StatePatchEntry` — durable shared domain/UI state delta (AG-UI `STATE_DELTA` semantics; `null` value deletes a key)
  - `ModelChangeEntry` — provider/model/reasoning-effort switch record
  - `ProfileChangeEntry` — zero-DDL same-session `AgentProfile` handoff record (`fromProfileId`, `toProfileId`, `reason`, `sticky`) (RFC-025)
  - `ApprovalGrantEntry` & `PendingApprovalEntry` — cluster-wide `APPROVE_SESSION` grants & zero-secret HITL suspension checkpoints (RFC-014)
  - `SessionInfoEntry` — append-only title & metadata updates
  - `CustomEntry` — plugin/extension state or branch summary (`modelVisible = true` projects as `UserMessage`)
- **Deep Snapshot Immutability (`StateSnapshotFreezer`, RFC-020)**: Recursively freezes nested `Map`/`List`/`Set` state values inside `BranchSnapshot` and `SessionProjection` so concurrent `PARALLEL_SAFE` or eager tools can never mutate shared state snapshots.
- **Pluggable Storage (`SessionStore`)**:
  - `InMemorySessionStore` — per-session `ReentrantLock` in-memory tree store
  - `JsonlSessionStore` — pure `java.nio.file` single-file `<baseDir>/<sessionId>.jsonl` store with atomic `create`/`fork`, format version gate, and optional `lenientTrailingLine` crash recovery
  - Fenced/CAS writes (`appendToLeafIfMatch`, `appendToLeafFenced`, `StaleSessionWriteException`) and O(window) `ActiveSessionWindow` + materialized `SessionHead`
  - Optional sibling modules: `openhusky-session-sqlite` (SQLite WAL + FTS5) and `openhusky-session-jdbc` (PostgreSQL / MySQL / H2 + extensible `SqlDialect` SPI)
- **Deterministic Projection (`SessionProjector`)**: `SessionProjector.project(branch)` computes `SessionProjection(messages, state, title, activeModel, activeProfile, ...)` in a single pass.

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
