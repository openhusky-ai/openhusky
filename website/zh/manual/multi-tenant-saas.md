# 多租户 SaaS 架构实战

构建企业级 B2B SaaS 智能体最大的风险不是模型幻觉，而是**租户数据串台、越权调用工具或对账接口、单个大客户打垮全局配额，或注销客户后残留长期记忆与持久队列记录**。本手册完整梳理如何基于 OpenHusky `0.7.2` 构建全链路 Fail-Closed 的多租户 SaaS 架构。

## 架构总览：多租户纵深隔离防线

```text
HTTP / JWT 鉴权 ─► 1. SpringAgUiPrincipalResolver (解析 Principal)
                    │
                    ├─► 2. QuotaPolicy / TurnQuotas (并发/RPM/TPM/队列上限 -> HTTP 429 + Retry-After)
                    ├─► 3. SessionAccessPolicy.TENANT_ISOLATED (幂等去重前强校验归属 -> HTTP 403)
                    ├─► 4. TurnReconciliationPolicy (未知副作用对账专属操作员 RBAC -> HTTP 403)
                    ├─► 5. RunOptionsResolver BYOK + 动态 ToolProvider (零密钥持久 + 按套餐裁剪)
                    ├─► 6. InputGuardrail + OutputStreamGuardrail (脱敏/阻断)
                    ├─► 7. MCP TENANT_SCOPED_STATEFUL (下游按租户独立 Session & Token)
                    └─► 8. Artifact / Memory / Knowledge (按 Principal 强隔离 + GDPR 清理)
```

## 1. 认证与 `Principal` 全链路透传

在入口层将 JWT / OAuth2 Claims 转换为不可变 `Principal`。返回 `null` 或抛出 `AgUiAuthException` 时入口自动 Fail-Closed 拒绝请求（HTTP 401/403）：

```java
import dev.openhusky.agui.AgUiAuthException;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.spring.SpringAgUiPrincipalResolver;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;

import java.util.Set;

@Configuration
public class TenantSecurityConfig {

    @Bean
    public SpringAgUiPrincipalResolver principalResolver() {
        return request -> {
            Authentication auth = SecurityContextHolder.getContext().getAuthentication();
            if (auth == null || !(auth.getPrincipal() instanceof Jwt jwt)) {
                throw AgUiAuthException.unauthorized("缺少有效 JWT 令牌");
            }
            String userId = jwt.getSubject();
            String tenantId = jwt.getClaimAsString("tenant_id");
            if (userId == null || tenantId == null || tenantId.isBlank()) {
                throw AgUiAuthException.forbidden("令牌缺少 tenant_id 声明");
            }
            Set<String> roles = Set.copyOf(jwt.getClaimAsStringList("roles"));
            return new Principal(userId, tenantId, roles);
        };
    }
}
```

解析出的 `Principal` 会由运行时显式透传至 `TurnStore`、会话校验、工具 `ToolContext`、`ToolResolutionContext`、`McpRequestContext`、`KnowledgeRequest`、`ArtifactScope` 与 `MemoryScope`，全程零 `ThreadLocal` 依赖。

## 2. 持久执行多租户隔离与操作员对账 RBAC

开启持久执行（`openhusky.durable.enabled=true`）后，`DurableTurnRuntime` 的每一个公共方法都强制要求显式传入 `Principal`，并在存储边界贯彻以下隔离防线：

1. **幂等去重与排队前先验权（HTTP `403`）**：首次接入持久模式时，`TurnStore.submit(...)` 会在 `openhusky_durable_session_queues` 原子登记 `(owner_tenant_id, owner_principal_id)`（并核对已有 `SessionHeader`）。后续所有 `submit`、`getTurnView`、`cancelTurn`、`resumeApproval` 与 `GET /agui/turns/{turnId}/events` 都会**先于** `(sessionId, idempotencyKey)` 去重和队列配额校验执行 `SessionAccessPolicy`——跨租户请求直接抛出 `SessionAccessDeniedException`（HTTP **`403 Forbidden`**），杜绝任何探测他租户幂等键或轮次状态的信息泄漏。
2. **持久队列配额与冲突拦截（HTTP `429` / `409`）**：
   - `TurnQuotas(maxQueuedPerSession, maxQueuedPerTenant)` 在 `TurnStore.submit(...)` 事务内原子限制单会话与单租户在途/排队上限，超限抛出 `TURN_QUOTA_EXCEEDED` / `SESSION_QUEUE_QUOTA_EXCEEDED` / `TENANT_QUEUE_QUOTA_EXCEEDED`（映射为 HTTP **`429 Too Many Requests`**）。
   - 相同 `(sessionId, idempotencyKey)` 但请求体摘要不一致时抛出 `TurnIdempotencyConflictException`（HTTP **`409 Conflict`**）。
   - 已切入持久模式的会话若再收到 Direct 内联写入会抛出 `DurableSessionConflictException`（HTTP **`409`**）；进入故障隔离的会话拒绝新提交并抛出 `SessionQuarantinedException`（HTTP **`409`**）。
3. **独立的操作员对账 RBAC（`TurnReconciliationPolicy` → HTTP `403`）**：
   - 解决 `SUSPENDED_UNKNOWN_EFFECT` 未知副作用（`reconcileUnknownEffect(...)` / `POST /agui/turns/{turnId}/reconcile`）属于高危运维动作。
   - `TurnReconciliationPolicy` 默认为 **`TurnReconciliationPolicy.denyAll()`**（Fail-Closed），并与 `SessionAccessPolicy` 叠加生效。非授权租户用户尝试对账会抛出 `ReconciliationDeniedException`（HTTP **`403 Forbidden`**）。

```java
@Bean
public TurnReconciliationPolicy strictOperatorReconciliationPolicy() {
    return (operator, turn, unknownEffect, resolution) ->
            operator.roles().contains("OPS_ADMIN")
                    && operator.tenantId().equals(turn.tenantId());
}
```

## 3. 零密钥持久 BYOK 与按租户动态工具

在 `ApprovalMode.SUSPEND` 与持久执行模式下，**`openhusky_turns`、`openhusky_approvals` 与 `openhusky_session_entries` 绝不落盘任何大模型 API Key 或 `LlmClient` 凭证**。当任意 Worker Pod 认领排队轮次或恢复人工挂起审批时，内核通过 `RunOptionsResolver` 按需从密钥库动态水合租户专属模型与收紧版权限策略：

```java
import dev.openhusky.ai.catalog.ModelCatalog;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.transport.Providers;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.runtime.RunOptionsResolver;
import dev.openhusky.core.tool.ToolContextKey;
import dev.openhusky.core.tool.ToolProvider;

public static final ToolContextKey<String> TENANT_PLAN =
        ToolContextKey.of("tenantPlan", String.class, "standard");

@Bean
public RunOptionsResolver tenantRunOptionsResolver(TenantConfigService tenantConfigs) {
    return ctx -> {
        TenantConfig cfg = tenantConfigs.load(ctx.principal().tenantId());
        RunOptions.Builder opts = RunOptions.builder()
                .toolAttribute(TENANT_PLAN, cfg.planTier());

        // 1. BYOK：企业客户使用自有端点与密钥（不落盘、跨 Pod 动态水合）
        if (cfg.hasByokKey()) {
            opts.model(ModelCatalog.defaults().require(cfg.preferredModel()))
                .llmClient(LlmClient.of(Providers.openai(cfg.byokApiKey())));
        }

        // 2. 按租户进一步收紧权限策略（内核通过 PermissionPolicy.strictest 合并，只缩不扩）
        if (!cfg.allowWriteActions()) {
            opts.permissionPolicy(PermissionPolicy.readOnly());
        }
        return opts.build();
    };
}

// 动态按租户套餐挂载高级工具
@Bean
public ToolProvider enterpriseToolsProvider(ExportAuditTool exportAuditTool) {
    return ctx -> "enterprise".equals(ctx.require(TENANT_PLAN))
            ? List.of(exportAuditTool)
            : List.of();
}
```

对于 Direct 模式的同步 HTTP `/agui/run` 请求，可同步配置 `SpringAgUiRunOptionsResolver` 复用同一套租户配置加载逻辑。

## 4. 下游 MCP 租户会话与凭证隔离

当后端连接外部多租户 MCP Server（如 CRM、工单系统）时：

1. 保持默认的 `openhusky.mcp.session-mode=tenant-scoped-stateful`，按 `(tenantId, principalId)` 维护独立上游 MCP Session，严禁跨租户复用。
2. 注册 `McpAuthProvider`，从显式 `McpRequestContext` 中读取当前调用方租户并签发对应凭证：

```java
import dev.openhusky.mcp.McpAuthProvider;

McpAuthProvider tenantMcpAuth = McpAuthProvider.perRequest(ctx -> {
    String token = tokenVault.exchangeForTenant(
            ctx.principal().tenantId(), ctx.principal().principalId());
    return Map.of("Authorization", "Bearer " + token);
});
```

## 5. 护栏与跨 Run 租户配额（HTTP 429）

同时配置输入脱敏、流式输出防泄漏与按租户限流配额：

- **输入护栏**：`RegexPiiGuardrail`（`Mode.REDACT`）在入库前自动脱敏手机号、邮箱与证件号；持久模式还可叠加上游 `AdmissionInputSanitizer` 在 `openhusky_turns.input_json` 落盘前先行脱敏。对高危 Prompt 注入检测可使用 `ExecutionMode.PARALLEL_TRIPWIRE` 与主 LLM 并行执行。
- **流式输出护栏**：`KeywordBlocklistGuardrail` 或自定义 `OutputStreamGuardrail` 实时扫描滑窗，防止模型把内部密钥或跨租户敏感标识吐给前端。
- **租户配额**：单节点使用 `InMemoryTenantQuotaPolicy`；多 Pod 集群实现 `QuotaPolicy` 对接 Redis Lua 令牌桶：
  - `acquireRun` 拒绝时抛出 `QuotaExceededException` → AG-UI 自动返回 **HTTP `429 Too Many Requests`** 及 `Retry-After` 头。
  - `checkBeforeStep` 在多步循环中实时控制单租户 TPM 与日成本预算，超限即优雅终止并返回 `RunTerminationReason.QUOTA_EXCEEDED`。

## 6. 数据面隔离与 GDPR 合规清理

| 数据面 | 隔离键 | Fail-Closed 约束 | 退租/注销清理方式 |
| :--- | :--- | :--- | :--- |
| **会话树与持久队列** | `SessionHeader.principal` / `owner_tenant_id` | `SessionAccessPolicy.TENANT_ISOLATED` 校验，越权抛 `SessionAccessDeniedException` | 取消在途持久轮次与定时任务，按 `(tenantId, principalId)` 删除会话 |
| **产物存储** | `ArtifactScope` (`tenantId`, `principalId`, `sessionId`, `visibility`) | 默认关闭 `allow-tenant-scope`；越权读取返回 `Optional.empty()` | 按租户/会话清理或依赖 TTL 自动过期 |
| **长期记忆** | `MemoryScope` (`tenantId`, `principalId`, `agentId`, `namespace`) | 严格限定在当前 Scope 内检索与修改 | 调用 `memoryStore.deleteByPrincipal(tenantId, principalId)` 一键彻底清除 |
| **知识检索** | `KnowledgeRequest.principal()` | 底层检索强制拼装 `tenant_id` 过滤条件；工具侧白名单校验 `allowedFilterKeys` | 从向量库/ES 删除对应 `tenant_id` 分片或文档 |

## 下一步

- [端到端场景配方](/zh/manual/recipes) — 获取企业多租户助手与抗崩溃订单退款的完整代码模板
- [生产部署与运维手册](/zh/manual/production-handbook) — 查看多 Pod K8s 数据库迁移、停机排空与告警监控配置
