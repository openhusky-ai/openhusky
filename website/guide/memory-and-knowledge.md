# Artifacts, Memory & Knowledge

Production agents routinely handle oversized tool outputs, remember user preferences across sessions, and cite authoritative enterprise documents. OpenHusky `0.7.2` solves all three cleanly inside `openhusky-core` (with JDBC persistence in `openhusky-cluster-jdbc`) while preserving prompt caching and strict multi-tenant isolation across both Direct and Durable runs.

## 1. Artifacts & Large Output Offloading (`ArtifactStore`)

Large SQL query results, audit reports, or stack traces quickly bloat LLM context windows and fail on ephemeral Kubernetes local disks. `ArtifactStore` provides a portable, tenant-scoped binary/text blob SPI with three built-in implementations:

| Implementation | Module | Best For |
| --- | --- | --- |
| `InMemoryArtifactStore` | `openhusky-core` | Unit tests, ephemeral single-JVM runs. |
| `LocalFileArtifactStore` | `openhusky-core` | Single-node / local CLI / Coding Harness (`Path` sharded storage). |
| `JdbcArtifactStore` | `openhusky-cluster-jdbc` | Multi-Pod Kubernetes & `DurableTurnRuntime` deployments sharing PostgreSQL / MySQL (`V4` migration). |

### Automatic Tool Output Spill + Slice Reading

Combine `OutputOffloadToolInterceptor.spillingTo(artifactStore, maxInlineChars)` with `ArtifactToolkit`:

1. Any tool output larger than `maxInlineChars` is automatically stored in `ArtifactStore` (scoped to `ArtifactScope.forSession(principal, sessionId)`) and replaced inline with a compact head/tail preview plus `artifact_id="art_..."`.
2. The agent inspects specific slices on demand using `read_artifact(artifact_id, offset, max_chars)` and `list_artifacts(scope, name_prefix)` (with UTF-8-safe byte/character slicing) without blowing up the prompt.

```java
import dev.openhusky.core.artifact.ArtifactStore;
import dev.openhusky.core.artifact.ArtifactToolkit;
import dev.openhusky.core.artifact.InMemoryArtifactStore;
import dev.openhusky.core.interceptor.OutputOffloadToolInterceptor;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;

ArtifactStore artifactStore = InMemoryArtifactStore.create(); // or JdbcArtifactStore.builder(ds).build()

AgentRuntime runtime = AgentRuntime.builder()
        .llmClient(client)
        .model(model)
        .tools(ArtifactToolkit.tools(artifactStore))
        .toolInterceptor(OutputOffloadToolInterceptor.spillingTo(artifactStore, 16_384))
        .permissionPolicy(PermissionPolicy.failClosed()
                .allow(ArtifactToolkit.TOOL_READ_ARTIFACT, ArtifactToolkit.TOOL_LIST_ARTIFACTS)
                .build())
        .build();
```

::: warning Fail-Closed Scope Isolation
`ArtifactScope.canAccess(ownerScope)` enforces strict tenant + principal + session checks on every read, list, and delete. Cross-tenant reads return empty results without leaking existence, and `ArtifactToolkit` disables tenant-wide scope (`allowTenantScope = false`) by default unless explicitly opted in.
:::

## 2. Cross-Session Memory (`MemoryStore` & `MemoryToolkit`)

Injecting retrieved memories into the system prompt on every turn invalidates LLM prompt caches and inflates token cost. OpenHusky uses **on-demand recall** via `MemoryToolkit` (`memory_remember`, `memory_recall`, `memory_forget`) scoped by `(tenantId, principalId, agentId, namespace)` so your system prompt remains 100% cache-stable.

```java
import dev.openhusky.core.memory.InMemoryMemoryStore;
import dev.openhusky.core.memory.MemoryStore;
import dev.openhusky.core.memory.MemoryToolkit;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;

MemoryStore memoryStore = InMemoryMemoryStore.create(); // or JdbcMemoryStore.builder(ds).build()

AgentRuntime runtime = AgentRuntime.builder()
        .llmClient(client)
        .model(model)
        .tools(MemoryToolkit.tools(memoryStore))
        .permissionPolicy(PermissionPolicy.failClosed()
                .allow(
                        MemoryToolkit.TOOL_REMEMBER,
                        MemoryToolkit.TOOL_RECALL,
                        MemoryToolkit.TOOL_FORGET
                )
                .build())
        .build();
```

### Background Extraction & GDPR Erasure

- **Async background ingestion**: Attach `AsyncMemoryIngestionListener` to `AgentRuntime` with a custom `MemoryExtractor` to extract durable facts asynchronously after `RunFinished` or `CompactionApplied` on virtual threads with bounded backpressure—adding zero latency to user replies.
- **GDPR / Right-to-Erasure**: Call `memoryStore.deleteByPrincipal(tenantId, principalId)` to atomically purge every memory record belonging to a user across all namespaces and agents:

```java
int purged = memoryStore.deleteByPrincipal("acme-corp", "user-42");
```

## 3. Thin RAG & Structured Citations (`KnowledgeRetriever` + `Citation`)

OpenHusky deliberately avoids bundling heavy document ETL parsers or dozens of vector-database SDKs. Instead, its entire RAG contract is **`<300 LOC`** in `openhusky-core`:

- **`KnowledgeRetriever`** — Single-method functional SPI receiving a tenant-scoped `KnowledgeRequest` (`query`, `principal`, `sessionId`, `topK`, `filters`, `abortSignal`) and returning `List<KnowledgeChunk>`.
- **`KnowledgeToolkit`** — Exposes a ready-to-use `search_knowledge` tool with fail-closed `allowedFilterKeys`, snippet truncation, and automatic `Citation` attachment in `ToolResult.details()` under `Citation.DETAILS_KEY` (`"citations"`).
- **`Citation.extractFromDetails(toolCallFinished.details())`** — Extracts typed citations directly from `AgentEvent.ToolCallFinished` or AG-UI `TOOL_CALL_RESULT` events for frontend footnote rendering and offline eval grounding checks.

```java
import dev.openhusky.core.knowledge.KnowledgeChunk;
import dev.openhusky.core.knowledge.KnowledgeRetriever;
import dev.openhusky.core.knowledge.KnowledgeToolkit;
import dev.openhusky.core.tool.AgentTool;

import java.util.Set;

KnowledgeRetriever retriever = request -> {
    // ALWAYS enforce request.principal().tenantId() in your backing store query!
    String tenantId = request.principal().tenantId();
    return searchBackend.query(tenantId, request.query(), request.topK(), request.filters());
};

AgentTool searchTool = KnowledgeToolkit.builder(retriever)
        .toolName("search_knowledge")
        .defaultTopK(5)
        .maxTopK(20)
        .allowedFilterKeys(Set.of("product", "region", "version"))
        .build();
```

### Adapting Existing Search & Vector Backends in 15 Lines

Because `KnowledgeRetriever` is a pure functional interface, wrapping PostgreSQL `pgvector`, Elasticsearch, or an internal HTTP/RPC search service takes ~15 lines with zero dependency lock-in:

::: code-group

```java [PostgreSQL pgvector (JDBC)]
KnowledgeRetriever pgvectorRetriever = req -> {
    String tenantId = req.principal().tenantId();
    String queryVectorLiteral = embeddingService.embedAsPgVectorLiteral(req.query());
    String sql = """
            SELECT id, content, source_uri, title, 1 - (embedding <=> ?::vector) AS score
            FROM kb_chunks
            WHERE tenant_id = ?
            ORDER BY embedding <=> ?::vector
            LIMIT ?
            """;
    List<KnowledgeChunk> chunks = new ArrayList<>();
    try (Connection conn = dataSource.getConnection();
         PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setString(1, queryVectorLiteral);
        ps.setString(2, tenantId);
        ps.setString(3, queryVectorLiteral);
        ps.setInt(4, req.topK());
        try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                chunks.add(new KnowledgeChunk(
                        rs.getString("id"),
                        rs.getString("content"),
                        rs.getString("source_uri"),
                        rs.getString("title"),
                        rs.getDouble("score"),
                        Map.of("tenant", tenantId)
                ));
            }
        }
    }
    return chunks;
};
```

```java [Elasticsearch / OpenSearch]
KnowledgeRetriever esRetriever = req -> {
    String tenantId = req.principal().tenantId();
    var response = esClient.search(s -> s
            .index("kb_docs")
            .size(req.topK())
            .query(q -> q.bool(b -> b
                    .filter(f -> f.term(t -> t.field("tenant_id").value(tenantId)))
                    .must(m -> m.multiMatch(mm -> mm.query(req.query()).fields("title^2", "body"))))),
            KbDoc.class);
    return response.hits().hits().stream()
            .map(hit -> new KnowledgeChunk(
                    hit.id(),
                    hit.source().body(),
                    hit.source().uri(),
                    hit.source().title(),
                    hit.score() != null ? hit.score() : 0.0,
                    Map.of("index", hit.index(), "tenant", tenantId)))
            .toList();
};
```

```java [Internal Search API (JDK HttpClient)]
KnowledgeRetriever httpSearchRetriever = req -> {
    String tenantId = req.principal().tenantId();
    List<InternalSearchHit> hits = searchGatewayClient.query(
            tenantId,
            req.query(),
            req.topK(),
            req.filters()
    );
    return hits.stream()
            .map(hit -> new KnowledgeChunk(
                    hit.docId(),
                    hit.snippet(),
                    hit.url(),
                    hit.title(),
                    hit.score(),
                    hit.metadata()))
            .toList();
};
```

:::

## Next Steps

- [Multi-Tenant SaaS Manual](/manual/multi-tenant-saas) — End-to-end scope isolation, Spring Boot auto-wiring, and GDPR workflows.
- [Multi-Pod Cluster & JDBC](/integrations/cluster) — Run `JdbcArtifactStore` and `JdbcMemoryStore` on PostgreSQL and MySQL (`V4` migrations).
- [Spring Boot Integration](/manual/spring-boot-integration) — Auto-configure `openhusky.artifact.*`, `openhusky.memory.*`, and `openhusky.knowledge.*`.
