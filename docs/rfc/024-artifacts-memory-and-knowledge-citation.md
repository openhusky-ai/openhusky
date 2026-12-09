# RFC-024: `ArtifactStore` (Multi-Pod Offload), Minimal Long-Term `MemoryStore`, and Standardized `KnowledgeRetriever` & Citations

- **Status**: Implemented (Accepted on `0.6.1-SNAPSHOT`)
- **Target Version**: `0.8.0` (developing on `0.6.1-SNAPSHOT`, Wave 2 / P1 Kickoff)
- **Affected Modules**:
  - `core/openhusky-core` (`dev.openhusky.core.artifact.*`, `dev.openhusky.core.memory.*`, `dev.openhusky.core.knowledge.*`, `OutputOffloadToolInterceptor`, `ArchitectureGuardrailTest`)
  - `cluster/openhusky-session-jdbc` (`SqlDialect`, `JdbcDialect` — additive `default String binaryTypeSql()` hook, 100% compatible)
  - `cluster/openhusky-cluster-jdbc` (`JdbcArtifactStore`, `JdbcMemoryStore`, `JdbcClusterSchema`, `META-INF/openhusky/sql/{,postgresql/,mysql/}V4__openhusky_artifacts_and_memory.sql`)
  - `integrations/openhusky-spring-boot-starter` (`OpenHuskyProperties`, `OpenHuskyJdbcArtifactMemoryAutoConfiguration`, `OpenHuskyAutoConfiguration`, `AutoConfiguration.imports`)
- **Hard Invariants (Enforced by ArchUnit)**:
  - **Zero new Maven dependencies across the entire repository**: `openhusky-core`, `openhusky-session-jdbc`, `openhusky-cluster-jdbc`, and `openhusky-spring-boot-starter` add **0** third-party artifacts.
  - **Microkernel Restraint**: `openhusky-core` MUST NEVER include a `VectorStore`, `EmbeddingModel` SDK, PDF/ETL chunker, Mem0/Zep client, S3 SDK, `java.sql.*`, Spring, Reactor, Netty, or `TransmittableThreadLocal`.
  - **JDK 17 Compilation Baseline + Automatic JDK 21+ Virtual Threads**: All concurrency routes through `HuskyExecutors` + `ReentrantLock` (zero `synchronized` across blocking I/O; zero direct JDK 18–21+ APIs).
  - **Fail-Closed Multi-Tenant Security**: `ArtifactScope`, `MemoryScope`, and `KnowledgeRequest` derive `tenantId`, `principalId`, and `sessionId` strictly from `ToolContext` / `EventContext` — LLMs can NEVER forge tenant/principal/session identifiers, and host filesystem paths are NEVER leaked to LLMs.
  - **100% Backward Compatibility**: All existing `OutputOffloadToolInterceptor` factories (`inMemory(int)`, `spillingTo(Path, int)`), `SqlDialect` custom implementations, `JdbcClusterSchema` methods, and Spring Boot Starter applications (including existing `openhusky.cluster.mode=jdbc` deployments with V1–V3 tables) continue compiling and running unchanged.

---

## 1. Motivation & Problem Statement

As the first Wave 2 (P1) RFC following the Wave 1 enterprise foundation (RFC-020 ~ RFC-023), RFC-024 closes three recurring production gaps for multi-Pod, multi-tenant business agents without bloating OpenHusky's microkernel:

1. **Broken Multi-Pod Tool Output Offloading & Host Path Leakage (`OutputOffloadToolInterceptor`)**:
   - Today, `OutputOffloadToolInterceptor.inMemory(maxInlineChars)` (the default in `OpenHuskyAutoConfiguration`) silently **drops** omitted tool output characters with no way for the LLM to paginate back through them.
   - `OutputOffloadToolInterceptor.spillingTo(Path, maxInlineChars)` writes to local container disk and embeds the raw host filesystem path (`full output saved to /var/tmp/...`) directly into the `ToolResult` text and `details.offloadPath`. In Kubernetes multi-Pod deployments (RFC-014), the next turn or HITL resume frequently lands on a different Pod where that local file does not exist — and exposing raw host paths to LLMs/clients violates container security hygiene.
   - OpenHusky needs a minimal, tenant-scoped `ArtifactStore` SPI + paginated `ArtifactToolkit` (`read_artifact` / `list_artifacts`) + zero-middleware `JdbcArtifactStore` so oversized tool outputs and generated files seamlessly survive Pod failover.

2. **Missing Cross-Session Long-Term Memory Primitive (`MemoryStore`)**:
   - `SessionStore` persists single-conversation history and `StatePatchEntry` state, but production assistants routinely need lightweight cross-session user preferences, domain facts, and agent working memories scoped cleanly to `(tenantId, principalId, agentId, namespace)` with GDPR erasure support.
   - Pulling a full vector database or Mem0 SDK into `openhusky-core` would violate OpenHusky's zero-framework microkernel design, while injecting unbounded memory summaries into the system prompt on every turn destroys Anthropic/OpenAI Prompt Cache hit rates.
   - OpenHusky needs a lean, key-idempotent `MemoryStore` SPI + `InMemoryMemoryStore` + zero-middleware `JdbcMemoryStore` + on-demand `MemoryToolkit` (preserving Prompt Cache) + asynchronous `AsyncMemoryIngestionListener` for custom background extraction.

3. **Unstandardized RAG Retrieval & Citation Attribution (`KnowledgeRetriever` + `Citation`)**:
   - Teams integrating Spring AI `VectorStore`, LangChain4j `ContentRetriever`, Elasticsearch, or internal enterprise search engines repeatedly hand-roll ad-hoc retrieval tools, forget to propagate `Principal` (causing cross-tenant RAG leakage), and invent incompatible JSON shapes for frontend citation cards.
   - `openhusky-core` already propagates `ToolResult.details` end-to-end into `AgentEvent.ToolCallFinished.details`, `AgUiEvent.ToolCallResult.metadata.details`, `ToolMessage.metadata.toolDetails` (`SessionJsonCodec`), and `openhusky-eval` (`ActiveTrajectory` / `ReplayToolInterceptor` / `DefaultSensitiveKeyRedactor`).
   - A razor-sharp `< 300 LOC` `dev.openhusky.core.knowledge` SPI + `KnowledgeToolkit` standardizes `Principal`-enforced retrieval and canonical `citations` details with **zero changes** to `openhusky-agui`, `openhusky-session`, or `openhusky-eval`.

### Architectural Four-Quadrant Boundary

- **Microkernel Built-ins (`core/openhusky-core`, 0 new deps)**:
  - `dev.openhusky.core.artifact`: `ArtifactStore` SPI, `ArtifactScope`, `ArtifactVisibility`, `ArtifactMetadata`, `ArtifactPutRequest`, `ArtifactListQuery`, `ArtifactSlice`, `ArtifactException`, `ArtifactTooLargeException`, `InMemoryArtifactStore`, `LocalFileArtifactStore`, `ArtifactToolkit`.
  - `dev.openhusky.core.memory`: `MemoryStore` SPI, `MemoryScope`, `MemoryPutRequest`, `MemoryRecord`, `MemoryQuery`, `InMemoryMemoryStore`, `MemoryToolkit`, `MemoryExtractor`, `AsyncMemoryIngestionListener`.
  - `dev.openhusky.core.knowledge` (`< 300 LOC`): `KnowledgeRetriever` (`@FunctionalInterface`), `KnowledgeRequest`, `KnowledgeChunk`, `Citation`, `KnowledgeToolkit`.
  - `OutputOffloadToolInterceptor`: upgraded with `spillingTo(ArtifactStore, int)` and builder options (100% backward compatible).
- **Zero-Middleware Multi-Pod JDBC (`cluster/openhusky-cluster-jdbc` + `SqlDialect`, 0 new deps)**:
  - `JdbcArtifactStore` (with `maxObjectBytes` guardrail) + `JdbcMemoryStore` + `V4__openhusky_artifacts_and_memory.sql` (root, `postgresql/`, `mysql/`).
- **Optional Spring Boot Starter Auto-Wiring (`integrations/openhusky-spring-boot-starter`, 0 new deps)**:
  - Opt-in `openhusky.artifact.*`, `openhusky.memory.*`, `openhusky.knowledge.*` properties + automatic bean-driven wiring for single-agent and multi-agent registries.
- **Deliberately Out of Scope (Wave 3 Outer-Ring / Caller SPI)**:
  - S3/OSS/GCS `ArtifactStore` (`extensions/openhusky-artifact-s3`), Mem0/pgvector `MemoryStore` (`extensions/openhusky-memory-mem0`), `EmbeddingModel` SPI, PDF/HTML ETL & chunking pipelines, and `VectorStore` implementations.

---

## 2. High-Level Architecture Overview

```text
┌──────────────────────────────────────────────────────────────────────────────────────────┐
│ core/openhusky-core (Zero-Framework, Pure JDK 17+, 0 New Dependencies)                   │
│                                                                                          │
│  [1. Artifacts — dev.openhusky.core.artifact]                                            │
│    OutputOffloadToolInterceptor.spillingTo(ArtifactStore, maxInlineChars)                │
│      ├─ Exceeds maxInlineChars? -> store via ArtifactScope.forSession(principal, sess)   │
│      ├─ Returns head+tail preview + opaque artifactId + read_artifact hint (NO host path)│
│      └─ Writes {truncated, originalChars, artifactId, artifactName, artifactByteSize}    │
│    ArtifactStore SPI ◄── InMemoryArtifactStore (bounded LRU + TTL, ReentrantLock)        │
│                      ◄── LocalFileArtifactStore (opaque ID, atomic write, sidecar JSON)  │
│    ArtifactToolkit   ──► read_artifact (UTF-8 slice pagination) & list_artifacts         │
│                          (both PARALLEL_SAFE, readOnly=true, scope strictly from ctx)    │
│                                                                                          │
│  [2. Long-Term Memory — dev.openhusky.core.memory]                                       │
│    MemoryStore SPI   ◄── InMemoryMemoryStore (token/CJK + tag + recency, ReentrantLock)  │
│    MemoryToolkit     ──► memory_recall (PARALLEL_SAFE, readOnly=true)                    │
│                          memory_remember / memory_forget (SEQUENTIAL, readOnly=false)    │
│                          (on-demand recall preserves Prompt Cache; zero scope spoofing)  │
│    AsyncMemoryIngestionListener (BiConsumer<EventContext, AgentEvent>, AutoCloseable)    │
│      └─ On RunFinished / CompactionApplied -> HuskyExecutors VT -> user MemoryExtractor  │
│                                                                                          │
│  [3. Knowledge & Citations — dev.openhusky.core.knowledge (< 300 LOC)]                   │
│    KnowledgeRetriever (@FunctionalInterface; mandatory Principal + AbortSignal)          │
│    KnowledgeToolkit  ──► search_knowledge (PARALLEL_SAFE, readOnly=true)                 │
│                          ├─ Formats numbered [1] [2] excerpts for LLM                    │
│                          └─ Writes ToolResult.details["citations"] = List<Map>           │
│                               └─► Zero-change flow to AG-UI TOOL_CALL_RESULT,            │
│                                   SessionJsonCodec, and openhusky-eval redactor/replay!  │
└───────────────────────────────────────┬──────────────────────────────────────────────────┘
                                        │ implements core SPIs (pure JDBC + SqlDialect)
┌───────────────────────────────────────▼──────────────────────────────────────────────────┐
│ cluster/openhusky-cluster-jdbc (Zero-Middleware Multi-Pod Persistence, 0 New Deps)       │
│   JdbcArtifactStore  ──► openhusky_artifacts (maxObjectBytes guardrail, BYTEA/LONGBLOB)  │
│   JdbcMemoryStore    ──► openhusky_memories  (key upsert, pipe-delimited tags_search)    │
│   V4__openhusky_artifacts_and_memory.sql     (root + postgresql/ + mysql/)               │
└───────────────────────────────────────┬──────────────────────────────────────────────────┘
                                        │ optional auto-wiring (opt-in, backward compat)
┌───────────────────────────────────────▼──────────────────────────────────────────────────┐
│ integrations/openhusky-spring-boot-starter (Single-Agent & Multi-Agent Aware)            │
│   OpenHuskyJdbcArtifactMemoryAutoConfiguration  (store=jdbc -> JdbcArtifact/MemoryStore) │
│   OpenHuskyAutoConfiguration                                                             │
│     ├─ ArtifactStore bean present -> OutputOffloadToolInterceptor.spillingTo(store, ...) │
│     │                                + optional ArtifactToolkit                          │
│     ├─ MemoryStore bean present   -> optional per-agent MemoryToolkit (+ async listener) │
│     └─ KnowledgeRetriever bean    -> optional KnowledgeToolkit                           │
└──────────────────────────────────────────────────────────────────────────────────────────┘
```

---

## 3. Deliverable 1 — `ArtifactStore` SPI & Multi-Pod `OutputOffloadToolInterceptor`

### 3.1 Package & Type Contracts (`dev.openhusky.core.artifact`)

#### 1. `ArtifactVisibility` & Fail-Closed `ArtifactScope`

```java
package dev.openhusky.core.artifact;

public enum ArtifactVisibility {
    /** Visible only within the owning (tenantId, principalId, sessionId). */
    SESSION,
    /** Visible across all sessions of the owning (tenantId, principalId). */
    USER,
    /** Visible across all principals and sessions within the owning tenantId. */
    TENANT
}
```

```java
package dev.openhusky.core.artifact;

public record ArtifactScope(
        String tenantId,
        String principalId,
        String sessionId,
        ArtifactVisibility visibility
) {
    public ArtifactScope {
        tenantId = requireNonBlank(tenantId, "tenantId");
        visibility = Objects.requireNonNull(visibility, "visibility");
        principalId = normalizeOptional(principalId);
        sessionId = normalizeOptional(sessionId);
        if (visibility == ArtifactVisibility.SESSION) {
            requireNonBlank(principalId, "principalId (required for SESSION visibility)");
            requireNonBlank(sessionId, "sessionId (required for SESSION visibility)");
        } else if (visibility == ArtifactVisibility.USER) {
            requireNonBlank(principalId, "principalId (required for USER visibility)");
            sessionId = null; // canonicalize: USER artifacts are not bound to a single session
        } else {
            // TENANT visibility is shared across the tenant
            principalId = null;
            sessionId = null;
        }
    }

    public static ArtifactScope forSession(Principal principal, String sessionId) {
        Principal p = principal != null ? principal : Principal.anonymous();
        return new ArtifactScope(p.tenantId(), p.id(), sessionId, ArtifactVisibility.SESSION);
    }

    public static ArtifactScope forUser(Principal principal) {
        Principal p = principal != null ? principal : Principal.anonymous();
        return new ArtifactScope(p.tenantId(), p.id(), null, ArtifactVisibility.USER);
    }

    public static ArtifactScope forTenant(Principal principal) {
        Principal p = principal != null ? principal : Principal.anonymous();
        return new ArtifactScope(p.tenantId(), null, null, ArtifactVisibility.TENANT);
    }

    /**
     * Fail-Closed authorization check: returns true ONLY when {@code this} caller scope
     * is permitted to read/delete an artifact owned by {@code ownerScope}.
     */
    public boolean canAccess(ArtifactScope ownerScope) {
        if (ownerScope == null) {
            return false;
        }
        if (!this.tenantId.equals(ownerScope.tenantId)) {
            return false; // Hard tenant boundary — never crossed
        }
        if (ownerScope.visibility == ArtifactVisibility.TENANT) {
            return true;
        }
        if (ownerScope.visibility == ArtifactVisibility.USER) {
            return this.principalId != null && this.principalId.equals(ownerScope.principalId);
        }
        // ArtifactVisibility.SESSION
        return this.principalId != null
                && this.principalId.equals(ownerScope.principalId)
                && this.sessionId != null
                && this.sessionId.equals(ownerScope.sessionId);
    }
}
```

**Fail-Closed Access Matrix (Caller -> Stored Artifact Owner)**:

| Stored Artifact Visibility | Condition for `caller.canAccess(owner)` to return `true` | Cross-Tenant / Mismatched Caller Result |
| :--- | :--- | :--- |
| `SESSION` | `caller.tenantId == owner.tenantId` AND `caller.principalId == owner.principalId` AND `caller.sessionId == owner.sessionId` | `Optional.empty()` / `false` (no existence oracle leak) |
| `USER` | `caller.tenantId == owner.tenantId` AND `caller.principalId == owner.principalId` | `Optional.empty()` / `false` |
| `TENANT` | `caller.tenantId == owner.tenantId` | `Optional.empty()` / `false` |

> [!IMPORTANT]
> **Single-user / anonymous safety**: Because `Principal.anonymous()` always has `tenantId = "default"` and `id = "anonymous"`, single-user local apps using `ArtifactScope.forSession(context.principal(), context.sessionId())` work seamlessly with zero extra setup while still isolating sessions by `sessionId`. When real multi-tenant `Principal.of("user-1", "tenant-a")` is present, `tenant-b` or `user-2` can never read, list, or delete `tenant-a / user-1`'s `SESSION`/`USER` artifacts.
>
> **Anti-Oracle Behavior**: `getMetadata`, `openStream`, and `readUtf8Slice` return `Optional.empty()` (and `delete` returns `false`) both when an `artifactId` does not exist AND when the caller is not authorized to access it — preventing attackers from probing whether an `artifactId` exists in another tenant.

#### 2. `ArtifactPutRequest`, `ArtifactMetadata`, `ArtifactListQuery`, `ArtifactSlice`, Exceptions

```java
public record ArtifactPutRequest(
        ArtifactScope scope,
        String name,
        String contentType,
        String idempotencyKey,
        Duration ttl,
        Map<String, Object> attributes
) {
    public static final String DEFAULT_CONTENT_TYPE = "application/octet-stream";
    public static final String TEXT_PLAIN_UTF8 = "text/plain; charset=utf-8";
    // Canonical constructor validates: scope != null, name non-blank (<= 255 chars, no NUL/control chars),
    // contentType non-blank (defaults to DEFAULT_CONTENT_TYPE, <= 128 chars),
    // idempotencyKey trimmed nullable (<= 191 chars), ttl == null || !ttl.isNegative() && !ttl.isZero(),
    // attributes unmodifiable LinkedHashMap copy.
    public static Builder builder(ArtifactScope scope, String name) { ... }
}

public record ArtifactMetadata(
        String id,
        ArtifactScope scope,
        String name,
        String contentType,
        long byteSize,
        String sha256,
        String idempotencyKey,
        Instant createdAt,
        Instant expiresAt,
        Map<String, Object> attributes
) {
    public boolean isExpired(Instant now) {
        return expiresAt != null && now != null && !now.isBefore(expiresAt);
    }
}

public record ArtifactListQuery(
        String namePrefix,
        int limit
) {
    public static final int DEFAULT_LIMIT = 50;
    public static final int MAX_LIMIT = 200;
    public static ArtifactListQuery defaults() { return new ArtifactListQuery(null, DEFAULT_LIMIT); }
}

public record ArtifactSlice(
        String artifactId,
        String name,
        String contentType,
        long totalBytes,
        int charOffset,
        int charCount,
        String text,
        boolean hasMore,
        int nextCharOffset
) {}

public class ArtifactException extends RuntimeException { ... }

public final class ArtifactTooLargeException extends ArtifactException {
    private final long maxBytes;
    private final long actualBytes; // -1 if stream aborted early before full length known
    // getters...
}
```

#### 3. `ArtifactStore` SPI

```java
package dev.openhusky.core.artifact;

public interface ArtifactStore {

    /**
     * Stores an artifact stream under {@code request.scope()}.
     *
     * <p>Idempotency contract: if {@code request.idempotencyKey()} is non-null and a non-expired
     * artifact already exists with the same {@code (scope, idempotencyKey)}, implementations
     * MUST return the existing {@link ArtifactMetadata} without creating a duplicate.</p>
     *
     * @throws ArtifactTooLargeException if the payload exceeds the store's configured byte limit
     */
    ArtifactMetadata put(ArtifactPutRequest request, InputStream content);

    default ArtifactMetadata putBytes(ArtifactPutRequest request, byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes");
        return put(request, new ByteArrayInputStream(bytes));
    }

    default ArtifactMetadata putText(ArtifactPutRequest request, String text) {
        Objects.requireNonNull(text, "text");
        ArtifactPutRequest effective = ArtifactPutRequest.DEFAULT_CONTENT_TYPE.equals(request.contentType())
                ? new ArtifactPutRequest(request.scope(), request.name(), ArtifactPutRequest.TEXT_PLAIN_UTF8,
                        request.idempotencyKey(), request.ttl(), request.attributes())
                : request;
        return putBytes(effective, text.getBytes(StandardCharsets.UTF_8));
    }

    /** Returns metadata if the artifact exists, is not expired, and is accessible by {@code caller}. */
    Optional<ArtifactMetadata> getMetadata(ArtifactScope caller, String artifactId);

    /** Opens a content stream if the artifact exists, is not expired, and is accessible by {@code caller}. Caller MUST close the stream. */
    Optional<InputStream> openStream(ArtifactScope caller, String artifactId);

    /**
     * Streaming, UTF-8-safe paginated slice read-back ({@code O(charOffset + maxChars)} time, {@code O(maxChars)} heap).
     * Never splits multi-byte UTF-8 sequences or UTF-16 surrogate pairs across page boundaries.
     */
    default Optional<ArtifactSlice> readUtf8Slice(
            ArtifactScope caller,
            String artifactId,
            int charOffset,
            int maxChars
    ) {
        if (charOffset < 0) {
            throw new IllegalArgumentException("charOffset must be >= 0: " + charOffset);
        }
        if (maxChars <= 0) {
            throw new IllegalArgumentException("maxChars must be > 0: " + maxChars);
        }
        Optional<ArtifactMetadata> metaOpt = getMetadata(caller, artifactId);
        if (metaOpt.isEmpty()) {
            return Optional.empty();
        }
        ArtifactMetadata meta = metaOpt.get();
        Optional<InputStream> streamOpt = openStream(caller, artifactId);
        if (streamOpt.isEmpty()) {
            return Optional.empty();
        }
        // Default implementation streams via InputStreamReader(UTF-8, REPLACE),
        // skips charOffset chars using a small char[4096] buffer (if EOF is reached before charOffset,
        // returns text="", charCount=0, hasMore=false, nextCharOffset=charOffset without throwing),
        // reads up to maxChars chars, backs off 1 char if the final char is a high surrogate
        // (avoiding split emoji/CJK pairs), and reads 1 lookahead char to compute exact hasMore and nextCharOffset.
        return Optional.of(ArtifactSliceReader.read(meta, streamOpt.get(), charOffset, maxChars));
    }

    /**
     * Lists non-expired artifacts strictly matching {@code scope} (exact visibility bucket of {@code scope},
     * ordered by {@code createdAt DESC, id ASC}).
     */
    List<ArtifactMetadata> list(ArtifactScope scope, ArtifactListQuery query);

    /** Deletes a single artifact if accessible by {@code caller}. Returns true if deleted. */
    boolean delete(ArtifactScope caller, String artifactId);

    /** Deletes all artifacts strictly owned by {@code scope}. Returns deleted count. */
    int deleteByScope(ArtifactScope scope);

    /** Purges expired artifacts with {@code expiresAt <= now}. Returns deleted count. */
    int deleteExpired(Instant now);
}
```

> **Opaque Artifact IDs**: Built-in stores generate opaque IDs (`"art_" + UUID.randomUUID().toString().replace("-", "")`) and reject any `artifactId` not matching `^[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}$` (returning `Optional.empty()` / `false` immediately without touching disk or DB).

### 3.2 Zero-Dependency Built-Ins in `core/openhusky-core`

#### 1. `InMemoryArtifactStore`
- **Concurrency**: `ReentrantLock` (virtual-thread safe; zero `synchronized`).
- **Bounds & Eviction**:
  - `maxObjectBytes`: default **4 MiB** (`4 * 1024 * 1024`). Rejects oversized puts with `ArtifactTooLargeException`.
  - `maxTotalBytes`: default **64 MiB** (`64 * 1024 * 1024`).
  - `maxEntries`: default **1,024**.
  - On `put`, first purges expired entries; if adding the new entry would exceed `maxTotalBytes` or `maxEntries`, evicts least-recently-used entries (tracked via `LinkedHashMap(16, 0.75f, true)`) until capacity fits.
  - `Clock` injectable for deterministic offline TTL tests.
- **Idempotency index**: secondary map `IdemKey(scope, idempotencyKey) -> artifactId`, cleaned up on eviction, expiration, and delete.

#### 2. `LocalFileArtifactStore`
- **Storage layout**:
  ```text
  <rootDir>/
    └── <shard2>/                 # first 2 safe chars of artifactId (e.g., "a9")
        ├── art_a9f3...bin        # raw payload bytes
        └── art_a9f3...meta.json  # sidecar ArtifactMetadata JSON
  ```
- **Path-traversal immunity**:
  - `artifactId` is generated internally and strictly validated against `^[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}$` (`..` and path separators impossible).
  - Every resolved path is verified with `resolved.normalize().startsWith(rootDir)` before any file I/O.
  - Caller-supplied `ArtifactPutRequest.name` and `sessionId` are stored **only inside JSON metadata**, never interpolated into filesystem paths!
- **Atomic writes & bounded streaming**:
  - Streams `InputStream` to a sibling temp file `.tmp-<id>-<uuid>.bin`, computing `MessageDigest("SHA-256")` and enforcing `maxObjectBytes` (default **16 MiB**) incrementally — aborting and deleting temp file immediately with `ArtifactTooLargeException` if exceeded.
  - Moves `.bin` via `ATOMIC_MOVE` (fallback `REPLACE_EXISTING`), then writes `.meta.json` via temp file + `ATOMIC_MOVE`.
  - Uses `ReentrantLock` guarding an in-memory metadata & idempotency index loaded lazily on construction from existing `*.meta.json` files (skipping orphan `.tmp-*` files).
  - **Zero host path disclosure**: `ArtifactMetadata`, `ArtifactSlice`, and all exception messages exposed to tools NEVER contain `rootDir` or host file paths.

#### 3. `ArtifactToolkit`
- Factory methods: `ArtifactToolkit.tools(ArtifactStore store)` and `ArtifactToolkit.builder(ArtifactStore store)...build().tools()`.
- Configurable options:
  - `defaultMaxChars` (default `8_000`)
  - `maxCharsCap` (default `32_000`)
  - `allowUserScope` (default `true`)
  - `allowTenantScope` (default `false` — Fail-Closed by default unless host explicitly opts in to tenant-wide artifact browsing!)
- Exposed tools (both `ToolExecutionMode.PARALLEL_SAFE` and `readOnly() == true`):
  1. **`read_artifact`**:
     - Parameters:
       - `artifact_id` (`string`, required): Opaque artifact identifier (e.g. `art_...`).
       - `offset` (`integer`, optional, default `0`, `>= 0`): Character offset to start reading from.
       - `max_chars` (`integer`, optional, default `8000`, clamped to `[1, maxCharsCap]`): Maximum characters to return in this page.
     - Security: Constructs `ArtifactScope caller = ArtifactScope.forSession(context.principal(), context.sessionId())`. Because `caller` carries `(tenantId, principalId, sessionId)`, `caller.canAccess(owner)` enforces tenant/principal/session boundaries; **in addition**, `read_artifact` MUST check `metadata.scope().visibility()` against `allowUserScope` (reject `USER` when `false`) and `allowTenantScope` (reject `TENANT` when `false`) with the same `"Artifact '<id>' not found or not accessible"` response (zero existence oracle leak), keeping `read_artifact` and `list_artifacts` 100% consistent.
     - Binary guard: Inspects `metadata.contentType()`. Only permits text-readable MIME types (`text/*`, `application/json`, `application/xml`, `application/javascript`, `application/csv`, `application/x-ndjson`, `application/yaml`, or `*+json` / `*+xml`). For binary artifacts (e.g. `image/png`, `application/pdf`), returns `ToolResult.error("Artifact '<id>' has binary content type '<type>' and cannot be read as UTF-8 text (size: <bytes> bytes).")`.
     - Output: Concise header + slice text + pagination footer (`has_more`, `next_offset`) + `ToolResult.details` (`artifactId`, `name`, `contentType`, `byteSize`, `charOffset`, `charCount`, `hasMore`, `nextCharOffset`).
  2. **`list_artifacts`**:
     - Parameters:
       - `scope` (`string`, optional enum `"session" | "user" | "tenant"`, default `"session"`): Visibility scope to list.
       - `name_prefix` (`string`, optional): Filter by logical artifact name prefix.
       - `limit` (`integer`, optional, default `20`, clamped to `[1, 100]`).
     - Security: Derives `ArtifactScope` strictly from `context.principal()` + `context.sessionId()`. Rejects `"user"` if `!allowUserScope` and rejects `"tenant"` if `!allowTenantScope` with a clear `ToolResult.error(...)`.
     - Output: Compact formatted list of `(id, name, contentType, byteSize, createdAt, expiresAt)` + `ToolResult.details` (`count`, `scope`, `artifacts`).

### 3.3 Upgrading `OutputOffloadToolInterceptor` (100% Backward Compatible)

Existing factories (`inMemory(int)`, `spillingTo(Path, int)`, `builder().offloadDir(Path)`) remain untouched in signature and behavior. New additive APIs:

```java
public final class OutputOffloadToolInterceptor implements ToolInterceptor {

    public static final String DEFAULT_READ_TOOL_NAME = "read_artifact";
    public static final Duration DEFAULT_ARTIFACT_TTL = Duration.ofHours(24);

    // Existing factories (100% preserved):
    public static Builder builder();
    public static OutputOffloadToolInterceptor inMemory(int maxInlineChars);
    public static OutputOffloadToolInterceptor spillingTo(Path offloadDir, int maxInlineChars);

    // NEW RFC-024 factory:
    public static OutputOffloadToolInterceptor spillingTo(ArtifactStore artifactStore, int maxInlineChars) {
        return builder()
                .artifactStore(Objects.requireNonNull(artifactStore, "artifactStore"))
                .maxInlineChars(maxInlineChars)
                .build();
    }

    public static final class Builder {
        // Existing setters preserved: maxInlineChars, offloadDir, headRatio, tailRatio
        // NEW setters:
        public Builder artifactStore(ArtifactStore artifactStore);
        public Builder artifactTtl(Duration ttl); // nullable = no TTL; default 24h when artifactStore is set
        public Builder artifactVisibility(ArtifactVisibility visibility); // default SESSION
        public Builder artifactNamePrefix(String prefix); // default "tool-output"
        public Builder readToolName(String readToolName); // default "read_artifact"
        public OutputOffloadToolInterceptor build(); // rejects setting BOTH offloadDir and artifactStore
    }
}
```

**Execution Semantics when `artifactStore != null`**:
1. **Anti-Recursion Guard**: If `invocation.tool().spec().name().equals(readToolName)` (default `"read_artifact"`), bypass offloading so paginated read-back results can never trigger an infinite spill loop!
2. **Scope Construction**: Builds `ArtifactScope` strictly from `invocation.context().principal()` and `invocation.context().sessionId()` using configured `artifactVisibility` (default `SESSION`).
3. **Idempotent Spill**:
   - Logical name: `artifactNamePrefix + "-" + sanitizeSegment(toolName, "tool") + "-" + sanitizeSegment(toolCallId, "call") + ".txt"`.
   - Idempotency key: `invocation.context().idempotencyKey()` (`sessionId:runId:toolCallId`) — guarantees tool retries do not create orphan duplicate blobs!
   - Attributes: `Map.of("toolName", toolName, "toolCallId", toolCallId, "originalChars", originalChars)`.
4. **Graceful `ArtifactTooLargeException` Degradation**:
   - If the tool output exceeds the store's `maxObjectBytes` guardrail (e.g. a 25 MiB dump against a 10 MiB `JdbcArtifactStore` cap), catch `ArtifactTooLargeException`, log a warning, and still return the bounded head+tail preview with a notice (`full output exceeded artifact store limit and could not be stored`) and `details.put("artifactOffloadSkipped", "TOO_LARGE")` — never crashing the agent turn!
5. **Clean Inline Marker & `ToolResult.details` (Zero Host Path Disclosure)**:
   - Inline text marker:
     ```text
     \n\n... [output truncated from 142850 chars; full output saved as artifact 'art_9f3a...' (145120 bytes). Use read_artifact(artifact_id="art_9f3a...", offset=..., max_chars=...) to inspect omitted sections] ...\n\n
     ```
   - `ToolResult.details` additions:
     - `"truncated": true`
     - `"originalChars": originalChars`
     - `"artifactId": meta.id()`
     - `"artifactName": meta.name()`
     - `"artifactByteSize": meta.byteSize()`
     - (`"offloadPath"` is **NEVER** populated when `artifactStore != null`.)

---

## 4. Deliverable 2 — Minimal Long-Term Memory (`dev.openhusky.core.memory`)

### 4.1 Package & Type Contracts

#### 1. Fail-Closed `MemoryScope`

```java
package dev.openhusky.core.memory;

public record MemoryScope(
        String tenantId,
        String principalId,
        String agentId,
        String namespace
) {
    public static final String DEFAULT_AGENT_ID = "default";
    public static final String DEFAULT_NAMESPACE = "default";
    /** Dedicated sentinel for server-side tenant/agent shared memories (never wildcard '*'). */
    public static final String SHARED_PRINCIPAL_ID = "_shared";

    public MemoryScope {
        tenantId = requireIdentifier(tenantId, "tenantId", 128);
        principalId = requireIdentifier(principalId, "principalId", 128);
        agentId = requireIdentifier(agentId, "agentId", 128);
        namespace = requireNamespace(namespace); // ^[a-zA-Z0-9][a-zA-Z0-9._:-]{0,63}$
    }

    public static MemoryScope forPrincipal(Principal principal) {
        return forPrincipal(principal, DEFAULT_AGENT_ID, DEFAULT_NAMESPACE);
    }

    public static MemoryScope forPrincipal(Principal principal, String agentId, String namespace) {
        Principal p = principal != null ? principal : Principal.anonymous();
        return new MemoryScope(
                p.tenantId(),
                p.id(),
                (agentId == null || agentId.isBlank()) ? DEFAULT_AGENT_ID : agentId.trim(),
                (namespace == null || namespace.isBlank()) ? DEFAULT_NAMESPACE : namespace.trim()
        );
    }

    public static MemoryScope forTenantAgent(String tenantId, String agentId, String namespace) {
        return new MemoryScope(tenantId, SHARED_PRINCIPAL_ID, agentId, namespace);
    }
}
```

- `requireIdentifier` rejects `null`, blank, `"*"`, control characters, or length `> 128` — preventing accidental wildcard leaks or index-length overflows.

#### 2. `MemoryPutRequest`, `MemoryRecord`, `MemoryQuery`, `MemoryStore`

```java
public record MemoryPutRequest(
        String key,
        String content,
        List<String> tags,
        Map<String, Object> metadata,
        Instant expiresAt
) {
    public static final int MAX_KEY_LENGTH = 128;
    public static final int MAX_TAGS = 16;
    // Canonical constructor validates: key non-blank <= 128 chars; content non-blank;
    // tags normalized lowercase trimmed deduplicated (rejects '|' delimiter char, max 16 tags, max 48 chars each);
    // metadata unmodifiable LinkedHashMap copy.
    public static Builder builder(String key, String content) { ... }
}

public record MemoryRecord(
        String id,
        MemoryScope scope,
        String key,
        String content,
        List<String> tags,
        Map<String, Object> metadata,
        Instant createdAt,
        Instant updatedAt,
        Instant expiresAt
) {
    public boolean isExpired(Instant now) {
        return expiresAt != null && now != null && !now.isBefore(expiresAt);
    }
}

public record MemoryQuery(
        String query,
        List<String> tags,
        int limit,
        Instant now
) {
    public static final int DEFAULT_LIMIT = 10;
    public static final int MAX_LIMIT = 100;
    // limit clamped to [1, MAX_LIMIT]; tags normalized lowercase deduplicated; now defaults to Instant.now() when null.
    public static MemoryQuery of(String query) { return new MemoryQuery(query, List.of(), DEFAULT_LIMIT, null); }
    public static Builder builder() { ... }
}

public interface MemoryStore {

    /**
     * Idempotent key-based upsert within {@code scope}.
     * If a record with the same {@code (scope, request.key())} already exists, updates its content,
     * tags, metadata, expiresAt, and updatedAt while preserving its stable {@code id} and {@code createdAt}.
     */
    MemoryRecord upsert(MemoryScope scope, MemoryPutRequest request);

    /** Returns non-expired record matching exact {@code (scope, id)}. */
    Optional<MemoryRecord> get(MemoryScope scope, String id);

    /** Returns non-expired record matching exact {@code (scope, key)}. */
    Optional<MemoryRecord> getByKey(MemoryScope scope, String key);

    /**
     * Searches non-expired memories strictly inside {@code scope}.
     * Semantic/vector implementations (e.g. Mem0, pgvector) can rank {@code query.query()}
     * semantically behind this exact contract while still enforcing {@code scope} & {@code tags}.
     */
    List<MemoryRecord> search(MemoryScope scope, MemoryQuery query);

    /** Lists up to {@code limit} most recently updated non-expired memories in {@code scope}. */
    List<MemoryRecord> list(MemoryScope scope, int limit);

    /** Deletes a memory in {@code scope} matching either {@code id} or {@code key}. */
    boolean delete(MemoryScope scope, String idOrKey);

    /** Deletes all memories in exact {@code scope}. Returns deleted count. */
    int deleteByScope(MemoryScope scope);

    /** GDPR / user-offboarding helper: deletes all memories for {@code (tenantId, principalId)} across all agents & namespaces. */
    int deleteByPrincipal(String tenantId, String principalId);

    /** Purges expired memories with {@code expiresAt <= now}. Returns deleted count. */
    int deleteExpired(Instant now);
}
```

### 4.2 Zero-Dependency Built-Ins in `core/openhusky-core`

#### 1. `InMemoryMemoryStore` & Shared Deterministic Scorer (`MemoryQueryScorer`)
- **Concurrency & Bounds**: `ReentrantLock`, configurable `maxEntries` (default `10_000`), injectable `Clock`. When full on insert (not update), purges expired entries first, then evicts the oldest `updatedAt` entry.
- **Portable Lexical + CJK Scoring (`public final class MemoryQueryScorer` in `dev.openhusky.core.memory`)**: Shared across both `InMemoryMemoryStore` and `JdbcMemoryStore` so in-memory and multi-Pod JDBC deployments produce identical deterministic ranking:
  - Tokenizes `query` into lowercase terms (splitting on whitespace & punctuation; keeps tokens length `>= 1` so CJK characters/phrases match cleanly).
  - Filters out records not containing all requested `query.tags()` (AND semantics).
  - If `query.query()` is blank: score = `1` for all tag-matching records (orders purely by `updatedAt DESC, id ASC`).
  - Otherwise scores each candidate:
    - Exact lowercase `key` match: `+20`
    - `key` contains full query or term: `+6` per distinct matched term
    - Tag exact match: `+5` per distinct matched term
    - `content` contains full trimmed query phrase: `+4`
    - `content` contains distinct query term: `+2` per matched term
  - Drops records with `score == 0`; sorts by `score DESC, updatedAt DESC, id ASC`; truncates to `query.limit()`.

#### 2. `MemoryToolkit` (Prompt-Cache-Friendly On-Demand Recall)

- Builder options:
  - `agentId` (default `"default"`), `namespace` (default `"default"`)
  - `defaultRecallLimit` (default `10`), `maxContentChars` (default `4_096`), `defaultTtl` (`Duration`, nullable = durable)
- Exposed tools (all derive `MemoryScope` **strictly from `ToolContext.principal()` + configured `agentId` + `namespace`** — zero tenant/user parameters in JSON Schema!):

| Tool Name | `executionMode()` | `readOnly()` | Parameters | Behavior |
| :--- | :--- | :--- | :--- | :--- |
| `memory_remember` | `SEQUENTIAL` | `false` | `key` (required), `content` (required), `tags` (optional string[]), `ttl_seconds` (optional int) | Validates `content.length() <= maxContentChars`, computes `expiresAt`, calls `store.upsert(scope, req)`. Idempotent by `key`. |
| `memory_recall` | `PARALLEL_SAFE` | `true` | `query` (optional), `tags` (optional string[]), `limit` (optional int, default 10, max 50) | Calls `store.search(scope, ...)` (or `list` if both query & tags blank). Returns structured list + `details` (`count`, `keys`). |
| `memory_forget` | `SEQUENTIAL` | `false` | `key` (required — key or record id) | Calls `store.delete(scope, key)`. Returns confirmation + `details` (`deleted`, `key`). |

> [!TIP]
> **Why on-demand tools instead of mutating the system prompt every turn?**
> Injecting dynamic memory blocks into the system prompt invalidates Anthropic/OpenAI/Gemini prompt caches on every turn where a memory changes. Exposing `memory_recall` as a `PARALLEL_SAFE` read-only tool preserves 100% static system-prompt prefix stability while still letting the agent recall memories whenever relevant. (Applications that *want* static session-start memory injection can still combine `MemoryStore.list(...)` with `AgentRuntime.Builder.systemPromptSupplier(...)`!)

#### 3. `AsyncMemoryIngestionListener` & `MemoryExtractor`

OpenHusky runtime listeners use `BiConsumer<EventContext, AgentEvent>` (registered via `AgentRuntime.Builder.eventListener(...)` or `AgentRuntime.addEventListener(...)`). `AsyncMemoryIngestionListener` directly implements `BiConsumer<EventContext, AgentEvent>` and `AutoCloseable`:

```java
@FunctionalInterface
public interface MemoryExtractor {

    List<MemoryPutRequest> extract(ExtractionContext context);

    enum Trigger {
        RUN_FINISHED,
        COMPACTION_APPLIED
    }

    record ExtractionContext(
            String sessionId,
            String runId,
            Principal principal,
            String agentId,
            String namespace,
            Trigger trigger,
            List<Message> recentMessages,
            MemoryStore memoryStore,
            MemoryScope targetScope
    ) {}
}
```

```java
public final class AsyncMemoryIngestionListener
        implements BiConsumer<EventContext, AgentEvent>, AutoCloseable {
    // Builder(SessionStore sessionStore, MemoryStore memoryStore, MemoryExtractor extractor)
    //   .agentId("default")
    //   .namespace("default")
    //   .onRunFinished(true)
    //   .onCompactionApplied(true)
    //   .eligibleTerminationReasons(Set.of(RunTerminationReason.COMPLETED, RunTerminationReason.MAX_STEPS_EXCEEDED))
    //   .maxMessagesToInspect(24)
    //   .maxConcurrentExtractions(16)     // bounded Semaphore backpressure
    //   .executor(ExecutorService)        // optional external executor; default owns HuskyExecutors VT executor
    //   .shutdownTimeout(Duration.ofSeconds(5))
    //   .onError(BiConsumer<ExtractionContext, Throwable>)
    //   .build()
}
```

**Operational Guarantees**:
1. **Zero SSE / Hot-Path Blocking**: `accept(EventContext ctx, AgentEvent event)` checks event type (`RunFinished` with eligible `terminationReason`, or `CompactionApplied`), tries `concurrencySemaphore.tryAcquire()` non-blockingly (if saturated, logs a warning and drops rather than blocking the runtime event loop), and submits work to the `HuskyExecutors` virtual-thread executor.
2. **O(window) History Load**: Inside the background virtual thread, calls `sessionStore.loadActiveWindow(ctx.sessionId())` (RFC-019), extracts up to `maxMessagesToInspect` trailing `Message`s (skipping deleted sessions cleanly), invokes `extractor.extract(...)`, and upserts each returned `MemoryPutRequest` into `memoryStore.upsert(targetScope, req)`.
3. **Full Error Isolation**: Every exception from `SessionStore`, `MemoryExtractor`, or `MemoryStore` is caught, logged at `WARN`, forwarded to optional `onError`, and **never** propagated into `AgentRuntime`.
4. **Clean Shutdown (`close()`)**: Sets `closed = true`, rejects further submissions, awaits in-flight extractions up to `shutdownTimeout`, and closes the owned executor via `HuskyExecutors.close(executor)`.

---

## 5. Deliverable 3 — Standardized Knowledge Retrieval & Citations (`dev.openhusky.core.knowledge`, < 300 LOC)

### 5.1 Compact SPI & Canonical Citation Schema (5 Files, < 300 LOC Total)

```java
package dev.openhusky.core.knowledge;

@FunctionalInterface
public interface KnowledgeRetriever {
    List<KnowledgeChunk> retrieve(KnowledgeRequest request);
}

public record KnowledgeRequest(
        String query,
        Principal principal,
        String sessionId,
        int topK,
        Map<String, Object> filters,
        AbortSignal abortSignal
) {
    public static final int DEFAULT_TOP_K = 5;
    public KnowledgeRequest {
        query = requireNonBlank(query, "query");
        principal = principal == null ? Principal.anonymous() : principal;
        topK = topK <= 0 ? DEFAULT_TOP_K : topK;
        filters = (filters == null || filters.isEmpty())
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(filters));
        abortSignal = abortSignal == null ? AbortSignal.none() : abortSignal;
    }
}

public record KnowledgeChunk(
        String id,
        String content,
        String sourceUri,
        String title,
        Double score,
        Map<String, Object> metadata
) {
    // id & content non-blank; sourceUri/title/score nullable; metadata unmodifiable LinkedHashMap copy.
}

public record Citation(
        String id,
        String title,
        String sourceUri,
        String snippet,
        Double score,
        Map<String, Object> metadata
) {
    /** Canonical ToolResult.details key (aligned with Message.AssistantMessage.META_CITATIONS). */
    public static final String DETAILS_KEY = "citations";

    public static Citation fromChunk(KnowledgeChunk chunk, int maxSnippetChars) { ... }

    /**
     * Converts to a plain JSON-friendly map for ToolResult.details so:
     * 1. SessionJsonCodec & TrajectoryCodec round-trip with identical runtime types;
     * 2. openhusky-eval DefaultSensitiveKeyRedactor recursively scrubs citation metadata;
     * 3. AG-UI clients receive clean JSON objects under TOOL_CALL_RESULT.metadata.details.citations.
     */
    public Map<String, Object> toMap() { ... }

    /** Lossless typed parser from live or deserialized ToolResult.details / AgUiEvent metadata. */
    public static List<Citation> extractFromDetails(Map<String, Object> details) { ... }
}
```

### 5.2 `KnowledgeToolkit`

- `KnowledgeToolkit.tool(KnowledgeRetriever retriever)` (default name `"search_knowledge"`) and `KnowledgeToolkit.builder(KnowledgeRetriever retriever)`:
  - `toolName` (default `"search_knowledge"`)
  - `description` (default `"Search the organization's knowledge base for authoritative documents and facts. Cite sources using [1], [2], etc."`)
  - `defaultTopK` (default `5`), `maxTopK` (default `20`)
  - `maxSnippetChars` (default `300`), `maxChunkChars` (default `2_000`)
  - `allowedFilterKeys` (`Set<String>`, default **empty** — Fail-Closed! Only explicitly allowlisted filter keys are exposed/accepted from the LLM so the LLM can never inject `tenant_id` or `acl` filters!)
- Properties: `ToolExecutionMode.PARALLEL_SAFE`, `readOnly() == true`.
- Execution:
  1. Reads `query` (required), optional `top_k` (clamped to `[1, maxTopK]`), optional `filters` (strictly intersected with `allowedFilterKeys`).
  2. Checks `context.abortSignal().isAborted()` before and after retrieval.
  3. Invokes `retriever.retrieve(new KnowledgeRequest(query, context.principal(), context.sessionId(), topK, safeFilters, context.abortSignal()))`.
  4. Formats numbered excerpts (`[1] <title> (<sourceUri>) [score: 0.92]\n<bounded content>`) for the LLM.
  5. Builds `List<Citation>` via `Citation.fromChunk(chunk, maxSnippetChars)` and emits `ToolResult.okWithDetails(formattedText, details)` where:
     ```json
     {
       "query": "refund policy",
       "resultCount": 2,
       "citations": [
         {
           "id": "doc-1#p2",
           "title": "Refund Policy",
           "sourceUri": "https://docs.example.com/refunds",
           "snippet": "Customers may request a full refund within 30 days...",
           "score": 0.92,
           "metadata": { "section": "billing" }
         }
       ]
     }
     ```
- **Zero-Change Downstream Verification**:
  - `BatchResultLedger` copies `ToolResult.details` onto `AgentEvent.ToolCallFinished.details` AND `ToolMessage.metadata["toolDetails"][toolCallId]`.
  - `AgUiEventMapper` (line 138) emits `TOOL_CALL_RESULT` with `metadata.details = tcf.details()` -> frontend immediately renders structured citation cards!
  - `SessionJsonCodec` persists and reloads `ToolMessage.metadata` losslessly.
  - `openhusky-eval` `ActiveTrajectory`, `ReplayToolInterceptor`, `SessionTrajectoryImporter`, and `DefaultSensitiveKeyRedactor` preserve and redact `details.citations` with zero code changes!

### 5.3 Ecosystem Bridge Recipes (~15–20 Lines Each, Zero Core Dependencies)

#### Recipe A: Spring AI `VectorStore` (with Mandatory Tenant ACL Filter)
```java
@Bean
KnowledgeRetriever springAiKnowledgeRetriever(VectorStore vectorStore) {
    return req -> {
        var filter = new FilterExpressionBuilder()
                .eq("tenant_id", req.principal().tenantId()).build();
        var docs = vectorStore.similaritySearch(SearchRequest.builder()
                .query(req.query())
                .topK(req.topK())
                .filterExpression(filter)
                .build());
        return docs.stream().map(d -> new KnowledgeChunk(
                d.getId(),
                d.getText(),
                String.valueOf(d.getMetadata().getOrDefault("source_uri", "")),
                String.valueOf(d.getMetadata().getOrDefault("title", d.getId())),
                d.getScore(),
                d.getMetadata()
        )).toList();
    };
}
```

#### Recipe B: LangChain4j `ContentRetriever`
```java
KnowledgeRetriever lc4jRetriever = req -> {
    var query = dev.langchain4j.rag.query.Query.from(req.query());
    return contentRetriever.retrieve(query).stream()
            .filter(c -> req.principal().tenantId().equals(c.textSegment().metadata().getString("tenant_id")))
            .limit(req.topK())
            .map(c -> {
                var meta = c.textSegment().metadata().toMap();
                return new KnowledgeChunk(
                        String.valueOf(meta.getOrDefault("id", UUID.randomUUID().toString())),
                        c.textSegment().text(),
                        String.valueOf(meta.getOrDefault("url", "")),
                        String.valueOf(meta.getOrDefault("title", "Document")),
                        null,
                        meta);
            }).toList();
};
```

#### Recipe C: Elasticsearch Hybrid Search (Pure JDK `HttpClient` or ES Client)
```java
KnowledgeRetriever esRetriever = req -> {
    var resp = esClient.search(s -> s.index("enterprise_kb").size(req.topK())
            .query(q -> q.bool(b -> b
                    .filter(f -> f.term(t -> t.field("tenant_id").value(req.principal().tenantId())))
                    .must(m -> m.multiMatch(mm -> mm.query(req.query()).fields("title^2", "body"))))),
            Map.class);
    return resp.hits().hits().stream().map(hit -> {
        Map<String, Object> src = hit.source();
        return new KnowledgeChunk(
                hit.id(),
                String.valueOf(src.getOrDefault("body", "")),
                String.valueOf(src.getOrDefault("source_uri", "")),
                String.valueOf(src.getOrDefault("title", hit.id())),
                hit.score(),
                src);
    }).toList();
};
```

---

## 6. Deliverable 4 — Multi-Pod Pure-JDBC Implementations & `V4` Migrations

### 6.1 Additive `SqlDialect` Binary Type Hook (`cluster/openhusky-session-jdbc`)

Add one backward-compatible `default` method to `dev.openhusky.session.jdbc.SqlDialect`:

```java
/**
 * Binary large object column type for artifact payloads
 * (PostgreSQL: {@code BYTEA}, MySQL: {@code LONGBLOB}, H2/Oracle: {@code BLOB},
 * SQL Server: {@code VARBINARY(MAX)}).
 */
default String binaryTypeSql() {
    return "BLOB";
}
```

Overrides in `JdbcDialect`:
- `POSTGRESQL` -> `"BYTEA"`
- `MYSQL` -> `"LONGBLOB"`
- `H2` -> `"BLOB"`

All custom external `SqlDialect` implementations remain **100% source and binary compatible**.

### 6.2 `V4__openhusky_artifacts_and_memory.sql` (PostgreSQL 13+, MySQL 8.0+, H2)

Packaged at three paths (matching RFC-023 convention):
- `cluster/openhusky-cluster-jdbc/src/main/resources/META-INF/openhusky/sql/V4__openhusky_artifacts_and_memory.sql` (root backward-compat, PG/H2 syntax)
- `cluster/openhusky-cluster-jdbc/src/main/resources/META-INF/openhusky/sql/postgresql/V4__openhusky_artifacts_and_memory.sql`
- `cluster/openhusky-cluster-jdbc/src/main/resources/META-INF/openhusky/sql/mysql/V4__openhusky_artifacts_and_memory.sql`

#### PostgreSQL 13+ Schema (`postgresql/V4__openhusky_artifacts_and_memory.sql`)
```sql
CREATE TABLE IF NOT EXISTS openhusky_artifacts (
    artifact_id      VARCHAR(128) PRIMARY KEY,
    tenant_id        VARCHAR(128) NOT NULL,
    principal_id     VARCHAR(128) NOT NULL,
    session_id       VARCHAR(128) NOT NULL,
    visibility       VARCHAR(16)  NOT NULL,
    idempotency_key  VARCHAR(191) NULL,
    name             VARCHAR(255) NOT NULL,
    content_type     VARCHAR(128) NOT NULL,
    byte_size        BIGINT       NOT NULL,
    sha256           VARCHAR(64)  NULL,
    attributes_json  TEXT         NULL,
    content_bytes    BYTEA        NOT NULL,
    created_at       TIMESTAMP    NOT NULL,
    expires_at       TIMESTAMP    NULL,
    CONSTRAINT uq_openhusky_artifacts_idem UNIQUE (tenant_id, principal_id, session_id, visibility, idempotency_key)
);

CREATE INDEX IF NOT EXISTS idx_openhusky_artifacts_scope
    ON openhusky_artifacts (tenant_id, visibility, principal_id, session_id, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_openhusky_artifacts_expires
    ON openhusky_artifacts (expires_at);

CREATE TABLE IF NOT EXISTS openhusky_memories (
    memory_id        VARCHAR(128)  PRIMARY KEY,
    tenant_id        VARCHAR(128)  NOT NULL,
    principal_id     VARCHAR(128)  NOT NULL,
    agent_id         VARCHAR(128)  NOT NULL,
    namespace        VARCHAR(64)   NOT NULL,
    memory_key       VARCHAR(128)  NOT NULL,
    content          TEXT          NOT NULL,
    tags_json        TEXT          NULL,
    tags_search      VARCHAR(1024) NOT NULL DEFAULT '',
    metadata_json    TEXT          NULL,
    created_at       TIMESTAMP     NOT NULL,
    updated_at       TIMESTAMP     NOT NULL,
    expires_at       TIMESTAMP     NULL,
    CONSTRAINT uq_openhusky_memories_scope_key UNIQUE (tenant_id, principal_id, agent_id, namespace, memory_key)
);

CREATE INDEX IF NOT EXISTS idx_openhusky_memories_scope_upd
    ON openhusky_memories (tenant_id, principal_id, agent_id, namespace, updated_at DESC);

CREATE INDEX IF NOT EXISTS idx_openhusky_memories_principal
    ON openhusky_memories (tenant_id, principal_id);

CREATE INDEX IF NOT EXISTS idx_openhusky_memories_expires
    ON openhusky_memories (expires_at);
```

#### MySQL 8.0+ Schema (`mysql/V4__openhusky_artifacts_and_memory.sql`)
- Uses `LONGBLOB`, `LONGTEXT`, `TIMESTAMP(6)`, `ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci`, and standard `CREATE INDEX ...`.
- **InnoDB 3072-byte composite key verification (`utf8mb4` = 4 bytes/char)**:
  - `uq_openhusky_artifacts_idem`: `(128 + 128 + 128 + 16 + 191) * 4 = 2,364` bytes <= `3,072` bytes.
  - `idx_openhusky_artifacts_scope`: `(128 + 16 + 128 + 128) * 4 + 8 = 1,608` bytes <= `3,072` bytes.
  - `uq_openhusky_memories_scope_key`: `(128 + 128 + 128 + 64 + 128) * 4 = 2,304` bytes <= `3,072` bytes.
  - `idx_openhusky_memories_scope_upd`: `(128 + 128 + 128 + 64) * 4 + 8 = 1,800` bytes <= `3,072` bytes.
- **Null-free sentinel in scope columns**: In `openhusky_artifacts`, `principal_id` is stored as `""` for `TENANT` visibility and `session_id` is stored as `""` for `USER`/`TENANT` visibility so `uq_openhusky_artifacts_idem` enforces uniqueness deterministically on both PG and MySQL when `idempotency_key IS NOT NULL`, while still permitting unlimited `idempotency_key IS NULL` rows.

#### `JdbcClusterSchema` Additions
- Add `initArtifactTable(DataSource, SqlDialect, String)`, `initMemoryTable(DataSource, SqlDialect, String)`, `initArtifactsAndMemoryTables(DataSource, SqlDialect, String)` (plus matching `JdbcDialect` delegating overloads), and invoke `initArtifactsAndMemoryTables(...)` from `initAll(...)`.

### 6.3 `JdbcArtifactStore` (`cluster/openhusky-cluster-jdbc`)

- Builder: `JdbcArtifactStore.builder(DataSource)` with `.dialect(SqlDialect)`, `.dialect(JdbcDialect)`, `.tablePrefix(String)`, `.schemaAutoInit(boolean)` (default `false`), `.maxObjectBytes(long)` (default **10 MiB** = `10 * 1024 * 1024`), `.clock(Clock)`.
- Accessors: `dialect()` (`JdbcDialect` compat) and `sqlDialect()` (`SqlDialect`).
- **Key Implementation Invariants**:
  1. **Bounded Buffering Guardrail**: Reads `InputStream` incrementally in 8 KiB chunks while updating SHA-256 and checking `totalRead <= maxObjectBytes`; throws `ArtifactTooLargeException` immediately without OOMing heap or bloating RDBMS WAL!
  2. **Portable Idempotent `put`**: Uses `JdbcSupport.inTransaction(..., 3, dialect::isDuplicateKeyException, ...)`: if `idempotencyKey != null`, checks for an existing row under `(tenant_id, principal_id, session_id, visibility, idempotency_key)`:
     - If found and NOT expired -> returns existing `ArtifactMetadata` (no duplicate!).
     - If found and expired -> deletes expired row and inserts fresh artifact in the same transaction.
  3. **Zero Blob Over-Fetching**: `getMetadata` and `list` NEVER select `content_bytes`. `openStream` selects only scope columns + `expires_at` + `content_bytes`, verifies `caller.canAccess(owner)` and `!isExpired(now)`, and returns `new ByteArrayInputStream(bytes)` (never holding a JDBC `Connection` open past method return!).
  4. **MySQL Timestamp Ceiling**: Clamps or validates `expiresAt` against `dialect.maxTimestamp()` (consistent with `JdbcScheduleStore`).
  5. **Pagination & LIKE Escaping**: Uses `dialect.appendLimitOffset(sql, false)` and portable ANSI `LIKE ? ESCAPE '!'` (escaping `!`, `%`, `_` — avoids MySQL vs PostgreSQL backslash escape divergence!).

### 6.4 `JdbcMemoryStore` (`cluster/openhusky-cluster-jdbc`)

- Builder: `JdbcMemoryStore.builder(DataSource)` with `.dialect(SqlDialect)`, `.dialect(JdbcDialect)`, `.tablePrefix(String)`, `.schemaAutoInit(boolean)` (default `false`), `.clock(Clock)`.
- Accessors: `dialect()` and `sqlDialect()`.
- **Key Implementation Invariants**:
  1. **Dialect-Agnostic Idempotent Upsert**: Uses `JdbcSupport.inTransaction(..., 3, dialect::isDuplicateKeyException, ...)`: executes `UPDATE openhusky_memories SET content=?, tags_json=?, tags_search=?, metadata_json=?, updated_at=?, expires_at=? WHERE tenant_id=? AND principal_id=? AND agent_id=? AND namespace=? AND memory_key=?`; if 1 row updated, reads back stable `memory_id`/`created_at`; if 0 rows updated, `INSERT`s a new row (concurrent insert race triggers duplicate-key retry -> hits `UPDATE` cleanly across PostgreSQL, MySQL, H2, Oracle, SQL Server!).
  2. **Portable Exact Tag Filtering (`tags_search`)**: Encodes normalized lowercase tags as `"|tag1|tag2|"` (empty string if no tags). Tag filtering compiles to `tags_search LIKE ? ESCAPE '!'` with parameter `"%|" + escapeLike(tag) + "|%"` — zero false substring matches and zero DB-specific JSON operators!
  3. **SQL Pushdown + Consistent Ranking**: Pushes scope, expiry, tag AND filters, and tokenized keyword OR predicates (`LOWER(memory_key) LIKE ? ESCAPE '!' OR LOWER(content) LIKE ? ESCAPE '!' OR tags_search LIKE ? ESCAPE '!'`) into SQL with `dialect.appendLimitOffset(sql, false)` (`candidateLimit = Math.min(Math.max(limit * 5, 50), 500)`), then ranks candidates via shared `MemoryQueryScorer` to match `InMemoryMemoryStore` ordering exactly.
  4. **GDPR Offboarding**: `deleteByScope(MemoryScope)` and `deleteByPrincipal(String tenantId, String principalId)` execute single indexed `DELETE` statements.

---

## 7. Deliverable 5 — Spring Boot Starter Auto-Wiring (`integrations/openhusky-spring-boot-starter`)

### 7.1 `OpenHuskyProperties` Additions (Zero Optional Integration Imports)

All new configuration properties use pure JDK types and local enums inside `OpenHuskyProperties` (satisfying `SpringStarterArchitectureGuardrailTest`):

```yaml
openhusky:
  artifact:
    store: none                 # none (default, 100% backward compat) | memory | local | jdbc
    local-dir: /var/openhusky/artifacts   # required when store=local
    max-inline-chars: 32768     # optional override for OutputOffloadToolInterceptor (null -> runtime.output-offload-max-bytes)
    max-object-bytes: 10485760  # 10 MiB guardrail for memory/local/jdbc stores
    max-total-bytes: 67108864   # 64 MiB cap for InMemoryArtifactStore
    max-entries: 1024           # entry cap for InMemoryArtifactStore
    ttl: 24h                    # default TTL for offloaded tool outputs
    register-toolkit: true      # auto-registers read_artifact & list_artifacts when ArtifactStore bean exists
    allow-user-scope: true
    allow-tenant-scope: false   # fail-closed default
    jdbc:
      schema-auto-init: null    # null inherits cluster.schema-auto-init when cluster.mode=jdbc, else false
      table-prefix: null        # null inherits cluster.table-prefix, else openhusky_

  memory:
    store: none                 # none (default, 100% backward compat) | memory | jdbc
    namespace: default
    share-across-agents: false  # false = each named agent gets its own agentId; true = shared "default" agentId
    max-entries: 10000          # cap for InMemoryMemoryStore
    default-recall-limit: 10
    max-content-chars: 4096
    default-ttl: null           # durable by default
    register-toolkit: true      # auto-registers memory_remember/memory_recall/memory_forget when MemoryStore bean exists
    async-ingestion-enabled: true # wires AsyncMemoryIngestionListener automatically iff user provides a MemoryExtractor bean
    jdbc:
      schema-auto-init: null
      table-prefix: null

  knowledge:
    register-toolkit: true      # auto-registers search_knowledge when user provides a KnowledgeRetriever bean
    tool-name: search_knowledge
    tool-description: null      # null uses KnowledgeToolkit default description
    default-top-k: 5
    max-top-k: 20
    max-snippet-chars: 300
    max-chunk-chars: 2000
    allowed-filter-keys: []     # fail-closed default
```

### 7.2 Auto-Configuration Beans & Ordering

1. **New `OpenHuskyJdbcArtifactMemoryAutoConfiguration`** (registered in `AutoConfiguration.imports` after `OpenHuskyJdbcSessionAutoConfiguration` & `OpenHuskyClusterAutoConfiguration`, before `OpenHuskyAutoConfiguration`):
   - `@ConditionalOnClass({DataSource.class, JdbcArtifactStore.class, JdbcMemoryStore.class})`
   - `@Bean @ConditionalOnMissingBean(ArtifactStore.class) @ConditionalOnSingleCandidate(DataSource.class) @ConditionalOnProperty(prefix = "openhusky.artifact", name = "store", havingValue = "jdbc")`: builds `JdbcArtifactStore` honoring `artifact.jdbc.*` (with fallback to `cluster.*`), `artifact.maxObjectBytes`, and optional `SqlDialect` bean.
   - `@Bean @ConditionalOnMissingBean(MemoryStore.class) @ConditionalOnSingleCandidate(DataSource.class) @ConditionalOnProperty(prefix = "openhusky.memory", name = "store", havingValue = "jdbc")`: builds `JdbcMemoryStore` honoring `memory.jdbc.*` (with fallback to `cluster.*`) and optional `SqlDialect` bean.
2. **`OpenHuskyAutoConfiguration` Store Beans**:
   - `ArtifactStore` bean (when `openhusky.artifact.store` is `memory` or `local`, `@ConditionalOnMissingBean(ArtifactStore.class)`):
     - `MEMORY` -> `InMemoryArtifactStore`
     - `LOCAL` -> `LocalFileArtifactStore` (fails fast if `local-dir` blank)
     - `JDBC` (when `OpenHuskyJdbcArtifactMemoryAutoConfiguration` didn't match) -> fail-fast `IllegalStateException("openhusky.artifact.store=jdbc requires dev.openhusky:openhusky-cluster-jdbc and a DataSource bean")`.
     - `NONE` -> no bean created (user may still supply their own `@Bean ArtifactStore`, e.g. custom S3 store!).
   - `MemoryStore` bean (when `openhusky.memory.store` is `memory`, `@ConditionalOnMissingBean(MemoryStore.class)`):
     - `MEMORY` -> `InMemoryMemoryStore`
     - `JDBC` (when `cluster-jdbc` or `DataSource` missing) -> fail-fast `IllegalStateException`.
     - `NONE` -> no bean created (user may still supply their own `@Bean MemoryStore`, e.g. Mem0/pgvector!).
3. **Runtime Wiring in `buildAgentRuntime(...)` (Single-Agent & Multi-Agent Uniformly)**:
   - **Offload Upgrade**:
     ```java
     int effectiveOffloadChars = (agentProps != null && agentProps.getOutputOffloadMaxBytes() != null)
             ? agentProps.getOutputOffloadMaxBytes()
             : (artifactProps.getMaxInlineChars() != null
                     ? artifactProps.getMaxInlineChars()
                     : rt.getOutputOffloadMaxBytes());
     ArtifactStore artifactStore = artifactStoreProvider.getIfUnique();
     if (effectiveOffloadChars > 0) {
         if (artifactStore != null) {
             builder.toolInterceptor(OutputOffloadToolInterceptor.builder()
                     .artifactStore(artifactStore)
                     .maxInlineChars(effectiveOffloadChars)
                     .artifactTtl(artifactProps.getTtl())
                     .build());
         } else {
             builder.toolInterceptor(OutputOffloadToolInterceptor.inMemory(effectiveOffloadChars));
         }
     }
     ```
   - **Toolkit Auto-Registration (before `agentProps.getTools()` wildcard filtering!)**:
     - If `artifactStore != null && artifactProps.isRegisterToolkit()` -> registers `ArtifactToolkit` tools (`read_artifact`, `list_artifacts`).
     - If `memoryStore != null && memoryProps.isRegisterToolkit()` -> registers `MemoryToolkit` tools (`memory_remember`, `memory_recall`, `memory_forget`) with `agentId = memoryProps.isShareAcrossAgents() ? "default" : agentName`.
     - If `knowledgeRetriever != null && knowledgeProps.isRegisterToolkit()` -> registers `KnowledgeToolkit` tool (`search_knowledge`).
   - **Async Memory Ingestion Wiring**:
     - If `memoryStore != null && memoryExtractor != null && memoryProps.isAsyncIngestionEnabled()` -> creates `AsyncMemoryIngestionListener` instances per agent (tracked in a Spring `DisposableBean` / managed lifecycle registry that calls `close()` on every created listener during Spring context shutdown) and attaches via `builder.eventListener(listener)`.
   - **Permission Policy Note**:
     - `read_artifact`, `list_artifacts`, `memory_recall`, and `search_knowledge` all declare `readOnly() == true`, so they are automatically permitted under `READ_ONLY`, `REQUIRE_APPROVAL_FOR_WRITES`, and `FAIL_CLOSED` + `allow-read-only-tools=true`.
     - `memory_remember` and `memory_forget` declare `readOnly() == false`, so they remain properly governed by `PermissionPolicy` (`allow` / `requireApproval` / `deny`).

---

## 8. Security & Architectural Invariants Checklist

1. **ArchUnit Guardrails**:
   - `ArchitectureGuardrailTest` (`openhusky-core`): add explicit assertion forbidding `java.sql..`, `javax.sql..`, `org.sqlite..` inside `dev.openhusky.core..` (in addition to existing Spring/Reactor/LangGraph/TTL/OTel bans).
   - `ClusterJdbcArchitectureGuardrailTest`: verifies `JdbcArtifactStore` and `JdbcMemoryStore` have zero Spring/Reactor/Netty/JPA/AG-UI/A2A/Harness dependencies.
   - `SpringStarterArchitectureGuardrailTest`: verifies `OpenHuskyProperties` (including new `Artifact`, `Memory`, `Knowledge` inner classes) has zero references to `dev.openhusky.cluster.jdbc..` or `dev.openhusky.session.jdbc..`.
2. **Multi-Tenant & LLM Privilege Boundaries**:
   - `ArtifactToolkit`, `MemoryToolkit`, and `KnowledgeToolkit` NEVER accept `tenantId`, `principalId`, or `sessionId` from LLM tool arguments.
   - `ArtifactStore` & `MemoryStore` enforce Fail-Closed scope matching on every read/search/list/delete and never expose existence oracles across tenants.
   - `LocalFileArtifactStore` uses opaque generated IDs + `normalize().startsWith(rootDir)` and NEVER leaks host filesystem paths to LLMs or `ToolResult.details`.
   - `JdbcArtifactStore` & `JdbcMemoryStore` use 100% parameterized `PreparedStatement`s and `ESCAPE '!'` LIKE escaping (zero SQL injection).
3. **Virtual-Thread & JDK 17 Safety**:
   - Zero `synchronized` blocks across I/O (`ReentrantLock` everywhere; `HuskyExecutors` for `AsyncMemoryIngestionListener`).
   - Zero JDK 18–21+ APIs (`List.getFirst()`, `Thread.ofVirtual()`, `switch` type patterns, etc.).

---

## 9. Phased Implementation Plan

### Phase 1 — `ArtifactStore` SPI, Built-Ins & `OutputOffloadToolInterceptor` Upgrade (`core/openhusky-core`)
- Implement `dev.openhusky.core.artifact.*` (`ArtifactVisibility`, `ArtifactScope`, `ArtifactPutRequest`, `ArtifactMetadata`, `ArtifactListQuery`, `ArtifactSlice`, `ArtifactException`, `ArtifactTooLargeException`, `ArtifactStore`, `ArtifactSliceReader`, `InMemoryArtifactStore`, `LocalFileArtifactStore`, `ArtifactToolkit`).
- Upgrade `OutputOffloadToolInterceptor` with `spillingTo(ArtifactStore, int)`, builder options, anti-recursion guard, and graceful `ArtifactTooLargeException` fallback (preserving 100% legacy compatibility).
- Add comprehensive offline unit & security tests (`ArtifactStoreTest`, `ArtifactToolkitAndOffloadTest`).

### Phase 2 — `MemoryStore` SPI, Built-Ins & `AsyncMemoryIngestionListener` (`core/openhusky-core`)
- Implement `dev.openhusky.core.memory.*` (`MemoryScope`, `MemoryPutRequest`, `MemoryRecord`, `MemoryQuery`, `MemoryStore`, `MemoryQueryScorer`, `InMemoryMemoryStore`, `MemoryToolkit`, `MemoryExtractor`, `AsyncMemoryIngestionListener`).
- Add offline unit, multi-tenant isolation, CJK/tag scoring, and virtual-thread async ingestion tests (`MemoryStoreAndToolkitTest`, `AsyncMemoryIngestionListenerTest`).

### Phase 3 — `KnowledgeRetriever` & `Citation` SPI (`core/openhusky-core`, `< 300 LOC`)
- Implement `dev.openhusky.core.knowledge.*` (`KnowledgeRequest`, `KnowledgeChunk`, `Citation`, `KnowledgeRetriever`, `KnowledgeToolkit`).
- Add offline tests covering `Principal`/`AbortSignal` propagation, `allowedFilterKeys` fail-closed filtering, `Citation.toMap()` / `extractFromDetails()` roundtrip, and end-to-end `AgentRuntime` -> `AgUiEventMapper` -> `openhusky-eval` citation preservation (`KnowledgeToolkitTest` + cross-module verification).
- Strengthen `ArchitectureGuardrailTest` with explicit `java.sql..` ban on `dev.openhusky.core..`.

### Phase 4 — Pure-JDBC Multi-Pod Persistence & `V4` Migrations (`cluster/openhusky-session-jdbc`, `cluster/openhusky-cluster-jdbc`)
- Add `default String binaryTypeSql()` to `SqlDialect` and overrides on `JdbcDialect`.
- Add `V4__openhusky_artifacts_and_memory.sql` (root, `postgresql/`, `mysql/`) and `JdbcClusterSchema` DDL methods.
- Implement `JdbcArtifactStore` and `JdbcMemoryStore` using `SqlDialect` and `JdbcSupport`.
- Add offline tests across H2 `MODE=PostgreSQL` and H2 `MODE=MySQL` + `JdbcMigrationScriptsTest` updates (`JdbcArtifactStoreTest`, `JdbcMemoryStoreTest`).

### Phase 5 — Spring Boot Starter Auto-Wiring (`integrations/openhusky-spring-boot-starter`)
- Add `OpenHuskyProperties.{Artifact,Memory,Knowledge}` and `OpenHuskyJdbcArtifactMemoryAutoConfiguration` + register in `AutoConfiguration.imports`.
- Wire `ArtifactStore` offload priority, `ArtifactToolkit`, per-agent `MemoryToolkit`, `AsyncMemoryIngestionListener`, and `KnowledgeToolkit` into `OpenHuskyAutoConfiguration`.
- Add offline starter tests (`OpenHuskyArtifactMemoryKnowledgeAutoConfigurationTest`) and run full `./mvnw -B -ntp test` across **both JDK 17 and JDK 21**.

---

## 10. Verification & Offline Test Matrix

All tests MUST run **100% offline** under `./mvnw -B -ntp test` on **both JDK 17 and JDK 21**:

| Deliverable | Test Suite | Mandatory Offline Assertions |
| :--- | :--- | :--- |
| **1. `ArtifactStore` & Offload** | `ArtifactStoreTest`, `ArtifactToolkitAndOffloadTest`, `ReliabilityInterceptorsTest` | (1) `InMemoryArtifactStore` & `LocalFileArtifactStore` CRUD, SHA-256, idempotency key dedup, TTL expiry + `deleteExpired`, LRU eviction, `maxObjectBytes` -> `ArtifactTooLargeException`; (2) UTF-8 multi-byte CJK & 4-byte emoji surrogate-safe `readUtf8Slice` pagination across page boundaries; (3) Fail-Closed cross-tenant & cross-principal isolation (returns `Optional.empty()` / `false` with zero oracle leak); (4) Path-traversal attack attempts in `name`/`sessionId`/`artifactId` rejected & zero host paths in LLM text or `details`; (5) `OutputOffloadToolInterceptor.spillingTo(store, ...)` end-to-end offload -> `read_artifact` roundtrip, anti-recursion on `read_artifact`, graceful `ArtifactTooLargeException` fallback, and 100% legacy `spillingTo(Path, ...)` compatibility. |
| **2. `MemoryStore` & Async Ingest** | `MemoryStoreAndToolkitTest`, `AsyncMemoryIngestionListenerTest` | (1) Keyed idempotent `upsert` preserves `id` & `createdAt`, updates `content`/`tags`/`updatedAt`; (2) Multi-tenant / multi-principal / multi-agent / namespace strict isolation; (3) Lexical + CJK + tag AND + recency scoring; (4) `delete`, `deleteByScope`, GDPR `deleteByPrincipal`, `deleteExpired`; (5) `MemoryToolkit` binds scope strictly from `ToolContext` (LLM cannot spoof tenant/user); (6) `AsyncMemoryIngestionListener` runs off-thread on `RunFinished`/`CompactionApplied`, skips `ABORTED`/`GUARDRAIL_BLOCKED`, isolates extractor exceptions, respects backpressure semaphore, and drains cleanly on `close()`. |
| **3. `KnowledgeRetriever` & Citations** | `KnowledgeToolkitTest`, `AgUiEventMapperTest` / `Eval` check | (1) `Principal` & `AbortSignal` propagation; (2) `allowedFilterKeys` fail-closed stripping of disallowed keys (e.g. `tenant_id`); (3) Formatted numbered `[1]` excerpts + `ToolResult.details["citations"]` JSON roundtrip via `SessionJsonCodec` and `Citation.extractFromDetails(...)`; (4) `AgUiEventMapper` emits `TOOL_CALL_RESULT` containing `metadata.details.citations`; (5) `DefaultSensitiveKeyRedactor` scrubs sensitive keys inside citation metadata; (6) Package line-count discipline (`dev.openhusky.core.knowledge` < 300 LOC). |
| **4. JDBC Stores & `V4` DDL** | `JdbcArtifactStoreTest`, `JdbcMemoryStoreTest`, `JdbcMigrationScriptsTest` | (1) `postgresql/V4` executes on H2 `MODE=PostgreSQL` and `mysql/V4` executes on H2 `MODE=MySQL` with `schemaAutoInit(false)`; (2) Full `JdbcArtifactStore` (multi-Pod shared DB, `maxObjectBytes` guardrail, idempotency, streaming UTF-8 slice, LIKE escaping, TTL purge) and `JdbcMemoryStore` (concurrent upsert race, exact `|tag|` filtering, CJK/keyword search ranking matching `InMemoryMemoryStore`, GDPR `deleteByPrincipal`); (3) Custom `SqlDialect` SPI compatibility with default `binaryTypeSql()`. |
| **5. Spring Boot Starter & Guardrails** | `OpenHuskyArtifactMemoryKnowledgeAutoConfigurationTest`, all ArchUnit tests | (1) Default `store=none` leaves legacy behavior untouched (including `cluster.mode=jdbc` without V4 tables); (2) `artifact.store=memory|local|jdbc` and custom `@Bean ArtifactStore` automatically upgrade `OutputOffloadToolInterceptor` + register `ArtifactToolkit`; (3) `memory.store=memory|jdbc` registers per-agent scoped `MemoryToolkit` in multi-agent mode (respecting `share-across-agents` and `agents.<name>.tools` wildcards) + wires `AsyncMemoryIngestionListener` when `@Bean MemoryExtractor` exists; (4) User `@Bean KnowledgeRetriever` auto-registers `KnowledgeToolkit`; (5) All 13+ ArchUnit guardrails green on JDK 17 and JDK 21. |

---

## 11. Coordinator Sign-Off & Locked Defaults

All four recommended defaults below are **Approved** for implementation:

1. **Spring Boot `artifact.store` / `memory.store` Default Value (`NONE` vs auto-enabling under `cluster.mode=jdbc`) (§7.1)**:
   - *Recommended Default*: **`NONE`** (explicit opt-in via `openhusky.artifact.store=memory|local|jdbc` / `openhusky.memory.store=memory|jdbc`, OR supplying a user `@Bean ArtifactStore`/`MemoryStore`).
   - *Rationale*: Existing `0.7.0` clusters running `openhusky.cluster.mode=jdbc` with `schema-auto-init=false` have only applied V1–V3 DDL scripts; auto-activating `JdbcArtifactStore` without opting in would break rolling upgrades on the first oversized tool output.
2. **Storing `Citation.toMap()` (`List<Map<String, Object>>`) vs Raw `List<Citation>` inside `ToolResult.details` (§5.1)**:
   - *Recommended Default*: Store plain JSON maps via **`Citation.toMap()`** under `ToolResult.details["citations"]` and provide **`Citation.extractFromDetails(details)`** for typed Java consumption.
   - *Rationale*: Guarantees (a) `openhusky-eval`'s `DefaultSensitiveKeyRedactor` recursively redacts sensitive keys inside `citation.metadata`, (b) identical runtime types before and after `SessionJsonCodec` / `TrajectoryCodec` JSON roundtrips, and (c) full alignment with RFC-021's `Message.AssistantMessage.META_CITATIONS` (`List<Map<String, Object>>`).
3. **`ArtifactToolkit` `list_artifacts` Tenant Scope Default (`allowTenantScope = false`) (§3.2)**:
   - *Recommended Default*: **`allowTenantScope = false`** (Fail-Closed) while `allowUserScope = true` and `SESSION` is default.
   - *Rationale*: Prevents a prompt-injected agent in a multi-user SaaS tenant from enumerating all tenant-shared artifacts unless the host application explicitly opts in.
4. **JDBC `JdbcArtifactStore` Default `maxObjectBytes` Cap (`10 MiB`) & Graceful Offload Fallback (§3.3, §6.3)**:
   - *Recommended Default*: **10 MiB** hard guardrail on `JdbcArtifactStore` (`ArtifactTooLargeException`) with graceful degradation inside `OutputOffloadToolInterceptor` (returns bounded head+tail preview + `details.artifactOffloadSkipped="TOO_LARGE"` instead of aborting the run). For multi-hundred-MB binaries, users plug S3/OSS via `ArtifactStore` SPI (Wave 3 `openhusky-artifact-s3`).
