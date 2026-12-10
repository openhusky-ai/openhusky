# 安全护栏与治理

生产环境中的 Agent 往往拥有查库、退款、发工单甚至执行代码的权限。OpenHusky 将安全控制直接内建在运行时内核，以 **Fail-Closed（默认拒绝）** 为第一原则，覆盖身份隔离、工具权限与审批、输入/流式输出护栏以及跨 Run 租户配额四道防线。

## 1. 身份透传与会话隔离：`Principal` & `TENANT_ISOLATED`

OpenHusky 不依赖易在虚拟线程和异步回调中泄漏的 `ThreadLocal`，而是通过显式不可变记录 `Principal`（包含 `principalId`、`tenantId`、`roles`）贯穿会话打开、工具调用、MCP 透传、知识检索、产物与记忆全链路。

`AgentRuntime` 默认启用 `SessionAccessPolicy.TENANT_ISOLATED`：

- 创建会话时将 `Principal` 归属写入 `SessionHeader`。
- 后续打开、续跑、Steer、Abort、审批恢复或查询历史时，内核强制校验调用方租户与归属权，越权操作直接抛出 `SessionAccessDeniedException`。

```java
Principal caller = Principal.of("ops-alice", "acme-corp");
AgentSession session = runtime.openSession("session-101", caller);
```

## 2. 工具权限与组合策略：`PermissionPolicy`

所有工具调用在进入实际执行前都必须通过 `PermissionPolicy` 审查，返回三种明确决策：`ALLOW`、`REQUIRE_APPROVAL` 或 `DENY`。

- **默认 Fail-Closed**：`PermissionPolicy.failClosed()` 拒绝一切未显式放行的工具。
- **策略收紧组合（`strictest`）**：使用 `PermissionPolicy.strictest(first, second)` 合并全局安全底线与租户/Profile 级策略——遵循最严优先（`DENY > REQUIRE_APPROVAL > ALLOW`），确保低层扩展永远无法越过平台安全底线。

```java
import dev.openhusky.core.policy.PermissionPolicy;

PermissionPolicy platformBaseline = PermissionPolicy.failClosed()
        .allow("lookup_*", "search_knowledge")
        .requireApproval("refund_*", "delete_*")
        .deny("drop_table")
        .build();

// 与租户或单次 RunOptions 策略做最严合并
PermissionPolicy effective = PermissionPolicy.strictest(platformBaseline, tenantPolicy);
```

## 3. HITL 人工审批：`BLOCKING` vs `SUSPEND` 与参数改写

当策略返回 `REQUIRE_APPROVAL` 时，运行时支持两种审批模式：

| 模式 | 适用部署 | 运行机制 |
| :--- | :--- | :--- |
| **`ApprovalMode.BLOCKING`** | 单机 / 本地开发 / 同步 CLI | 挂起当前虚拟线程等待 `ApprovalHandler` 或 `AgUiApprovalBroker` 回调 |
| **`ApprovalMode.SUSPEND`** | 无状态多 Pod K8s 生产集群 | 持久化 `PendingApprovalEntry`、立即释放线程与 Fencing Lease，返回 `RunTerminationReason.SUSPENDED_WAITING_APPROVAL`；人工审批回调可命中任意 Pod，通过 `session.resumeApproval(approvalId, decision)` 断点续跑 |

### 审批参数改写（Modified Arguments）

审批人不仅可以批准（`APPROVE_ONCE` / `APPROVE_SESSION`）或拒绝（`REJECT`），还可以在批准时**安全改写工具参数**（例如把 Agent 申请的 `$500` 退款改为 `$200`）：

```java
import dev.openhusky.core.policy.ApprovalDecision;
import java.util.Map;

ApprovalDecision modified = ApprovalDecision.approveOnceWithModifiedArgs(
        Map.of("orderId", "ORD-901", "amountUsd", 200.00)
);
RunResult resumed = session.resumeApproval(approvalId, modified);
```

改写后的参数仅在 `APPROVE_ONCE` 下生效，执行前会重新经过 JSON Schema 校验并持久化审计记录。

## 4. 内核级安全护栏：输入与流式输出

OpenHusky `0.7.0` 在内核提供了无需外部网关即可生效的输入与输出安全护栏，触发时统一发出 `AgentEvent.GuardrailTriggered`（AG-UI 映射为 `openhusky:guardrail_triggered`）并计入 OTel 指标：

### 输入护栏：`InputGuardrail`

覆盖全部外部输入通道（`USER_PROMPT`、`FOLLOW_UP`、`STEERING`、`CONTEXT_INJECT`），支持两种执行模式：

- **`BLOCKING`（默认）**：在写入 `SessionStore` 与调用 LLM 之前同步执行，支持 `Allow`、`Modify`（如 PII 脱敏后再落库）与 `Block`（可选 `HistoryPolicy`：`OMIT` / `PERSIST_REDACTED` / `PERSIST_REFUSAL_ONLY`）。
- **`PARALLEL_TRIPWIRE`**：在虚拟线程上与主 LLM 调用**并行执行**，避免增加首字延迟（TTFT）。配合内核暂存提交（Staged Commit）、提前工具执行门控与可选输出缓冲（`bufferOutputUntilParallelGuardrailsPass`），一旦触发 Tripwire 立即中止主请求并拦截副作用（仅支持 `Allow` 与 `Block`）。

### 流式输出护栏：`OutputStreamGuardrail`

嵌入模型流式事件翻译管道（覆盖 `TEXT` 与 `THINKING` 通道），每次尝试自动开启独立 `Session` 并在 `finally` 关闭：

- 内置 `RegexPiiGuardrail`（支持邮箱、手机号、身份证/银行卡等正则脱敏或阻断）与 `KeywordBlocklistGuardrail`（支持滑窗跨 chunk 关键词掩码或阻断），以及用于外部审核模型的 `SlidingWindowBatchOutputGuardrail`。
- 返回 `ChunkAction.Emit` / `Hold`（滑窗暂存等待边界字符）/ `Block`（支持 `retractPrevious` 通知前端撤回已输出片段并替换为安全文案）。

```java
import dev.openhusky.core.guardrail.KeywordBlocklistGuardrail;
import dev.openhusky.core.guardrail.RegexPiiGuardrail;

RegexPiiGuardrail piiRedactor = RegexPiiGuardrail.builder()
        .mode(RegexPiiGuardrail.Mode.REDACT)
        .build();

KeywordBlocklistGuardrail secretMasker = KeywordBlocklistGuardrail.builder()
        .keyword("INTERNAL_SECRET_99")
        .mode(KeywordBlocklistGuardrail.Mode.MASK)
        .maskText("[REDACTED]")
        .build();

AgentRuntime runtime = AgentRuntime.builder()
        .provider(provider)
        .model(model)
        .inputGuardrail(piiRedactor)
        .outputStreamGuardrail(secretMasker)
        .build();
```

## 5. 跨 Run 租户配额治理：`QuotaPolicy`

除单次运行保护（`maxStepsPerTurn`、`maxTotalTokensPerRun`、`maxRunDuration` 与 `DoomLoopGuardInterceptor`）外，`QuotaPolicy` SPI 提供跨会话、跨 Run 的租户级资源治理：

- **Run 准入（`acquireRun`）**：在 `RunStarted` 之前校验并发数、RPM、TPM 与日成本预算；超限时抛出 `QuotaExceededException`，AG-UI 协议层自动映射为 **HTTP `429 Too Many Requests`**（附带 `Retry-After` 响应头）。
- **步前检查（`checkBeforeStep`）与真实扣减（`recordStepUsage`）**：支持 `Allow`、`Throttle` 或 `Deny`（中途中止并返回 `RunTerminationReason.QUOTA_EXCEEDED`），退出时在 `finally` 中幂等释放 `QuotaLease`。

```java
import dev.openhusky.core.quota.InMemoryTenantQuotaPolicy;

InMemoryTenantQuotaPolicy quota = InMemoryTenantQuotaPolicy.builder()
        .maxConcurrentRuns(8)
        .requestsPerMinute(120)
        .tokensPerMinute(200_000)
        .maxDailyCostUsd(50.0)
        .build();
```

多 Pod 集群中可实现 `QuotaPolicy` 对接 Redis 令牌桶或数据库配额中心。

## 全链路 Fail-Closed 隔离边界一览

| 子系统 | 默认 Fail-Closed 保障 |
| :--- | :--- |
| **工具权限** | `PermissionPolicy.failClosed()` 默认拒绝一切未显式放行的工具；`strictest` 只能收紧 |
| **动态工具** | 动态 `ToolProvider` 不可覆盖静态工具；跨来源同名冲突直接失败 |
| **会话访问** | `SessionAccessPolicy.TENANT_ISOLATED` 默认阻止跨租户访问 |
| **产物与记忆** | 按 `Principal` + Scope 严格校验；跨租户查询返回空结果不泄露存在性 |
| **知识检索** | `KnowledgeRequest` 强制携带 `Principal`；工具层仅允许白名单过滤键 |
| **MCP 客户端** | 默认 `TENANT_SCOPED_STATEFUL` 会话隔离，防止租户凭证/上下文串台 |
| **HTTP 端点与 DevUI** | AG-UI / A2A Spring MVC 无 `PrincipalResolver` 时拒绝匿名访问；DevUI 默认关闭且仅限本机 `127.0.0.1` |

## 下一步

- [多租户 SaaS 架构实战](/zh/manual/multi-tenant-saas) — 将上述安全原语串联成可上线的企业多租户架构
- [OTel 链路与指标](/zh/integrations/otel) — 监控护栏触发、配额拒绝与审批等待时长指标
- [测试、异常体系与故障排查手册](/zh/manual/testing-and-troubleshooting) — 查看完整安全与配额异常分类表
