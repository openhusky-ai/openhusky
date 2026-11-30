# 生产实战手册（Cookbook）

本手册面向真实研发与运维场景，涵盖离线测试、自定义拦截器、子 Agent 委派、自定义数据库持久化以及生产预算与停机治理。

## 1. 零 API Key 确定性离线单元测试

`LlmProvider` 是一个标准 `@FunctionalInterface`。在 JUnit 5 中，你可以用几行代码编写脚本化 Provider，毫秒级确定性验证工具并发、权限策略、HITL 审批、实时 `steer` 与上下文压缩逻辑：

```java
import dev.openhusky.ai.model.*;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.RunResult;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

AtomicInteger step = new AtomicInteger(0);
LlmProvider scripted = (req, signal, onEvent) -> {
    if (step.getAndIncrement() == 0) {
        // 第 1 步：模拟模型发起工具调用
        var call = new ContentBlock.ToolCallBlock("tc-1", "lookup_order", Map.of("orderId", "#1042"));
        var msg = new Message.AssistantMessage(List.of(call), StopReason.TOOL_USE, TokenUsage.ZERO, Map.of());
        return new ChatResponse(msg, StopReason.TOOL_USE, TokenUsage.ZERO, "mock", req.model().id());
    }
    // 第 2 步：模拟流式输出最终回复
    onEvent.accept(new StreamEvent.TextDelta("订单 #1042 预计明天 14:00 送达。"));
    var msg = Message.AssistantMessage.ofText("订单 #1042 预计明天 14:00 送达。");
    return new ChatResponse(msg, StopReason.END_TURN, TokenUsage.ZERO, "mock", req.model().id());
};

try (AgentRuntime runtime = AgentRuntime.builder()
        .provider(scripted)
        .model(ModelSpec.custom("mock-model", 128_000, 4_096))
        .toolsFrom(new OrderTools())
        .permissionPolicy(PermissionPolicy.readOnly())
        .build()) {

    AgentSession session = runtime.openSession();
    RunResult result = session.prompt("查一下订单 #1042 的状态");
    assertEquals("订单 #1042 预计明天 14:00 送达。", result.finalText());
    assertEquals(2, result.stepsExecuted());
}
```

## 2. 编写自定义 `StepInterceptor` 与 `ToolInterceptor`

拦截器采用 OkHttp 风格的同步瀑布责任链，适合做限流、审计日志、敏感字段脱敏或动态请求改写：

```java
import dev.openhusky.core.interceptor.ToolInterceptor;
import dev.openhusky.core.tool.ToolResult;

ToolInterceptor auditInterceptor = (invocation, next) -> {
    long startNs = System.nanoTime();
    String toolName = invocation.tool().spec().name();
    String tenantId = invocation.context().principal().tenantId();

    ToolResult result = next.proceed(invocation);

    long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
    auditLog.info("tenant={} tool={} error={} durationMs={}",
            tenantId, toolName, result.isError(), elapsedMs);
    return result;
};
```

通过 `AgentRuntime.builder().stepInterceptor(...)` / `.toolInterceptor(...)` 注册，按注册顺序依次生效。

## 3. 层级化多 Agent 委派（`SubagentTool`）

将任意专职 `AgentRuntime` 封装为 `SubagentTool` 暴露给父 Agent，即可获得：
- **级联取消（Linked `AbortSignal`）**：父会话中止时，所有子 Agent 立即同步取消
- **递归深度防爆保护**：通过 `maxDelegationDepth` 防止无限委派
- **只读权限自动推导**：若子 Runtime 的策略仅允许只读工具，`SubagentTool.readOnly()` 自动为 `true`
- **血缘追踪与 `session_id` 续跑**：子会话自动记录 `parentSessionId` 与 `sessionKind=subagent`，续跑时严格校验租户、主体与父会话归属

```java
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.subagent.SubagentTool;

import java.time.Duration;

AgentRuntime researchRuntime = AgentRuntime.builder()
        .llmClient(llmClient)
        .model(fastModel)
        .systemPrompt("你是只读调研专家，只返回准确简洁的事实结论。")
        .sessionStore(sharedStore)
        .tools(readOnlyTools)
        .permissionPolicy(PermissionPolicy.readOnly())
        .maxStepsPerTurn(12)
        .build();

SubagentTool researchSubagent = SubagentTool.builder(
                "research_subagent",
                "将深度只读调研任务委派给专职子智能体。",
                researchRuntime)
        .inheritHistory(false)
        .maxDelegationDepth(2)
        .timeout(Duration.ofMinutes(3))
        .build();

AgentRuntime parentRuntime = AgentRuntime.builder()
        .llmClient(llmClient)
        .model(primaryModel)
        .sessionStore(sharedStore)
        .tool(researchSubagent)
        .permissionPolicy(PermissionPolicy.failClosed()
                .allowReadOnlyTools() // 自动放行只读 research_subagent
                .build())
        .build();
```

## 4. 实现自定义 `SessionStore` SPI（接入 PostgreSQL / MySQL）

在多副本无状态部署场景下，只需实现 `dev.openhusky.session.SessionStore` 即可接入 PostgreSQL、MySQL 或任意自有数据库：

**推荐表结构（2 张表）：**
1. `session_headers(id PK, tenant_id, principal_id, agent_id, session_key, parent_session_id, title, active_leaf_id, metadata_json, created_at, updated_at)`
2. `session_entries(id PK, session_id FK, parent_id, seq BIGSERIAL, entry_type, payload_json, created_at)`

**实现 SPI 时的 3 条核心不变量：**
1. **`appendToLeaf(sessionId, entryFactory)` 必须原子化**：在同一事务内行锁读取当前叶子节点（`SELECT active_leaf_id FROM session_headers WHERE id = ? FOR UPDATE`），调用 `entryFactory.apply(currentLeafId)` 生成节点，写入 `session_entries` 并更新 `active_leaf_id`，避免并发写入产生意外分叉。
2. **保留 `StatePatchEntry.patch` 中的 `null` 值**：在 `SessionProjector` 语义中，`null` 表示删除对应键，序列化 `payload_json` 时切勿过滤 `null`。
3. **完整实现 `SessionQuery` 过滤条件**：按 `tenantId`、`principalId`、`agentId`、`sessionKey`、`includeForkedChildren`、`limit` 与 `offset` 过滤，确保 `AgentRuntime.listSessions(principal, query)` 严格隔离多租户数据。

## 5. 预算控制、超时与优雅停机

生产环境强烈建议为 `AgentRuntime` 配置完整的安全边界，避免异常循环消耗过多 Token 或悬挂连接：

```java
AgentRuntime runtime = AgentRuntime.builder()
        .llmClient(llmClient)
        .model(model)
        .maxStepsPerTurn(20)                           // 单轮最大推理步数（默认 32）
        .maxTotalTokensPerRun(200_000)                 // 单次 Run 总 Token 预算（默认 0 不限）
        .maxRunDuration(Duration.ofMinutes(5))         // 单次 Run 最大挂钟时长
        .toolTimeout(Duration.ofSeconds(45))           // 单个工具执行超时（默认 2 分钟）
        .approvalTimeout(Duration.ofMinutes(5))        // HITL 人工审批最长等待时间
        .stepInterceptor(DoomLoopGuardInterceptor.defaults())
        .toolInterceptor(OutputOffloadToolInterceptor.inMemory(32_768))
        .build();
```

进程退出时按「先中止活跃 Run → 再关闭 Runtime → 再释放外部连接与存储」的顺序回收资源：

```java
Runtime.getRuntime().addShutdownHook(new Thread(() -> {
    agUiRunner.abortAll("JVM shutting down");
    runtime.close();
    mcpToolkit.close();
    sessionStore.close();
}));
```
