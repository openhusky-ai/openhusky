# `openhusky-core`

Zero-framework Java 17+ (native JDK 21+ Virtual Threads via `HuskyExecutors`) Agent Runtime microkernel — depends strictly on `openhusky-ai` and `openhusky-session` (enforced by `ArchitectureGuardrailTest`).

## Maven Coordinates

```xml
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-core</artifactId>
    <version>0.7.2</version>
</dependency>
```

*(Version managed automatically when importing `dev.openhusky:openhusky-bom:0.7.2`.)*

## Core Capabilities

- **`AgentRuntime`, `AgentSession` & `AgentLoop`**:
  - Direct prompts enter `AgentLoop.runTurn` at `PROCESS_INPUT`. Approval resumes enter at `EXECUTE_TOOLS` with the original step coordinates and remaining calls. Both paths enter `ROUTE_AFTER_TOOLS` after tool execution to decide whether to finish or return to `CALL_MODEL`. The run-scoped `DirectTurnHost` retains the session lease context, quota and structured result across follow-ups.
  - `DurableExecutionBridge.executeTurn` creates a `DurableTurnHost` and one `AgentLoop` per claim. The host recovers committed evidence and enters the same loop at `PROCESS_INPUT`, `CALL_MODEL`, `EXECUTE_TOOLS` or `ROUTE_AFTER_TOOLS`. Cleanup and finalization can finish without a model. The caller retains the lease, heartbeat and final store transaction. See [RFC-029](../../docs/rfc/029-unified-agent-loop-and-execution-host.md) for recovery boundaries and V5 rollback.
  - Virtual-thread concurrent execution for `PARALLEL_SAFE` tools, optional mid-stream **`eagerToolExecution(true)`**, and zero-extra-round-trip presentation tools (`AgentTool.endsTurnOnSuccess()`).
  - **Per-Run Multi-Tenancy (`RunOptions`) & Dual Queues**: Per-request overrides of `llmClient`, `model`, `permissionPolicy`, `systemPrompt`, `toolProviders`, `serverTools`, budgets, and typed `toolAttributes`, plus mid-run `steer(...)`, `followUp(...)`, and non-destructive `Command.Inject`.
  - **Cooperative Cancellation & Cluster SPIs**: Cascading `AbortSignal`, 3-stage `CancelTiming`, `SessionLeaseManager`, `RunControlPlane`, `ApprovalMode.SUSPEND`, `ConcurrentRunPolicy`, and `AgentRuntime.shutdownGracefully(Duration)`.
- **Dynamic Tooling & Zero-Dep Schema DX (RFC-020)**:
  - Per-step dynamic **`ToolProvider`** (`ToolResolutionContext` → step-frozen `ResolvedToolCatalog` with deterministic insertion order for Prompt Cache stability).
  - First-class deeply frozen **`ToolContext.state()`** and compile-time typed **`ToolContextKey<T>`** attributes.
  - `@Tool` / `@ToolParam` (targeting `PARAMETER`, `RECORD_COMPONENT`, and `FIELD`) with zero-dependency reflective Bean Validation (`jakarta.validation.constraints.*` / `javax.validation.constraints.*`) and Swagger (`@Schema`) metadata, `sealed interface` polymorphic JSON Schema generation, and pre-compiled tool argument validation.
- **Non-Bypassable Safety Guardrails & Tenant Quotas (RFC-022)**:
  - `dev.openhusky.core.guardrail`: `InputGuardrail` (`BLOCKING` and `PARALLEL_TRIPWIRE` with optional output buffering), real-time `OutputStreamGuardrail`, `SlidingWindowBatchOutputGuardrail`, `KeywordBlocklistGuardrail`, and `RegexPiiGuardrail` (with Chinese ID & Luhn checks).
  - `dev.openhusky.core.quota`: `QuotaPolicy` SPI, `InMemoryTenantQuotaPolicy` (concurrent runs, subagent concurrency, RPM, TPM, daily USD cost), and `QuotaExceededException`.
- **Multi-Pod Artifacts, Long-Term Memory & Knowledge Citations (RFC-024)**:
  - `dev.openhusky.core.artifact`: `ArtifactStore` (`InMemoryArtifactStore`, `LocalFileArtifactStore`, plus `JdbcArtifactStore` in `openhusky-cluster-jdbc`), `ArtifactToolkit` (`read_artifact`, `list_artifacts`), and `OutputOffloadToolInterceptor.spillingTo(artifactStore, maxInlineChars)`.
  - `dev.openhusky.core.memory`: `MemoryStore` (`InMemoryMemoryStore`, `JdbcMemoryStore`), `MemoryToolkit` (`memory_remember`, `memory_recall`, `memory_forget`), and `AsyncMemoryIngestionListener` + `MemoryExtractor`.
  - `dev.openhusky.core.knowledge`: `KnowledgeRetriever` SPI, `KnowledgeChunk`, structured `Citation`, and `KnowledgeToolkit` (`search_knowledge`).
- **Same-Session `Handoff`, `PlanToolkit`, Async Subagents & Durable Scheduling (RFC-018/019/025)**:
  - `dev.openhusky.core.handoff`: `AgentProfile` + auto-generated `transfer_to_<profileId>` (`HandoffTool`) + `PermissionPolicy.strictest(...)` for zero-re-narration, single-lease, single-SSE-stream specialist handoffs.
  - `dev.openhusky.core.plan`: `PlanToolkit` (`update_plan`) syncing structured multi-step progress into the `plan` state namespace.
  - Unified sync/async `SubagentTool` (`BackgroundSubagentManager`, `SubagentControlToolkit`) and pure-JDK `ScheduleDispatcher` (`CronExpression`, `ScheduleToolkit`).
- **Cut-Point-Safe Context Governance**:
  - `ContextStrategy` / `ContextPipeline` (`maxRecentTurns`, `ToolPairSanitizer`, `CompactionCutPoint`, `StructuredCompactor`, pluggable `TokenEstimator`, `DoomLoopGuardInterceptor`).

## Quickstart

```java
ToolContextKey<String> REGION_KEY = ToolContextKey.of("region", String.class, "us-east");

ArtifactStore artifacts = new InMemoryArtifactStore();
MemoryStore memory = new InMemoryMemoryStore();

AgentProfile triage = AgentProfile.builder("triage")
        .description("Front-desk triage specialist")
        .systemPrompt("Classify the customer request and transfer billing issues to billing.")
        .handoffTarget("billing")
        .build();

AgentProfile billing = AgentProfile.builder("billing")
        .description("Billing & refund specialist")
        .systemPrompt("Handle invoice and refund inquiries accurately.")
        .toolsFrom(billingTools)
        .build();

AgentRuntime runtime = AgentRuntime.builder()
        .llmClient(LlmClient.of(provider).withInterceptor(RetryInterceptor.defaults()))
        .model(ModelCatalog.defaults().require("gpt-4.1"))
        .profile(triage)
        .profile(billing)
        .defaultProfileId("triage")
        .tools(ArtifactToolkit.tools(artifacts))
        .tools(MemoryToolkit.tools(memory))
        .tools(PlanToolkit.tools())
        .inputGuardrail(RegexPiiGuardrail.defaults())
        .outputStreamGuardrail(RegexPiiGuardrail.defaults())
        .quotaPolicy(InMemoryTenantQuotaPolicy.builder()
                .defaultLimits(InMemoryTenantQuotaPolicy.TenantLimits.builder()
                        .maxConcurrentRuns(10)
                        .requestsPerMinute(60)
                        .build())
                .build())
        .permissionPolicy(PermissionPolicy.failClosed()
                .allow("transfer_to_billing", "read_artifact", "memory_recall", "update_plan")
                .requireApproval("refund_order")
                .build())
        .approvalHandler(req -> ApprovalDecision.approveOnce())
        .stepInterceptor(DoomLoopGuardInterceptor.defaults())
        .toolInterceptor(OutputOffloadToolInterceptor.spillingTo(artifacts, 32_768))
        .build();

AgentSession session = runtime.openSession("session-1", Principal.of("user-42", "acme"));
RunOptions opts = RunOptions.builder().toolAttribute(REGION_KEY, "eu-west").build();
RunResult result = session.prompt("Please check invoice #9012 and issue a refund.", opts, event -> {
    if (event instanceof AgentEvent.TextDelta td) {
        System.out.print(td.delta());
    }
});
```

## Progressive Tool Discovery (RFC-032)

Discovery is **off by default**. For a large catalog, keep common tools `DIRECT`, provide a one-line `SUMMARY` for occasional actions, and group infrequent tools under `DEFERRED`. Enable it on either `AgentDefinition.Builder` or `AgentRuntime.Builder`. The example assumes an existing model and collection of tools named `localTools`.

```java
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentDefinition;
import dev.openhusky.core.tool.ToolDiscoveryConfig;
import dev.openhusky.core.tool.ToolDiscoveryConfig.Exposure;

ToolDiscoveryConfig discovery = ToolDiscoveryConfig.builder()
        .classifier(tool -> {
            String name = tool.spec().name();
            if (name.startsWith("local_")) {
                return Exposure.direct();              // Always send full declaration
            }
            if (name.startsWith("order_")) {
                return Exposure.summary("orders");     // First line (<=160 code points) in catalog
            }
            if (name.startsWith("mcp__github__")) {
                return Exposure.deferred("github");    // One catalog entry per visible group
            }
            return Exposure.direct();                  // null also normalizes to DIRECT
        })
        .maxCatalogBytes(4096)   // Must be >= 256 (UTF-8 bytes, includes header & truncation notice)
        .maxActiveTools(16)      // Positive limit on concurrently activated tools
        .maxActiveBytes(65_536)  // Compact JSON UTF-8 byte budget for activated ToolSpecs (not token count)
        .groupDescription("github", "Issues, pull requests, and repository operations")
        .build();

AgentDefinition definition = AgentDefinition.builder("support")
        .model(model)
        .tools(localTools)
        .toolDiscovery(discovery)
        .permissionPolicy(PermissionPolicy.requireApprovalForWrites())
        .build();
```

Each `search_tools` call takes one operation. Changes apply to the next model request.

| Arguments | Behavior |
|---|---|
| `{"query":"order status","limit":4}` | Rank eligible tools. Only this operation accepts `limit` (default 8, maximum 32). |
| `{"names":["order_get"]}` | Load exact names or refresh their retention priority. |
| `{"unload":["order_get"]}` | Remove selected tools from the active list. They remain discoverable. |
| `{"reset":true}` | Clear the current scope's active list. Direct tools stay visible. |

The default BM25 strategy weights names twice and groups, group descriptions and tool descriptions once. Repeating a query searches the remaining inactive candidates. Use `.includeActiveInSearch(true)` to restore the original behavior, which also refreshes active matches.

To customize ranking, pass a thread-safe `ToolSearchStrategy` to the builder. This example maps a business term to a tool name and uses BM25 for other queries.

```java
import dev.openhusky.core.tool.Bm25ToolSearchStrategy;
import dev.openhusky.core.tool.ToolDiscoveryConfig;
import dev.openhusky.core.tool.ToolSearchStrategy;

var bm25 = new Bm25ToolSearchStrategy();
ToolSearchStrategy ranking = request -> {
    if ("where is my parcel".equalsIgnoreCase(request.query())) {
        return request.candidates().stream()
                .map(candidate -> candidate.name())
                .filter("logistics_track_shipment"::equals)
                .toList();
    }
    return bm25.search(request);
};
var config = ToolDiscoveryConfig.builder()
        .classifier(tool -> ToolDiscoveryConfig.Exposure.deferred("shipping"))
        .groupDescription("shipping", "Find parcels and delivery receipts")
        .searchStrategy(ranking)
        .build();
```

A remote strategy should send only approved fields, apply a timeout, honor `request.signal()`, and tolerate retries. The runtime filters returned names against the authorized candidates, removes duplicates, enforces the limit and applies the activation budget. See the [live embedding test](src/test/java/dev/openhusky/core/runtime/ToolDiscoveryEmbeddingLiveTest.java) for a vector search example.

- **Native loading.** Function calling is the default. Opt in for a verified model with `.nativeLoadingWhen(verifiedModel::equals)`. OpenAI Responses uses client-executed tool search. Its search output carries definitions only, so detailed errors and unload confirmation stay local. Anthropic Messages sends all eligible schemas to the provider and uses deferred loading and tool references to limit model context. `ChatRequest.tools()` retains the generic view for budgeting and fallback. Changing the routed model clears native metadata.
- **Permissions.** Enabling discovery reserves `search_tools`. The runtime includes the search tool and catalog only if eligible candidates exist and the tool filter permits search. Explicit deny and approval rules both disable the search entry (including `unload`/`reset`). Otherwise search runs without approval. Custom strategies are re-checked against live policy before and after execution; strategy errors return a fixed sanitized message without leaking exception text or falling back to BM25. A business tool always goes through its own authorization and approval checks, even when the model guesses an undisclosed name.
- **State.** The session stores one ordered list under `openhusky.toolDiscovery.slot` (`{version:1, scopeFingerprint, names, origins?}`), scoped by a fingerprint of the tenant, principal and profile. Switching scope hides the list. A successful search in another scope replaces it. `origins` maps active names to the `toolCallId` that loaded them and is independently fault-tolerant (corrupt entries are ignored while valid `names` remain intact). Returning to the original profile may require another search. Session history and state exports can include tool names. Reducing permissions does not erase previous messages.
- **Budgets.** New hits take priority over older selections. An oversized item is skipped and the next candidate is tried. The byte limit covers compact UTF-8 JSON for active tool definitions only. Direct tools, search, the catalog and provider wrappers cost extra. A first search usually adds one model call and may reduce prompt cache reuse.
- **Metrics.** `ToolCallFinished.details` reports `matchedCount` after limiting, `activatedCount` for new additions, `evictedCount` (including items removed by `unload`/`reset`) and `activeBytes`. The search query and identities stay out of metric labels.
- **Rollout.** Upgrade all workers before enabling discovery with matching configuration. To roll back, switch back to generic mode, stop new searches and drain affected batches and approvals before disabling discovery. Disabled runtimes ignore the slot. No schema migration or deletion is required.

See [RFC-032](../../docs/rfc/032-progressive-tool-discovery.md) for the recovery contract and measurements.

## Testing

```bash
# Offline unit, integration & ArchUnit guardrail tests
./mvnw -B -ntp test -pl core/openhusky-core

# Live end-to-end LiteLLM test (requires LITELLM_BASE_URL & LITELLM_API_KEY)
./mvnw -B -ntp test -Plive-tests -Dtest=LiteLLMCoreLiveTest
```

## RFC-033 可恢复交互

原有工具无需改动。在已认证的 Durable 任务中显式注册 `AskUserTool` 可等待用户回答。外部业务工具实现 `InteractionTool.prepare` 生成计划，宿主在 `InteractionConfig` 注册同名适配器和服务回调权限。等待期间释放执行租约，答案或回调到达后继续原调用。Direct、匿名及默认关闭状态均隐藏交互工具。详见[接入、验证与回滚指南](../../docs/guides/rfc-033-interactions-verification.md)。

## RFC-034 工具参数级权限与条件审批

通过现有 `PermissionPolicy.failClosed().allow("refund").argumentPolicy("refund", "refund-v1", req -> ...)` 接入，支持 `AgentDefinition`、`AgentRuntime` 及 Spring `AgentRuntimeCustomizer` / `NamedAgentRuntimeCustomizer`，无新增配置开关。命中参数规则的调用走顺序路径、禁用 eager，所有审批按一次性处理（`APPROVE_SESSION` 同样仅覆盖当次），并在拦截器终点（写前日志与 RFC-033 `prepare` 前）固定规范化快照与摘要复核。规则语义变更必须升级 `ruleId`。详见[接入与独立验收指南](../../docs/guides/rfc-034-argument-policies-verification.md)。
