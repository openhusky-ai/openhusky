# 多租户 SaaS 架构实战

构建企业级 B2B SaaS 智能体最大的风险不是模型幻觉，而是**租户数据串台、越权调用工具、单个大客户打垮全局模型配额，或注销客户后残留长期记忆**。本手册完整梳理如何基于 OpenHusky `0.7.1` 构建全链路 Fail-Closed 的多租户 SaaS 架构。

## 架构总览：七层租户隔离防线

```text
HTTP/JWT 鉴权 ─► 1. SpringAgUiPrincipalResolver (解析 Principal)
                    │
                    ├─► 2. QuotaPolicy (租户并发/RPM/TPM/日成本准入，超限 HTTP 429)
                    ├─► 3. SessionAccessPolicy.TENANT_ISOLATED (会话归属强校验)
                    ├─► 4. RunOptions BYOK + 动态 ToolProvider (按套餐裁剪工具与模型)
                    ├─► 5. InputGuardrail + OutputStreamGuardrail (脱敏/阻断)
                    ├─► 6. MCP TENANT_SCOPED_STATEFUL (下游按租户独立 Session & Token)
                    └─► 7. Artifact / Memory / Knowledge (按 Principal 强隔离 + GDPR 清理)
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

解析出的 `Principal` 会由运行时显式透传至会话校验、工具 `ToolContext`、`ToolResolutionContext`、`McpRequestContext`、`KnowledgeRequest`、`ArtifactScope` 与 `MemoryScope`，全程零 `ThreadLocal` 依赖。

## 2. 按租户动态工具与 BYOK 模型覆盖

通过 `SpringAgUiRunOptionsResolver` 与动态 `ToolProvider`，实现企业大客户自带密钥（BYOK）、租户专属权限收紧与按套餐动态开放工具：

```java
import dev.openhusky.ai.catalog.ModelCatalog;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.ai.transport.OpenAiChatCompletionsProvider;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.tool.ToolContextKey;
import dev.openhusky.spring.SpringAgUiRunOptionsResolver;

public static final ToolContextKey<String> TENANT_PLAN =
        ToolContextKey.of("tenantPlan", String.class, "standard");

@Bean
public SpringAgUiRunOptionsResolver runOptionsResolver(TenantConfigService tenantConfigs) {
    return (request, input, principal) -> {
        TenantConfig cfg = tenantConfigs.load(principal.tenantId());
        RunOptions.Builder opts = RunOptions.builder()
                .toolAttribute(TENANT_PLAN, cfg.planTier());

        // 1. BYOK：企业客户使用自有 OpenAI/Azure 端点与密钥
        if (cfg.hasByokKey()) {
            LlmClient byokClient = LlmClient.of(new OpenAiChatCompletionsProvider(
                    ProviderConfig.builder("byok-" + cfg.tenantId(), cfg.byokBaseUrl())
                            .apiKey(cfg.byokApiKey())
                            .build()));
            opts.model(ModelCatalog.defaults().require(cfg.preferredModel()))
                    .llmClient(byokClient);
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

## 3. 下游 MCP 租户会话与凭证隔离

当后端连接外部多租户 MCP Server（如 CRM、工单系统）时：

1. 保持默认的 `openhusky.mcp.session-mode=tenant-scoped-stateful`，按 `(tenantId, principalId)` 维护独立上游 MCP Session，严禁跨租户复用。
2. 注册 `McpAuthProvider`，从显式 `McpRequestContext` 中读取当前调用方租户并签发对应凭证：

```java
import dev.openhusky.mcp.McpAuthProvider;
import dev.openhusky.mcp.McpRequestContext;

McpAuthProvider tenantMcpAuth = McpAuthProvider.perRequest(ctx -> {
    String token = tokenVault.exchangeForTenant(
            ctx.principal().tenantId(), ctx.principal().principalId());
    return Map.of("Authorization", "Bearer " + token);
});
```

## 4. 护栏与跨 Run 租户配额（HTTP 429）

同时配置输入脱敏、流式输出防泄漏与按租户限流配额：

- **输入护栏**：`RegexPiiGuardrail`（`Mode.REDACT`）在入库前自动脱敏手机号、邮箱与证件号；对高危 Prompt 注入检测可使用 `ExecutionMode.PARALLEL_TRIPWIRE` 与主 LLM 并行执行，兼顾安全与零首字延迟损耗。
- **流式输出护栏**：`KeywordBlocklistGuardrail` 或自定义 `OutputStreamGuardrail` 实时扫描滑窗，防止模型把内部密钥或跨租户敏感标识吐给前端。
- **租户配额**：单节点使用 `InMemoryTenantQuotaPolicy`；多 Pod 集群实现 `QuotaPolicy` 对接 Redis Lua 令牌桶：
  - `acquireRun` 拒绝时抛出 `QuotaExceededException` → AG-UI 自动返回 **HTTP `429 Too Many Requests`** 及 `Retry-After` 头。
  - `checkBeforeStep` 在多步循环中实时控制单租户 TPM 与日成本预算，超限即优雅终止并返回 `RunTerminationReason.QUOTA_EXCEEDED`。

## 5. 数据面隔离与 GDPR 合规清理

| 数据面 | 隔离键 | Fail-Closed 约束 | 退租/注销清理方式 |
| :--- | :--- | :--- | :--- |
| **会话树** | `SessionHeader.principal` | `SessionAccessPolicy.TENANT_ISOLATED` 校验，越权抛 `SessionAccessDeniedException` | 按 `(tenantId, principalId)` 查询并删除会话 |
| **产物存储** | `ArtifactScope` (`tenantId`, `principalId`, `sessionId`, `visibility`) | 默认关闭 `allow-tenant-scope`；越权读取返回 `Optional.empty()` | 按租户/会话清理或依赖 TTL 自动过期 |
| **长期记忆** | `MemoryScope` (`tenantId`, `principalId`, `agentId`, `namespace`) | 严格限定在当前 Scope 内检索与修改 | 调用 `memoryStore.deleteByPrincipal(tenantId, principalId)` 一键彻底清除 |
| **知识检索** | `KnowledgeRequest.principal()` | 底层检索强制拼装 `tenant_id` 过滤条件；工具侧白名单校验 `allowedFilterKeys` | 从向量库/ES 删除对应 `tenant_id` 分片或文档 |

## 下一步

- [端到端场景配方](/zh/manual/recipes) — 获取企业多租户助手的完整代码组装示例
- [生产部署与运维手册](/zh/manual/production-handbook) — 查看多 Pod K8s 数据库迁移、停机排空与告警监控配置
