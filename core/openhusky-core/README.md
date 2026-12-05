# `openhusky-core`

Zero-framework Java 21 Virtual-Thread Agent Runtime microkernel (depends only on `openhusky-ai` and `openhusky-session`).

## Core Capabilities

- **`AgentRuntime` & `AgentSession` & `AgentLoop`**:
  - Virtual-thread concurrent execution for `ToolExecutionMode.PARALLEL_SAFE` tools; ordered execution for `SEQUENTIAL` / sensitive tools.
  - **Multimodal & Live Switching**: `session.prompt(Message.UserMessage, ...)`, live `session.setModel(...)` / `session.setReasoningEffort(...)` (persisting `ModelChangeEntry` and emitting `AgentEvent.ModelChanged`), and `session.compactNow()`.
  - **Steering & Follow-up**: Mid-run `session.steer(...)` at tool boundaries (synthesizing skipped `ToolResultBlock`s) and `session.followUp(...)` continuation turns.
  - **Cooperative Cancellation & Budgets**: Linked `AbortSignal.createLinked(...)` propagation, per-tool `AgentTool.timeout()` / `AgentRuntime.toolTimeout()`, `maxTotalTokensPerRun`, `maxRunDuration`, and single-active-run concurrency guard.
- **Declarative Java 21 Tool DX (`@Tool`, `@ToolParam`, `AnnotatedToolScanner`)**:
  - Pure JDK 21 reflection + Jackson JSON Schema generation (primitives, `BigDecimal`, `Enum`, `List`/`Set`/arrays, `Map`, `Optional<T>`, cycle-safe nested `record`/POJO), `AgentRuntime.Builder.toolsFrom(beans...)`, and auto-injection of `ToolContext`, `Principal`, and `AbortSignal`.
- **Unified AG-UI-Aligned Event Stream (`AgentEvent`)**:
  - Single `sealed interface` covering runs, turns, steps, text/thinking/`ToolCallDelta` streams, tool progress, `ToolCallFinished` (`details`), approvals, `StateDelta` (with `null` key deletion), steering, compaction, `ModelChanged`, and `DoomLoopDetected`.
- **Production Reliability Interceptors**:
  - `OutputOffloadToolInterceptor`: disk spill or in-memory head+tail truncation for huge tool outputs while preserving `ImageBlock`s and populating `details`.
  - `DoomLoopGuardInterceptor`: stateless history detection of repeated identical tool calls with configurable `nudgeThreshold` (default 3) and `breakThreshold` (default 5).
- **Cut-Point-Safe Context Governance**:
  - `ToolPairSanitizer` + `CompactionCutPoint` (never splits `ToolCall`/`ToolResult` pairs) + `ContextPipeline.prepareBranch(...)` + `StructuredCompactor` (incremental Goal/Constraints/Progress/Artifacts/Next-Steps summaries with deterministic fallback) + `ContextOverflowException` single-retry recovery.
- **Minimal Multi-Agent Delegation (`SubagentTool`)**:
  - `PARALLEL_SAFE` Agent-as-Tool primitive with `SessionHeader.parentSessionId` lineage, optional `inheritHistory` fork, linked `AbortSignal` cancellation, `maxDelegationDepth` guard, and progress forwarding.

## Quickstart

```java
AgentRuntime runtime = AgentRuntime.builder()
        .llmClient(LlmClient.of(provider).withInterceptor(RetryInterceptor.defaults()))
        .model(ModelCatalog.defaults().require("gpt-4o"))
        .systemPromptSupplier(ctx -> "You are helping principal " + ctx.principal().id())
        .toolsFrom(myToolBean)
        .permissionPolicy(PermissionPolicy.failClosed()
                .allow("search_products")
                .requireApproval("create_order")
                .build())
        .approvalHandler(req -> ApprovalDecision.approveOnce())
        .stepInterceptor(DoomLoopGuardInterceptor.defaults())
        .toolInterceptor(OutputOffloadToolInterceptor.inMemory(32_768))
        .build();

AgentSession session = runtime.openSession("session-1", Principal.of("user-42"));
RunResult result = session.prompt("Find running shoes under $80", event -> {
    if (event instanceof AgentEvent.TextDelta td) {
        System.out.print(td.delta());
    }
});
```

## Testing

```bash
# Offline unit, integration & ArchUnit guardrail tests
./mvnw -B -ntp test -pl core/openhusky-core

# Full reactor suite
./mvnw -B -ntp test

# Live end-to-end LiteLLM test (requires LITELLM_BASE_URL & LITELLM_API_KEY)
./mvnw -B -ntp test -Plive-tests -Dtest=LiteLLMCoreLiveTest
```
