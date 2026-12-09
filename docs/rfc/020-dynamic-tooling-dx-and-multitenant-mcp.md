# RFC-020: Dynamic Tooling (`ToolProvider`), First-Class `ToolContext.state()`, Zero-Dependency Schema DX & Multi-Tenant MCP

- **Status**: Implemented (Accepted on `0.6.1-SNAPSHOT`)
- **Target Version**: `0.7.0` (developing on `0.6.1-SNAPSHOT`, Wave 1 / P0)
- **Affected Modules**:
  - `core/openhusky-ai` (additive `ProviderConfig.sharedHttpClient()` static accessor only)
  - `core/openhusky-session` (`StateSnapshotFreezer`, `BranchSnapshot`, `SessionProjection`, `SessionProjector`)
  - `core/openhusky-core` (`AgentRuntime`, `RunOptions`, `EffectiveRunConfig`, `ResolvedToolCatalog`, `ToolProvider`, `ToolResolutionContext`, `ToolContext`, `ToolContextKey`, `ModelStepExecutor`, `EagerToolDispatcher`, `ToolBatchExecutor`, `ToolInvocationRunner`, `ApprovalCheckpointRecovery`, `BatchResultLedger`, `AgentLoop`, `AgentSession`, `SubagentTool`, `ToolParam`, `AnnotatedToolScanner`, `JsonSchemaGenerator`, `StructuredOutputCodec`)
  - `protocols/openhusky-mcp` (`McpRequestContext`, `McpAuthProvider`, `McpTransport`, `StreamableHttpMcpTransport`, `McpClient`, `McpToolAdapter`, `McpToolkit`)
  - `extensions/openhusky-eval` (`ReplayToolProvider`)
- **Hard Invariants (Enforced by ArchUnit)**:
  - **Zero framework / zero new compile dependencies**: No Spring, Project Reactor, Netty, JDBC, Servlet API, ASM, Hibernate Validator, `jakarta.validation-api`, `swagger-annotations`, or `TransmittableThreadLocal` in any affected module.
  - **JDK 17 compilation baseline + automatic JDK 21+ Virtual Threads**: All concurrency MUST route through `HuskyExecutors` + `ReentrantLock` (never `synchronized` across blocking I/O; never direct `Thread.ofVirtual()` / `List.getFirst()` / JDK 21 `switch` type patterns).
  - **100% Backward Compatibility**: All existing public constructors, method signatures, wire schemas, and tests MUST continue to compile and pass without modification.

---

## 1. Motivation & Problem Statement

As OpenHusky transitions from `0.6.0` (single-profile runtime + async subagents + durable wakeup) toward enterprise multi-tenant SaaS and large-scale production deployments (`0.7.x – 1.0`), five interconnected production defects and DX bottlenecks must be eliminated together:

1. **Immediate Production Defects (P0)**:
   - **Cross-JVM Prompt Cache Invalidation (`AgentRuntime.tools`)**: `AgentRuntime.Builder.tools` collects tools in a `LinkedHashMap`, yet `AgentRuntime` constructor calls `Map.copyOf(builder.tools)` (`AgentRuntime.java:164`). JDK's `ImmutableCollections.MapN` iterates in per-JVM salted hash order, silently shuffling the `tools` JSON array across restarts and K8s pods and invalidating Anthropic `cache_control` / OpenAI Prompt Cache prefixes. The same issue exists in `McpToolkit.clients` (`McpToolkit.java:70`).
   - **Broken `@ToolParam` Target**: `ToolParam.java:12` declares `@Target(ElementType.PARAMETER)` only, even though `JsonSchemaGenerator.java:218,227` already inspects `RecordComponent` and `Field` for `@ToolParam`. Annotating Java `record` components or POJO fields fails to compile.
   - **Shallow State Immutability**: `BranchSnapshot`, `SessionProjection`, and `BatchResultLedger.applyStatePatchCopyOnWrite(...)` wrap only the top two map levels (`Map<String, Map<String, Object>>`) with `Collections.unmodifiableMap(...)`. Nested `List`/`Map`/`Set` values (such as Jackson-deserialized arrays/objects) remain mutable; a buggy concurrent `PARALLEL_SAFE` or eager tool mutating a nested list corrupts the shared snapshot and breaks snapshot isolation.
2. **Hidden State & Untyped Attributes in `ToolContext`**:
   - The runtime already maintains a Copy-on-Write projected state snapshot in `BatchResultLedger` and propagates it into every tool, but hides it behind the untyped magic key `attributes.get("projectedState")`.
   - Business applications passing tenant-scoped handles (e.g., `TenantAuthToken`, `TraceId`, `Region`) through `RunOptions.toolAttribute(String, Object)` lack compile-time type safety, and nothing stops callers from accidentally overwriting internal runtime attribute keys (`projectedState`, `openhusky.tool.eager`, `delegationDepth`).
3. **Static Build-Time-Only Tool Registry**:
   - `AgentRuntime.tools` is frozen once at `build()` time. Multi-tenant feature flags, workflow-stage tool unlocking, per-request `RunOptions` ad-hoc tools, and live MCP `notifications/tools/list_changed` hot-refresh cannot take effect without rebuilding the entire `AgentRuntime`.
   - Nine internal call sites across `openhusky-core` read `runtime.tools()` directly; without a single step-scoped frozen `ResolvedToolCatalog`, dynamic tools would suffer split-brain between model declaration, eager dispatch, parallel/sequential execution, `endsTurnOnSuccess`, and cross-pod `ApprovalMode.SUSPEND` recovery.
4. **Multi-Tenant MCP Session Bleed & Missing Hot-Refresh**:
   - `McpAuthProvider.authorizationHeaders()` receives no request-level context (`Principal` / `toolAttributes`), forcing enterprise gateways either to create one `McpClient` per user (exploding connections) or resort to forbidden `ThreadLocal` hacks.
   - `StreamableHttpMcpTransport` holds a single global `volatile String sessionId` (`Mcp-Session-Id`). Sharing one transport across tenants causes cross-tenant session bleed on stateful MCP servers.
   - Every `StreamableHttpMcpTransport` allocates its own `HttpClient` (and OS selector thread) by default instead of sharing `ProviderConfig`'s pooled virtual-thread `HttpClient`.
   - `McpToolkit` neither implements `ToolProvider` nor wires `McpClient`'s `onToolsChanged` callback; synchronously calling `listTools()` from `StdioMcpTransport`'s stdout reader thread would deadlock.
5. **Annotation Schema & Runtime Argument Validation DX Gaps**:
   - `@ToolParam` lacks common validation constraints (`defaultValue`, `pattern`, `minimum`, `maximum`, `minLength`, `maxLength`, `notBlank`).
   - Enterprise codebases already annotate DTOs with `jakarta.validation.constraints.*` / `javax.validation.constraints.*` or Swagger `@Schema`, or model tagged unions via JDK 17 `sealed interface` + `@JsonTypeInfo`/`@JsonSubTypes`, none of which `JsonSchemaGenerator` recognizes yet.
   - `AnnotatedToolScanner` neither validates constraints before invoking the Java method nor falls back to `@JsonProperty` when `-parameters` is missing.

---

## 2. High-Level Architecture Overview

```text
  AgentRuntime (static tools: LinkedHashMap order  +  List<ToolProvider>)
       │
       ├── RunOptions (extraTools, toolProviders, toolFilter, ToolContextKey<T> attrs)
       │
       ▼  [Start of each LLM Step / resumeApproval / compactNow]
  ┌───────────────────────────────────────────────────────────────────────────────┐
  │  ResolvedToolCatalog (Step-Scoped Frozen Immutable Snapshot)                  │
  │                                                                               │
  │  [ Static Tools (Registration Order) ]  +  [ Dynamic Tools (Lexicographic) ]  │
  │   ├─ Prefix-Preserving for Anthropic / OpenAI Prompt Cache stability          │
  │   ├─ Fail-Closed: dynamic NEVER shadows static; distinct duplicate dyn throws │
  │   └─ Shrink-Only: toolFilter applied before catalog freeze; Policy enforces   │
  └──────┬──────────────────────┬───────────────────────┬─────────────────────────┘
         │                      │                       │
         ▼                      ▼                       ▼
  ModelStepExecutor      EagerToolDispatcher     ToolBatchExecutor /
  (visibleSpecs +        (PARALLEL_SAFE +        ToolInvocationRunner /
   ToolResolutionCtx)     ALLOW mid-stream)      ApprovalCheckpointRecovery /
                                                 AgentLoop (endsTurnOnSuccess)
                                                        │
                                                        ▼
                                             ToolContext (8-arg record)
                                              ├─ state(): deep-frozen CoW Map
                                              ├─ get/require/getOrDefault(Key<T>)
                                              └─ principal + attributes (no TL)
                                                        │
                                                        ▼  (explicit parameter)
                                             McpToolAdapter -> McpClient
                                               -> McpTransport(McpRequestContext)
                                               -> StreamableHttpMcpTransport
                                                   ├─ SHARED_STATEFUL (default)
                                                   ├─ STATELESS (zero session bleed)
                                                   └─ TENANT_SCOPED_STATEFUL (LRU+TTL)
                                                   └─ Shared ProviderConfig HttpClient

  McpToolkit (implements ToolProvider)
   ├─ notifications/tools/list_changed ─► Debounced single-server VT async refresh
   └─ optional refreshTtl              ─► Non-blocking Stale-While-Revalidate
```

---

## 3. Deliverable 1: Immediate P0 Defect Fixes

### 3.1 Deterministic Tool Ordering (`AgentRuntime.tools` & `McpToolkit.clients`)

- **Root Cause**:
  - `AgentRuntime.java:164`: `this.tools = Map.copyOf(builder.tools);` replaces `LinkedHashMap` insertion order with `ImmutableCollections.MapN`'s per-JVM randomized hash iteration order.
  - `McpToolkit.java:70-71`: `this.clients = Map.copyOf(activeClients);` and `this.startupErrors = Map.copyOf(errors);` suffer the same cross-JVM order drift when `refreshAllTools()` iterates `clients.values()`.
- **Fix**:
  - In `AgentRuntime`:
    ```java
    this.tools = builder.tools.isEmpty()
            ? Map.of()
            : Collections.unmodifiableMap(new LinkedHashMap<>(builder.tools));
    ```
  - In `McpToolkit`:
    ```java
    this.clients = activeClients.isEmpty()
            ? Map.of()
            : Collections.unmodifiableMap(new LinkedHashMap<>(activeClients));
    this.startupErrors = errors.isEmpty()
            ? Map.of()
            : Collections.unmodifiableMap(new LinkedHashMap<>(errors));
    ```
- **Ordering Policy Rationale (Registration Order vs. Full Lexicographic Sort)**:
  - Static tools in `AgentRuntime.tools` **preserve explicit registration order** (note that `AnnotatedToolScanner.scan(...)` already sorts scanned methods lexicographically at `AnnotatedToolScanner.java:61`, so bean-scanned tools remain deterministic as well).
  - Preserving registration order:
    1. Lets callers intentionally place high-stability built-in tools at the front of the prompt prefix;
    2. Round-trips losslessly through `AgentRuntime.toBuilder()`;
    3. Pairs cleanly with Deliverable 3's Prefix-Preserving `ResolvedToolCatalog`, where static tools occupy the immutable prefix in registration order and dynamic tools are appended lexicographically after them.
- **Invariant**: Given the same `AgentRuntime.Builder` call sequence across any number of JVMs/pods, `List.copyOf(runtime.tools().keySet())` MUST be byte-for-byte identical.

### 3.2 `@ToolParam` `@Target` Expansion

- **File**: `core/openhusky-core/src/main/java/dev/openhusky/core/tool/ToolParam.java`
- **Change**:
  ```java
  @Retention(RetentionPolicy.RUNTIME)
  @Target({ElementType.PARAMETER, ElementType.RECORD_COMPONENT, ElementType.FIELD})
  public @interface ToolParam { ... }
  ```
- **Alignment**: `JsonSchemaGenerator` (`lines 218, 227`) already probes `RecordComponent`, accessor `Method`, backing `Field`, and canonical constructor `Parameter`. Expanding `@Target` immediately unlocks `@ToolParam` on Java `record` components and POJO fields without breaking any existing parameter annotation usage.

### 3.3 Lightweight `deepFreeze(Object)` for Nested State Containers

- **New Utility Class**: `core/openhusky-session/src/main/java/dev/openhusky/session/StateSnapshotFreezer.java` (`public final class`, zero external dependencies; placed in `openhusky-session` so both `openhusky-session` and `openhusky-core` share one canonical implementation without violating layer boundaries).
- **Public API**:
  ```java
  package dev.openhusky.session;

  public final class StateSnapshotFreezer {
      public static final int MAX_DEPTH = 32;

      public static Object deepFreeze(Object value) { ... }
      public static Map<String, Object> freezeNamespace(Map<String, Object> namespace) { ... }
      public static Map<String, Map<String, Object>> freezeState(Map<String, Map<String, Object>> state) { ... }
  }
  ```
- **Exact Freezing Semantics**:
  1. **Zero-allocation fast path for known immutable scalars**: `null`, `String`, `Boolean`, `Character`, `Byte`, `Short`, `Integer`, `Long`, `Float`, `Double`, `BigInteger`, `BigDecimal`, `Enum<?>`, `Instant`, `LocalDate`, `LocalTime`, `LocalDateTime`, `OffsetDateTime`, `ZonedDateTime`, `Duration`, `UUID`, `URI` return immediately without allocation.
  2. **O(1) already-frozen fast path**: Package-private/internal marker interface `DeeplyFrozen` implemented by lightweight delegating wrappers (`FrozenMap<K, V> extends AbstractMap<K, V>`, `FrozenList<E> extends AbstractList<E> implements RandomAccess`, `FrozenSet<E> extends AbstractSet<E>`).
     - All three implement standard `java.util.Map`/`List`/`Set`, so Jackson serializes them identically to normal collections and `equals`/`hashCode` remain 100% compliant with `java.util` contracts.
     - Any mutation method (`put`, `remove`, `clear`, `add`, `set`, `iterator().remove()`) throws `UnsupportedOperationException`.
     - If an input is already `instanceof DeeplyFrozen` (or `Map.of()`/`List.of()`/`Set.of()` empty singletons), `deepFreeze` returns it in O(1) without re-traversing the subtree.
  3. **Null-preserving container copies** (never `Map.copyOf` / `List.copyOf` / `Set.copyOf`, which throw NPE on `null` elements/values):
     - `Map<?, ?>`: preserves iteration order via `LinkedHashMap`, recursively freezes every non-null value (keeping `null` values inside nested JSON objects intact), returns `Map.of()` if empty else `new FrozenMap<>(copy)`.
     - `List<?>`: preserves order and `null` elements via `ArrayList`, recursively freezes each element, returns `List.of()` if empty else `new FrozenList<>(copy)`.
     - `Set<?>`: preserves iteration order and `null` elements via `LinkedHashSet`, recursively freezes each element, returns `Set.of()` if empty else `new FrozenSet<>(copy)`.
     - Non-container custom user objects (e.g., user `record`s): returned as-is (documented contract: state values MUST be JSON-compatible immutable values, primitives, records, or standard `Map`/`List`/`Set`).
  4. **Cycle & Depth Guardrail**:
     - Allocates an `IdentityHashMap<Object, Boolean>` lazily only when descending into a non-frozen container.
     - If `depth > MAX_DEPTH` (`32`) or a cycle is detected (`visiting.containsKey(value)`), throws `IllegalArgumentException("Cyclic or excessively nested state snapshot value (max depth " + MAX_DEPTH + ")")` (Fail-Closed, preventing `StackOverflowError` and downstream Jackson infinite recursion).
- **Wiring Call Sites**:
  - `BranchSnapshot` compact constructor (`BranchSnapshot.java:30-43`): delegates to `StateSnapshotFreezer.freezeState(state)` (O(1) when already frozen).
  - `BranchSnapshot.apply(StatePatchEntry)` (`BranchSnapshot.java:91-97`): freezes only newly patched values via `StateSnapshotFreezer.deepFreeze(kv.getValue())`, then wraps `nextNs` in `FrozenMap` (preserving O(delta) incremental cost!).
  - `SessionProjection` compact constructor (`SessionProjection.java:29-40`): delegates to `StateSnapshotFreezer.freezeState(state)` (O(1) when seeded from `BranchSnapshot`).
  - `SessionProjector.applyStatePatch(...)` (`SessionProjector.java:277-286`): freezes each newly applied `kv.getValue()` via `StateSnapshotFreezer.deepFreeze(...)`.
  - `BatchResultLedger` constructor & `applyStatePatchCopyOnWrite(...)` (`BatchResultLedger.java:45, 331-352`):
    - Constructor ensures `this.projectedState = StateSnapshotFreezer.freezeState(initialProjectedState)`.
    - `applyStatePatchCopyOnWrite` calls `StateSnapshotFreezer.deepFreeze(kv.getValue())` on each non-null delta entry before inserting into `nextNs`, wrapping `nextNs` and `nextState` via `StateSnapshotFreezer`.

---

## 4. Deliverable 2: First-Class `ToolContext.state()` & `ToolContextKey<T>`

### 4.1 `ToolContext` Record Evolution (`dev.openhusky.core.tool.ToolContext`)

```java
public record ToolContext(
        String sessionId,
        String runId,
        String toolCallId,
        Principal principal,
        AbortSignal abortSignal,
        Consumer<String> progressEmitter,
        Map<String, Object> attributes,
        Map<String, Map<String, Object>> state
) {
    /** Runtime-populated attribute key storing approval wait duration in milliseconds ({@link Long}). */
    public static final String ATTR_APPROVAL_WAIT_MS = "openhusky.tool.approval_wait_ms";

    /** Runtime-populated attribute key indicating whether the tool was dispatched eagerly ({@link Boolean}). */
    public static final String ATTR_EAGER = "openhusky.tool.eager";

    /**
     * Transitional alias for {@link #state()}. Maintained during 0.7.x for backward compatibility;
     * callers should migrate to {@link #state()}, {@link #state(String)}, and {@link #stateValue(String, String, Class)}.
     */
    @Deprecated(since = "0.7.0")
    public static final String ATTR_PROJECTED_STATE = "projectedState";

    /** Reserved attribute key prefix owned by the OpenHusky runtime. */
    public static final String RESERVED_ATTR_PREFIX = "openhusky.tool.";

    /** Exact attribute keys reserved by the runtime and forbidden in user-supplied RunOptions / ToolContextKey. */
    public static final Set<String> RESERVED_ATTRIBUTE_KEYS = Set.of(
            ATTR_APPROVAL_WAIT_MS,
            ATTR_EAGER,
            ATTR_PROJECTED_STATE,
            "delegationDepth"
    );

    public ToolContext {
        sessionId = Objects.requireNonNull(sessionId, "sessionId");
        runId = Objects.requireNonNull(runId, "runId");
        toolCallId = Objects.requireNonNull(toolCallId, "toolCallId");
        principal = principal == null ? Principal.anonymous() : principal;
        abortSignal = abortSignal == null ? AbortSignal.none() : abortSignal;
        progressEmitter = progressEmitter == null ? ignored -> {} : progressEmitter;
        attributes = (attributes == null || attributes.isEmpty())
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(attributes));
        state = StateSnapshotFreezer.freezeState(state);
    }

    /** Backward-compatible 7-arg constructor delegating to the 8-arg canonical constructor with {@code Map.of()}. */
    public ToolContext(
            String sessionId,
            String runId,
            String toolCallId,
            Principal principal,
            AbortSignal abortSignal,
            Consumer<String> progressEmitter,
            Map<String, Object> attributes
    ) {
        this(sessionId, runId, toolCallId, principal, abortSignal, progressEmitter, attributes, Map.of());
    }

    /** Returns an immutable snapshot of the specified state namespace, or {@link Map#of()} if absent. */
    public Map<String, Object> state(String namespace) {
        if (namespace == null || namespace.isBlank()) {
            return Map.of();
        }
        Map<String, Object> ns = state.get(namespace);
        return ns != null ? ns : Map.of();
    }

    /** Type-safe lookup inside a state namespace; returns {@link Optional#empty()} if absent or type-mismatched. */
    public <T> Optional<T> stateValue(String namespace, String key, Class<T> type) {
        Objects.requireNonNull(type, "type");
        if (key == null) {
            return Optional.empty();
        }
        Object value = state(namespace).get(key);
        return type.isInstance(value) ? Optional.of(type.cast(value)) : Optional.empty();
    }

    /** Type-safe lookup for a {@link ToolContextKey}, falling back to {@link ToolContextKey#defaultValue()} if present. */
    public <T> Optional<T> get(ToolContextKey<T> key) {
        Objects.requireNonNull(key, "key");
        Object raw = attributes.get(key.name());
        if (raw == null) {
            return Optional.ofNullable(key.defaultValue());
        }
        if (!key.type().isInstance(raw)) {
            throw new ClassCastException(
                    "ToolContextKey '" + key.name() + "' expected " + key.type().getName()
                            + " but found " + raw.getClass().getName());
        }
        return Optional.of(key.type().cast(raw));
    }

    /** Returns the typed value for {@code key} (or its defaultValue), throwing {@link IllegalStateException} if absent. */
    public <T> T require(ToolContextKey<T> key) {
        return get(key).orElseThrow(() ->
                new IllegalStateException("Missing required ToolContextKey '" + key.name() + "'"));
    }

    /**
     * Returns the typed value for {@code key} if present in {@link #attributes()}, otherwise returns
     * the caller-supplied {@code fallback} (which takes precedence over {@link ToolContextKey#defaultValue()}).
     */
    public <T> T getOrDefault(ToolContextKey<T> key, T fallback) {
        Objects.requireNonNull(key, "key");
        Object raw = attributes.get(key.name());
        if (raw == null) {
            return fallback;
        }
        if (!key.type().isInstance(raw)) {
            throw new ClassCastException(
                    "ToolContextKey '" + key.name() + "' expected " + key.type().getName()
                            + " but found " + raw.getClass().getName());
        }
        return key.type().cast(raw);
    }

    public static boolean isReservedAttributeKey(String key) {
        return key != null && (RESERVED_ATTRIBUTE_KEYS.contains(key) || key.startsWith(RESERVED_ATTR_PREFIX));
    }
}
```

> **Note on `attributes` copy**: Switching `ToolContext`'s `attributes` copy from `Map.copyOf(attributes)` to `Collections.unmodifiableMap(new LinkedHashMap<>(attributes))` (when non-empty) also guarantees deterministic iteration order and avoids `Map.copyOf` NPE surprises if any internal map carries ordered entries.

### 4.2 Concurrency Visibility Contract: *Eager / Parallel Snapshot Isolation + Sequential Read-Your-Writes*

Every execution path passes the exact same deep-frozen `projectedState` into both `ToolContext.state` and transitional `attributes.get("projectedState")`:

| Execution Path | Source of `ToolContext.state()` | Visibility Guarantee |
| :--- | :--- | :--- |
| **Eager (`EagerToolDispatcher`)** | `projection.state()` captured at `ModelStepExecutor.executeModelStep` entry | **Snapshot Isolation**: All eager tools in the step observe the pre-step frozen snapshot; they cannot observe each other's uncommitted or committed deltas mid-stream. |
| **Parallel Batch (`ToolBatchExecutor.prepareAndDispatchParallelCalls`)** | Single `ctx.ledger().snapshotProjectedState()` captured immediately before dispatching the parallel batch | **Snapshot Isolation**: All `PARALLEL_SAFE` tools in the batch share one frozen snapshot (including deltas already committed by reconciled eager tools in the same step), and cannot observe sibling parallel writes. |
| **Sequential (`ToolInvocationRunner.executeValidatedTool`)** | Fresh `ledger.snapshotProjectedState()` taken right before each sequential tool executes | **Read-Your-Writes**: Because `ledger.commitAndEmit(...)` persists `StatePatchEntry` and updates `ledger.projectedState` via CoW synchronously before returning, sequential tool $i+1$ always observes deltas committed by all preceding eager, parallel, and sequential tools $1 \dots i$ in the same step. Failed `StatePatchEntry` persistence never mutates `ledger.projectedState`. |
| **Suspended HITL Resume (`ApprovalCheckpointRecovery`)** | `ledger` seeded with `stepSnapshot.state()` (which already folds all persisted pre-suspend `StatePatchEntry` records) | **Read-Your-Writes** across the resumed pending tool and `remainingToolCalls`. |

- **Mutation Contract**: Tools MUST ONLY mutate session state declaratively via `ToolResult.okWithState(text, namespace, stateDelta)` (preserving `null` map values as key deletion). Any attempt to mutate `context.state()`, `context.state(ns)`, or any nested `List`/`Map`/`Set` throws `UnsupportedOperationException`.

### 4.3 Reserved Attribute Key Protection & Transitional Compatibility

- **Fail-Fast in `ToolContextKey.of(...)` (New Typed API)**:
  - `ToolContextKey.of(name, type[, defaultValue])` MUST reject any key where `ToolContext.isReservedAttributeKey(key)` is `true` by throwing `IllegalArgumentException("Reserved system attribute key: " + name)`.
- **100% Backward-Compatible Defense-in-Depth for Legacy `RunOptions.Builder.toolAttribute(String, Object)`**:
  - Existing callers and tests (e.g., `RunOptionsAndByokTest`) verify that passing a reserved key such as `"projectedState"` via legacy `RunOptions.Builder.toolAttribute(String, Object)` does not throw at build time and is safely prevented from tampering with runtime metadata.
  - Therefore, legacy `RunOptions.Builder.toolAttribute(String, Object)` / `toolAttributes(Map)` remain non-throwing for backward compatibility, while **all runtime attribute merge sites** (`ToolInvocationRunner.buildToolAttributes(...)` and `ToolResolutionContext` assembly) **strip any key matching `ToolContext.isReservedAttributeKey(key)` from `runConfig.toolAttributes()`** before merging `inheritedAttributes` and runtime-owned keys (`ATTR_PROJECTED_STATE`, `ATTR_APPROVAL_WAIT_MS`, `ATTR_EAGER`).
  - `SubagentTool` continues to propagate `SubagentTool.ATTR_DELEGATION_DEPTH` via the internal `inheritedAttributes` parameter of `AgentSession.promptWithParentSignal(...)`, so recursive subagent depth enforcement stays intact while external callers cannot spoof `delegationDepth`, `openhusky.tool.*`, or `projectedState` via `RunOptions`.
- **Transitional `ATTR_PROJECTED_STATE` Alias**:
  - `ToolInvocationRunner.buildToolAttributes(...)` writes `attrs.put(ToolContext.ATTR_PROJECTED_STATE, projectedState)` (pointing to the exact same deep-frozen reference as `ToolContext.state`, zero extra memory) last, preserving 100% compatibility with existing tests and callers.
  - All three runtime construction sites (`ToolInvocationRunner.java:175`, `ToolBatchExecutor.java:467`, `EagerToolDispatcher.java:266`) upgrade to the 8-argument `new ToolContext(..., attrs, projectedState)`.

### 4.4 Type-Safe `ToolContextKey<T>` (gRPC `Context.Key` Style)

- **Why NOT Generify `AgentRuntime<D>` / `AgentTool<D>` / `ToolContext<D>`**:
  - In Java, parameterizing `AgentRuntime<D>` causes wildcard infectiousness across `SubagentTool`, `McpToolAdapter`, `SkillToolkit`, `SandboxToolkit`, `ToolInterceptor`, and Spring Bean registries (`AgentRuntime<?>`). `ToolContextKey<T>` provides full compile-time type safety at call sites with zero generic pollution of the microkernel.
- **New Class**: `core/openhusky-core/src/main/java/dev/openhusky/core/tool/ToolContextKey.java`
  ```java
  package dev.openhusky.core.tool;

  public final class ToolContextKey<T> {
      private final String name;
      private final Class<T> type;
      private final T defaultValue; // nullable

      public static <T> ToolContextKey<T> of(String name, Class<T> type) { ... }
      public static <T> ToolContextKey<T> of(String name, Class<T> type, T defaultValue) { ... }

      public String name() { return name; }
      public Class<T> type() { return type; }
      public T defaultValue() { return defaultValue; } // may be null
  }
  ```
  - **Validation in constructor**:
    - `name` must be non-null and non-blank (trimmed).
    - `type` must be non-null.
    - If `ToolContext.isReservedAttributeKey(name)` is `true`, throws `IllegalArgumentException("Reserved system attribute key: " + name)`.
    - In 3-arg `of(name, type, defaultValue)`: `defaultValue` must be non-null and `type.isInstance(defaultValue)` must hold.
  - **`equals` / `hashCode`**: Based on `(name, type)`.
- **`RunOptions.Builder` Integration**:
  ```java
  public <T> Builder toolAttribute(ToolContextKey<T> key, T value) {
      Objects.requireNonNull(key, "key");
      if (value == null) {
          this.toolAttributes.remove(key.name());
      } else {
          if (!key.type().isInstance(value)) {
              throw new IllegalArgumentException(
                      "Value for ToolContextKey '" + key.name() + "' must be an instance of "
                              + key.type().getName() + ", got " + value.getClass().getName());
          }
          this.toolAttributes.put(key.name(), value);
      }
      return this;
  }
  ```

---

## 5. Deliverable 3: Dynamic Tooling SPI (`ToolProvider`, `RunOptions`, Step-Scoped `ResolvedToolCatalog` & Eval Replay)

### 5.1 Public SPI (`dev.openhusky.core.tool`)

1. **`ToolResolutionContext`**:
   ```java
   package dev.openhusky.core.tool;

   import dev.openhusky.ai.model.ModelSpec;
   import dev.openhusky.session.StateSnapshotFreezer;

   public record ToolResolutionContext(
           String sessionId,
           Principal principal,
           ModelSpec model,
           Map<String, Map<String, Object>> state,
           Map<String, Object> runAttributes
   ) {
       public ToolResolutionContext {
           sessionId = Objects.requireNonNull(sessionId, "sessionId");
           principal = principal == null ? Principal.anonymous() : principal;
           state = StateSnapshotFreezer.freezeState(state);
           runAttributes = (runAttributes == null || runAttributes.isEmpty())
                   ? Map.of()
                   : Collections.unmodifiableMap(new LinkedHashMap<>(runAttributes));
       }

       public Map<String, Object> state(String namespace) { ... }
       public <T> Optional<T> stateValue(String namespace, String key, Class<T> type) { ... }
       public <T> Optional<T> get(ToolContextKey<T> key) { ... }
       public <T> T require(ToolContextKey<T> key) { ... }
       public <T> T getOrDefault(ToolContextKey<T> key, T fallback) { ... }
   }
   ```
   - `runAttributes` contains the merged `inheritedAttributes` + `runConfig.toolAttributes()` (excluding step-execution-only runtime keys like `ATTR_EAGER` / `ATTR_APPROVAL_WAIT_MS` / `ATTR_PROJECTED_STATE`, because `state` is already first-class).

2. **`ToolProvider`**:
   ```java
   package dev.openhusky.core.tool;

   @FunctionalInterface
   public interface ToolProvider {
       /**
        * Resolves dynamic tools for the upcoming LLM step (or HITL approval resume).
        * Implementations MUST be thread-safe and non-blocking (prefer volatile snapshots refreshed in background).
        */
       List<AgentTool> resolve(ToolResolutionContext context);

       static ToolProvider empty() {
           return ignored -> List.of();
       }

       static ToolProvider of(AgentTool... tools) { ... }
       static ToolProvider of(Collection<? extends AgentTool> tools) { ... }
   }
   ```

### 5.2 `AgentRuntime.Builder`, `RunOptions.Builder` & `EffectiveRunConfig` Additions

- **`AgentRuntime` / `AgentRuntime.Builder`**:
  - `Builder.toolProvider(ToolProvider provider)` (non-null, appends in registration order)
  - `Builder.toolProviders(Collection<? extends ToolProvider> providers)`
  - `Builder.clearToolProviders()`
  - `AgentRuntime.toolProviders()` → immutable `List<ToolProvider>`
  - `AgentRuntime.toBuilder()` copies all registered `toolProviders`.
  - Pre-built cached `staticToolCatalog` inside `AgentRuntime` for zero-allocation fast path when no dynamic sources or filters are active.
- **`RunOptions` / `RunOptions.Builder`**:
  - `Builder.extraTool(AgentTool tool)`
  - `Builder.extraTools(AgentTool... tools)`
  - `Builder.extraTools(Collection<? extends AgentTool> tools)`
  - `Builder.toolProvider(ToolProvider provider)`
  - `Builder.toolProviders(Collection<? extends ToolProvider> providers)`
  - `Builder.toolFilter(Predicate<AgentTool> filter)` (single-value override semantics matching `permissionPolicy` / `systemPromptSupplier`; callers compose with `Predicate.and(...)`)
  - Read accessors on `RunOptions`: `List<AgentTool> extraTools()`, `List<ToolProvider> toolProviders()`, `Predicate<AgentTool> toolFilter()`.
  - `RunOptions.toBuilder()` preserves `extraTools`, `toolProviders`, and `toolFilter`.
- **`EffectiveRunConfig`**:
  - Adds `List<AgentTool> extraTools`, `List<ToolProvider> toolProviders`, `Predicate<AgentTool> toolFilter`, resolved directly from `RunOptions` (empty list / `null` filter when absent).

### 5.3 Package-Private `ResolvedToolCatalog` (`dev.openhusky.core.runtime.ResolvedToolCatalog`)

`ResolvedToolCatalog` is resolved **once at the entry of each step** (and once on `resumeApproval`), frozen as an immutable lookup table + ordered list, and threaded through every collaborator for the duration of that step.

```java
final class ResolvedToolCatalog {
    private final Map<String, AgentTool> toolsByName; // LinkedHashMap unmodifiable, prefix-preserving
    private final List<AgentTool> orderedTools;       // List.copyOf(toolsByName.values())

    static ResolvedToolCatalog staticOnly(Map<String, AgentTool> staticTools) { ... }

    static ResolvedToolCatalog resolve(
            AgentRuntime runtime,
            EffectiveRunConfig runConfig,
            ToolResolutionContext context) { ... }

    AgentTool get(String name) { return toolsByName.get(name); }
    List<AgentTool> allTools() { return orderedTools; }
    List<ToolSpec> visibleSpecs(PermissionPolicy policy) { ... }
    boolean isEmpty() { return orderedTools.isEmpty(); }
}
```

#### Resolution, Prefix-Preserving Ordering & Fail-Closed Conflict Rules

1. **Zero-Overhead Fast Path**:
   - If `runtime.toolProviders().isEmpty() && runConfig.toolProviders().isEmpty() && runConfig.extraTools().isEmpty() && runConfig.toolFilter() == null`, return `runtime.staticToolCatalog()` directly with zero heap allocations.
2. **Candidate Collection Order**:
   - Static base: `runtime.tools()` (already in deterministic registration order).
   - Dynamic sources evaluated in order:
     1. `runtime.toolProviders()` (in registration order)
     2. `runConfig.toolProviders()` (in registration order)
     3. `runConfig.extraTools()` (in registration order)
   - If a `ToolProvider.resolve(context)` returns `null`, treat as `List.of()`. Null elements inside a returned list are skipped.
   - If a `ToolProvider.resolve(context)` throws a runtime exception (including `AbortSignal.AbortedException`), propagate it immediately (Fail-Closed: never silently run a step with missing security/domain tools).
   - Every candidate `AgentTool` MUST have a non-null, non-blank `tool.spec().name()`; otherwise throw `IllegalArgumentException`.
3. **Fail-Closed Name Collision Rules (Evaluated BEFORE `toolFilter` and `PermissionPolicy`)**:
   - **Rule 1 — Static Protection (No Shadowing)**: If any dynamic tool has a name present in `runtime.tools()`, throw:
     `IllegalStateException("Dynamic tool '" + name + "' conflicts with statically registered tool")`
     Dynamic tools (including MCP servers and per-run `extraTools`) can NEVER shadow or hijack built-in static tools.
   - **Rule 2 — Dynamic Duplicate Conflict**: Track `Map<String, AgentTool> dynamicByName = new LinkedHashMap<>()`. When another dynamic candidate arrives with an already-seen `name`:
     - If `existing == candidate` (exact same instance reference, e.g. same `AgentTool` object returned idempotently), keep it without error.
     - If `existing != candidate`, throw:
       `IllegalStateException("Duplicate dynamic tool name '" + name + "' resolved across tool providers / extraTools")`
       Fail-Closed prevents silent last-wins tool shadowing across multi-tenant MCP servers.
4. **Prefix-Preserving Deterministic Ordering (Prompt Cache Friendly)**:
   - Static tools come **first**, preserving `runtime.tools()` registration order.
   - Dynamic tools are sorted lexicographically by `Comparator.comparing(t -> t.spec().name())` and appended **after** static tools.
   - Therefore, adding/removing dynamic tools on step $N$ NEVER shifts the byte prefix of static built-in tool schemas!
5. **Shrink-Only `toolFilter` Semantics**:
   - If `runConfig.toolFilter() != null`, apply `filter.test(tool)` across the combined ordered sequence (static + dynamic) when assembling `toolsByName` / `orderedTools`.
   - Tools rejected by `toolFilter` are absent from **both** `visibleSpecs(policy)` (model cannot see them) **and** `catalog.get(name)` (model cannot hallucinate-call them; `ToolInvocationRunner` returns `"Unknown tool: ..."`).
   - `PermissionPolicy` remains the final non-bypassable gate in `visibleSpecs(policy)`, `EagerToolDispatcher`, `ToolBatchExecutor`, and `ToolInvocationRunner`.

### 5.4 Complete Audit & Refactor Plan for All 9+ `runtime.tools()` Call Sites

| # | File & Current Line | Current Usage | RFC-020 Refactor |
| :-: | :--- | :--- | :--- |
| 1 | `ModelStepExecutor.java:114, 213, 223` | `resolveVisibleTools` iterates `runtime.tools().values()` | Build `ToolResolutionContext` at step entry (`projection.state()`, `binding.model()`, merged `runAttributes`), resolve `ResolvedToolCatalog catalog`, compute `visibleTools = forceNoTools ? List.of() : catalog.visibleSpecs(policy)`. Attach `catalog` to `ModelStepResult`. Reuse the exact same `catalog` on `ContextOverflowException` emergency compaction retry within the same step. |
| 2 | `EagerToolDispatcher.java:87` | `runtime.tools().get(call.name())` | Accept `ResolvedToolCatalog toolCatalog` in constructor (passed by `ModelStepExecutor`); lookup `toolCatalog.get(call.name())`. |
| 3 | `ToolBatchExecutor.java:201` | `partitionRemainingCalls` calls `runtime.tools().get(call.name())` | Accept `ResolvedToolCatalog toolCatalog` in `executeToolBatch(...)` and `continueRemainingBatch(...)`, store in `BatchContext`; lookup `ctx.toolCatalog().get(call.name())`. |
| 4 | `ToolBatchExecutor.java:270` | `preflightParallelCall` calls `runtime.tools().get(toolName)` | Lookup `ctx.toolCatalog().get(toolName)`. |
| 5 | `ToolInvocationRunner.java:90` | `executeSingleTool` calls `runtime.tools().get(toolName)` | Accept `ResolvedToolCatalog toolCatalog` parameter; lookup `toolCatalog.get(toolName)`. |
| 6 | `ApprovalCheckpointRecovery.java:103` | `executeResumedPendingTool` calls `runtime.tools().get(pending.pendingToolName())` | **Cross-pod `ApprovalMode.SUSPEND` recovery**: Re-resolve `ResolvedToolCatalog` at resume entry using `(sessionId, principal, binding.model(), stepSnapshot.state(), mergedRunAttributes)` and include `toolCatalog` in `ResumedPendingContext` (forwarded to `continueRemainingBatch` and `shouldEndTurnAfterBatch`). See §5.5 below for offline-tool degradation semantics. |
| 7 | `AgentLoop.java:603` | `shouldEndTurnAfterBatch` calls `runtime.tools().get(call.name())` | Pass `ResolvedToolCatalog toolCatalog` into `commitToolBatchOutcome(...)` and `shouldEndTurnAfterBatch(...)`; lookup `toolCatalog.get(call.name())` so dynamic tools declaring `endsTurnOnSuccess() == true` close the turn cleanly. |
| 8 | `AgentSession.java:635` | `compactNow` builds `visibleTools` from `runtime.tools().values()` | Resolve `ResolvedToolCatalog` with `(sessionId, principal, binding.model(), projection.state(), runOptions.toolAttributes())` to give `ContextStrategy` accurate tool token estimates. Add overload `compactNow(RunOptions, AbortSignal)` (existing `compactNow()` / `compactNow(AbortSignal)` delegate with `RunOptions.empty()`). If a `ToolProvider` fails during manual `compactNow`, log a warning and fall back to `runtime.staticToolCatalog()` so manual compaction remains resilient. |
| 9 | `SubagentTool.java:269` | `resolveReadOnly` scans `childRuntime.tools().values()` | **Fail-Closed Security Fix**: If `explicitReadOnly == null` and `!childRuntime.toolProviders().isEmpty()`, immediately return `false` (dynamic tools cannot be proven read-only at build time). |
| *Info* | `OpenHuskyA2aAutoConfiguration.java:58`, `HarnessWorkspaceApiHandler.java:90` | Static UI/AgentCard metadata inspection via `runtime.tools()` | Unchanged & backward compatible (now benefits from deterministic registration order). |

### 5.5 Cross-Pod `ApprovalMode.SUSPEND` Recovery with Dynamic Tools

- **Zero-Closure Persistence Invariant**: `SessionEntry.PendingApprovalEntry` continues to store only serializable metadata (`pendingToolName`, `pendingToolArgumentsJson`, `remainingToolCalls`, etc.) — NEVER `AgentTool` instances or `ToolProvider` closures (mirroring RFC-014's zero-secret BYOK contract).
- **Resume Flow (`AgentSession.resumeApproval(approvalId, decision, runOptions, ...)`)**:
  1. `ApprovalCheckpointRecovery.executeResumedPendingTool(...)` builds `ToolResolutionContext(sessionId, principal, binding.model(), stepSnapshot.state(), mergedRunAttributes)` and resolves a fresh `ResolvedToolCatalog`.
  2. If the pending tool is present in `toolCatalog` and allowed by `currentPolicy`, execution proceeds normally and `resumed.toolCatalog()` is passed to `toolBatchExecutor.continueRemainingBatch(...)` and `AgentLoop.commitToolBatchOutcome(...)`.
  3. **Graceful Fail-Closed Degradation When a Dynamic Tool Goes Offline**:
     - If `toolCatalog.get(pending.pendingToolName()) == null` (e.g., an MCP server disconnected while waiting for human approval, a tenant feature flag was revoked, or the caller omitted per-run `RunOptions.extraTools` / `toolProvider` on resume):
     - Do **not** crash the session with an uncaught exception. Instead, transition `PendingApprovalEntry` to `STATUS_RESOLVED`, emit `AgentEvent.ApprovalResolved(approved=false, reason=...)`, and commit a clear `ToolResult.error("Tool '" + pending.pendingToolName() + "' is no longer available upon approval resume (dynamic tool may have been removed or omitted from RunOptions).")`.
     - Remaining calls in `pending.remainingToolCalls()` continue through `continueRemainingBatch` with `resumed.toolCatalog()`, preserving exact `ToolCallBlock`/`ToolResultBlock` pairing in `SessionStore` and letting the LLM recover cleanly on the next step.
  4. **Caller Guidance**: When a suspended tool originated from per-run `RunOptions.extraTools` / `RunOptions.toolProvider` (rather than `AgentRuntime.toolProvider`), callers MUST supply the corresponding `RunOptions` to `resumeApproval(...)`, identical to BYOK `RunOptions.llmClient(...)`.

### 5.6 Offline Eval Replay Support: `ReplayToolProvider` (`extensions/openhusky-eval`)

- **Problem**: Trajectories recorded with `ToolProvider`, `McpToolkit`, or `RunOptions.extraTools` contain dynamic `ToolSpec`s in `RecordedStep.request().tools()`. During offline CI replay, live MCP servers or tenant backends do not exist; without supplying those dynamic `ToolSpec`s to `AgentRuntime`, `ToolInvocationRunner` fails with `"Unknown tool: ..."` before `ReplayToolInterceptor` is ever reached.
- **New Public Class**: `dev.openhusky.eval.ReplayToolProvider implements ToolProvider`
  - **Dependency Check**: Depends strictly on `dev.openhusky.core.tool.*` and `dev.openhusky.ai.model.ToolSpec` — 100% compliant with `EvalArchitectureGuardrailTest`.
  - **Factory & Builder API**:
    ```java
    public final class ReplayToolProvider implements ToolProvider {
        public static ReplayToolProvider fromCassette(TrajectoryCassette cassette);
        public static ReplayToolProvider fromCassettes(Collection<TrajectoryCassette> cassettes);
        public static Builder builder();

        public static final class Builder {
            public Builder fromCassette(TrajectoryCassette cassette);
            public Builder fromCassettes(Collection<TrajectoryCassette> cassettes);
            public Builder fromJsonl(Path jsonlFile);
            public Builder excludeToolNames(String... toolNames);
            public Builder excludeToolNames(Collection<String> toolNames);
            public Builder excludeStaticTools(AgentRuntime runtime);
            public Builder stepScoped(boolean stepScoped); // default false (union catalog)
            public ReplayToolProvider build();
        }
    }
    ```
  - **Behavior**:
    1. **Default Union Mode (`stepScoped = false`)**: Extracts every unique `ToolSpec` from `cassette.steps().request().tools()` (preserving first-seen order), plus fallback minimal `{ "type": "object" }` `ToolSpec`s for any `RecordedToolCall.toolName()` not present in `steps` (e.g., synthetic cassettes). Filters out any names in `excludedToolNames` so callers replaying against a runtime that already has static built-in tools never trip `ResolvedToolCatalog`'s static-shadowing check.
    2. **Optional Step-Scoped Mode (`stepScoped = true`)**: Tracks an `AtomicInteger` step cursor; the $k$-th `resolve(...)` returns the exact `ToolSpec` list recorded on `steps.get(k)` (clamping to the last step if the replay takes extra steps), enabling faithful offline testing of multi-stage dynamic tool unlocking.
    3. **Fail-Closed Stub `AgentTool`**: Each synthesized stub tool implements `AgentTool` (`readOnly() = false`, `executionMode() = SEQUENTIAL`) whose `execute(...)` unconditionally throws `IllegalStateException("ReplayToolProvider stub tool '" + spec.name() + "' cannot be executed directly; attach ReplayToolInterceptor.")`. Thus real side effects are impossible and forgotten `ReplayToolInterceptor` wiring fails immediately.

---

## 6. Deliverable 4: Multi-Tenant MCP Auth Propagation, Session Isolation, Shared `HttpClient` & Hot-Refresh

### 6.1 Request-Scoped Context: `dev.openhusky.mcp.McpRequestContext` (Zero ThreadLocal)

```java
package dev.openhusky.mcp;

import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolContextKey;

public record McpRequestContext(
        String serverName,
        Principal principal,
        Map<String, Object> toolAttributes
) {
    public static final McpRequestContext SYSTEM =
            new McpRequestContext("", Principal.anonymous(), Map.of());

    public McpRequestContext {
        serverName = serverName == null ? "" : serverName;
        principal = principal == null ? Principal.anonymous() : principal;
        toolAttributes = (toolAttributes == null || toolAttributes.isEmpty())
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(toolAttributes));
    }

    public static McpRequestContext forServer(String serverName) {
        return new McpRequestContext(serverName, Principal.anonymous(), Map.of());
    }

    public static McpRequestContext fromToolContext(String serverName, ToolContext context) {
        if (context == null) {
            return forServer(serverName);
        }
        return new McpRequestContext(serverName, context.principal(), context.attributes());
    }

    public <T> Optional<T> get(ToolContextKey<T> key) { ... }
    public <T> T require(ToolContextKey<T> key) { ... }
    public <T> T getOrDefault(ToolContextKey<T> key, T fallback) { ... }

    /**
     * Collision-free multi-tenant isolation key separating tenantId and principalId with NUL ('\0'),
     * preventing delimiter collision (e.g. ("a:b", "c") vs ("a", "b:c")).
     */
    public String tenantScopeKey() {
        return principal.tenantId() + "\0" + principal.id();
    }
}
```

### 6.2 Context-Aware `McpAuthProvider` (100% Backward Compatible)

```java
public interface McpAuthProvider {

    Map<String, String> authorizationHeaders();

    default boolean onUnauthorized(int statusCode, String wwwAuthenticateHeader, String failedAuthHeader) {
        return false;
    }

    /** Context-aware overload invoked by StreamableHttpMcpTransport with per-call Principal and toolAttributes. */
    default Map<String, String> authorizationHeaders(McpRequestContext context) {
        return authorizationHeaders();
    }

    /** Context-aware 401 refresh hook. */
    default boolean onUnauthorized(
            McpRequestContext context,
            int statusCode,
            String wwwAuthenticateHeader,
            String failedAuthHeader) {
        return onUnauthorized(statusCode, wwwAuthenticateHeader, failedAuthHeader);
    }

    /** Ergonomic factory for per-request multi-tenant header resolvers (e.g. forwarding user OAuth JWT). */
    static McpAuthProvider perRequest(Function<McpRequestContext, Map<String, String>> headerResolver) {
        Objects.requireNonNull(headerResolver, "headerResolver");
        return new McpAuthProvider() {
            @Override
            public Map<String, String> authorizationHeaders() {
                Map<String, String> resolved = headerResolver.apply(McpRequestContext.SYSTEM);
                return resolved != null ? resolved : Map.of();
            }

            @Override
            public Map<String, String> authorizationHeaders(McpRequestContext context) {
                Map<String, String> resolved = headerResolver.apply(
                        context != null ? context : McpRequestContext.SYSTEM);
                return resolved != null ? resolved : Map.of();
            }
        };
    }
}
```

- `OAuthMcpAuthProvider` requires **zero modifications** — it automatically inherits the default delegations and preserves its existing `ReentrantLock` + double-checked token generation state machine.

### 6.3 End-to-End Explicit Propagation Chain

1. **`McpToolAdapter.execute(ToolContext context, Map<String, Object> arguments)`**:
   - Constructs `McpRequestContext reqCtx = McpRequestContext.fromToolContext(client.serverName(), context);`
   - Invokes `client.callTool(definition.name(), arguments, timeout, signal, progressCallback, reqCtx)`.
2. **`McpClient`**:
   - Keeps existing 2-arg and 5-arg `callTool(...)` overloads delegating with `McpRequestContext.forServer(serverName)`.
   - Adds 6-arg overload:
     ```java
     public McpModels.CallToolResult callTool(
             String toolName,
             Map<String, Object> arguments,
             Duration timeout,
             AbortSignal signal,
             Consumer<McpModels.ProgressNotification> onProgress,
             McpRequestContext requestContext)
     ```
   - Adds context-aware `listTools(McpRequestContext)`, `ping(McpRequestContext)`, and internal `reinitialize(McpRequestContext)` passing `requestContext` to `performInitialize(requestContext)` (`initialize` + `notifications/initialized`) and `sendCancelledBestEffort(requestId, reason, requestContext)`.
   - Registers `transport.setSessionExpiredHandler(this::reinitialize)` using the new `Consumer<McpRequestContext>` hook so HTTP 404 recovery re-initializes under the **same tenant's `McpRequestContext`**.
   - Replaces single `private final Runnable onToolsChanged` with a thread-safe `CopyOnWriteArrayList<Runnable> toolsChangedListeners` (seeded with `builder.onToolsChanged` if non-null) and adds `public AutoCloseable addOnToolsChangedListener(Runnable listener)` so `McpToolkit` can attach its auto-refresh listener even to pre-built `McpClient` instances without overwriting user callbacks.
3. **`McpTransport`**:
   - Preserves existing `sendRequest(6-arg)`, `sendNotification(2-arg)`, and `setSessionExpiredHandler(Runnable)`.
   - Adds backward-compatible `default` overloads:
     ```java
     default Response sendRequest(long requestId, String method, JsonNode params,
                                  Duration timeout, AbortSignal signal,
                                  Consumer<JsonNode> onNotification,
                                  McpRequestContext requestContext) {
         return sendRequest(requestId, method, params, timeout, signal, onNotification);
     }

     default void sendNotification(String method, JsonNode params, McpRequestContext requestContext) {
         sendNotification(method, params);
     }

     default void setSessionExpiredHandler(Consumer<McpRequestContext> onSessionExpired) {
         if (onSessionExpired == null) {
             setSessionExpiredHandler((Runnable) null);
         } else {
             setSessionExpiredHandler(() -> onSessionExpired.accept(McpRequestContext.SYSTEM));
         }
     }
     ```
   - `StdioMcpTransport` inherits the defaults unchanged; `StreamableHttpMcpTransport` overrides all three.

### 6.4 `StreamableHttpMcpTransport.SessionMode` & Multi-Tenant Session Isolation

```java
public enum SessionMode {
    /** Default (100% backward compatible): single transport-wide Mcp-Session-Id. */
    SHARED_STATEFUL,
    /** Never caches or sends Mcp-Session-Id; eliminates cross-tenant session bleed on stateless MCP gateways. */
    STATELESS,
    /** Per-(tenantId, principalId) bounded LRU + idle-TTL session cache with per-scope initialization & 404 recovery. */
    TENANT_SCOPED_STATEFUL
}
```

#### Behavioral Matrix & Concurrency Invariants

| Aspect | `SHARED_STATEFUL` (Default) | `STATELESS` | `TENANT_SCOPED_STATEFUL` |
| :--- | :--- | :--- | :--- |
| Outgoing `Mcp-Session-Id` | Single `volatile String sessionId` | **Never sent** | Looked up from bounded LRU cache by `reqCtx.tenantScopeKey()`; ignored if idle-expired |
| Response `Mcp-Session-Id` | Stored in `this.sessionId` | **Ignored** | Stored under `reqCtx.tenantScopeKey()` with `lastAccessNanos = System.nanoTime()` |
| Cold-start for new tenant scope | N/A (initialized at startup) | None | On first non-`initialize` request for a scope with no cached session, acquires per-scope striped lock and runs `sessionExpiredHandler.accept(reqCtx)` to establish an isolated session before sending the request |
| HTTP 404 Session Expiry | Global `reinitLock`, double-checked on `usedSessionId`, calls `sessionExpiredHandler` once | **No session retry** (404 propagates as `McpException`) | Per-scope striped lock (`ReentrantLock[64]`), double-checked on `usedSessionId` for that `scopeKey` only; **never blocks other tenants** |
| Cache Bound & TTL | Single slot | None | `maxScopedSessions` (default `1024`), `sessionIdleTtl` (default `30m`); access-order `LinkedHashMap` protected by short non-I/O `cacheLock` (`ReentrantLock`) |
| Credential Retention Safety | N/A | Zero | Cache stores **only** `(String sessionId, long lastAccessNanos)` — NEVER caches user JWTs or `toolAttributes` |
| `close()` Cleanup | Best-effort `DELETE` on `this.sessionId` | No `DELETE` | Clears cache and sends bounded best-effort `DELETE` (or up to a small cap / skips if empty) without holding `cacheLock` across I/O |
| `sessionId()` / inspection | Returns `this.sessionId` | Returns `null` | `sessionId()` returns `null`; adds `public String sessionIdFor(Principal principal)` & `public int activeScopedSessionCount()` |

- **Striped Lock Invariant (No Lock-Table Leak, No Global I/O Lock)**:
  - `private static final int SCOPE_LOCK_STRIPES = 64;`
  - `private final ReentrantLock[] scopeInitLocks = ...;` (64 pre-allocated `ReentrantLock` instances, indexed via `Math.floorMod(scopeKey.hashCode(), SCOPE_LOCK_STRIPES)`).
  - `cacheLock` (`ReentrantLock`) is held **strictly for in-memory LRU `get`/`put`/`remove`** (nanoseconds, NEVER across HTTP I/O).
  - HTTP `initialize` / 404 re-initialization runs under `scopeInitLocks[stripe]`, preventing thundering-herd duplicate `initialize` calls for the same tenant while allowing concurrent initialization across independent tenants and guaranteeing bounded memory with zero lock-map eviction races.
- **Note on Startup `initialize()` in `TENANT_SCOPED_STATEFUL`**:
  - `McpClient.initialize()` runs at startup with `McpRequestContext.forServer(serverName)` (anonymous/system scope) to negotiate `protocolVersion` and fetch initial `ServerInfo` / `tools/list`. That startup session is stored under `default\0anonymous`, completely isolated from real tenant principals (`acme\0alice`, `globex\0bob`), each of which transparently establishes its own session on first call.

### 6.5 Shared JDK `HttpClient` Connection Pool

- **`core/openhusky-ai` (`ProviderConfig.java`)**:
  - Add 3-line public static accessor mirroring `sharedObjectMapper()`:
    ```java
    public static HttpClient sharedHttpClient() {
        return DefaultHttpClientHolder.INSTANCE;
    }
    ```
    (`DefaultHttpClientHolder.INSTANCE` already exists in `ProviderConfig.java:60-68` with `EnvProxySelector.systemDefault()` and `HuskyExecutors.newVirtualOrCachedExecutor("openhusky-llm-http-")`).
- **`StreamableHttpMcpTransport.Builder`**:
  - Track `boolean connectTimeoutExplicit` and `boolean proxySelectorExplicit`.
  - Resolution order in constructor:
    1. If `builder.httpClient != null` → use caller-supplied `HttpClient`;
    2. Else if `!builder.connectTimeoutExplicit && !builder.proxySelectorExplicit` → reuse `ProviderConfig.sharedHttpClient()` (**zero extra `SelectorManager` thread or connection pool per MCP server**);
    3. Else → build a dedicated `HttpClient` configured with `builder.connectTimeout`, `builder.proxySelector`, and `.executor(HuskyExecutors.newVirtualOrCachedExecutor("openhusky-mcp-http-"))`.
  - New builder methods:
    - `sessionMode(SessionMode sessionMode)` (default `SessionMode.SHARED_STATEFUL`)
    - `maxScopedSessions(int maxScopedSessions)` (default `1024`, must be `> 0`)
    - `sessionIdleTtl(Duration sessionIdleTtl)` (default `Duration.ofMinutes(30)`, must be positive)
- **`McpToolkit.Builder`**:
  - New builder methods propagated to all HTTP servers created by `McpToolkit`:
    - `httpClient(HttpClient httpClient)`
    - `sessionMode(StreamableHttpMcpTransport.SessionMode sessionMode)`
    - `maxScopedSessions(int maxScopedSessions)`
    - `sessionIdleTtl(Duration sessionIdleTtl)`

### 6.6 `McpToolkit` as `ToolProvider` + Debounced Single-Server Async Hot-Refresh + Lazy TTL

- **Type Signature**:
  ```java
  public final class McpToolkit implements AutoCloseable, ToolProvider {
      public ToolProvider asToolProvider() { return this; }

      @Override
      public List<AgentTool> resolve(ToolResolutionContext context) {
          maybeTriggerLazyTtlRefresh();
          return cachedTools.get();
      }
  }
  ```
- **Per-Server Tool Snapshots & Deterministic Assembly**:
  - Maintain `ConcurrentHashMap<String, List<AgentTool>> toolsByServer` alongside the ordered `clients` map.
  - Helper `rebuildCachedTools()` acquires a short `snapshotLock` (`ReentrantLock`), iterates `clients.keySet()` in deterministic registration order, concatenates each server's `List<AgentTool>`, and publishes `cachedTools.set(List.copyOf(combined))`.
  - Public `refreshServer(String serverName)` refreshes a single server and calls `rebuildCachedTools()` without touching other servers.
  - Existing `refreshAllTools()` iterates `clients` in order, updates `toolsByServer`, refreshes `lastGlobalRefreshNanos`, and calls `rebuildCachedTools()`.
- **`autoRefreshOnToolsChanged(boolean)` — Debounced Single-Server Virtual-Thread Async Refresh**:
  - `McpToolkit.Builder` adds:
    - `autoRefreshOnToolsChanged(boolean enabled)` (default `true`; opt-out via `false`)
    - `refreshDebounce(Duration debounce)` (default `Duration.ofMillis(200)`, must be non-negative)
    - `refreshTtl(Duration ttl)` (default `null` = disabled; if non-null, must be positive)
  - **Deadlock Prevention Invariant**: `StdioMcpTransport.readStdoutLoop` invokes `notificationHandler` synchronously on the stdout reader thread. Calling `client.listTools()` synchronously inside `onToolsChanged` would deadlock waiting for a stdout reply that only the reader thread can read.
  - **Per-Server Debounced Single-Flight State Machine (`ServerRefreshCoordinator`)**:
    - For each active server, `McpToolkit` registers a listener via `client.addOnToolsChangedListener(() -> scheduleServerRefresh(serverName))` (handles stored and closed on `McpToolkit.close()`).
    - `scheduleServerRefresh(String serverName)` acquires the server's `ReentrantLock` (microseconds, zero I/O):
      1. If `closed.get()`, return immediately.
      2. Sets `dirty = true` and `debounceUntilNanos = System.nanoTime() + debounceNanos`.
      3. If `!workerActive`, sets `workerActive = true` and launches **one** virtual thread via `HuskyExecutors.startThread("mcp-refresh-" + serverName, () -> runDebouncedRefreshLoop(serverName))` (outside lock).
    - `runDebouncedRefreshLoop(String serverName)`:
      1. Sleeps in bounded intervals (using `Condition.awaitNanos` on the server's `ReentrantLock` — immediately wakeable on `McpToolkit.close()`, zero busy spin, no leaked scheduler thread!) until `System.nanoTime() >= debounceUntilNanos` or `closed.get()`.
      2. Under lock: if `closed.get()`, set `workerActive = false` and return; else clear `dirty = false`.
      3. **Outside lock**: call `client.toAgentTools(naming)`.
         - On success: update `toolsByServer.put(serverName, fresh)` and call `rebuildCachedTools()`.
         - On failure (`Exception`): log `WARN` and **preserve the previous `toolsByServer` snapshot** (graceful degradation; never wipe out healthy cached tools on transient RPC failure).
      4. Re-check `dirty` under lock: if another `list_changed` arrived during the RPC, loop back to step 1; otherwise set `workerActive = false` and exit cleanly.
- **Optional Lazy `refreshTtl(Duration)` (Stale-While-Revalidate)**:
  - On `resolve(ToolResolutionContext)` (when `refreshTtlNanos > 0`):
    - If `System.nanoTime() - lastGlobalRefreshNanos >= refreshTtlNanos` and `ttlRefreshInFlight.compareAndSet(false, true)`:
      - Launch `HuskyExecutors.startThread("mcp-ttl-refresh", ...)` to refresh each server (per-server failure isolated, preserving stale snapshot for any failing server), update `lastGlobalRefreshNanos`, and reset `ttlRefreshInFlight.set(false)` in `finally`.
    - Current `resolve(...)` returns `cachedTools.get()` immediately with **zero blocking on the LLM step hot path**.
- **`McpToolkit.close()`**:
  - Sets `closed.set(true)`, signals all per-server `Condition`s so any sleeping debounce worker wakes and exits immediately, closes all registered `onToolsChanged` listener handles, and closes all `McpClient`s.

---

## 7. Deliverable 5: Zero-Dependency Schema Enhancements & Runtime Argument Validation

### 7.1 `@ToolParam` Backward-Compatible Constraint Attributes

```java
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.PARAMETER, ElementType.RECORD_COMPONENT, ElementType.FIELD})
public @interface ToolParam {
    String name() default "";
    String description() default "";
    boolean required() default true;

    // --- RFC-020 constraint attributes (all optional with safe sentinels) ---

    /**
     * Optional default value expressed as a string (parsed into the target parameter type at scan time).
     * When non-empty on a {@code @Tool} method parameter, the parameter is treated as optional in JSON Schema
     * and populated automatically when omitted by the model. Empty string means "no default".
     */
    String defaultValue() default "";

    /** Optional Java regex pattern validated at runtime and emitted as JSON Schema {@code pattern}. */
    String pattern() default "";

    /** Inclusive numeric lower bound ({@link Double#NaN} means unset). */
    double minimum() default Double.NaN;

    /** Inclusive numeric upper bound ({@link Double#NaN} means unset). */
    double maximum() default Double.NaN;

    /** Minimum string length ({@code < 0} means unset). */
    int minLength() default -1;

    /** Maximum string length ({@code < 0} means unset). */
    int maxLength() default -1;

    /** When {@code true}, rejects whitespace-only strings at runtime and enforces {@code minLength >= 1}. */
    boolean notBlank() default false;
}
```

- **Default Value Coercion Rules**:
  - Validated and pre-parsed at `AnnotatedToolScanner.buildTool(...)` time (Fail-Fast on invalid default like `@ToolParam(defaultValue = "abc") int limit` → throws `IllegalArgumentException`).
  - Type parsing: `String`/`CharSequence` → raw string; `boolean`/`Boolean` → strict `"true"`/`"false"`; integer types (`int`, `long`, `short`, `byte`, `BigInteger`) → integral parse; floating types (`double`, `float`, `BigDecimal`) → decimal parse; `Enum` → match by wire name (`@JsonProperty`) or enum constant name; complex/other types → Jackson `MAPPER.readValue(defaultValue, javaType)` (or `convertValue`).
  - JSON Schema `"default"` emission (when `strict == false`): emits properly typed JSON node (`IntNode`/`LongNode`/`DoubleNode`/`BooleanNode`/`TextNode`), not always a string!
  - Interaction with `required`: if `!tp.defaultValue().isEmpty()`, the `@Tool` method parameter is marked optional in `required` (even if the user didn't also write `required = false`, matching Spring `@RequestParam(defaultValue = ...)` / FastAPI semantics).

### 7.2 `JsonSchemaGenerator` Zero-Dependency Reflection Enhancements

#### 7.2.1 Optional Annotation Probing by Class Name (0 New Dependencies)

Introduce package-private helper `dev.openhusky.core.schema.OptionalAnnotationInspector` that inspects `Annotation[]` on `Parameter`, `RecordComponent`, accessor `Method`, and `Field` strictly by `ann.annotationType().getName()` + cached reflective `Method` invocation (zero compile-time imports of `jakarta.validation`, `javax.validation`, or `io.swagger.v3`):

1. **Jakarta / Javax Bean Validation** (`jakarta.validation.constraints.*` and `javax.validation.constraints.*`):
   - `NotNull`: marks reference field non-optional unless overridden by `Optional<T>`.
   - `NotBlank`: marks `notBlank = true`, `minLength = max(cur, 1)` on strings, non-optional.
   - `NotEmpty`: `minLength = max(cur, 1)` on strings; `minItems = max(cur, 1)` on arrays/collections, non-optional.
   - `Size(min, max)`: on strings → `minLength` (if `min > 0`) / `maxLength` (if `max < Integer.MAX_VALUE`); on arrays/collections → `minItems` / `maxItems`.
   - `Min(value)` / `Max(value)`: `minimum` / `maximum` (long).
   - `DecimalMin(value, inclusive)` / `DecimalMax(value, inclusive)`: `minimum`/`exclusiveMinimum` or `maximum`/`exclusiveMaximum` (`BigDecimal`).
   - `Positive` / `PositiveOrZero`: `exclusiveMinimum: 0` (or `minimum: 1` for integral types) / `minimum: 0`.
   - `Negative` / `NegativeOrZero`: `exclusiveMaximum: 0` (or `maximum: -1` for integral types) / `maximum: 0`.
   - `Pattern(regexp)`: `pattern`.
   - `Email`: `format: "email"`.
2. **Swagger / OpenAPI 3 (`io.swagger.v3.oas.annotations.media.Schema`)**:
   - `hidden() == true` → treat as `@JsonIgnore` (exclude field from schema).
   - `name()` → property name fallback (priority: `@ToolParam.name` > `@JsonProperty.value` > `@Schema.name` > field/param name).
   - `description()` → description fallback (priority: `@ToolParam.description` > `@JsonPropertyDescription` > `@Schema.description`).
   - `allowableValues()` (non-empty `String[]`) → emits `"enum": [...]` if not already an enum.
   - `defaultValue()` (non-empty) → fallback default if `@ToolParam.defaultValue` is empty.
   - `pattern()`, `minimum()`, `maximum()`, `minLength()`, `maxLength()`, `minItems()`, `maxItems()` → applied when not explicitly set by `@ToolParam`.
   - `requiredMode()` (`REQUIRED` / `NOT_REQUIRED`) and legacy `required()` → optionality fallback (priority: `Optional<T>` always optional > `@ToolParam(required=...)` / non-empty `defaultValue` > `@Schema(requiredMode=...)` > `@NotNull`/`@NotBlank`/`@NotEmpty` > default required).

> **Precedence Rule**: OpenHusky's native `@ToolParam` always takes precedence over Jackson (`@JsonProperty`/`@JsonPropertyDescription`), which takes precedence over Swagger `@Schema`, while numeric/length constraints from `@ToolParam` and Bean Validation merge cleanly (with `@ToolParam` winning on direct conflicts).

#### 7.2.2 JDK 17 `sealed` Types & `@JsonTypeInfo` / `@JsonSubTypes` Polymorphic `anyOf`

- **Detection**:
  - In `JsonSchemaGenerator.generateNode(...)`, before falling through to POJO field reflection, check whether `clazz` is polymorphic:
    - `clazz.isSealed()` with non-empty `clazz.getPermittedSubclasses()`, **OR**
    - `clazz.isAnnotationPresent(JsonSubTypes.class)`.
- **Concrete Subtype Resolution**:
  - If `@JsonSubTypes` is present on `clazz`, collect its `JsonSubTypes.Type[]` entries in declaration order (preserving explicit `name()`).
  - Otherwise, collect `clazz.getPermittedSubclasses()`, recursively flattening any intermediate `sealed` abstract class/interface into concrete leaves, and sort deterministically by `Class::getName` (preventing cross-JVM order drift!).
  - Guard recursion via the existing `visiting` set.
- **Jackson `@JsonTypeInfo` Discriminator Injection**:
  - Inspect `@JsonTypeInfo` on `clazz`:
    - **`As.PROPERTY` / `As.EXISTING_PROPERTY`** (standard Jackson tagged union):
      - Determine property name: `!typeInfo.property().isBlank() ? typeInfo.property() : defaultPropertyName(typeInfo.use())` (`Id.NAME` / `Id.SIMPLE_NAME` → `"@type"`, `Id.CLASS` → `"@class"`).
      - Determine discriminator value for each concrete subtype:
        1. Explicit `@JsonSubTypes.Type(name = ...)` (if non-blank);
        2. Subtype's `@JsonTypeName(value = ...)` (if non-blank);
        3. `subClass.getName()` for `Id.CLASS`, or `subClass.getSimpleName()` for `Id.NAME` / `Id.SIMPLE_NAME`.
      - On each subtype's generated `ObjectNode`:
        - Put discriminator property in `properties`: `{ "type": "string", "enum": ["<discriminatorValue>"] }` (**single-value `enum` instead of `const`**, ensuring 100% compatibility across OpenAI Strict, Anthropic Strict, and Gemini OpenAPI-subset schemas!).
        - Ensure the discriminator property is included in `required` (without duplicates).
    - **`As.WRAPPER_OBJECT`**:
      - Wrap each subtype schema in `{ "type": "object", "properties": { "<discriminatorValue>": <subSchema> }, "required": ["<discriminatorValue>"], "additionalProperties": false }` (with `additionalProperties: false` when `strict == true`).
    - **Unsupported inclusions** (`As.WRAPPER_ARRAY`, `As.EXTERNAL_PROPERTY`):
      - `strict == true` → Fail-Fast `IllegalArgumentException("Unsupported @JsonTypeInfo.As mode for strict JSON Schema: " + typeInfo.include())`.
      - `strict == false` → emit plain `anyOf` without synthetic discriminator.
  - Emit `{ "anyOf": [ <branch1>, <branch2>, ... ] }`.
- **Cross-Vendor `strict=true` vs `strict=false` Safe Subset**:

| Keyword / Construct | `strict = false` (`@Tool` default) | `strict = true` (`promptStructured` constrained decoding) |
| :--- | :--- | :--- |
| `type`, `properties`, `required`, `items`, `enum`, `anyOf`, `description` | Emitted | Emitted |
| `additionalProperties: false` | Omitted (unless Map) | Emitted on every object (including every `anyOf` branch) |
| Discriminator property | `{ "type": "string", "enum": ["<tag>"] }` | `{ "type": "string", "enum": ["<tag>"] }` (OpenAI + Anthropic + Gemini safe) |
| `pattern`, `minimum`, `maximum`, `exclusiveMinimum`, `exclusiveMaximum`, `minLength`, `maxLength`, `minItems`, `maxItems`, `format`, `default` | Emitted as native JSON Schema keywords | **Omitted from wire schema** (avoids HTTP 400 rejections on OpenAI Strict / Anthropic Structured Outputs / Gemini) AND **appended as concise hints into `description`** (e.g., `"Email address (constraints: non-blank, format=email)"`) |
| Client-side validation (`StructuredOutputCodec.decode`) | N/A | `StructuredOutputCodec` holds a companion non-strict constraint schema (or extracted `ConstraintSpec`) and validates all numeric/length/pattern/notBlank/items constraints locally after JSON parsing, triggering `maxValidationRetries` self-correction on violation! |

- **Root `anyOf` Wrapping in `StructuredOutputCodec`**:
  - `StructuredOutputCodec.java:54` (`boolean wrapped = !"object".equals(generated.path("type").asText());`) already wraps non-`type: "object"` roots inside `{ "type": "object", "properties": { "result": <generated> }, "required": ["result"], "additionalProperties": false }` — seamlessly supporting `promptStructured(prompt, MySealedInterface.class)` across OpenAI, Anthropic, and Gemini!
  - `StructuredOutputCodec.validate(...)` is extended to validate `minLength`, `maxLength`, `pattern`, `minimum`, `maximum`, `exclusiveMinimum`, `exclusiveMaximum`, `minItems`, `maxItems`, and `notBlank` (tracked via a companion `validationSchema` generated with `strict=false` semantics or an internal `SchemaConstraints` map) so constrained fields are enforced end-to-end even when stripped from the wire strict schema.

### 7.3 `AnnotatedToolScanner` Pre-Compiled Validation & DX Polish

1. **Parameter Name Resolution Priority & Actionable `-parameters` Error**:
   - Priority order for each non-injected method parameter:
     1. `@ToolParam(name = ...)` (when non-blank);
     2. `@JsonProperty(value = ...)` (when non-blank and not `JsonProperty.USE_DEFAULT_NAME`);
     3. `@Schema(name = ...)` (via zero-dependency `OptionalAnnotationInspector`, when non-blank);
     4. `param.getName()` (when `param.isNamePresent()`);
     5. Otherwise throw a clear `IllegalStateException`:
        ```text
        Parameter #1 (String) of @Tool method 'OrderTools.searchOrders' has no discoverable name.
        Fix using one of:
          1. Compile with javac -parameters (Maven: <compilerArgs><arg>-parameters</arg></compilerArgs> or <parameters>true</parameters>; Gradle: options.compilerArgs.add("-parameters"))
          2. Annotate the parameter with @ToolParam(name = "...")
          3. Annotate the parameter with @JsonProperty("...")
        ```
2. **Pre-Compiled Parameter Constraints at `buildTool(...)` Time**:
   - New package-private immutable record `CompiledParamConstraints` compiled once during `AnnotatedToolScanner.buildTool(...)` (zero per-call regex compilation or reflection scanning):
     - Merges constraints from `@ToolParam` + Jakarta/Javax Validation + Swagger `@Schema` on the `Parameter`.
     - Pre-compiles `Pattern.compile(pattern)` at scan time (Fail-Fast `IllegalArgumentException` on invalid regex!).
     - Pre-parses `defaultValue` into target `valueType` at scan time (Fail-Fast `IllegalArgumentException` on invalid default!).
     - For complex `record` / POJO parameter types, recursively pre-compiles a bounded (depth ≤ 8) field/component constraint tree so nested DTO constraints (`@ToolParam(minimum=1)`, `@NotBlank`, `@Size`) are also enforced before method invocation!
3. **Pre-Invocation Runtime Validation in `invokeMethod(...)`**:
   - Execution sequence per call:
     1. Bind injected parameters (`ToolContext`, `Principal`, `AbortSignal`).
     2. For each `ARG` / `OPTIONAL_ARG`:
        - If absent or `null`: apply `parsedDefaultValue` if present; else if `required`, collect violation `"<name>: missing required argument"`; else bind `Optional.empty()` / default primitive / `null`.
        - Otherwise convert via Jackson `MAPPER.convertValue(raw, javaType)` (conversion failure collected as violation `"<name>: invalid value (...)"`).
        - Run `CompiledParamConstraints.validate(paramName, convertedValue, violations)` checking:
          - `notBlank` (`CharSequence` must have `!s.toString().isBlank()`);
          - `notEmpty` (`CharSequence` / `Collection` / `Map` / array non-empty);
          - `minLength` / `maxLength` (`CharSequence.length()`);
          - `minItems` / `maxItems` (`Collection.size()` / array length);
          - `minimum` / `maximum` (with inclusive/exclusive support for all `Number` types via `BigDecimal` or `double`);
          - `pattern` (`compiledPattern.matcher(str).find()`): follows JSON Schema draft 2020-12 / OpenAI / Ajv / Pydantic unanchored search semantics uniformly (explicitly documented in `@ToolParam.pattern()` Javadoc; callers wanting full-string matching anchor with `^...$`, which behaves identically under both `find()` and `matches()`).
          - `allowableValues` (if set from `@Schema(allowableValues=...)`).
          - Nested `record` / POJO field constraints (reporting dotted paths like `filter.limit: value 0 must be >= 1`).
     3. If `violations` is non-empty: **do NOT invoke the Java method**; return a single aggregated, self-correction-friendly `ToolResult.error(...)`:
        ```text
        Invalid arguments for tool '<toolName>':
        - <param1>: <reason1>
        - <param2>: <reason2>
        Please fix the arguments and retry.
        ```
        Returning all violations in one `ToolResult.error(...)` lets the LLM fix every bad field in a single retry step instead of burning N steps.

---

## 8. Security & Architectural Invariants Checklist

1. **Zero ThreadLocal / Zero TTL**: `Principal`, `ToolContext.state()`, `ToolContextKey<T>` values, and `McpRequestContext` flow strictly via explicit method arguments (`ToolContext` → `McpToolAdapter` → `McpClient` → `McpTransport` → `StreamableHttpMcpTransport` → `McpAuthProvider`).
2. **Fail-Closed Everywhere**:
   - Dynamic tools CANNOT shadow static `AgentRuntime.tools`.
   - Distinct duplicate dynamic tools fail resolution immediately (`IllegalStateException`).
   - `SubagentTool.resolveReadOnly` defaults to `false` whenever `childRuntime.toolProviders()` is non-empty.
   - `ToolContextKey.of(...)` rejects reserved system attribute keys (`projectedState`, `openhusky.tool.*`, `delegationDepth`), and runtime attribute merging strips any reserved keys from untrusted `RunOptions.toolAttributes`.
   - `PermissionPolicy` remains the final authority after `toolFilter` and across `ApprovalMode.SUSPEND` resume.
   - `StreamableHttpMcpTransport` in `TENANT_SCOPED_STATEFUL` mode isolates sessions by `tenantId + "\0" + principalId` and NEVER retains user JWTs in its LRU cache.
   - `ReplayToolProvider` stub tools unconditionally throw if invoked without `ReplayToolInterceptor`.
3. **Virtual-Thread Safety**:
   - Zero `synchronized` blocks across I/O.
   - `StreamableHttpMcpTransport` separates short non-I/O `cacheLock` from 64-way striped `scopeInitLocks` during HTTP `initialize` / 404 re-init.
   - `McpToolkit` debounced refresh runs on virtual threads (`HuskyExecutors.startThread`) using `ReentrantLock` + `Condition.awaitNanos`, never blocking `StdioMcpTransport`'s stdout reader thread.
4. **Prompt Cache Stability**:
   - Static tools preserve registration order (`LinkedHashMap`).
   - Dynamic tools are appended lexicographically after static tools (Prefix-Preserving).
   - `McpToolkit.clients` preserves registration order so `tools()` / `resolve()` snapshots never drift across JVMs.
5. **ArchUnit Compliance**:
   - All existing guardrail tests (`ArchitectureGuardrailTest`, `McpArchitectureGuardrailTest`, `EvalArchitectureGuardrailTest`, etc.) remain 100% green; no new compile dependencies added to any `pom.xml`.

---

## 9. Phased Implementation Plan

### Phase 1 — P0 Fixes, `StateSnapshotFreezer`, `ToolContext.state()` & `ToolContextKey<T>` (`core/openhusky-session`, `core/openhusky-core`)
- Implement `StateSnapshotFreezer` in `core/openhusky-session`; wire into `BranchSnapshot`, `SessionProjection`, `SessionProjector`, and `BatchResultLedger`.
- Fix `AgentRuntime.tools` (`LinkedHashMap` copy instead of `Map.copyOf`).
- Expand `@ToolParam` `@Target` to `{PARAMETER, RECORD_COMPONENT, FIELD}`.
- Add `ToolContextKey<T>`, upgrade `ToolContext` to 8-arg record (retaining 7-arg compat constructor), add `state(ns)` / `stateValue(...)` / `get`/`require`/`getOrDefault(ToolContextKey<T>)`, add reserved-key guards in `RunOptions.Builder`, and update the 3 `ToolContext` instantiation sites (`ToolInvocationRunner`, `ToolBatchExecutor`, `EagerToolDispatcher`).

### Phase 2 — Dynamic Tooling SPI & Eval Replay (`core/openhusky-core`, `extensions/openhusky-eval`)
- Add `ToolResolutionContext`, `ToolProvider`, `ResolvedToolCatalog`.
- Extend `AgentRuntime.Builder`, `RunOptions.Builder`, `EffectiveRunConfig`.
- Refactor all 9 core `runtime.tools()` call sites (`ModelStepExecutor`, `EagerToolDispatcher`, `ToolBatchExecutor` ×2, `ToolInvocationRunner`, `ApprovalCheckpointRecovery`, `AgentLoop`, `AgentSession.compactNow`, `SubagentTool.resolveReadOnly`).
- Implement `ReplayToolProvider` in `extensions/openhusky-eval`.

### Phase 3 — Multi-Tenant MCP & Hot-Refresh (`core/openhusky-ai`, `protocols/openhusky-mcp`)
- Add `ProviderConfig.sharedHttpClient()` in `core/openhusky-ai`.
- Add `McpRequestContext`, context-aware default overloads on `McpAuthProvider` and `McpTransport`, and explicit propagation through `McpToolAdapter` → `McpClient` → `StreamableHttpMcpTransport`.
- Implement `StreamableHttpMcpTransport.SessionMode` (`SHARED_STATEFUL` / `STATELESS` / `TENANT_SCOPED_STATEFUL` with bounded LRU + Idle-TTL + 64-stripe init locks) and shared `HttpClient` reuse.
- Fix `McpToolkit.clients` deterministic ordering, implement `ToolProvider` on `McpToolkit`, wire `autoRefreshOnToolsChanged` (debounced single-server virtual-thread async refresh), and add optional lazy `refreshTtl`.

### Phase 4 — Zero-Dependency Schema DX & Runtime Validation (`core/openhusky-core`)
- Extend `@ToolParam` with `defaultValue`, `pattern`, `minimum`, `maximum`, `minLength`, `maxLength`, `notBlank`.
- Add `OptionalAnnotationInspector` and enhance `JsonSchemaGenerator` (Jakarta/Javax Validation, Swagger `@Schema`, JDK 17 `sealed` + `@JsonTypeInfo`/`@JsonSubTypes` `anyOf` with `strict=true/false` safe subset).
- Update `StructuredOutputCodec` to validate extended constraints client-side on `promptStructured(...)`.
- Update `AnnotatedToolScanner` with pre-compiled `CompiledParamConstraints`, pre-invocation validation with aggregated self-correction `ToolResult.error(...)`, `@JsonProperty`/`@Schema` name fallback, and actionable `-parameters` diagnostics.

---

## 10. Verification & Offline Test Matrix

All tests MUST run **100% offline** (pure JDK `com.sun.net.httpserver.HttpServer` for HTTP MCP tests, pure Java child processes or in-memory transports for stdio tests, no external network or Maven dependencies) under `./mvnw -B -ntp test` on **both JDK 17 and JDK 21**:

| Deliverable | Test Class / Scope | Mandatory Test Cases |
| :--- | :--- | :--- |
| **1. P0 Fixes** | `StateSnapshotFreezerTest`, `AgentRuntimeCoreTest`, `JsonSchemaGeneratorTest` | (1) `AgentRuntime.tools()` preserves exact registration order across `build()` and `toBuilder()`; (2) `@ToolParam` compiles and generates descriptions/optionality on `record` components and POJO fields; (3) Nested `List`/`Map`/`Set` inside `ToolContext.state()` and `BranchSnapshot` throw `UnsupportedOperationException` on mutation; (4) `null` values inside nested maps/lists preserved; (5) Cyclic reference and depth > 32 throw `IllegalArgumentException`; (6) Already-frozen subtree returns same instance in O(1). |
| **2. `ToolContext.state()` & `ToolContextKey<T>`** | `ToolContextAndKeyTest`, `StepProjectionSnapshotTest` | (1) 7-arg backward-compat constructor defaults `state()` to `Map.of()`; (2) `state(ns)` returns `Map.of()` on missing ns; `stateValue` typed lookup; (3) Eager & Parallel Snapshot Isolation vs Sequential Read-Your-Writes verified via `ctx.state()` AND transitional `ctx.attributes().get("projectedState")`; (4) `ToolContextKey.of(...)` rejects `"projectedState"`, `"openhusky.tool.eager"`, `"openhusky.tool.approval_wait_ms"`, `"openhusky.tool.custom"`, `"delegationDepth"`, and untrusted `RunOptions.toolAttribute(...)` reserved keys are stripped at merge time without tampering with `delegationDepth`/`projectedState`/`openhusky.tool.*`; (5) `ToolContextKey.of(name, type)` / `of(name, type, default)` with `get`, `require`, `getOrDefault`, and `ClassCastException` on type mismatch. |
| **3. Dynamic `ToolProvider` & `ReplayToolProvider`** | `DynamicToolProviderTest`, `ApprovalResumeDynamicToolTest`, `ReplayToolProviderTest`, `SubagentToolTest` | (1) Prefix-preserving order: static tools stay in registration order first, dynamic tools sorted lexicographically after; (2) Dynamic tool conflicting with static tool throws `IllegalStateException` (even when `toolFilter` would exclude it); (3) Two distinct dynamic tools with same name throw `IllegalStateException`, same instance deduplicates cleanly; (4) `RunOptions.extraTools` + `toolProvider` + `toolFilter` shrink-only (filtered tool invisible to LLM AND rejected if hallucinated); (5) Dynamic tool with `PARALLEL_SAFE` works in `EagerToolDispatcher` and `ToolBatchExecutor`; (6) Dynamic tool with `endsTurnOnSuccess() == true` closes turn cleanly; (7) Cross-pod `ApprovalMode.SUSPEND` resume: re-resolves dynamic tool when available, degrades cleanly to error `ToolResult` with intact tool-call pairing when dynamic tool went offline; (8) `SubagentTool.resolveReadOnly` returns `false` when `childRuntime` has any `toolProvider`; (9) `compactNow()` includes dynamic tool schemas in token estimate and falls back gracefully if provider throws; (10) `ReplayToolProvider.fromCassette(...)` (union + `stepScoped` + `excludeStaticTools`) replays dynamic/MCP cassette 100% offline with `ReplayToolInterceptor` and fails closed if invoked without interceptor. |
| **4. Multi-Tenant MCP & Hot-Refresh** | `MultiTenantMcpTransportTest`, `McpToolkitHotRefreshTest`, `McpArchitectureGuardrailTest` | (1) `McpRequestContext` propagates `Principal` and `ToolContextKey` attributes from `RunOptions` → `ToolContext` → `McpToolAdapter` → `McpClient` → `StreamableHttpMcpTransport` → `McpAuthProvider` under concurrent multi-tenant virtual threads (zero cross-tenant bleed); (2) `SessionMode.STATELESS` never sends `Mcp-Session-Id` even when server returns one; (3) `SessionMode.TENANT_SCOPED_STATEFUL` isolates `Mcp-Session-Id` per `(tenantId, principalId)`, handles `a:b` + `c` vs `a` + `b:c` without collision, enforces LRU `maxScopedSessions` eviction and `sessionIdleTtl` expiration, and recovers HTTP 404 only for the expired tenant scope without stalling other tenants; (4) Default `StreamableHttpMcpTransport` reuses `ProviderConfig.sharedHttpClient()`; explicit `.httpClient(...)` overrides; (5) `McpToolkit` registered as `AgentRuntime.Builder.toolProvider(toolkit)` automatically reflects newly added/removed tools after `notifications/tools/list_changed` (debouncing rapid bursts into 1 RPC, never deadlocking `StdioMcpTransport` stdout reader, preserving stale tools on refresh error); (6) Lazy `refreshTtl` triggers non-blocking background refresh (Stale-While-Revalidate). |
| **5. Zero-Dep Schema & Validation** | `JsonSchemaGeneratorTest`, `AnnotatedToolScannerTest`, `StructuredOutputTest` | (1) `@ToolParam` constraints (`defaultValue`, `pattern`, `minimum`, `maximum`, `minLength`, `maxLength`, `notBlank`) emit expected schema in `strict=false` and strip + describe in `strict=true`; (2) Test-only synthetic annotations in packages `jakarta.validation.constraints.*`, `javax.validation.constraints.*`, and `io.swagger.v3.oas.annotations.media.Schema` (defined inside test sources to keep zero Maven deps!) verify reflective detection; (3) JDK 17 `sealed interface` with and without `@JsonTypeInfo`/`@JsonSubTypes` generates deterministic `anyOf` with single-value `enum` discriminator, and round-trips through `StructuredOutputCodec` (`promptStructured`); (4) `AnnotatedToolScanner` rejects invalid regex / invalid `defaultValue` at scan time (Fail-Fast), applies `defaultValue` when omitted, aggregates multiple validation errors into one `ToolResult.error(...)` without invoking the method body, falls back to `@JsonProperty` when parameter names are absent, and emits the actionable `-parameters` message otherwise. |
| **6. Guardrails & JDK 17/21** | Full `./mvnw -B -ntp test` | All 19 reactor modules + all 13 ArchUnit guardrail test suites pass cleanly on JDK 17 and JDK 21. |
