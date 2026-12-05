# Tools & Structured Output

OpenHusky combines declarative Java 17+ `@Tool` authoring, programmatic `AgentTool` registration, virtual-thread concurrency scheduling, null-preserving state delta emission, and type-safe `promptStructured(...)` execution.

---

## Declarative `@Tool` & `@ToolParam`

Annotate public methods on any plain Java object and register instances via `AgentRuntime.Builder.toolsFrom(Object... beans)` (or `@OpenHuskyTools` in Spring Boot). `AnnotatedToolScanner` inspects method signatures using standard JDK reflection and builds Jackson JSON Schemas via `JsonSchemaGenerator`.

### `@Tool` Attributes (`dev.openhusky.core.tool.Tool`)

| Attribute | Type | Default | Description |
|---|---|---|---|
| `name` | `String` | `""` | Explicit tool identifier. When empty, derived from the Java method name using `camelCase -> snake_case`. |
| `description` | `String` | *(required)* | Model-facing description explaining purpose, preconditions, and expected arguments. |
| `mode` | `ToolExecutionMode` | `SEQUENTIAL` | Concurrency mode (`PARALLEL_SAFE` or `SEQUENTIAL`) when a model emits multiple tool calls in one step. |
| `readOnly` | `boolean` | `false` | Declares that the tool has no side effects. Defaults to `false` (fail-closed) for `PermissionPolicy` evaluation. |
| `timeoutSeconds` | `long` | `-1` | Per-tool timeout in seconds. Values `<= 0` inherit `AgentRuntime.toolTimeout()` (default `2m`). |

### `@ToolParam` Attributes (`dev.openhusky.core.tool.ToolParam`)

| Attribute | Type | Default | Description |
|---|---|---|---|
| `name` | `String` | `""` | JSON Schema property name. When empty, uses `Parameter.getName()` (requires javac `-parameters`). |
| `description` | `String` | `""` | Property description emitted into the JSON Schema. |
| `required` | `boolean` | `true` | Whether the property is listed in JSON Schema `required`. Always `false` for `Optional<T>` parameters. |

---

## Supported Parameter Types & Runtime Injection

`JsonSchemaGenerator` supports:
- Primitives, boxed types, `String`, `BigDecimal`, `BigInteger`, and `Enum`s
- `List<T>`, `Set<T>`, arrays, and `Map<String, V>`
- `Optional<T>` (automatically unwrapped to optional schema properties)
- Cycle-safe nested Java `record`s and POJOs

### Runtime-Injected Parameters (Never Exposed in LLM Schema)

Any method parameter typed as one of the following is automatically excluded from the JSON Schema sent to the LLM and injected directly by the runtime:

| Parameter Type | Source & Security Guarantee |
|---|---|
| `ToolContext` | Carries `sessionId()`, `runId()`, `toolCallId()`, `idempotencyKey()` (`sessionId:runId:toolCallId`), `principal()`, `abortSignal()`, `emitProgress(String)`, `attributes()`, and typed `attribute(String key, Class<T> type)`. |
| `Principal` | Authenticated caller identity (`id()`, `tenantId()`), guaranteed never to be spoofed by model-generated JSON arguments. |
| `AbortSignal` | Cooperative cancellation token linked to the parent session/HTTP request. |

---

## Programmatic `AgentTool` SPI

For dynamic tools generated from databases, MCP servers (`McpToolAdapter`), skills (`SkillToolkit`), or sandboxes (`SandboxToolkit`), implement `dev.openhusky.core.tool.AgentTool`:

```java
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolResult;

import java.time.Duration;
import java.util.Map;

public final class MetricsQueryTool implements AgentTool {

    private final ToolSpec spec = new ToolSpec(
            "query_prometheus",
            "Execute a read-only PromQL instant query.",
            schemaNode // Jackson ObjectNode JSON Schema
    );

    @Override
    public ToolSpec spec() {
        return spec;
    }

    @Override
    public ToolExecutionMode executionMode() {
        return ToolExecutionMode.PARALLEL_SAFE;
    }

    @Override
    public boolean readOnly() {
        return true;
    }

    @Override
    public Duration timeout() {
        return Duration.ofSeconds(15);
    }

    @Override
    public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
        context.abortSignal().throwIfAborted();
        String promql = String.valueOf(arguments.get("query"));
        return ToolResult.ok(prometheusClient.instantQuery(context.principal().tenantId(), promql));
    }
}
```

---

## Concurrency Scheduler: `PARALLEL_SAFE` vs. `SEQUENTIAL`

When a model step returns multiple `ToolCallBlock`s, `ToolBatchExecutor` partitions them using the active `PermissionPolicy`:

- **`PARALLEL_SAFE` + `ALLOW`** (when > 1 eligible call): Dispatched concurrently onto `AgentRuntime.toolExecutor()` (a virtual-thread-per-task executor by default). `BatchResultLedger` buffers completions and commits `ToolResultBlock`s and `StatePatchEntry` nodes deterministically in the exact order requested by the model.
- **`SEQUENTIAL` or `REQUIRE_APPROVAL`**: Executed one at a time in order. If a `steer()` instruction arrives at a tool boundary, remaining queued tools are skipped cleanly with synthetic `ToolResultBlock`s so the session history remains protocol-valid.

### Opt-In Streaming Eager Tool Execution (RFC-016)

By default (`eagerToolExecution = false`), `AgentLoop` waits for the full LLM response stream to finish before dispatching tools. When latency matters and models stream multiple tool calls or trailing commentary, opt in via `AgentRuntime.Builder.eagerToolExecution(true)` or per-request `RunOptions.Builder.eagerToolExecution(true)`:

- As soon as a provider emits `StreamEvent.ToolCallEnd` mid-stream (supported across Anthropic, OpenAI Responses, OpenAI Chat Completions, and Google Gemini), `EagerToolDispatcher` immediately dispatches eligible **`PARALLEL_SAFE` + `ALLOW`** tools onto `toolExecutor()`. (`SEQUENTIAL`, `REQUIRE_APPROVAL`, and `DENY` tools are **never** dispatched eagerly.)
- **Zero pre-`StepFinished` side effects**: Progress events are buffered until `StepFinished`, and no `SessionStore` writes occur early. If the LLM step fails, retries, aborts, or receives steering, all eager tasks are cancelled and discarded cleanly.
- **Deterministic reconciliation & telemetry**: Matched eager results commit in original `toolCalls` order alongside any remaining sequential or approval-gated tools, and `AgentEvent.ToolCallFinished` reports `approvalWaitMs`, `executionMs`, and `eagerlyExecuted = true`.

```java
public final class ShopTools {

    @Tool(
            name = "search_catalog",
            description = "Search products by keyword and max price.",
            mode = ToolExecutionMode.PARALLEL_SAFE,
            readOnly = true
    )
    public ToolResult searchCatalog(
            ToolContext ctx,
            @ToolParam(name = "query", required = false) Optional<String> query,
            @ToolParam(name = "maxPrice", required = false) Optional<Double> maxPrice
    ) {
        ctx.emitProgress("Searching catalog...");
        return ToolResult.ok(toJson(store.search(query.orElse(""), maxPrice.orElse(null))));
    }

    @Tool(
            name = "add_to_cart",
            description = "Add a SKU to the active shopping cart.",
            mode = ToolExecutionMode.SEQUENTIAL,
            readOnly = false
    )
    public ToolResult addToCart(
            @ToolParam(name = "sku") String sku,
            @ToolParam(name = "quantity", required = false) Optional<Integer> quantity
    ) {
        CartState cart = store.addToCart(sku, quantity.orElse(1));
        return ToolResult.okWithState(
                "Added " + sku + " to cart.",
                "storefront",
                Map.of("cart", cart)
        );
    }
}
```

---

## `ToolResult` Factories & Null-Deleting State Deltas

`ToolResult` (`dev.openhusky.core.tool.ToolResult`) supports text, multimodal `ContentBlock.ImageBlock`s, UI-only metadata (`details`), and durable state deltas (`stateNamespace` + `stateDelta`):

| Factory Method | Behavior |
|---|---|
| `ToolResult.ok(String text)` | Returns a single `TextBlock` with `isError = false`. |
| `ToolResult.ok(List<ContentBlock> content)` | Returns multimodal content (`TextBlock`, `ImageBlock`). |
| `ToolResult.ok(List<ContentBlock> content, Map<String, Object> details)` | Attaches UI/audit metadata excluded from LLM prompt history. |
| `ToolResult.okWithDetails(String text, Map<String, Object> details)` | Text output plus structured `details` map (emitted on `ToolCallFinished` and persisted on `Message.ToolMessage.metadata()` under `"toolDetails"` for `AgUiSessionProjector` replay). |
| `ToolResult.okWithState(String text, String namespace, Map<String, Object> stateDelta)` | Returns `text` to the LLM, appends a `StatePatchEntry` to `SessionStore`, and emits `AgentEvent.StateDelta`. |
| `ToolResult.error(String message)` / `error(String, Map<String, Object>)` | Marks `isError = true` so the model can observe and recover from tool failures. |

**Null-deletion semantics**: `ToolResult` and `StatePatchEntry` preserve `null` map values via `Collections.unmodifiableMap(new LinkedHashMap<>(...))`. In both `SessionProjector` and `AgUiEventMapper`, a `null` value deletes that key from the namespace (mapped to RFC 6902 `{"op":"remove","path":"/<namespace>/<key>"}` in AG-UI).

---

## Streaming Progress & `OutputOffloadToolInterceptor`

- **Progress Streaming**: Call `ctx.emitProgress("...")` inside any tool to emit `AgentEvent.ToolCallProgress` (forwarded as AG-UI `CUSTOM` event `openhusky:tool_progress`).
- **Context Protection (`OutputOffloadToolInterceptor`)**: Register `.toolInterceptor(OutputOffloadToolInterceptor.inMemory(32_768))` or `.spillingTo(Path.of("offload"), 32_768)` to truncate oversized text outputs using a head (`60%`) + tail (`20%`) preview while preserving `ImageBlock`s and `details` (`truncated=true`, `originalChars`, `offloadPath`).

---

## Typed Structured Output (`promptStructured`)

When backend workflows require validated Java objects rather than prose, call `session.promptStructured(...)` with any `Class<T>` or Jackson `TypeReference<T>`:

```java
public record TicketTriage(
        String category,
        String severity,
        String sentiment,
        double confidence,
        List<String> citedPolicies,
        boolean requiresSupervisor,
        String recommendedAction
) {}

AgentSession session = runtime.openSession("triage-884", Principal.of("agent-1", "nimbus-cloud"));
StructuredOutputOptions options = StructuredOutputOptions.builder()
        .schemaName("ticket_triage")
        .strict(true)
        .maxValidationRetries(2)
        .build();

StructuredRunResult<TicketTriage> result = session.promptStructured(
        "Classify ticket #884: Enterprise SSO SAML assertions failing after certificate rotation.",
        TicketTriage.class,
        options,
        event -> {}
);

TicketTriage triage = result.value();
System.out.println(triage.severity() + " -> " + triage.recommendedAction());
```

### Execution & Validation Lifecycle

1. **Schema Generation**: Generates a JSON Schema from `Class<T>` or `TypeReference<T>` via `StructuredOutputCodec`.
2. **Transport Enforcement**: Attaches `ResponseFormat.jsonSchema(...)` on the `ChatRequest` (falling back cleanly on `OpenAiCompat.StructuredOutputMode.JSON_OBJECT_ONLY` or `PROMPT_ONLY` providers).
3. **Validation & Self-Repair Retry Loop**: After tool calls finish, `AgentLoop` parses and validates the assistant output against `T`. If parsing or validation fails (and `stopReason != MAX_TOKENS`), it appends a corrective retry prompt and forces a tool-free finalization step up to `StructuredOutputOptions.maxValidationRetries()` (default `2`).
4. **Diagnostics on Failure**: If retries are exhausted or the run terminates early (`ABORTED`, `ERROR`, budget limit), `promptStructured(...)` throws `StructuredOutputException` carrying `rawText()` and the full `runResult()`.
5. **Typed Result**: On success, `StructuredRunResult<T>` exposes `value()`, `runResult()`, `sessionId()`, `runId()`, `totalUsage()`, `stepsExecuted()`, `turnsExecuted()`, and `rawText()`.
