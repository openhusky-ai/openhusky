# 产物、记忆与检索

在真实生产环境中，Agent 面临三类经典数据难题：单次工具返回数万字日志撑爆上下文、跨会话无法记住用户偏好与历史事实、以及检索增强（RAG）缺乏可追溯的引用溯源。OpenHusky `0.7.1` 在 `openhusky-core` 中原生提供了三套轻量、多租户隔离、零第三方依赖的存储与检索 SPI。

## 1. 产物存储与大输出卸载：`ArtifactStore`

### 问题与机制

单机本地临时文件无法在多 Pod Kubernetes 集群中共享。`ArtifactStore` 提供租户隔离的二进制/文本产物存储 SPI，内置三种实现：

- `InMemoryArtifactStore`（开发与测试）
- `LocalFileArtifactStore`（单机持久化）
- `JdbcArtifactStore`（位于 `openhusky-cluster-jdbc`，多 Pod 共享，自动对齐 `V4` 迁移表）

配合 `OutputOffloadToolInterceptor.spillingTo(artifactStore, maxInlineChars)`，当工具输出字符数超过阈值时，拦截器会自动将完整输出溢出存入 `ArtifactStore`，并把上下文中的工具结果替换为紧凑摘要 + `artifact_id` 指针。Agent 随后可按需通过 `ArtifactToolkit`（`list_artifacts`、`read_artifact`）以 UTF-8 安全分页切片（`readUtf8Slice`）回读任意片段，既不丢失信息，也不撑爆上下文窗口。

```java
import dev.openhusky.core.artifact.ArtifactToolkit;
import dev.openhusky.core.artifact.InMemoryArtifactStore;
import dev.openhusky.core.interceptor.OutputOffloadToolInterceptor;

InMemoryArtifactStore artifactStore = InMemoryArtifactStore.create();

AgentRuntime runtime = AgentRuntime.builder()
        .provider(provider)
        .model(model)
        .tools(ArtifactToolkit.tools(artifactStore))
        // 工具输出超过 8000 字符时自动溢出到 ArtifactStore
        .toolInterceptor(OutputOffloadToolInterceptor.spillingTo(artifactStore, 8_000))
        .build();
```

### 可见性与 Fail-Closed 隔离

每个产物均绑定 `ArtifactScope`（包含 `tenantId`、`principalId`、`sessionId` 与 `ArtifactVisibility`）。读取与列表查询严格按调用方 `Principal` 与会话边界校验：跨租户或越权访问直接返回空结果，不泄露产物是否存在；`artifactId` 强制校验安全字符集，杜绝路径穿越。默认仅开启会话级与用户级可见，租户共享级（`TENANT`）默认关闭，需显式授权。

## 2. 跨会话长期记忆：`MemoryStore`

`MemoryStore` 为 Agent 提供跨会话、按 `(tenantId, principalId, agentId, namespace)` 严格隔离的键幂等（Upsert）长期记忆存储：

- **内置实现**：`InMemoryMemoryStore` 与集群级 `JdbcMemoryStore`（支持自定义向量/语义检索引擎在相同 SPI 下替换排名算法）。
- **显式工具集**：`MemoryToolkit.tools(memoryStore)` 提供 `memory_remember`、`memory_recall`、`memory_forget` 三个工具，支持按键幂等更新、标签过滤与 TTL 过期。
- **后台异步沉淀**：通过 `AsyncMemoryIngestionListener` 监听 `AgentEvent.RunFinished` 或 `AgentEvent.CompactionApplied`，在虚拟线程上配合有界 `Semaphore` 背压异步执行 `MemoryExtractor`，将高价值事实沉淀入库，完全不阻塞用户响应流。
- **合规与 GDPR 清理**：`MemoryStore.deleteByPrincipal(tenantId, principalId)` 一键彻底清除指定租户下某用户在全部 Agent 与命名空间中的所有长期记忆。

```java
import dev.openhusky.core.memory.AsyncMemoryIngestionListener;
import dev.openhusky.core.memory.InMemoryMemoryStore;
import dev.openhusky.core.memory.MemoryToolkit;

InMemoryMemoryStore memoryStore = InMemoryMemoryStore.create();

// 注册显式记忆工具
AgentRuntime runtime = AgentRuntime.builder()
        .provider(provider)
        .model(model)
        .tools(MemoryToolkit.tools(memoryStore))
        .build();

// 合规注销用户数据时一键清理
int deleted = memoryStore.deleteByPrincipal("acme-corp", "user-42");
```

## 3. 轻量知识检索与引用溯源：`KnowledgeRetriever`

OpenHusky **刻意不内置沉重的文档切分、Embedding 管道或数十种向量数据库客户端**。相反，`openhusky-core` 提供了不到 300 行代码的 `KnowledgeRetriever` 函数式 SPI 与结构化 `Citation` 契约，让你用 20 行胶水代码无缝对接团队已有的检索引擎：

- **`KnowledgeRequest`**：透传查询词 `query`、`topK`、过滤条件 `filters` 以及**强制携带的调用方 `Principal`**，确保底层检索严格按租户权限过滤（Fail-Closed）。
- **`KnowledgeChunk` 与 `Citation`**：检索结果经 `KnowledgeToolkit.tool(retriever)` 包装为 `search_knowledge` 工具后，自动将结构化 `Citation` 写入 `ToolResult.details()`。前端可通过 AG-UI 事件中的工具详情或 `Citation.extractFromDetails(details)` 渲染精准来源卡片，评测模块也可据此做幻觉校验。

```java
import dev.openhusky.core.knowledge.Citation;
import dev.openhusky.core.knowledge.KnowledgeChunk;
import dev.openhusky.core.knowledge.KnowledgeRetriever;
import dev.openhusky.core.knowledge.KnowledgeToolkit;

import java.util.List;
import java.util.Map;

KnowledgeRetriever retriever = request -> {
    // 强制按当前 Principal 租户过滤，防止跨租户知识泄露
    String tenantId = request.principal().tenantId();
    return mySearchClient.search(tenantId, request.query(), request.topK()).stream()
            .map(hit -> new KnowledgeChunk(
                    hit.id(),
                    hit.content(),
                    hit.sourceUrl(),
                    hit.title(),
                    hit.score(),
                    Map.of("tenant", tenantId)
            ))
            .toList();
};

AgentRuntime runtime = AgentRuntime.builder()
        .provider(provider)
        .model(model)
        .tool(KnowledgeToolkit.tool(retriever))
        .build();
```

### 桥接主流向量库与搜索引擎

由于 `KnowledgeRetriever` 是纯函数式接口，你可以直接桥接任何现有检索基础设施：

::: code-group

```java [Spring AI VectorStore]
KnowledgeRetriever springAiRetriever = req -> {
    String tenant = req.principal().tenantId();
    SearchRequest sr = SearchRequest.builder()
            .query(req.query())
            .topK(req.topK())
            .filterExpression("tenant == '" + escape(tenant) + "'")
            .build();
    return vectorStore.similaritySearch(sr).stream()
            .map(doc -> new KnowledgeChunk(
                    doc.getId(),
                    doc.getText(),
                    String.valueOf(doc.getMetadata().getOrDefault("url", "")),
                    String.valueOf(doc.getMetadata().getOrDefault("title", doc.getId())),
                    doc.getScore() != null ? doc.getScore() : 0.0,
                    doc.getMetadata()
            ))
            .toList();
};
```

```java [LangChain4j EmbeddingStore]
KnowledgeRetriever lc4jRetriever = req -> {
    Embedding queryVec = embeddingModel.embed(req.query()).content();
    EmbeddingSearchRequest esr = EmbeddingSearchRequest.builder()
            .queryEmbedding(queryVec)
            .maxResults(req.topK())
            .filter(metadataKey("tenant").isEqualTo(req.principal().tenantId()))
            .build();
    return embeddingStore.search(esr).matches().stream()
            .map(m -> new KnowledgeChunk(
                    m.embeddingId(),
                    m.embedded().text(),
                    m.embedded().metadata().getString("url"),
                    m.embedded().metadata().getString("title"),
                    m.score(),
                    m.embedded().metadata().toMap()
            ))
            .toList();
};
```

```java [Elasticsearch / OpenSearch]
KnowledgeRetriever esRetriever = req -> {
    String tenant = req.principal().tenantId();
    // 组合 term(tenant) 过滤 + BM25/kNN 混合查询
    var response = esClient.search(s -> s
            .index("kb_chunks")
            .size(req.topK())
            .query(q -> q.bool(b -> b
                    .filter(f -> f.term(t -> t.field("tenant").value(tenant)))
                    .must(m -> m.match(mt -> mt.field("content").query(req.query())))
            )), KbDoc.class);
    return response.hits().hits().stream()
            .map(hit -> new KnowledgeChunk(
                    hit.id(),
                    hit.source().content(),
                    hit.source().url(),
                    hit.source().title(),
                    hit.score() != null ? hit.score() : 0.0,
                    Map.of("tenant", tenant)
            ))
            .toList();
};
```

:::

## 下一步

- [多 Agent 与编排](/zh/guide/multi-agent-and-flow) — 学习如何协同多个专职 Agent 与确定性流水线
- [多 Pod JDBC 集群](/zh/integrations/cluster) — 配置 `JdbcArtifactStore`、`JdbcMemoryStore` 与 `V4` 数据库迁移
- [多租户 SaaS 架构实战](/zh/manual/multi-tenant-saas) — 查看完整的租户隔离与合规数据治理方案
