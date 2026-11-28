# `husky-core`

Zero-framework Java 21 Virtual-Thread Agent Runtime microkernel (depends only on `husky-ai` and `husky-session`).

## Core Capabilities

- **`AgentRuntime` & `AgentSession` & `AgentLoop`**:
  - Virtual-thread concurrent execution for `ToolExecutionMode.PARALLEL_SAFE` tools; ordered execution for `SEQUENTIAL` / sensitive tools.
  - **Steering (`session.steer(...)`)**: Mid-run course correction at tool boundaries, synthesizing skipped `ToolResultBlock`s for unexecuted calls.
  - **Follow-up (`session.followUp(...)`)**: Queued continuation turns after the active turn completes.
  - **Cooperative Cancellation (`session.abort(...)`)**: Propagates `AbortSignal` into in-flight LLM streams and tools.
- **Unified AG-UI-Aligned Event Stream (`AgentEvent`)**: Single `sealed interface` covering runs, turns, steps, text/thinking deltas, tool progress, approvals, `StateDelta`, steering, and compaction.
- **Typed Waterfall Interceptors**: `StepInterceptor` and `ToolInterceptor` for auditing, rate limiting, redaction, and dynamic context injection.
- **Fail-Closed Permissions & HITL Approval**: `PermissionPolicy.failClosed()` with exact/wildcard `allow`, `requireApproval`, `deny`, and `ApprovalDecision.Handler`.
- **In-Loop Context Governance**: `ToolPairSanitizer` (exact `toolCallId` invariant) + `ContextPipeline` micro-pruning + `ContextOverflowException` auto-compaction retry before every model step.

## Quickstart

```java
AgentRuntime runtime = AgentRuntime.builder()
        .llmClient(LlmClient.of(provider).withInterceptor(RetryInterceptor.defaults()))
        .model(ModelCatalog.defaults().require("gpt-4o"))
        .systemPrompt("You are a helpful assistant.")
        .tool(myTool)
        .permissionPolicy(PermissionPolicy.failClosed()
                .allow("search_products")
                .requireApproval("create_order")
                .build())
        .approvalHandler(req -> ApprovalDecision.approveOnce())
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
./mvnw -B -ntp test -pl husky-core

# Live end-to-end LiteLLM test (requires LITELLM_BASE_URL & LITELLM_API_KEY)
./mvnw -B -ntp test -pl husky-core -Plive-tests -Dtest=LiteLLMCoreLiveTest
```
