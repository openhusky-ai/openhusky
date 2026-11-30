# Production Cookbook & Recipes

Practical recipes for testing, extending, budgeting, and operating OpenHusky agents in production.

## 1. Deterministic Offline Testing (Zero API Keys)

`LlmProvider` is a `@FunctionalInterface`. In JUnit 5 tests, replace live HTTP calls with a scripted provider to verify tool execution order, permissions, HITL approvals, steering, and compaction deterministically in milliseconds:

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
        // Step 1: request a tool call
        var call = new ContentBlock.ToolCallBlock("tc-1", "lookup_order", Map.of("orderId", "#1042"));
        var msg = new Message.AssistantMessage(List.of(call), StopReason.TOOL_USE, TokenUsage.ZERO, Map.of());
        return new ChatResponse(msg, StopReason.TOOL_USE, TokenUsage.ZERO, "mock", req.model().id());
    }
    // Step 2: emit final answer
    onEvent.accept(new StreamEvent.TextDelta("Order #1042 arrives tomorrow at 14:00."));
    var msg = Message.AssistantMessage.ofText("Order #1042 arrives tomorrow at 14:00.");
    return new ChatResponse(msg, StopReason.END_TURN, TokenUsage.ZERO, "mock", req.model().id());
};

try (AgentRuntime runtime = AgentRuntime.builder()
        .provider(scripted)
        .model(ModelSpec.custom("mock-model", 128_000, 4_096))
        .toolsFrom(new OrderTools())
        .permissionPolicy(PermissionPolicy.readOnly())
        .build()) {

    AgentSession session = runtime.openSession();
    RunResult result = session.prompt("Where is order #1042?");
    assertEquals("Order #1042 arrives tomorrow at 14:00.", result.finalText());
    assertEquals(2, result.stepsExecuted());
}
```

## 2. Writing Custom `StepInterceptor` & `ToolInterceptor`

Both interceptors follow an OkHttp-style synchronous waterfall chain—ideal for rate limiting, audit logging, PII redaction, or dynamic prompt injection:

```java
import dev.openhusky.core.interceptor.ToolInterceptor;
import dev.openhusky.core.tool.ToolResult;

ToolInterceptor auditAndRedact = (invocation, next) -> {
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

Register interceptors on `AgentRuntime.builder()` via `.stepInterceptor(...)` and `.toolInterceptor(...)`. Interceptors execute in registration order.

## 3. Hierarchical Multi-Agent Delegation (`SubagentTool`)

Wrap any specialized `AgentRuntime` inside a `SubagentTool` so a parent agent can delegate focused tasks to a bounded child agent with automatic:
- **Linked `AbortSignal` cancellation** (aborting the parent immediately cancels child runs)
- **Recursion depth guard** (`maxDelegationDepth`)
- **Read-only propagation** (if the child runtime's policy only permits read-only tools, `SubagentTool.readOnly()` automatically evaluates to `true`)
- **Session lineage & `session_id` resume** (child sessions record `parentSessionId` and `sessionKind=subagent`, strictly verified against tenant and principal)

```java
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.subagent.SubagentTool;

import java.time.Duration;

AgentRuntime researchRuntime = AgentRuntime.builder()
        .llmClient(llmClient)
        .model(fastModel)
        .systemPrompt("You are a read-only research specialist. Return concise factual findings.")
        .sessionStore(sharedStore)
        .tools(readOnlyTools)
        .permissionPolicy(PermissionPolicy.readOnly())
        .maxStepsPerTurn(12)
        .build();

SubagentTool researchSubagent = SubagentTool.builder(
                "research_subagent",
                "Delegate deep read-only investigation tasks to a specialist subagent.",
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
                .allowReadOnlyTools() // Allows research_subagent automatically!
                .build())
        .build();
```

## 4. Implementing a Custom `SessionStore` SPI (PostgreSQL / MySQL)

When running stateless multi-replica services behind a load balancer, implement `dev.openhusky.session.SessionStore` over your existing database (PostgreSQL, MySQL, CockroachDB, etc.):

**Recommended schema (2 tables):**
1. `session_headers(id PK, tenant_id, principal_id, agent_id, session_key, parent_session_id, title, active_leaf_id, metadata_json, created_at, updated_at)`
2. `session_entries(id PK, session_id FK, parent_id, seq BIGSERIAL, entry_type, payload_json, created_at)`

**Three critical SPI invariants to preserve:**
1. **`appendToLeaf(sessionId, entryFactory)` must be atomic**: Lock the session row (`SELECT active_leaf_id FROM session_headers WHERE id = ? FOR UPDATE`), invoke `entryFactory.apply(currentLeafId)`, insert the entry, and update `active_leaf_id` inside one transaction.
2. **Preserve `null` values in `StatePatchEntry.patch`**: A `null` map value deletes a key in `SessionProjector`—do not strip `null` entries when serializing `payload_json`.
3. **Honor `SessionQuery` filters**: Filter by `tenantId`, `principalId`, `agentId`, `sessionKey`, `includeForkedChildren`, `limit`, and `offset` so `AgentRuntime.listSessions(principal, query)` remains tenant-safe.

## 5. Budgets, Timeouts & Graceful Shutdown

Always configure explicit safety bounds on production `AgentRuntime` instances so runaway prompts cannot exhaust spend or hang threads:

```java
AgentRuntime runtime = AgentRuntime.builder()
        .llmClient(llmClient)
        .model(model)
        .maxStepsPerTurn(20)                           // Max LLM+tool cycles per turn (default: 32)
        .maxTotalTokensPerRun(200_000)                 // Token budget per run (default: 0 = unlimited)
        .maxRunDuration(Duration.ofMinutes(5))         // Wall-clock deadline per run
        .toolTimeout(Duration.ofSeconds(45))           // Per-tool execution timeout (default: 2m)
        .approvalTimeout(Duration.ofMinutes(5))        // Max wait for HITL approval
        .stepInterceptor(DoomLoopGuardInterceptor.defaults())
        .toolInterceptor(OutputOffloadToolInterceptor.inMemory(32_768))
        .build();
```

On JVM shutdown, abort active runs first, then close `AgentRuntime`, external toolkits (`McpToolkit`), and your `SessionStore`:

```java
Runtime.getRuntime().addShutdownHook(new Thread(() -> {
    agUiRunner.abortAll("JVM shutting down");
    runtime.close();
    mcpToolkit.close();
    sessionStore.close();
}));
```
