# Tools & Structured Output

OpenHusky `0.7.2` treats tools as strongly typed, schema-validated, latency-optimized execution primitives with built-in durability contracts. Declare tools via `@Tool`, resolve them dynamically per step with `ToolProvider`, start safe tools early while streaming (`eagerToolExecution`), close UI turns in zero extra round-trips (`endsTurnOnSuccess`), extract typed records with `promptStructured`, and protect mutating tools against `kill -9` crashes via `ToolContext.idempotencyKey()` and `ToolRecoveryPolicy`.

## Declarative `@Tool` & `@ToolParam`

Annotate `public` methods on any plain Java object and register the bean with `AgentRuntime.Builder#toolsFrom(...)`. OpenHusky generates strict JSON Schema and pre-compiles parameter validation at scan time.

```java
import dev.openhusky.core.tool.Tool;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolParam;

import java.util.Optional;

public final class InventoryTools {

    @Tool(
        name = "search_catalog",
        description = "Search products by category and price cap.",
        mode = ToolExecutionMode.PARALLEL_SAFE,
        readOnly = true,
        timeoutSeconds = 15
    )
    public String searchCatalog(
            ToolContext ctx,
            @ToolParam(name = "category", description = "Product category", notBlank = true)
            String category,
            @ToolParam(name = "maxPrice", description = "Maximum USD price", minimum = 1, maximum = 10000)
            double maxPrice,
            @ToolParam(name = "skuPrefix", pattern = "^[A-Z]{2,5}-", defaultValue = "HK-")
            String skuPrefix,
            Optional<Integer> limit
    ) {
        ctx.emitProgress("Searching " + category + " <= $" + maxPrice);
        return catalogService.search(ctx.principal().tenantId(), category, maxPrice, skuPrefix, limit.orElse(10));
    }
}
```

### Zero-Dependency Schema & Pre-Compiled Validation

`JsonSchemaGenerator` and `OptionalAnnotationInspector` inspect standard annotations via reflection — **without adding Bean Validation or Swagger as compile-time dependencies**:

- **`@ToolParam` constraints**: `required`, `defaultValue`, `pattern` (unanchored JSON Schema semantics), `minimum`, `maximum`, `minLength`, `maxLength`, `notBlank`.
- **Bean Validation (`jakarta.validation.constraints.*` / `javax.validation.constraints.*`)**: `@NotNull`, `@NotBlank`, `@NotEmpty`, `@Size`, `@Min`, `@Max`, `@DecimalMin`, `@DecimalMax`, `@Pattern`.
- **Swagger / OpenAPI (`io.swagger.v3.oas.annotations.media.Schema`)** & Jackson `@JsonProperty`: automatically honored for property names and descriptions.
- **Java `record`s & `sealed` hierarchies**: Nested records and `sealed interface` / `sealed class` subtypes emit standard `oneOf` schemas automatically.

Invalid tool arguments from an LLM are rejected **before** your Java method runs and returned to the model as a structured error so it can self-correct on the next step.

## Type-Safe `ToolContext`, State & `ToolContextKey<T>`

Every tool can declare a `ToolContext` parameter (omitted from the LLM JSON Schema) to access:

- `ctx.principal()` — Authenticated caller (`tenantId`, `id`, `roles`).
- `ctx.sessionId()`, `ctx.runId()`, `ctx.toolCallId()`, `ctx.idempotencyKey()` — Tracing & collision-free idempotency.
- `ctx.abortSignal()` — Cooperative cancellation when the user aborts or steers.
- `ctx.emitProgress(String)` — Streams `AgentEvent.ToolCallProgress` live to AG-UI / MCP clients.
- `ctx.state(namespace)` / `ctx.stateValue(namespace, key, type)` — Reads the live projected `BranchSnapshot` session state without querying the database.
- `ctx.get(key)` / `ctx.require(key)` / `ctx.getOrDefault(key, fallback)` — Type-safe access to per-run `ToolContextKey<T>` attributes set via `RunOptions.Builder#toolAttribute(key, value)`.

```java
public static final ToolContextKey<String> DEPLOY_REGION =
        ToolContextKey.of("deployRegion", String.class, "us-east-1");

// Caller passes per-run context:
RunOptions opts = RunOptions.builder()
        .toolAttribute(DEPLOY_REGION, "eu-central-1")
        .build();

// Inside any tool or ToolProvider:
String region = ctx.require(DEPLOY_REGION);
int planRevision = ctx.stateValue(PlanToolkit.STATE_NAMESPACE, "revision", Number.class)
        .map(Number::intValue)
        .orElse(0);
```

## Dynamic `ToolProvider` & `ResolvedToolCatalog`

Static tool lists break down when available tools depend on tenant entitlements, current workflow phase, or live MCP server refreshes. Register one or more `ToolProvider`s on `AgentRuntime`:

```java
ToolProvider stageTools = (ToolResolutionContext ctx) -> {
    int rev = ctx.stateValue("plan", "revision", Number.class).map(Number::intValue).orElse(0);
    if (rev < 1) {
        return List.of();
    }
    return List.of(regionHealthCheckTool(ctx.require(DEPLOY_REGION)));
};

AgentRuntime runtime = AgentRuntime.builder()
        .llmClient(client)
        .model(model)
        .toolsFrom(new InventoryTools())
        .toolProvider(stageTools)
        .build();
```

Before each LLM step, the runtime freezes static tools, active `AgentProfile` tools, and `ToolProvider` outputs into an immutable `ResolvedToolCatalog` with three guarantees:

1. **Prompt-cache stable prefix**: Static tools retain their deterministic ordering ahead of sorted dynamic and `RunOptions.extraTools()` entries.
2. **Fail-closed shadowing guard**: Dynamic providers can never shadow static tools, and conflicting names across providers fail fast.
3. **Monotonic narrowing**: `RunOptions.toolFilter()` can only narrow the resolved catalog, never expand privileges.

## Latency Optimization: Eager Execution & 0-RTT Presentation Tools

### 1. Streaming Eager Tool Execution (`eagerToolExecution(true)`)

In Direct Mode (`AgentSession.prompt()`), enabling `.eagerToolExecution(true)` launches any tool that is **`ToolExecutionMode.PARALLEL_SAFE`**, **directly `ALLOW`ed by `PermissionPolicy`**, and **not blocked by a parallel input guardrail** the instant its `ToolCallEnd` arrives in the SSE stream—overlapping tool I/O with remaining LLM token generation.

```java
AgentRuntime runtime = AgentRuntime.builder()
        .llmClient(client)
        .model(model)
        .eagerToolExecution(true)
        .toolsFrom(new InventoryTools())
        .build();
```

### 2. Zero-Round-Trip Presentation Tools (`endsTurnOnSuccess = true`)

In consumer and e-commerce UIs, a tool like `show_product_cards` emits structured `StateDelta` or UI payloads directly to the frontend. Setting `endsTurnOnSuccess = true` tells the runtime: if every tool in the batch succeeds and declares `endsTurnOnSuccess = true`, **finish the turn immediately** without paying for a redundant LLM summarization call.

```java
@Tool(
    name = "show_product_cards",
    description = "Display interactive product cards directly in the shopping UI.",
    mode = ToolExecutionMode.PARALLEL_SAFE,
    readOnly = true,
    endsTurnOnSuccess = true
)
public ToolResult showProductCards(ToolContext ctx, @ToolParam(name = "skus") List<String> skus) {
    return ToolResult.okWithState(
            "Displayed " + skus.size() + " product cards.",
            "ui",
            Map.of("cards", productRepo.findBySkus(skus))
    );
}
```

::: tip Null-Preserving State Patches
`ToolResult.okWithState(text, namespace, patch)` treats `null` map values as **key deletions** in the projected session state (backed by `Collections.unmodifiableMap(new LinkedHashMap<>(...))`, never `Map.copyOf`).
:::

## Typed Structured Output (`promptStructured`)

In Direct Mode, use `AgentSession#promptStructured(...)` when you need the agent to use tools freely during reasoning and return a schema-validated Java `record`, POJO, or generic `TypeReference<T>` at the end of the turn:

```java
import dev.openhusky.core.runtime.StructuredOutputOptions;
import dev.openhusky.core.runtime.StructuredRunResult;

public record RefundDecision(
        boolean approved,
        String orderId,
        double amountUsd,
        String policyCitation
) {}

StructuredRunResult<RefundDecision> result = session.promptStructured(
        "Evaluate refund eligibility for ORD-901 and cite our SLA policy.",
        RefundDecision.class,
        StructuredOutputOptions.builder()
                .schemaName("refund_decision")
                .strict(true)
                .maxValidationRetries(2)
                .build()
);

RefundDecision decision = result.value();
```

If the model returns malformed JSON or violates a constraint, OpenHusky feeds the exact validation error back into the loop up to `maxValidationRetries` times before throwing `StructuredOutputException`.

::: info Direct Mode vs. Durable Mode Note
In `DurableTurnRuntime` (`v1`), `EagerToolDispatcher` and `submitStructured()` are intentionally disabled so every phase transition stays deterministically checkpointable across pod crashes. All `@Tool` beans, `ToolProvider`s, `ToolContext`, and `endsTurnOnSuccess` work seamlessly across both hosts.
:::

## Durable Tool Idempotency & Recovery (`ToolContext.idempotencyKey()` & `ToolRecoveryPolicy`)

When running inside `DurableTurnRuntime` (RFC-028/029), OpenHusky protects external mutations from duplicate execution across network retries and worker `kill -9` crashes:

### 1. Canonical 69-Character `ToolContext.idempotencyKey()`

Before each LLM stream starts, the runtime pre-allocates an `assistantMessageEntryId`. Every `ToolContext` computes a step-unique key:

```text
"ohv1:" + lowerHex(SHA-256(utf8(sessionId + "\0" + logicalRunId + "\0" + assistantMessageEntryId + "\0" + toolCallId)))
```

In durable mode, `logicalRunId == turnId` and `assistantMessageEntryId` remain constant across recovery attempts—so replayed or retried calls emit the exact same 69-character `ohv1:...` key, while subsequent steps always generate distinct keys even if the model reuses `call_0`. Forward `ctx.idempotencyKey()` as the `Idempotency-Key` header to downstream payment, order, or ticket APIs.

### 2. Fail-Closed `ToolRecoveryPolicy`

Declare `@Tool(recoveryPolicy = ...)` (or override `AgentTool.recoveryPolicy()`) to control what happens if a worker crashes mid-invocation:

| `ToolRecoveryPolicy` | Default For | Write-Ahead `DISPATCHED` Row? | Recovery Behavior on Mid-Execution Crash |
| --- | --- | --- | --- |
| `AUTO_RETRY` | Trusted `readOnly = true` tools | Skipped (result still memoized on commit) | Automatically re-invoked on a healthy pod with the same `ToolInvocationId`. |
| `SUSPEND_FOR_RECONCILIATION` | **All non-`readOnly` tools (fail-closed default)** | **Yes**, persisted before calling the tool | Transitions journal row to `UNKNOWN` and parks the turn in `SUSPENDED_UNKNOWN_EFFECT` for operator reconciliation. |
| `FAIL_TO_MODEL` | Explicit opt-in for benign mutations | **Yes** | Marks journal row `UNKNOWN` and passes a structured error `ToolResult` back to the LLM. |

```java
@Tool(
    name = "charge_card",
    description = "Charge a customer card once using the durable idempotency key.",
    mode = ToolExecutionMode.SEQUENTIAL,
    readOnly = false,
    recoveryPolicy = { ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION }
)
public ToolResult chargeCard(
        ToolContext ctx,
        @ToolParam(name = "orderId", notBlank = true) String orderId,
        @ToolParam(name = "amountUsd", minimum = 1) double amountUsd
) {
    String receipt = paymentGateway.charge(orderId, amountUsd, ctx.idempotencyKey());
    return ToolResult.ok("{\"receipt\":\"" + receipt + "\"}");
}
```

## Next Steps

- [HITL & Unknown-Effect Reconciliation](/durable/interactions) — Learn how operators inspect `UnknownEffectInfo` and resolve `SUSPENDED_UNKNOWN_EFFECT` turns safely.
- [Sessions, State & Live Control](/guide/sessions-and-control) — Understand tree sessions, `steer`/`followUp`/`abort`, `SubagentTool`, and `ScheduleDispatcher`.
- [Memory, Artifacts & Knowledge](/guide/memory-and-knowledge) — Spill large tool outputs to `ArtifactStore` and wire `KnowledgeRetriever` citations.
- [Security & Multi-Tenant Isolation](/guide/security-and-multi-tenant) — Lock down tools with fail-closed `PermissionPolicy`, `ApprovalMode.SUSPEND`, and `TurnReconciliationPolicy`.
