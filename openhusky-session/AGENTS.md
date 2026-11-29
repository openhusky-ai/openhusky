# AGENTS.md — `husky-session`

Module-specific invariants for the append-only session tree & persistence SPI (`io.github.huskyruntime.session`).

## 1. Non-Negotiable Architecture & Dependency Invariants

1. **Zero JDBC / Zero SQLite / Zero Framework**:
   - `husky-session` MUST ONLY depend on `husky-ai`, Jackson (`jackson-databind`, `jackson-datatype-jsr310`), and `slf4j-api`.
   - NEVER import `java.sql.*`, `javax.sql.*`, `org.sqlite.*`, Spring, Reactor, or `husky-core` inside `husky-session`.
   - Optional JDBC/SQLite storage lives strictly in the sibling `husky-session-sqlite` module.
2. **Single Polymorphic SPI**:
   - Keep `SessionStore` as the ONLY polymorphic interface in `husky-session`. Model types and codecs stay flat `final` classes, `record`s, or `sealed interface`s.
3. **Virtual-Thread Safety**:
   - Use per-session `ReentrantLock`s (NEVER `synchronized` blocks wrapping disk or DB I/O).

## 2. Session Tree, Codec & Fail-Closed Invariants

1. **Append-Only Tree Integrity**:
   - `setLeaf(sessionId, leafEntryId)` moves the active branch pointer without deleting or mutating existing nodes.
   - `CompactionEntry` MUST remain non-destructive; historical nodes stay queryable via `getAllEntries` and forkable via `fork`.
   - `StatePatchEntry` folding MUST support `null` values as key deletion (never replace `patch` with `Map.copyOf`, which rejects `null` values).
2. **Lossless Jackson MixIns (`SessionJsonCodec`)**:
   - Keep `husky-ai` domain classes untouched by Jackson annotations; register all polymorphic MixIns inside `SessionJsonCodec`.
   - Preserve `ThinkingBlock(signature, redacted)`, `ImageBlock(mediaType, base64Data, url)`, `ToolCallBlock(thoughtSignature)`, `ToolResultBlock(isError)`, `TokenUsage` cache fields, and `null` map values in `StatePatchEntry.patch`.
3. **Fail-Closed Version & Path Validation**:
   - Validate `sessionId` via `SessionHeader.requireSafeSessionId(...)` to reject `/`, `\`, `..`, and control characters with `SessionCorruptionException`.
   - Reject persisted formats newer than `SessionHeader.CURRENT_FORMAT_VERSION` (`1`) with `SessionFormatException`.
