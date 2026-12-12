# Memory, Artifacts & Knowledge

Production agents routinely handle oversized tool outputs, remember user preferences across sessions, and cite authoritative enterprise documents. OpenHusky `0.7.1` solves all three cleanly inside `openhusky-core` (with JDBC persistence in `openhusky-cluster-jdbc`) while preserving prompt caching and strict multi-tenant isolation.

## 1. Artifacts & Large Output Offloading (`ArtifactStore`)

Large SQL query results, audit reports, or stack traces quickly bloat LLM context windows and fail on ephemeral Kubernetes local disks. `ArtifactStore` provides a portable, tenant-scoped binary/text blob SPI with three built-in implementations:

| Implementation | Module | Best For |
| --- | --- | --- |
| `InMemoryArtifactStore` | `openhusky-core` | Unit tests, ephemeral single-JVM runs. |
| `LocalFileArtifactStore` | `openhusky-core` | Single-node / local CLI / Coding Harness (`Path` sharded storage). |
| `JdbcArtifactStore` | `openhusky-cluster-jdbc` | Multi-Pod Kubernetes deployments sharing PostgreSQL / MySQL (`V4` migration). |

### Automatic Tool Output Spill + Slice Reading

Combine `OutputOffloadToolInterceptor.spillingTo(artifactStore, maxInlineChars)` with `ArtifactToolkit`:
1. Any tool output larger than `maxInlineChars` is automatically stored in `ArtifactStore` (scoped to `ArtifactScope.forSession(principal, sessionId)`) and replaced inline with a compact head/tail preview plus `artifact_id="art_..."`.
2. The agent inspects specific slices on demand using `read_artifact(artifact_id, offset, max_chars)` and `list_artifacts(scope, name_prefix)` without blowing up the prompt.

```java
import dev.openhusky.core.artifact.ArtifactToolkit;
import dev.openhusky.core.artifact.InMemoryArtifactStore;
import dev.openhusky.core.interceptor.OutputOffloadToolInterceptor;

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
`ArtifactScope.canAccess(ownerScope)` enforces strict tenant + principal + session checks on every read/list/delete. `ArtifactToolkit` disables tenant-wide scope (`allowTenantScope = false`) by default unless explicitly opted in.
:::

## 2. Cross-Session Memory (`MemoryStore` & `MemoryToolkit`)

Many frameworks inject retrieved memories directly into the system prompt on every turn — **invalidating LLM prompt caches** and inflating latency/cost. OpenHusky uses **on-demand recall** via `MemoryToolkit` (`memory_remember`, `memory_recall`, `memory_forget`) so your system prompt stays 100% cache-stable.

```java
import dev.openhusky.core.memory.AsyncMemoryIngestionListener;
import dev.openhusky.core.memory.InMemoryMemoryStore;
import dev.openhusky.core.memory.MemoryExtractor;
import dev.openhusky.core.memory.MemoryScope;
import dev.openhusky.core.memory.MemoryToolkit;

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

- **Async background ingestion**: Attach `AsyncMemoryIngestionListener` as a runtime event listener (`runtime.addEventListener(listener)`) with a custom `MemoryExtractor` to extract durable facts asynchronously after `RunFinished` or `CompactionApplied` without adding latency to user responses.
- **GDPR / Right-to-Erasure**: Call `memoryStore.deleteByPrincipal(tenantId, principalId)` to atomically purge every memory record belonging to a user across all namespaces and agents.

```java
int purged = memoryStore.deleteByPrincipal("acme-corp", "user-42");
```

## 3. Thin RAG & Structured Citations (`KnowledgeRetriever` + `Citation`)

OpenHusky intentionally refuses to bundle 20 heavy vector-DB clients or document ETL pipelines. Instead, its entire RAG contract is **`<300 LOC`**:
- `KnowledgeRetriever` — Single-method functional interface receiving a tenant-scoped `KnowledgeRequest` (`query`, `principal`, `sessionId`, `topK`, `filters`) and returning `List<KnowledgeChunk>`.
- `KnowledgeToolkit` — Exposes a ready-to-use `search_knowledge` tool with configurable `allowedFilterKeys` (fail-closed filter allowlist), snippet truncation, and automatic `Citation` attachment in `ToolResult.details()` under `Citation.DETAILS_KEY` (`"citations"`).
- `Citation.extractFromDetails(toolCallFinished.details())` — Extracts typed citations directly from `AgentEvent.ToolCallFinished` or AG-UI `TOOL_CALL_RESULT` events for frontend footnote rendering.

```java
import dev.openhusky.core.knowledge.Citation;
import dev.openhusky.core.knowledge.KnowledgeChunk;
import dev.openhusky.core.knowledge.KnowledgeRetriever;
import dev.openhusky.core.knowledge.KnowledgeToolkit;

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
        .build()
        .tool();
```

### Bridging External Vector Stores in 10 Lines

::: code-group

```java [Spring AI VectorStore]
KnowledgeRetriever springAiRetriever = req -> {
    var searchReq = org.springframework.ai.vectorstore.SearchRequest.builder()
            .query(req.query())
            .topK(req.topK())
            .filterExpression("tenantId == '" + req.principal().tenantId() + "'")
            .build();
    return vectorStore.similaritySearch(searchReq).stream()
            .map(doc -> new KnowledgeChunk(
                    doc.getId(),
                    doc.getText(),
                    String.valueOf(doc.getMetadata().getOrDefault("source", "")),
                    String.valueOf(doc.getMetadata().getOrDefault("title", doc.getId())),
                    doc.getScore(),
                    doc.getMetadata()))
            .toList();
};
```

```java [LangChain4j EmbeddingStore]
KnowledgeRetriever lc4jRetriever = req -> {
    var embedding = embeddingModel.embed(req.query()).content();
    var filter = dev.langchain4j.store.embedding.filter.MetadataFilterBuilder
            .metadataKey("tenantId").isEqualTo(req.principal().tenantId());
    var matches = embeddingStore.search(
            dev.langchain4j.store.embedding.EmbeddingSearchRequest.builder()
                    .queryEmbedding(embedding)
                    .maxResults(req.topK())
                    .filter(filter)
                    .build()).matches();
    return matches.stream()
            .map(m -> new KnowledgeChunk(
                    m.embeddingId(),
                    m.embedded().text(),
                    m.embedded().metadata().getString("sourceUri"),
                    m.embedded().metadata().getString("title"),
                    m.score(),
                    m.embedded().metadata().toMap()))
            .toList();
};
```

```java [Elasticsearch Java Client]
KnowledgeRetriever esRetriever = req -> {
    var hits = esClient.search(s -> s
            .index("kb_docs")
            .size(req.topK())
            .query(q -> q.bool(b -> b
                    .filter(f -> f.term(t -> t.field("tenant_id").value(req.principal().tenantId())))
                    .must(m -> m.multiMatch(mm -> mm.query(req.query()).fields("title^2", "body"))))),
            KbDoc.class).hits().hits();
    return hits.stream()
            .map(h -> new KnowledgeChunk(
                    h.id(), h.source().body(), h.source().uri(), h.source().title(),
                    h.score(), Map.of("index", h.index())))
            .toList();
};
```

:::

## Next Steps

- [Multi-Tenant SaaS Manual](/manual/multi-tenant-saas) — End-to-end scope isolation, Spring Boot auto-wiring, and GDPR workflows.
- [Multi-Pod Cluster & JDBC](/integrations/cluster) — Run `JdbcArtifactStore` and `JdbcMemoryStore` on PostgreSQL and MySQL (`V4` migrations).
- [Spring Boot Integration](/manual/spring-boot-integration) — Auto-configure `openhusky.artifact.*`, `openhusky.memory.*`, and `openhusky.knowledge.*`.
