# Spring Boot 配置属性参考（`openhusky.*`）

本文档列出 `openhusky-spring-boot-starter`（`0.3.1`）中 `OpenHuskyProperties` 绑定的全部配置属性、Java 类型、默认值与生效条件（均已与 `OpenHuskyProperties.java` 及各 `OpenHusky*AutoConfiguration.java` 源码核对一致）。

---

## 顶层开关

| 属性名 | 类型 | 默认值 | 说明 |
|---|---|---|---|
| `openhusky.enabled` | `boolean` | `true` | 全局总开关；设为 `false` 时关闭全部 OpenHusky 自动装配（Core、SQLite、OTel、AG-UI 与 MVC）。 |

---

## 模型供应商配置（`openhusky.provider.*`）

| 属性名 | 类型 | 默认值 | 可选值 / 行为说明 |
|---|---|---|---|
| `openhusky.provider.type` | `String` | `null` | **内置驱动类型**（需与自定义 `LlmProvider` Bean 二选一）：`openai` \| `openai-responses` \| `anthropic` \| `gemini` \| `deepseek` \| `qwen` \| `zhipu` \| `mistral` \| `openrouter` \| `ollama` \| `litellm`。 |
| `openhusky.provider.api-key` | `String` | `""` | 模型服务商 API Key。 |
| `openhusky.provider.base-url` | `String` | `null` | 覆盖默认 API 基础地址；当 `type=litellm` 时为**必填项**。 |
| `openhusky.provider.model` | `String` | `"gpt-4.1"` | 模型 ID；优先从 `ModelCatalog.defaults()` 查找元数据，未命中时回退为 `ModelSpec.custom(...)`。 |
| `openhusky.provider.context-window` | `Integer` | `null` | 显式覆盖模型上下文窗口大小（未知自定义模型默认 `128000`）。 |
| `openhusky.provider.max-output-tokens` | `Integer` | `null` | 显式覆盖模型最大输出 Token 上限（未知自定义模型默认 `8192`）。 |
| `openhusky.provider.retry-enabled` | `boolean` | `true` | 是否为自动装配的 `LlmClient` 默认添加 `RetryInterceptor.defaults()`。 |

---

## 运行时内核配置（`openhusky.runtime.*`）

| 属性名 | 类型 | 默认值 | 可选值 / 行为说明 |
|---|---|---|---|
| `openhusky.runtime.system-prompt` | `String` | `""` | 默认静态系统提示词（可通过 `AgentRuntimeCustomizer` 设置动态 `systemPromptSupplier` 覆盖）。 |
| `openhusky.runtime.temperature` | `Double` | `null` | 可选采样温度（`null` 表示沿用模型厂商默认值）。 |
| `openhusky.runtime.max-output-tokens` | `Integer` | `null` | 可选单步最大输出 Token 数限制。 |
| `openhusky.runtime.max-steps-per-turn` | `int` | `32` | 单轮对话最大「推理 + 工具」循环步数。 |
| `openhusky.runtime.reasoning-effort` | `ReasoningEffort` | `NONE` | 推理深度：`NONE` \| `MINIMAL` \| `LOW` \| `MEDIUM` \| `HIGH` \| `XHIGH`。 |
| `openhusky.runtime.cache-retention` | `CacheRetention` | `SHORT` | Prompt 缓存保留策略：`NONE` \| `SHORT` \| `LONG`。 |
| `openhusky.runtime.cache-key` | `String` | `null` | 可选的 Prompt 缓存路由键。 |
| `openhusky.runtime.tool-timeout` | `Duration` | `2m` (`PT2M`) | 默认单个工具调用超时时间（当工具自身未指定超时时生效）。 |
| `openhusky.runtime.approval-timeout` | `Duration` | `null` | 可选的运行时级 HITL 审批等待超时（`null` 表示由审批处理器自身超时或 `AbortSignal` 控制）。 |
| `openhusky.runtime.max-total-tokens-per-run` | `int` | `0` | 单次 Run 累计 Token 硬预算（`0` 表示不限制）。 |
| `openhusky.runtime.max-run-duration` | `Duration` | `null` | 可选的单次 Run 最大挂钟时长。 |
| `openhusky.runtime.session-access-policy` | `SessionAccessPolicy` | `TENANT_ISOLATED` | 多租户会话访问隔离策略：`TENANT_ISOLATED` \| `PRINCIPAL_ISOLATED` \| `UNRESTRICTED`。 |
| `openhusky.runtime.doom-loop-guard-enabled` | `boolean` | `true` | 是否自动注册 `DoomLoopGuardInterceptor.defaults()`。 |
| `openhusky.runtime.output-offload-max-bytes` | `int` | `32768` | `OutputOffloadToolInterceptor.inMemory(...)` 内联输出字符阈值（`<= 0` 表示禁用）。 |

---

## 工具权限策略（`openhusky.permissions.*`）

| 属性名 | 类型 | 默认值 | 可选值 / 行为说明 |
|---|---|---|---|
| `openhusky.permissions.mode` | `Permissions.Mode` | `FAIL_CLOSED` | 基础策略预设：`FAIL_CLOSED` \| `READ_ONLY` \| `REQUIRE_APPROVAL_FOR_WRITES` \| `ALLOW_ALL`。 |
| `openhusky.permissions.allow-read-only-tools` | `boolean` | `false` | 当 `mode=FAIL_CLOSED` 时，是否自动放行声明了 `readOnly=true` 的工具。 |
| `openhusky.permissions.allow` | `List<String>` | `[]` | 显式放行的工具名或前缀通配符列表（如 `mcp__docs__*`）。 |
| `openhusky.permissions.require-approval` | `List<String>` | `[]` | 要求人工审批（HITL）的工具名或前缀通配符列表。 |
| `openhusky.permissions.deny` | `List<String>` | `[]` | 显式拒绝的工具名或前缀通配符列表（优先级最高）。 |

---

## 会话存储配置（`openhusky.session.*`）

| 属性名 | 类型 | 默认值 | 可选值 / 行为说明 |
|---|---|---|---|
| `openhusky.session.store` | `Session.StoreType` | `IN_MEMORY` | 存储后端：`IN_MEMORY` \| `JSONL` \| `SQLITE`（选择 `SQLITE` 需在 classpath 中引入 `openhusky-session-sqlite`）。 |
| `openhusky.session.path` | `String` | `null` | `JSONL` 模式的会话目录路径，或 `SQLITE` 模式的 `.db` 文件路径（非内存模式下**必填**）。 |

---

## 工具扫描配置（`openhusky.tools.*`）

| 属性名 | 类型 | 默认值 | 说明 |
|---|---|---|---|
| `openhusky.tools.auto-scan` | `boolean` | `true` | 是否自动扫描容器中标注 `@OpenHuskyTools` 的 Bean 及全部 `AgentTool` Bean 并注册进 `AgentRuntime`。 |

---

## OpenTelemetry 可观测性配置（`openhusky.otel.*`）

| 属性名 | 类型 | 默认值 | 说明 |
|---|---|---|---|
| `openhusky.otel.enabled` | `boolean` | `true` | 当 classpath 存在 `openhusky-otel` 且容器存在 `OpenTelemetry` Bean 时启用自动埋点。 |
| `openhusky.otel.agent-name` | `String` | `"openhusky-agent"` | 写入根 Span 的 `gen_ai.agent.name` 属性值。 |
| `openhusky.otel.capture-content` | `boolean` | `false` | 是否在 Span 属性中记录工具参数、工具返回值与纠偏文本（隐私默认关闭）。 |

---

## AG-UI 协议与 Spring MVC 配置（`openhusky.agui.*`）

| 属性名 | 类型 | 默认值 | 说明 |
|---|---|---|---|
| `openhusky.agui.enabled` | `boolean` | `true` | 当 classpath 存在 `openhusky-agui` 时自动装配 `AgUiApprovalBroker`、`AgUiRunner` 及停机钩子。 |
| `openhusky.agui.approval-timeout` | `Duration` | `5m` (`PT5M`) | `AgUiApprovalBroker` 等待人工审批回调的最大超时时间（必须为正值）。 |
| `openhusky.agui.emit-initial-state-snapshot` | `boolean` | `true` | 当会话已有投影状态时，是否在 `RUN_STARTED` 后立即发射 `STATE_SNAPSHOT`。 |
| `openhusky.agui.mvc.enabled` | `boolean` | `true` | 当引入 `spring-boot-starter-web` 时启用 `OpenHuskyAgUiMvcController`。 |
| `openhusky.agui.mvc.base-path` | `String` | `"/agui"` | AG-UI MVC 控制器的基础路由前缀（映射 `/run`、`/steer`、`/abort`、`/approve`）。 |
| `openhusky.agui.mvc.allow-anonymous` | `boolean` | `false` | **默认拒绝（Fail-Closed）安全开关**：当容器未注册 `SpringAgUiPrincipalResolver` Bean 时，仅当显式设为 `true` 才会激活 MVC 控制器。 |
| `openhusky.agui.mvc.heartbeat-interval` | `Duration` | `15s` (`PT15S`) | SSE 周期性保活注释帧（`: keepalive`）间隔；零或负值禁用心跳。 |
| `openhusky.agui.mvc.disconnect-policy` | `Agui.Mvc.DisconnectPolicy` | `DETACH` | 客户端 SSE 断连时的处理策略：`DETACH`（仅断开流写出，后台 Run 继续完成并持久化） \| `ABORT`（立即触发 `AbortSignal` 取消运行）。 |
