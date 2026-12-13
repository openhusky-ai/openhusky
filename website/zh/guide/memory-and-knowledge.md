# 产物、记忆与知识检索

在真实生产环境中，Agent 面临三类经典数据难题：单次工具返回数万字日志撑爆上下文、跨会话无法记住用户偏好与历史事实、以及检索增强（RAG）缺乏可追溯的引用溯源。OpenHusky `0.7.2` 在 `openhusky-core` 中原生提供了三套轻量、多租户隔离、零第三方依赖的存储与检索 SPI（并在 `openhusky-cluster-jdbc` 中提供配套 JDBC 集群实现），在直连模式与持久模式下行为完全一致。

## 1. 产物存储与大输出卸载：`ArtifactStore`

单机本地临时文件无法在多 Pod Kubernetes 集群中共享。`ArtifactStore` 提供租户隔离的二进制/文本产物存储 SPI，内置三种实现：

| 实现类 | 所属模块 | 适用场景 |
| --- | --- | --- |
| `InMemoryArtifactStore` | `openhusky-core` | 单元测试、短生命周期单机运行。 |
| `LocalFileArtifactStore` | `openhusky-core` | 单机持久化 / 本地 CLI / Coding Harness（按路径分片存储）。 |
| `JdbcArtifactStore` | `openhusky-cluster-jdbc` | 多 Pod Kubernetes 与 `DurableTurnRuntime` 集群共享 PostgreSQL / MySQL（对应 `V4` 迁移表）。 |

### 自动输出溢出与分片回读

将 `OutputOffloadToolInterceptor.spillingTo(artifactStore, maxInlineChars)` 与 `ArtifactToolkit` 组合使用：

1. 当任意工具返回字符数超过 `maxInlineChars` 时，拦截器自动将完整内容写入 `ArtifactStore`（限定在 `ArtifactScope.forSession(principal, sessionId)` 内），上下文中仅保留紧凑头尾预览与 `artifact_id="art_..."` 指针。
2. Agent 可按需调用 `read_artifact(artifact_id, offset, max_chars)` 与 `list_artifacts(scope, name_prefix)` 以 UTF-8 安全切片回读细节，不撑爆上下文窗口。

```java
import dev.openhusky.core.artifact.ArtifactStore;
import dev.openhusky.core.artifact.ArtifactToolkit;
import dev.openhusky.core.artifact.InMemoryArtifactStore;
import dev.openhusky.core.interceptor.OutputOffloadToolInterceptor;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;

ArtifactStore artifactStore = InMemoryArtifactStore.create(); // 或 JdbcArtifactStore.builder(ds).build()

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

::: warning Fail-Closed 作用域隔离
`ArtifactScope.canAccess(ownerScope)` 在每次读取、列举与删除时严格校验 `tenantId + principalId + sessionId`。跨租户读取直接返回空结果而不泄露产物是否存在；`ArtifactToolkit` 默认禁用租户共享级作用域（`allowTenantScope = false`），需显式开启。
:::

## 2. 跨会话长期记忆：`MemoryStore` 与 `MemoryToolkit`

每轮把检索到的记忆拼接进 System Prompt 会直接破坏 LLM Prompt Cache 并抬高延迟与费用。OpenHusky 通过 `MemoryToolkit`（`memory_remember`、`memory_recall`、`memory_forget`）采用**按需主动召回**策略，按 `(tenantId, principalId, agentId, namespace)` 严格隔离，确保 System Prompt 前缀 100% 稳定缓存。

```java
import dev.openhusky.core.memory.InMemoryMemoryStore;
import dev.openhusky.core.memory.MemoryStore;
import dev.openhusky.core.memory.MemoryToolkit;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;

MemoryStore memoryStore = InMemoryMemoryStore.create(); // 或 JdbcMemoryStore.builder(ds).build()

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

### 后台异步沉淀与 GDPR 一键抹除

- **后台异步摄取**：将 `AsyncMemoryIngestionListener` 注册到 `AgentRuntime` 并配合自定义 `MemoryExtractor`，即可在 `RunFinished` 或 `CompactionApplied` 后通过虚拟线程与有界背压异步沉淀长期事实，对用户首字延迟零影响。
- **合规注销 / 被遗忘权**：调用 `memoryStore.deleteByPrincipal(tenantId, principalId)` 即可原子清除该用户在指定租户下跨全部 Agent 与命名空间的记忆记录：

```java
int purged = memoryStore.deleteByPrincipal("acme-corp", "user-42");
```

## 3. 轻量知识检索与引用溯源：`KnowledgeRetriever` + `Citation`

OpenHusky 刻意不捆绑沉重的文档切片解析器或几十种向量库驱动。`openhusky-core` 仅用不到 300 行纯 Java 定义完整 RAG 契约：

- **`KnowledgeRetriever`**：单方法函数式 SPI，接收强制携带调用方 `Principal` 的 `KnowledgeRequest`（`query`、`principal`、`sessionId`、`topK`、`filters`、`abortSignal`），返回 `List<KnowledgeChunk>`。
- **`KnowledgeToolkit`**：暴露 `search_knowledge` 工具，支持 Fail-Closed 的 `allowedFilterKeys` 白名单、摘要截断，并自动将结构化 `Citation` 写入 `ToolResult.details()`（键名 `Citation.DETAILS_KEY`，即 `"citations"`）。
- **`Citation.extractFromDetails(toolCallFinished.details())`**：直接从 `AgentEvent.ToolCallFinished` 或 AG-UI `TOOL_CALL_RESULT` 提取强类型引用，供前端脚注渲染与离线评测核查。

```java
import dev.openhusky.core.knowledge.KnowledgeChunk;
import dev.openhusky.core.knowledge.KnowledgeRetriever;
import dev.openhusky.core.knowledge.KnowledgeToolkit;
import dev.openhusky.core.tool.AgentTool;

import java.util.Set;

KnowledgeRetriever retriever = request -> {
    // 务必在底层检索查询中强制按 request.principal().tenantId() 隔离过滤！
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

### 15 行代码适配主流检索与向量后端

由于 `KnowledgeRetriever` 是纯函数式接口，只需约 15 行代码即可接入 PostgreSQL `pgvector`、Elasticsearch 或企业内部检索微服务，零额外框架包袱：

::: code-group

```java [PostgreSQL pgvector (纯 JDBC)]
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

```java [内部 HTTP / RPC 检索网关 (JDK HttpClient)]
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

## 下一步

- [多租户 SaaS 架构实战](/zh/manual/multi-tenant-saas) — 端到端作用域隔离、Spring Boot 自动装配与 GDPR 合规清理流程。
- [多 Pod JDBC 集群](/zh/integrations/cluster) — 在 PostgreSQL 与 MySQL 上部署 `JdbcArtifactStore` 与 `JdbcMemoryStore`（`V4` 迁移脚本）。
- [Spring Boot 集成手册](/zh/manual/spring-boot-integration) — 通过 YAML 自动配置 `openhusky.artifact.*`、`openhusky.memory.*` 与 `openhusky.knowledge.*`。
