# Spring Boot 配置参考（`openhusky.*`）

本页完整列出 `openhusky-spring-boot-starter`（版本 `0.7.2`）中 `OpenHuskyProperties`（前缀 `openhusky.*`）的全部配置项、类型、默认值与说明，所有默认值均直接核对自 Java 源码。

## 顶层开关与默认路由

| 属性 | 类型 | 默认值 | 说明 |
| :--- | :--- | :--- | :--- |
| `openhusky.enabled` | `boolean` | `true` | 自动装配总开关 |
| `openhusky.default-model` | `String` | `null` | 多模型配置下的默认模型别名（对应 `openhusky.models.<alias>`） |
| `openhusky.default-agent` | `String` | `null` | 多 Agent 配置下的默认代理名（对应 `openhusky.agents.<name>`） |

## 模型网关与多模型路由（`provider` / `providers.<id>` / `models.<alias>`）

### 单 Provider（`openhusky.provider.*`）与多 Provider（`openhusky.providers.<id>.*`）

| 属性 | 类型 | 默认值 | 说明 |
| :--- | :--- | :--- | :--- |
| `type` | `String` | `null` | `openai`、`openai-responses`、`anthropic`、`gemini`、`deepseek`、`qwen`、`zhipu`、`mistral`、`openrouter`、`ollama`、`litellm`、`volcengine-ark`、`azure-openai`、`azure-openai-responses`、`vertex-ai-express`、`vertex-ai` |
| `api-key` | `String` | `""` | 静态 API 密钥 |
| `base-url` | `String` | `null`（厂商默认） | 自定义网关 Base URL |
| `auth-bean` | `String` | `null` | Spring `RequestAuth` Bean 名称（用于 Azure Entra ID / GCP ADC / STS 动态鉴权） |
| `deployment` / `api-version` | `String` | `null` | Azure OpenAI Legacy 部署名与版本参数（需同时配置） |
| `project` / `location` | `String` | `null` | GCP Vertex AI 项目 ID 与区域（或 `global`） |
| `headers` | `Map<String, String>` | `{}` | 附加在每次请求上的自定义默认 HTTP 头 |
| `model` | `String` | `"gpt-4.1"` | 默认模型 ID（单 Provider 模式） |
| `context-window` / `max-output-tokens` | `Integer` | `null`（未知模型默认 `128000` / `8192`） | 自定义模型窗口与最大输出覆写 |
| `retry-enabled` | `boolean` | `true` | 是否自动挂载 `RetryInterceptor.defaults()` |
| `connect-timeout` / `read-timeout` | `Duration` | `30s` / `5m` | TCP 建连与首字节响应超时（`ProviderConfig` 默认值） |
| `stream-idle-timeout` / `stream-total-timeout` | `Duration` | `120s` / `30m` | SSE 流相邻分片空闲超时与总墙钟上限（`0s` 关闭） |

### 多模型与故障转移（`openhusky.models.<alias>.*`）

| 属性 | 类型 | 默认值 | 说明 |
| :--- | :--- | :--- | :--- |
| `provider` / `model` | `String` | `null` | 引用 `openhusky.providers.<id>` 及目标模型 ID |
| `primary` | `boolean` | `false` | 标记为主模型 |
| `reasoning-effort` | `ReasoningEffort` | `null` | 思考强度（`NONE` / `LOW` / `MEDIUM` / `HIGH`） |
| `retry-enabled` | `Boolean` | `null`（继承 Provider） | 覆写是否启用重试 |
| `context-window` / `max-output-tokens` | `Integer` | `null` | 覆写上下文窗口与最大输出 |
| `fallback.cooldown` | `Duration` | `60s` | 故障路由冷却时间 |
| `fallback.routes[].{provider,model,context-window,max-output-tokens}` | `List` | `[]` | 按优先级排列的备用路由列表 |

## 运行时与多 Agent（`runtime.*` / `agents.<name>.*` / `tools.*`）

| 属性 | 类型 | 默认值 | 说明 |
| :--- | :--- | :--- | :--- |
| `openhusky.runtime.system-prompt` | `String` | `""` | 默认系统提示词 |
| `openhusky.runtime.temperature` | `Double` | `null` | 采样温度 |
| `openhusky.runtime.max-output-tokens` | `Integer` | `null` | 单步最大输出 Token |
| `openhusky.runtime.max-steps-per-turn` | `int` | `32` | 单轮最大 Agent 循环步数 |
| `openhusky.runtime.reasoning-effort` | `ReasoningEffort` | `NONE` | 默认思考强度 |
| `openhusky.runtime.cache-retention` / `cache-key` | `CacheRetention` / `String` | `SHORT` / `null` | Prompt Cache 保留策略与缓存键 |
| `openhusky.runtime.tool-timeout` | `Duration` | `2m` | 单次工具执行超时 |
| `openhusky.runtime.approval-timeout` | `Duration` | `null` | 运行时审批等待超时 |
| `openhusky.runtime.max-total-tokens-per-run` | `int` | `0` | 单次 Run 总 Token 预算（`0` 不限制） |
| `openhusky.runtime.max-run-duration` | `Duration` | `null` | 单次 Run 最大总耗时 |
| `openhusky.runtime.session-access-policy` | `SessionAccessPolicy` | `TENANT_ISOLATED` | 默认按租户隔离会话访问（`TENANT_ISOLATED` / `PRINCIPAL_ISOLATED` / `SHARED_TENANT` / `UNRESTRICTED`） |
| `openhusky.runtime.doom-loop-guard-enabled` | `boolean` | `true` | 启用死循环防呆拦截器 |
| `openhusky.runtime.output-offload-max-bytes` | `int` | `32768` | 超大工具输出溢出阈值（`<= 0` 关闭） |
| `openhusky.runtime.eager-tool-execution` | `boolean` | `false` | 流式提前并行执行 `PARALLEL_SAFE` 放行工具 |
| `openhusky.runtime.buffer-output-until-parallel-guardrails-pass` | `boolean` | `true` | 并行 Tripwire 护栏通过前缓冲输出增量 |
| `openhusky.tools.auto-scan` | `boolean` | `true` | 自动扫描 `@OpenHuskyTools` 与 `AgentTool` Bean |

`openhusky.agents.<name>.*` 支持按命名 Agent 覆写 `model`、`primary`、`system-prompt`、`temperature`、`max-output-tokens`、`max-steps-per-turn`、`reasoning-effort`、`cache-retention`、`cache-key`、`tool-timeout`、`approval-timeout`、`max-total-tokens-per-run`、`max-run-duration`、`session-access-policy`、`eager-tool-execution`、`buffer-output-until-parallel-guardrails-pass`、`doom-loop-guard-enabled`、`output-offload-max-bytes`、`otel-agent-name`、`tools[]`、`permissions.*` 及 `a2a.{description,version,public-url}`。

## 安全权限（`permissions.*`）

| 属性 | 类型 | 默认值 | 说明 |
| :--- | :--- | :--- | :--- |
| `openhusky.permissions.mode` | `Mode` | `FAIL_CLOSED` | `FAIL_CLOSED` \| `READ_ONLY` \| `REQUIRE_APPROVAL_FOR_WRITES` \| `ALLOW_ALL` |
| `openhusky.permissions.allow-read-only-tools` | `boolean` | `false` | `FAIL_CLOSED` 下是否自动放行 `readOnly=true` 工具 |
| `openhusky.permissions.allow` / `require-approval` / `deny` | `List<String>` | `[]` | 工具名或前缀通配符（如 `lookup_*`、`mcp__crm__*`） |

## 持久执行引擎（`openhusky.durable.*`）

由 `OpenHuskyDurableAutoConfiguration` 按需激活的持久轮次运行时配置（默认关闭）：

| 属性 | 类型 | 默认值 | 说明 |
| :--- | :--- | :--- | :--- |
| `openhusky.durable.enabled` | `boolean` | **`false`** | 显式开启 `DurableTurnRuntime`、`SmartLifecycle` 排空、`OtelDurableTurnObserver` 与 `DurableAgUiStreamBridge` 自动装配 |
| `openhusky.durable.worker-enabled` | `boolean` | `true` | 是否启动后台 Worker 轮询认领（纯 API 接入 Pod 设为 `false`） |
| `openhusky.durable.max-concurrent-turns` | `int` | `8` | 当前 Worker Pod 允许同时并发执行的最大持久轮次数 |
| `openhusky.durable.poll-interval` | `Duration` | `100ms` | 扫描可运行轮次的轮询间隔 |
| `openhusky.durable.heartbeat-interval` | `Duration` | `null` | 统一租约 + 轮次心跳续期间隔（未设置时默认取 `leaseTtl / 3`） |
| `openhusky.durable.default-max-attempts` | `int` | `3` | 单轮崩溃 / 瞬态故障恢复的默认最大尝试次数 |
| `openhusky.durable.default-max-yields` | `int` | `5` | 优雅停机协作让出（不扣减恢复预算）的默认上限次数 |
| `openhusky.durable.base-retry-backoff` | `Duration` | `1s` | 瞬态重试与崩溃回收的基础退避延迟 |
| `openhusky.durable.max-retry-backoff` | `Duration` | `60s` | 指数退避重试的延迟上限 |
| `openhusky.durable.max-queued-per-session` | `int` | `0` | 单会话允许排队/活跃轮次上限（`<= 0` 表示不限制） |
| `openhusky.durable.max-queued-per-tenant` | `int` | `0` | 单租户允许排队/活跃轮次上限（`<= 0` 表示不限制） |
| `openhusky.durable.turn-retention` | `Duration` | `7d` | 终态轮次（`COMPLETED`、`FAILED`、`CANCELLED`）的保留时长 |
| `openhusky.durable.reaper-interval` | `Duration` | `5s` | 过期租约 Stale Reaper 巡检间隔 |
| `openhusky.durable.cleanup-interval` | `Duration` | `5m` | 过期终态轮次自动清理任务间隔 |
| `openhusky.durable.graceful-shutdown-timeout` | `Duration` | `15s` | Spring 容器停机时协作排空（`COOPERATIVE_YIELD`）的最长等待时间 |

## 会话存储与多 Pod 集群（`session.*` / `cluster.*`）

| 属性 | 类型 | 默认值 | 说明 |
| :--- | :--- | :--- | :--- |
| `openhusky.session.store` | `StoreType` | `IN_MEMORY` | `IN_MEMORY` \| `JSONL` \| `SQLITE` \| `JDBC` |
| `openhusky.session.path` | `String` | `null` | `JSONL` 目录或 `SQLITE` 数据库文件路径 |
| `openhusky.session.jdbc.schema-auto-init` | `Boolean` | `null` | `null` 时继承 `cluster.schema-auto-init`，否则 `false` |
| `openhusky.session.jdbc.table-prefix` | `String` | `null` | 默认 `openhusky_`（优先继承 `cluster.table-prefix`） |
| `openhusky.cluster.mode` | `Mode` | `IN_MEMORY` | `IN_MEMORY` \| `JDBC`（`durable.enabled=true` 时同时装配 `JdbcTurnStore` / `JdbcToolExecutionJournal` / `JdbcApprovalStore`） |
| `openhusky.cluster.approval-mode` | `ApprovalMode` | `null` | `BLOCKING` \| `SUSPEND` |
| `openhusky.cluster.concurrent-run-policy` | `ConcurrentRunPolicy` | `REJECT` | `REJECT` \| `STEER` \| `FOLLOW_UP` \| `INTERRUPT` |
| `openhusky.cluster.pending-approval-policy` | `PendingApprovalPolicy` | `SUPERSEDE_AND_CONTINUE` | 存在挂起审批时收到新提示的处理策略 |
| `openhusky.cluster.lease-ttl` | `Duration` | `30s` | 会话独占 Fencing Lease TTL |
| `openhusky.cluster.graceful-shutdown-timeout` | `Duration` | `15s` | `SIGTERM` 排空等待上限 |
| `openhusky.cluster.schema-auto-init` | `boolean` | `false` | Fail-Closed：生产默认关闭自动建表 |
| `openhusky.cluster.table-prefix` | `String` | `null` | 集群表名前缀 |
| `openhusky.cluster.control-poll-interval` / `event-stream-poll-interval` | `Duration` | `200ms` / `100ms` | 跨 Pod 控制面与 SSE 追尾轮询间隔 |

## 产物、记忆与知识检索（`artifact.*` / `memory.*` / `knowledge.*`）

| 属性 | 类型 | 默认值 | 说明 |
| :--- | :--- | :--- | :--- |
| `openhusky.artifact.store` | `Store` | `NONE` | `NONE` \| `MEMORY` \| `LOCAL` \| `JDBC` |
| `openhusky.artifact.local-dir` | `String` | `null` | `LOCAL` 模式存储目录 |
| `openhusky.artifact.max-inline-chars` | `Integer` | `null` | 溢出阈值覆写 |
| `openhusky.artifact.max-object-bytes` / `max-total-bytes` / `max-entries` | `long`/`int` | `10MiB` / `64MiB` / `1024` | 单对象、总容量与条目数上限 |
| `openhusky.artifact.ttl` | `Duration` | `24h` | 默认过期 TTL |
| `openhusky.artifact.register-toolkit` | `boolean` | `true` | 自动注册 `ArtifactToolkit` |
| `openhusky.artifact.allow-user-scope` / `allow-tenant-scope` | `boolean` | `true` / `false` | 可见性范围开关（租户共享默认关闭） |
| `openhusky.artifact.jdbc.{schema-auto-init,table-prefix}` | `Boolean`/`String` | 继承 | JDBC 产物表覆写 |
| `openhusky.memory.store` | `Store` | `NONE` | `NONE` \| `MEMORY` \| `JDBC` |
| `openhusky.memory.namespace` | `String` | `"default"` | 记忆命名空间 |
| `openhusky.memory.share-across-agents` | `boolean` | `false` | 默认按 Agent 隔离，不跨 Agent 共享 |
| `openhusky.memory.max-entries` / `default-recall-limit` / `max-content-chars` | `int` | `10000` / `10` / `4096` | 容量与单次召回上限 |
| `openhusky.memory.default-ttl` | `Duration` | `null` | 默认记忆 TTL |
| `openhusky.memory.register-toolkit` / `async-ingestion-enabled` | `boolean` | `true` / `true` | 自动注册 `MemoryToolkit` 与后台异步提取 |
| `openhusky.memory.jdbc.{schema-auto-init,table-prefix}` | `Boolean`/`String` | 继承 | JDBC 记忆表覆写 |
| `openhusky.knowledge.register-toolkit` | `boolean` | `true` | 检测到 `KnowledgeRetriever` Bean 时自动注册检索工具 |
| `openhusky.knowledge.tool-name` / `tool-description` | `String` | `"search_knowledge"` / `null` | 暴露给模型的工具名与描述 |
| `openhusky.knowledge.default-top-k` / `max-top-k` | `int` | `5` / `20` | 默认与最大召回条数 |
| `openhusky.knowledge.max-snippet-chars` / `max-chunk-chars` | `int` | `300` / `2000` | 引用摘要与正文片段截断上限 |
| `openhusky.knowledge.allowed-filter-keys` | `List<String>` | `[]` | 允许模型传入的检索过滤键白名单 |

## 定时唤醒与后台子代理（`wakeup.*`）

| 属性 | 类型 | 默认值 | 说明 |
| :--- | :--- | :--- | :--- |
| `openhusky.wakeup.enabled` | `boolean` | `false` | Fail-Closed：显式开启定时唤醒与后台子代理 |
| `openhusky.wakeup.schedule-poll-interval` / `schedule-claim-lease` | `Duration` | `500ms` / `30s` | 调度扫描间隔与分布式认领租约 |
| `openhusky.wakeup.min-interval` / `default-ttl` | `Duration` | `60s` / `7d` | 最小触发间隔与默认过期窗口 |
| `openhusky.wakeup.default-max-fires` / `default-jitter-max-ms` / `max-failures` | `int`/`long` | `100` / `5000` / `5` | 最大触发次数、抖动毫秒数与死信阈值 |
| `openhusky.wakeup.max-active-per-session` / `max-active-per-tenant` | `int` | `10` / `200` | 单会话与单租户最大活跃定时任务数 |
| `openhusky.wakeup.max-autonomous-wakeups-without-human-input` | `int` | `50` | 无人工干预连续自主唤醒上限 |
| `openhusky.wakeup.register-schedule-tools` / `register-subagent-control-tools` | `boolean` | `true` / `true` | 自动注册定时与子代理控制工具集 |
| `openhusky.wakeup.max-concurrent-subagents-per-session` / `max-subagents-per-session` / `global-max-concurrent-subagents` | `int` | `5` / `20` / `32` | 子代理并发与总量配额 |
| `openhusky.wakeup.subagent-timeout` / `subagent-collect-window` | `Duration` | `15m` / `200ms` | 子代理超时与合并防抖窗口 |
| `openhusky.wakeup.allow-completion-wakeups` | `boolean` | `true` | 允许子代理完成时唤醒空闲父会话 |

## 协议、可观测性与 DevUI（`agui.*` / `a2a.*` / `mcp.*` / `skills.*` / `otel.*` / `metrics.*` / `devui.*`）

| 模块前缀 | 关键属性与默认值 |
| :--- | :--- |
| **`openhusky.agui.*`** | `enabled=true`、`approval-timeout=5m`、`emit-initial-state-snapshot=true`；`mvc.{enabled=true, base-path="/agui", allow-anonymous=false, heartbeat-interval=15s, disconnect-policy=DETACH, startup-timeout=30s, sse-timeout=30m, max-request-body-bytes=4MiB}` |
| **`openhusky.a2a.*`** | `enabled=true`、`mvc-enabled=true`、`rpc-path="/a2a"`、`agent-name="openhusky-agent"`、`agent-description="OpenHusky AI Agent"`、`agent-version="1.0.0"`、`public-url=""`、`streaming-enabled=true`、`public-agent-card=true`、`allow-anonymous=false`、`heartbeat-interval=15s`、`startup-timeout=30s`、`sse-timeout=30m`、`max-request-body-bytes=4MiB` |
| **`openhusky.mcp.*`** | `enabled=true`、`resilient-startup=false`、`naming=MCP_PREFIXED`、`session-mode=TENANT_SCOPED_STATEFUL`、`max-scoped-sessions=1024`、`session-idle-ttl=30m`、`auto-refresh=true`、`refresh-debounce=200ms`、`refresh-ttl=5m`、`auto-register-tools=true`、`register-resource-tools=false`、`resource-max-chars=32000`、`resource-max-bytes=65536`、`include-server-instructions=false`、`config-file=null`、`servers.<name>.{enabled=true,transport,url,headers,command,env,timeout=30s,trust-read-only-hint=false,agents[]}` |
| **`openhusky.skills.*`** | `enabled=true`、`locations=[]`、`strict=false`、`max-resource-bytes=65536`、`auto-register-tools=true`、`append-to-system-prompt=true` |
| **`openhusky.otel.*`** | `enabled=true`、`agent-name="openhusky-agent"`、`capture-content=false`、`content-capture-mode=NO_CONTENT`、`max-captured-chars=4096`、`record-lifecycle-span-events=true`、`emit-legacy-gen-ai-system=true`、`metrics-enabled=true` |
| **`openhusky.metrics.micrometer.*`** | `enabled=null`（自动：当存在 `MeterRegistry` 且未启用 OTel Metrics 时激活） |
| **`openhusky.devui.*`** | `enabled=false`（Fail-Closed）、`path="/openhusky-ui"`、`allow-remote=false`、`allow-anonymous-remote=false`、`read-only=false`、`heartbeat-interval=15s`、`startup-timeout=30s`、`sse-timeout=30m`、`max-request-body-bytes=4MiB` |

## 下一步

- [Spring Boot 集成手册](/zh/manual/spring-boot-integration) — 结合持久执行与多 Agent 场景查看典型 YAML 组合示例
- [核心、模型与持久执行 API](/zh/reference/api-core) — 查阅 Java 编程接口速查表
