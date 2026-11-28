# `husky-session`

Append-only tree-structured session log and deterministic message projection for **HuskyRuntimeAgent** (depends only on `husky-ai`).

## Core Concepts

- **Single Source of Truth (`SessionEntry`)**: Every model-visible fact is stored as an immutable tree node with `(id, parentId, timestamp)`:
  - `MessageEntry` — user, assistant, system, or tool messages
  - `CompactionEntry` — non-destructive summary anchor (historical entries remain intact for audit, replay, and pre-compaction forking)
  - `StatePatchEntry` — durable domain/UI state delta (aligned with AG-UI `STATE_DELTA`)
  - `CustomEntry` — extensible metadata entries
- **Pluggable Storage (`SessionStore`)**: Ships with thread-safe `InMemorySessionStore` supporting `append`, `getBranch`, `getActiveBranch`, and `fork`. (Planned next: `JsonlSessionStore` and `SqliteSessionStore`.)
- **Deterministic Projection (`SessionProjector.deriveMessages`)**: Walks from the latest `CompactionEntry` forward to reconstruct exact model-visible `List<Message>`.

## Quickstart

```java
SessionStore store = new InMemorySessionStore();
store.append("s1", new SessionEntry.MessageEntry("e1", null, Instant.now(), Message.UserMessage.of("Hello")));
store.append("s1", new SessionEntry.MessageEntry("e2", "e1", Instant.now(), Message.AssistantMessage.text("Hi!")));

List<Message> modelHistory = SessionProjector.deriveMessages(store.getActiveBranch("s1"));
String forkedSessionId = store.fork("s1", "e1", "s1-branch");
```

## Testing

```bash
./mvnw -B -ntp test -pl husky-session
```
