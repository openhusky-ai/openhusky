# RFC-025: Same-Session `Handoff` (`AgentProfile`), Lightweight Deterministic Orchestration (`extensions/openhusky-flow`), and `PlanToolkit`

- **Status**: Implemented (Accepted on `0.6.1-SNAPSHOT`)
- **Target Version**: `0.8.0` (developing on `0.6.1-SNAPSHOT`, Wave 2 / P1)
- **Affected Modules**:
  - `core/openhusky-session` (`SessionEntry.ProfileChangeEntry`, `BranchSnapshot`, `SessionProjection`, `SessionProjector`, `SessionJsonCodec`) — **0 DDL changes**
  - `cluster/openhusky-session-jdbc` (`JdbcSessionStore.entryTypeName`) — **0 DDL changes**
  - `cluster/openhusky-session-sqlite` (`SqliteSessionStore.entryTypeName`) — **0 DDL changes**
  - `core/openhusky-core` (`dev.openhusky.core.handoff.*`, `dev.openhusky.core.plan.*`, `AgentEvent.AgentHandoff`, `PermissionPolicy.strictest` / `evaluateExplicitRule`, `AgentRuntime`, `AgentSession`, `AgentLoop`, `ModelStepExecutor`, `ToolBatchExecutor`, `EagerToolDispatcher`, `BatchResultLedger`, `ApprovalCheckpointRecovery`, `ResolvedToolCatalog`, `EffectiveRunConfig`)
  - `extensions/openhusky-flow` (**NEW** published Maven module `dev.openhusky:openhusky-flow`, pure JDK 17+, **0 third-party dependencies** beyond `openhusky-core`; registered in root `pom.xml` and `openhusky-bom/pom.xml` + `FlowArchitectureGuardrailTest`)
  - `protocols/openhusky-agui` (`AgUiEventMapper`, `AgUiRunner.extractRunId`)
  - `protocols/openhusky-otel` (`OtelRunState`, `OtelMetrics`)
  - `extensions/openhusky-eval` (`TrajectoryRecorder`, `SessionTrajectoryImporter`, `EvalArchitectureGuardrailTest`)
  - `openhusky-harness` (`HarnessSessionViewMapper`)
  - `integrations/openhusky-spring-boot-starter` (`OpenHuskyMicrometerAutoConfiguration` additive handoff counter; `SpringStarterArchitectureGuardrailTest` updated to guard `dev.openhusky.flow..`; zero breaking changes)
  - `AGENTS.md` (architecture diagram & module invariant list updated for `extensions/openhusky-flow`)
- **Hard Invariants (Enforced by ArchUnit)**:
  - **Zero new third-party Maven dependencies across the entire repository**: `extensions/openhusky-flow` depends strictly on `dev.openhusky:openhusky-core` (and transitively `openhusky-ai` / `openhusky-session` / `jackson-databind` / `slf4j-api`), with **0** framework, graph-VM, OTel, Servlet, or JDBC dependencies.
  - **Zero DDL Changes**: `SessionEntry.ProfileChangeEntry` serializes inside the existing JSON envelope (`entryType = "profile_change"`) and `BranchSnapshot` JSON column (`head_snapshot_json`), requiring **0** SQL migrations in `openhusky-session-sqlite` or `openhusky-session-jdbc`.
  - **Zero-Re-Narration, Single-Lease, Single-SSE-Stream Handoff**: Same-session handoffs NEVER tear down the active `AgentSession`, NEVER release `SessionLeaseManager`, NEVER close the AG-UI SSE stream, and NEVER incur a second proxy re-narration turn.
  - **Air-Tight Tool Pairing & Eager Safety**: Auto-generated `transfer_to_<profileId>` tools are strictly `SEQUENTIAL` and `readOnly() == false`, cannot be speculatively dispatched by `EagerToolDispatcher`, enforce barrier ordering inside `ToolBatchExecutor`, and synthesize paired `ToolResultBlock`s for any skipped trailing tools in the same batch.
  - **Parallel Branch Isolation**: Every `Flows.parallel` branch MUST run on an isolated derived child session ID (`<parentSessionId>-flow-<shortRunId>-<sanitizedBranchName>-<index>`) and branch-local blackboard delta — NEVER mutating the parent `SessionStore` or parent `FlowContext` concurrently.
  - **JDK 17 Compilation Baseline + Automatic JDK 21+ Virtual Threads**: All concurrency routes strictly through `HuskyExecutors` + `ReentrantLock` (zero `synchronized` across blocking I/O; zero direct JDK 18–21+ APIs).
  - **100% Backward Compatibility**: Existing `AgentRuntime`s without profiles, existing serialized `BranchSnapshot` JSON lacking `activeProfile`, custom `SessionStore` implementations, and Spring Boot Starter apps continue compiling and running unchanged with zero hot-path overhead.

---

## 1. Motivation & Problem Statement

OpenHusky already provides hierarchical Agent-as-Tool delegation (`SubagentTool`, RFC-018) and cross-service multi-agent collaboration (`protocols/openhusky-a2a`, RFC-015). However, three common production multi-agent patterns remain awkward or impossible without custom boilerplate:

1. **Zero-Re-Narration Same-Session Specialist Transfer (`Handoff`)**:
   - With `SubagentTool`, when a Triage agent delegates to a Billing specialist, the Billing agent executes in a separate child session, returns a text summary to Triage, and Triage must spend an extra LLM step re-narrating the answer back to the user — doubling TTFT, wasting output tokens, losing streaming voice continuity, and requiring Triage to proxy follow-up turns.
   - OpenAI Agents SDK (`handoffs`) and Google ADK (`transfer_to_agent`) solve this with same-session persona/control transfer. OpenHusky needs a production-hardened equivalent that respects OpenHusky's **event-sourced tree sessions**, **multi-Pod `SessionLeaseManager`**, **Archetype B `ApprovalMode.SUSPEND`**, **`EagerToolDispatcher`**, **Anthropic/OpenAI/Gemini `tool_use`/`tool_result` pairing**, **AG-UI SSE**, and **OTel GenAI semantic conventions** — with **0 DDL changes**.

2. **Lightweight Deterministic Multi-Agent Composition (`extensions/openhusky-flow`)**:
   - Many enterprise workflows require deterministic control flow around agents — e.g., *Draft → Critique → Revise* loops with a hard iteration cap, *Parallel Research Fan-out → Synthesizer Join*, or *Intent Classifier → Deterministic Router → Specialist + Java Post-Processor*.
   - Teams either over-engineer a heavyweight DAG/StateGraph VM (LangGraph4j) with a second incompatible checkpointer, or hand-roll brittle `CompletableFuture` orchestration that leaks threads, races on shared `SessionStore` writes, drops `AbortSignal` propagation, and swallows `SUSPENDED_WAITING_APPROVAL` checkpoints.
   - OpenHusky needs a tiny, composable, **zero-dependency** outer-ring extension (`extensions/openhusky-flow`) providing `Sequential`, `Parallel`, `Router`, `Loop`, pure Java `Step`, and `Agent` nodes with strict parallel session isolation, cooperative `AbortSignal` cancellation, HITL `SUSPENDED_WAITING_APPROVAL` passthrough, and a zero-OTel `FlowObserver` SPI.

3. **Lightweight Stateful Task Planning (`PlanToolkit`)**:
   - Complex multi-step tasks benefit from explicit structured plans visible to both the LLM and frontend UIs (e.g., live progress checklists over AG-UI).
   - Heavy object-oriented `PlanNotebook` frameworks duplicate persistence and fail across Pod failovers and context compaction.
   - OpenHusky ALREADY has durable `StatePatchEntry`, automatic `BranchSnapshot` preservation across `StructuredCompactor`, `ToolContext.state(namespace)` (RFC-020), and live AG-UI `STATE_DELTA` streaming. A lean `PlanToolkit` (`update_plan`) writing to `StatePatchEntry(namespace = "plan")` unlocks durable, multi-Pod, UI-streaming plans in `< 350 LOC` with **zero protocol changes**.

### Architectural Restraint (Explicitly Out of Scope)

Consistent with `docs/roadmap.md` architectural invariants, RFC-025 **explicitly refuses** to build:
- A heavyweight DAG / StateGraph virtual machine or cyclic graph compiler.
- A second workflow checkpointer / durable execution engine (all durable state remains in `SessionStore` and `PendingApprovalEntry`).
- Group-chat broadcast hubs (`MsgHub` / N-to-N chatrooms).
- YAML workflow DSLs in `openhusky-spring-boot-starter` (flows are strongly-typed, refactorable Java).

---

## 2. High-Level Architecture Overview

```text
┌───────────────────────────────────────────────────────────────────────────────────────────────┐
│ core/openhusky-session (0 DDL Changes — JSON Envelope & BranchSnapshot)                       │
│   SessionEntry.ProfileChangeEntry(id, parentId, ts, profileId, previousProfileId,             │
│                                   reason, sticky)   [entryType = "profile_change"]            │
│   BranchSnapshot (+ activeProfile) · SessionProjection (+ activeProfile)                      │
│   SessionProjector (fold + searchableText) · SessionJsonCodec (MixIn)                         │
│   JdbcSessionStore & SqliteSessionStore (entryTypeName += "profile_change"; 0 SQL migrations) │
└──────────────────────────────────────────────┬────────────────────────────────────────────────┘
                                               │
┌──────────────────────────────────────────────▼────────────────────────────────────────────────┐
│ core/openhusky-core (Zero-Framework Microkernel, Pure JDK 17+, 0 New Dependencies)            │
│                                                                                               │
│  [1. Same-Session Handoff — dev.openhusky.core.handoff]                                       │
│    AgentProfile (id, displayName, description, systemPrompt/Supplier, tools, toolProviders,   │
│                  inheritRuntimeTools, permissionPolicy, modelSpec/llmClient/effort,           │
│                  handoffTargets, sticky, read-only historyFilter)                             │
│    HandoffTool (package/internal AgentTool: "transfer_to_<id>", SEQUENTIAL, readOnly=false)   │
│    AgentRuntime.Builder: .profile(...) / .profiles(...) / .defaultProfileId(...) /            │
│                          .maxHandoffsPerRun(int)                                              │
│    AgentLoop + ModelStepExecutor + ToolBatchExecutor + EagerToolDispatcher +                  │
│    ApprovalCheckpointRecovery:                                                                │
│      ├─ Same-turn step re-resolution (zero re-narration, single lease, single SSE stream)     │
│      ├─ Barrier ordering: prefix executes -> transfer_to_<id> -> trailing tools skipped       │
│      ├─ Non-sticky auto-reset at start of next genuine user turn (persisted for Pod failover) │
│      └─ Emits AgentEvent.AgentHandoff(sessionId, runId, from, to, reason, sticky, count, ts)  │
│                                                                                               │
│  [2. Lightweight Planning — dev.openhusky.core.plan]                                          │
│    PlanToolkit -> single tool "update_plan" (SEQUENTIAL, readOnly=false)                      │
│      └─ Writes ToolResult.okWithState(summary, "plan", delta).withDetails(details)            │
│         └─► StatePatchEntry("plan") -> survives compaction & Pod failover                     │
│         └─► AgentEvent.StateDelta -> live AG-UI STATE_DELTA (0 protocol changes!)             │
│         └─► Readable by other tools via ToolContext.state("plan") + PlanSnapshot.fromState()  │
└──────────────┬───────────────────────────────────────────────┬────────────────────────────────┘
               │                                               │
┌──────────────▼──────────────────────────────┐  ┌─────────────▼────────────────────────────────┐
│ extensions/openhusky-flow (NEW Module)      │  │ Downstream Protocol & Observability Sync     │
│ Pure JDK 17+, 0 3rd-party deps, in BOM      │  │                                              │
│   FlowNode · FlowContext · FlowResult       │  │  protocols/openhusky-agui:                   │
│   FlowStatus · FailurePolicy · FlowObserver │  │    AgUiEventMapper -> openhusky:agent_handoff│
│   Flows.agent / .step / .sequential /       │  │    AgUiRunner.extractRunId -> AgentHandoff   │
│         .parallel (isolated child sessions) │  │  protocols/openhusky-otel:                   │
│         .route / .loop (maxIterations >= 1) │  │    OtelRunState -> dynamic gen_ai.agent.name │
│   FlowArchitectureGuardrailTest             │  │      + span event openhusky.agent.handoff    │
│                                             │  │    OtelMetrics -> openhusky.agent.handoffs   │
│                                             │  │  extensions/openhusky-eval:                  │
│                                             │  │    TrajectoryRecorder + SessionImporter      │
│                                             │  │  openhusky-harness:                          │
│                                             │  │    HarnessSessionViewMapper (profile_change) │
│                                             │  │  openhusky-spring-boot-starter:              │
│                                             │  │    Micrometer counter + zero breaking changes│
└─────────────────────────────────────────────┘  └──────────────────────────────────────────────┘
```

---

## 3. Codebase Verification & Exhaustive Cross-Module Impact Audit

Before designing contracts, every `instanceof SessionEntry.` and `instanceof AgentEvent.` site across all 19 existing reactor modules (`src/main/java`) was audited so **zero** exhaustive switches or fail-closed `else { throw new IllegalStateException(...); }` guards break or silently drop events.

### 3.1 Exhaustive `SessionEntry` Consumer Audit (for `ProfileChangeEntry`)

| Module | File | Action Required | Failure Mode If Missed |
| :--- | :--- | :--- | :--- |
| `core/openhusky-session` | `SessionEntry.java` | Add `SessionEntry.ProfileChangeEntry` to `permits` + record definition | Compile error |
| `core/openhusky-session` | `SessionJsonCodec.java` | Add `@JsonSubTypes.Type(value = SessionEntry.ProfileChangeEntry.class, name = "profile_change")` | Serialization/deserialization failure |
| `core/openhusky-session` | `BranchSnapshot.java` | Add `activeProfile` field (+ backward-compat 5-arg ctor), update `apply()`, `isSnapshotMutating()`, `fromProjection()` | `IllegalStateException("Unhandled SessionEntry")` at runtime |
| `core/openhusky-session` | `SessionProjection.java` | Add `activeProfile` field (+ backward-compat 6-arg ctor) | Active profile unavailable to runtime |
| `core/openhusky-session` | `SessionProjector.java` | Seed & fold `ProfileChangeEntry` in `foldNonMessageEntries()`; add branch in `searchableText()` | `IllegalStateException("Unhandled SessionEntry")` at runtime |
| `cluster/openhusky-session-jdbc` | `JdbcSessionStore.java` | Add `ProfileChangeEntry -> "profile_change"` in `entryTypeName()` (L656) | `IllegalStateException("Unhandled SessionEntry")` on JDBC append |
| `cluster/openhusky-session-sqlite` | `SqliteSessionStore.java` | Add `ProfileChangeEntry -> "profile_change"` in `entryTypeName()` (L707) | `IllegalStateException("Unhandled SessionEntry")` on SQLite append |
| `openhusky-harness` | `HarnessSessionViewMapper.java` | Add `ProfileChangeEntry` branch in `encodeEntryForUi()` (L312) | `IllegalStateException("Unhandled SessionEntry")` in UI session view |
| `extensions/openhusky-eval` | `SessionTrajectoryImporter.java` | Record `"AgentHandoff"` lifecycle event on `ProfileChangeEntry` | Silent omission of handoffs in imported trajectories |
| *Other `SessionEntry` readers* | `InMemorySessionStore`, `JsonlSessionStore`, `SessionQuerySupport`, `CompactionCutPoint`, `ContextPipeline`, `RunWindowState`, `AgUiRunner`, `AgUiSessionProjector`, `HarnessSessionEventRecorder`, `SupportBackend` | Verified safe (type-filtered, no exhaustive throw) | None |

### 3.2 Exhaustive `AgentEvent` Consumer Audit (for `AgentEvent.AgentHandoff`)

| Module | File | Action Required | Failure Mode If Missed |
| :--- | :--- | :--- | :--- |
| `core/openhusky-core` | `AgentEvent.java` | Add `AgentEvent.AgentHandoff` to `permits` + record definition | Compile error |
| `protocols/openhusky-agui` | `AgUiEventMapper.java` | Map `AgentHandoff` → `AgUiEvent.Custom("openhusky:agent_handoff", ...)` | `IllegalStateException("Unhandled AgentEvent")` breaks SSE stream |
| `protocols/openhusky-agui` | `AgUiRunner.java` | Add `AgentHandoff -> e.runId()` in `extractRunId()` (L862) | Missing `runId` correlation in `EventStreamLog` / `Last-Event-ID` replay |
| `protocols/openhusky-otel` | `OtelRunState.java` & `OtelMetrics.java` | Update per-run `activeAgentName` (`gen_ai.agent.name` on subsequent chat/tool spans), add `openhusky.agent.handoff` span event, increment `openhusky.agent.handoffs` counter | Missing handoff telemetry & stale `gen_ai.agent.name` |
| `extensions/openhusky-eval` | `TrajectoryRecorder.java` | Record `"AgentHandoff"` lifecycle event in `ActiveTrajectory` | Handoffs omitted from recorded eval cassettes |
| `integrations/openhusky-spring-boot-starter` | `OpenHuskyMicrometerAutoConfiguration.java` | Increment low-cardinality `openhusky.agent.handoffs` Micrometer counter | OTel/Micrometer parity gap |
| *Other `AgentEvent` listeners* | `AsyncMemoryIngestionListener`, `ModelStepExecutor`, `ParallelGuardrailGate`, `ScheduleDispatcher`, `BackgroundSubagentManager`, `SubagentTool`, `HarnessSessionEventRecorder`, `A2aMessageMapper` | Verified safe (type-filtered) | None |

---

## 4. Deliverable 1 — Same-Session `Handoff` (`AgentProfile` + `ProfileChangeEntry`)

### 4.1 Session Layer Contracts (`core/openhusky-session`, 0 DDL)

#### 1. `SessionEntry.ProfileChangeEntry`

Symmetrical to `SessionEntry.ModelChangeEntry`:

```java
package dev.openhusky.session;

public sealed interface SessionEntry permits
        SessionEntry.MessageEntry,
        SessionEntry.CompactionEntry,
        SessionEntry.StatePatchEntry,
        SessionEntry.ModelChangeEntry,
        SessionEntry.ProfileChangeEntry,
        SessionEntry.SessionInfoEntry,
        SessionEntry.CustomEntry,
        SessionEntry.ApprovalGrantEntry,
        SessionEntry.PendingApprovalEntry {

    /**
     * Records an active {@code AgentProfile} transition on the session branch so restarts,
     * branch rewinds, and multi-Pod HITL resumes restore the exact active persona.
     *
     * <p>{@code profileId} is non-blank for transfers to a named profile, or {@code null}
     * strictly when explicitly resetting back to the runtime's unnamed root configuration
     * (e.g., when a non-sticky profile expires on the next user turn and no
     * {@code defaultProfileId} is configured).</p>
     */
    record ProfileChangeEntry(
            String id,
            String parentId,
            Instant timestamp,
            String profileId,
            String previousProfileId,
            String reason,
            boolean sticky
    ) implements SessionEntry {
        public ProfileChangeEntry {
            id = Objects.requireNonNull(id, "id");
            timestamp = timestamp == null ? Instant.now() : timestamp;
            profileId = (profileId == null || profileId.isBlank()) ? null : profileId.trim();
            previousProfileId = (previousProfileId == null || previousProfileId.isBlank())
                    ? null : previousProfileId.trim();
            reason = (reason == null || reason.isBlank()) ? null : reason;
        }
    }
}
```

#### 2. `SessionJsonCodec`, `BranchSnapshot`, `SessionProjection`, and `SessionProjector`

- **`SessionJsonCodec.SessionEntryMixIn`**:
  - Adds `@JsonSubTypes.Type(value = SessionEntry.ProfileChangeEntry.class, name = "profile_change")`.
  - Because `SessionJsonCodec`'s `ObjectMapper` disables `FAIL_ON_UNKNOWN_PROPERTIES` and Jackson binds missing record fields to `null`, **all pre-RFC-025 `BranchSnapshot` JSON rows in SQLite/PostgreSQL/MySQL/JSONL deserialize cleanly with `activeProfile = null`**.
- **`BranchSnapshot`**:
  ```java
  public record BranchSnapshot(
          Map<String, Map<String, Object>> state,
          String title,
          SessionEntry.ModelChangeEntry activeModel,
          Map<String, Set<String>> approvedToolsByPolicy,
          SessionEntry.PendingApprovalEntry pendingApproval,
          SessionEntry.ProfileChangeEntry activeProfile
  ) {
      /** Backward-compatible 5-arg constructor delegating null activeProfile. */
      public BranchSnapshot(
              Map<String, Map<String, Object>> state,
              String title,
              SessionEntry.ModelChangeEntry activeModel,
              Map<String, Set<String>> approvedToolsByPolicy,
              SessionEntry.PendingApprovalEntry pendingApproval
      ) {
          this(state, title, activeModel, approvedToolsByPolicy, pendingApproval, null);
      }

      /** Convenience accessor returning the active profile ID, or null if none/root. */
      public String activeProfileId() {
          return activeProfile != null ? activeProfile.profileId() : null;
      }
  }
  ```
  - `BranchSnapshot.EMPTY` initializes `activeProfile = null`.
  - `BranchSnapshot.apply(SessionEntry)` handles `ProfileChangeEntry pc -> new BranchSnapshot(state, title, activeModel, approvedToolsByPolicy, pendingApproval, pc)`.
  - `BranchSnapshot.isSnapshotMutating(SessionEntry)` returns `true` for `SessionEntry.ProfileChangeEntry`.
  - `BranchSnapshot.fromProjection(SessionProjection)` copies `projection.activeProfile()`.
  - Because `CompactionEntry.baseSnapshot()` embeds `BranchSnapshot`, the active `AgentProfile` automatically survives context compaction and O(window) active-window loading!
- **`SessionProjection`**:
  - Adds `SessionEntry.ProfileChangeEntry activeProfile` as 7th component, with a backward-compatible 6-arg constructor delegating `null`, plus `public String activeProfileId()`.
- **`SessionProjector`**:
  - `foldNonMessageEntries`: seeds `activeProfile = seed.activeProfile()`, updates `activeProfile = pc` on `SessionEntry.ProfileChangeEntry pc`, passes `activeProfile` into `BranchSnapshot` and `SessionProjection`.
  - `searchableText`: appends `profileId`, `previousProfileId`, and `reason` (non-blank tokens).
- **`JdbcSessionStore` & `SqliteSessionStore`**:
  - Add `else if (entry instanceof SessionEntry.ProfileChangeEntry) { return "profile_change"; }` in `entryTypeName(SessionEntry)`.
  - **0 DDL changes** — existing `openhusky_session_entries.entry_type` (`VARCHAR`) and `openhusky_sessions.head_snapshot_json` (`TEXT`/`JSONB`) store it natively.

---

### 4.2 `AgentProfile` Contract (`core/openhusky-core`, `dev.openhusky.core.handoff`)

```java
package dev.openhusky.core.handoff;

public final class AgentProfile {

    /** Tool name prefix for auto-generated handoff tools: "transfer_to_<profileId>". */
    public static final String TRANSFER_TOOL_PREFIX = "transfer_to_";

    /** Allowed profile ID syntax: 1..48 chars of [a-zA-Z0-9_-] so "transfer_to_<id>" <= 60 chars. */
    public static final Pattern VALID_ID_PATTERN = Pattern.compile("^[a-zA-Z0-9_-]{1,48}$");

    public static Builder builder(String id) { ... }

    public String id();
    public String displayName();                                                // defaults to id
    public String description();                                                // required, non-blank
    public String systemPrompt();                                               // nullable (inherits runtime if null)
    public Function<AgentRuntime.SessionContext, String> systemPromptSupplier();// nullable
    public Map<String, AgentTool> tools();                                      // insertion-ordered immutable Map
    public boolean inheritRuntimeTools();                                       // default false (least privilege!)
    public List<ToolProvider> toolProviders();                                  // immutable List
    public PermissionPolicy permissionPolicy();                                 // nullable (inherits session/runtime)
    public ModelSpec modelSpec();                                               // nullable (inherits session/runtime)
    public LlmClient llmClient();                                               // nullable
    public ReasoningEffort reasoningEffort();                                   // nullable
    public List<String> handoffTargets();                                       // deterministic ordered, unique, immutable
    public boolean sticky();                                                    // default true
    public Function<List<Message>, List<Message>> historyFilter();              // nullable; read-only projection transform

    /** Convenience returning "transfer_to_" + id. */
    public String transferToolName() {
        return TRANSFER_TOOL_PREFIX + id;
    }

    public Builder toBuilder();
}
```

#### `AgentProfile.Builder` Methods
- `AgentProfile.builder(String id)` — validates `id != null && VALID_ID_PATTERN.matcher(id).matches()`.
- `.displayName(String)`
- `.description(String)` — required non-blank; becomes the LLM-facing description of `transfer_to_<id>`.
- `.systemPrompt(String)` / `.systemPromptSupplier(Function<AgentRuntime.SessionContext, String>)`
- `.tool(AgentTool)` / `.tools(Collection<AgentTool>)` / `.toolsFrom(Object annotatedInstance)` (uses `AnnotatedToolScanner.scan(instance)`)
- `.inheritRuntimeTools(boolean)` (default `false`: specialists get a tight, least-privilege tool surface unless they opt in to inherit `AgentRuntime.tools()` & `AgentRuntime.toolProviders()`!)
- `.toolProvider(ToolProvider)` / `.toolProviders(Collection<ToolProvider>)`
- `.permissionPolicy(PermissionPolicy)`
- `.model(ModelSpec)` / `.model(ModelSpec, LlmClient)` / `.model(ModelSpec, LlmClient, ReasoningEffort)` / `.reasoningEffort(ReasoningEffort)`
- `.handoffTarget(String targetProfileId)` / `.handoffTargets(String... targetProfileIds)` / `.handoffTargets(Collection<String>)`
- `.sticky(boolean)` (default `true`)
- `.historyFilter(Function<List<Message>, List<Message>>)` (default `null`)

#### `AgentRuntime.Builder` & `AgentSession` Additions

On `AgentRuntime.Builder`:
- `.profile(AgentProfile profile)` — registers profile by `profile.id()` (duplicate ID throws `IllegalArgumentException`).
- `.profiles(Collection<AgentProfile> profiles)`
- `.defaultProfileId(String profileId)` — optional; defaults to `null` (runtime root configuration).
- `.maxHandoffsPerRun(int maxHandoffsPerRun)` — default `5`; rejects `<= 0` (`IllegalArgumentException`).

**Fail-Fast Validations in `AgentRuntime.Builder.build()`**:
1. If `defaultProfileId != null` and `!profiles.containsKey(defaultProfileId)` → throw `IllegalStateException`.
2. For every registered profile `P`:
   - Every `targetId` in `P.handoffTargets()`:
     - MUST NOT equal `P.id()` (self-handoff forbidden → `IllegalArgumentException`).
     - MUST exist in `profiles` (`IllegalStateException` naming the missing target ID).
   - No static tool on `AgentRuntime` or `P` may collide with any generated `transfer_to_<targetId>` name (`IllegalStateException`).
   - If `P.modelSpec() != null && P.llmClient() == null`:
     - If runtime has a configured `modelSpec` with a different `provider()` or `protocol()` AND `runtime.modelBindingResolver() == null` → fail fast with `IllegalStateException` advising `.model(spec, client)` or `.modelBindingResolver(...)`!
3. `AgentRuntime.toBuilder()` preserves `profiles`, `defaultProfileId`, and `maxHandoffsPerRun`.
4. Read-only accessors on `AgentRuntime`: `Map<String, AgentProfile> profiles()`, `Optional<AgentProfile> profile(String id)`, `String defaultProfileId()`, `int maxHandoffsPerRun()`.

On `AgentSession`:
- `public Optional<String> activeProfileId()`: returns the currently active profile ID from `SessionHead` / `defaultProfileId` (read-only, zero phantom writes).
- `public void setActiveProfile(String profileId)`: programmatically switches active profile (validates `profileId == null` allowed only if `defaultProfileId == null` or exists in `runtime.profiles()`, persists `ProfileChangeEntry(..., reason="manual", sticky=...)`, increments `externalMutationVersion`, emits `AgentEvent.AgentHandoff`).

---

### 4.3 Precedence Rules When an `AgentProfile` Is Active

When `runtime.profiles().isEmpty()`, all runtime code takes the **zero-allocation fast path** with 100% identical behavior to pre-RFC-025. When an `AgentProfile activeProfile` is active on step `k`:

| Dimension | Resolution Precedence & Invariants |
| :--- | :--- |
| **System Prompt** | `activeProfile.systemPromptSupplier()` → `activeProfile.systemPrompt()` → `RunOptions.systemPromptSupplier()` → `RunOptions.systemPrompt()` → `runtime.systemPromptSupplier()` → `runtime.systemPrompt()`. Rationale: when a run transfers mid-turn to `billing`, `billing`'s specialist prompt MUST activate immediately. |
| **Static Tools** | If `activeProfile.inheritRuntimeTools() == true`: `runtime.tools()` + `activeProfile.tools()` (profile tool overrides runtime tool of same name? No — fail-fast duplicate check at `build()` time prevents ambiguity!). If `false` (default): strictly `activeProfile.tools()`. In both cases, auto-generated `transfer_to_<target>` tools for `activeProfile.handoffTargets()` are appended in deterministic `handoffTargets` order (Prompt Cache friendly!). |
| **Dynamic `ToolProvider`s & `RunOptions` Tools** | `activeProfile.toolProviders()` (+ `runtime.toolProviders()` iff `inheritRuntimeTools == true`) + `RunOptions.toolProviders()` + `RunOptions.extraTools()`, filtered by `RunOptions.toolFilter()` (shrink-only). Dynamic tools may NEVER shadow profile static tools or `transfer_to_*` tools (Fail-Closed). |
| **`PermissionPolicy`** | Base = `activeProfile.permissionPolicy() != null ? activeProfile.permissionPolicy() : sessionPolicy`. If `RunOptions.permissionPolicy() != null`: compose **`PermissionPolicy.strictest(base, runOptions.permissionPolicy())`** where `DENY > REQUIRE_APPROVAL > ALLOW` (Fail-Closed: neither a profile switch nor a per-run override can ever escalate beyond the stricter policy!). |
| **`PermissionPolicy` for `transfer_to_<id>`** | Because `transfer_to_<id>` is explicitly whitelisted by the host via `activeProfile.handoffTargets()`, evaluation uses `PermissionPolicy.evaluateExplicitRule(toolName)`: if an explicit `deny` / `requireApproval` / `allow` pattern matches (e.g., `requireApproval("transfer_to_refund")` or `deny("transfer_to_vip")`), that explicit rule governs; otherwise (no explicit rule), it defaults to `ALLOW` — even under `PermissionPolicy.readOnly()` or `requireApprovalForWrites()`! This gives zero-friction UX out of the box while preserving 100% enterprise HITL & multi-tenant deny controls. |
| **`ModelSpec` / `LlmClient` / `ReasoningEffort`** | (1) If `RunOptions` supplies BYOK `llmClient` + `model`: BYOK `llmClient` is NEVER bypassed; if `activeProfile.modelSpec()` shares the same `provider` & `protocol` as `RunOptions.model()`, `activeProfile.modelSpec()` may select a specialist model tier on the tenant's BYOK `LlmClient`, otherwise `RunOptions` wins. (2) Without `RunOptions` model/client override: if `activeProfile.modelSpec() != null`: use `activeProfile.llmClient()` if present, else reuse session `LlmClient` if same provider/protocol, else resolve via `runtime.modelBindingResolver()`, else throw `IllegalStateException`. ReasoningEffort: `RunOptions` → `activeProfile` → `AgentSession` → `AgentRuntime`. |
| **`historyFilter`** | Applied strictly inside `ModelStepExecutor` **after** `ContextStrategy.prepare(...)` + `ToolPairSanitizer.sanitize(...)`, followed by a **second** `ToolPairSanitizer.sanitize(...)` pass before `assembleChatRequest(...)`. Pure read-only view transform — **NEVER mutates `SessionStore` or `RunWindowState`**. If `historyFilter` returns `null`, fail fast with `IllegalStateException`. (Also applied consistently on the `ContextOverflowException` emergency-compaction retry path!) |

> **Addition to `PermissionPolicy`**:
> Add two small methods on the flat `final class PermissionPolicy` (zero new interfaces):
> 1. `public Optional<Decision> evaluateExplicitRule(String toolName)` — checks `denyPatterns`, `approvalPatterns`, `allowPatterns` in strict precedence order, returning `Optional.empty()` if none matched.
> 2. `public static PermissionPolicy strictest(PermissionPolicy first, PermissionPolicy second)` — returns an immutable `PermissionPolicy` whose `evaluate(...)` returns the stricter decision (`DENY > REQUIRE_APPROVAL > ALLOW`), `evaluateExplicitRule(...)` merges explicit rules with `DENY > REQUIRE_APPROVAL > ALLOW`, and `fingerprint()` is a deterministic SHA-256 over both fingerprints (so `ApprovalGrantEntry` and `PendingApprovalEntry` remain 100% consistent across Pods!).

---

### 4.4 Generated `HandoffTool` (`transfer_to_<profileId>`) & Air-Tight Execution Semantics

#### 1. Tool Specification & Invariants

Public final `HandoffTool implements AgentTool` in `dev.openhusky.core.handoff` (accessible to `dev.openhusky.core.runtime` for fast `instanceof HandoffTool` barrier detection; constructed internally via factory by `AgentRuntime` / `ResolvedToolCatalog`):
- **Name**: `"transfer_to_" + targetProfile.id()`
- **Description**: `"Transfer the conversation to " + targetProfile.displayName() + ": " + targetProfile.description()`
- **Input JSON Schema**:
  ```json
  {
    "type": "object",
    "properties": {
      "reason": {
        "type": "string",
        "description": "Optional brief internal note explaining why you are transferring and any key context for the target specialist."
      }
    }
  }
  ```
- `executionMode()` → **`ToolExecutionMode.SEQUENTIAL`** (invariant)
- `readOnly()` → **`false`** (invariant)
- `endsTurnOnSuccess()` → **`false`** (invariant — guarantees immediate same-turn continuation by the target specialist!)

#### 2. `EagerToolDispatcher` Guard (Zero Speculative Side Effects)

In `EagerToolDispatcher.onToolCallEnd(ContentBlock.ToolCallBlock call)`:
- Because `HandoffTool.executionMode() == SEQUENTIAL`, a `HandoffTool` itself is **never** dispatched eagerly.
- **Critical barrier invariant**: If the model streams `[lookup_order (PARALLEL_SAFE), transfer_to_billing (SEQUENTIAL), check_shipping (PARALLEL_SAFE)]`:
  - `lookup_order` arrives before `transfer_to_billing` and may run eagerly under the current profile (valid!).
  - When `ToolCallEnd` arrives for any `HandoffTool`, `EagerToolDispatcher` sets `seenHandoffCall = true` under `lock` and **refuses to eagerly dispatch any subsequent tool calls** (`check_shipping`) in that step!

#### 3. `ToolBatchExecutor` Barrier Ordering & Same-Batch Skip Invariant

Currently, `ToolBatchExecutor.partitionRemainingCalls` hoists all `PARALLEL_SAFE` calls ahead of all `SEQUENTIAL` calls. If the assistant emits `[tool_x, transfer_to_billing, tool_y]`, hoisting `tool_y` before `transfer_to_billing` would violate handoff semantics!

**Fix in `ToolBatchExecutor`** (zero overhead when no handoff tool is present):
1. Scan `calls` for the first index `firstHandoffIdx` where `toolCatalog.get(call.name()) instanceof HandoffTool`.
2. **Fast path (`firstHandoffIdx < 0`)**: 100% unchanged existing parallel/sequential partition & eager reconciliation.
3. **Handoff barrier path (`firstHandoffIdx >= 0`)**:
   - **Prefix (`calls[0 .. firstHandoffIdx - 1]`)**: runs normally under the current profile (may claim matched eager tasks and run `PARALLEL_SAFE` prefix calls in parallel, then sequential prefix calls).
   - **Suffix (`calls[firstHandoffIdx .. n - 1]`)**: MUST NOT claim eager tasks (any stale eager task for suffix calls is cancelled!) and executes strictly **in original declaration order** inside `executeSequentialCalls`.
   - When a `HandoffTool` call at index `i` executes:
     - First goes through standard `ToolInvocationRunner` checks: `PermissionPolicy` (using `evaluateExplicitRule` fallback-to-ALLOW), `ToolApprovalGate` (supports `ApprovalMode.BLOCKING` and `ApprovalMode.SUSPEND`!), `ToolInterceptor` chain, and `maxHandoffsPerRun` check.
     - **If denied by policy, rejected in HITL approval, or `handoffCount >= maxHandoffsPerRun`**:
       - Returns `ToolResult.error(...)` (e.g., `"Handoff limit reached (5 handoffs in this run). Continue answering directly without transferring."`).
       - NO `ProfileChangeEntry` is appended, NO `AgentHandoff` event is emitted, active profile is unchanged, and execution continues cleanly to `calls[i + 1]`.
     - **If approved & executed successfully**:
       - `HandoffTool` returns a successful `ToolResult.ok("Transferred to '" + target.id() + "' (" + target.displayName() + ").")` with structured `details = {fromProfile, toProfile, reason, sticky, handoffCount}`.
       - `ToolBatchExecutor` (inside the sequential loop, immediately after `HandoffTool` succeeds):
         1. Increments `handoffCount` (1-based).
         2. Appends `SessionEntry.ProfileChangeEntry` via `windowState.appendFenced(fencingToken, ...)` with `(target.id(), fromProfileId, reason, target.sticky())`.
         3. Emits `AgentEvent.AgentHandoff(sessionId, runId, fromProfileId, target.id(), reason, target.sticky(), handoffCount, Instant.now())`.
         4. Records `handoffTargetProfileId = target.id()` in `ToolBatchOutcome`.
         5. **Skips every remaining tool call `calls[i + 1 .. n - 1]`** via `ledger.recordHandoffSkipped(remainingCall, target.id())`, producing synthetic `ToolResultBlock`s with `isError = false` and text:
            `"Skipped because conversation was handed off to '" + target.id() + "'."`
            (preserving 100% Anthropic/OpenAI/Gemini `tool_use` / `tool_result` ID pairing!).
         6. Breaks out of the sequential loop immediately and returns `ToolBatchOutcome`.
4. `AgentLoop.commitToolBatchOutcome` commits the single paired `Message.ToolMessage` (containing results for `tool_x`, `transfer_to_billing`, and skipped `tool_y`), updates `state.activeProfileId = batchOutcome.handoffTargetProfileId()` and `state.handoffCount`, and immediately continues to **Step `k + 1` of the same Turn**!
5. On Step `k + 1`, `ModelStepExecutor` re-resolves `activeProfile` (`billing`) — immediately using `billing`'s `systemPrompt`, `tools`, `PermissionPolicy`, `ModelSpec`/`LlmClient`, and `historyFilter` — and streams `billing`'s answer directly to the user on the **same AG-UI SSE connection** and **same `SessionLease`** with **zero re-narration latency**!

#### 4. Non-Sticky Profile Auto-Reset & Multi-Pod `ApprovalMode.SUSPEND` Safety

Let's trace both edge cases end-to-end:

1. **Sticky vs Non-Sticky Across Turns**:
   - At the start of every **genuine user turn** in `AgentLoop.drainFollowUpTurns` (`USER_PROMPT` or `FOLLOW_UP`, NOT `CONTEXT_INJECT`, NOT `STEERING`, NOT `RESUME_APPROVAL`):
     - Read `SessionEntry.ProfileChangeEntry latest = windowState.projection().activeProfile()`.
     - If `latest != null && !latest.sticky()`:
       - The prior turn ended in a non-sticky specialist profile.
       - Compute `String resetTarget = runtime.defaultProfileId()` (may be `null` if unnamed root).
       - If `!Objects.equals(latest.profileId(), resetTarget)`:
         - Determine `boolean resetSticky = resetTarget == null || runtime.profile(resetTarget).map(AgentProfile::sticky).orElse(true)`.
         - Append `SessionEntry.ProfileChangeEntry(..., profileId = resetTarget, previousProfileId = latest.profileId(), reason = "non_sticky_turn_reset", sticky = resetSticky)` via `windowState.appendFenced(...)` BEFORE Step 1!
         - Emit `AgentEvent.AgentHandoff(sessionId, runId, latest.profileId(), resetTarget, "non_sticky_turn_reset", resetSticky, 0, Instant.now())` (does **not** count against `maxHandoffsPerRun`!).
     - Why persist the reset entry instead of resetting only in memory? Because if Step 1 of Turn 2 hits `ApprovalMode.SUSPEND` and resumes on Pod B, Pod B reads `BranchSnapshot.activeProfile()` from `SessionStore` and unambiguously restores the reset profile!

2. **Multi-Pod `ApprovalMode.SUSPEND` Compatibility (Both Post-Handoff Tools AND Suspended Handoff Tool Itself)**:
   - **Case A — Tool suspended *after* a handoff**:
     - Pod A hands off `triage -> billing` (`ProfileChangeEntry("billing")` persisted in `SessionStore`), then `billing` calls `issue_refund` which suspends (`PendingApprovalEntry` persisted, including `metadata["handoffCount"] = state.handoffCount`).
     - Pod B calls `session.resumeApproval(approvalId, APPROVE_ONCE)`:
       - `AgentLoop.resumeApproval` loads `BranchSnapshot` → `activeProfile = "billing"`!
       - `ApprovalCheckpointRecovery` resolves `ResolvedToolCatalog` and `PermissionPolicy` under `billing`, finds `issue_refund`, executes it, and finishes the turn under `billing`!
   - **Case B — `transfer_to_billing` itself requires human approval and suspends**:
     - Pod A calls `transfer_to_billing` (which has explicit `requireApproval("transfer_to_billing")`) → suspends with `PendingApprovalEntry(pendingToolName="transfer_to_billing", remainingToolCalls=[tool_y], metadata={"handoffCount": 0})`.
     - Pod B calls `session.resumeApproval(approvalId, APPROVE_ONCE)`:
       - `BranchSnapshot.activeProfile` is still `"triage"` (since `ProfileChangeEntry` is ONLY appended upon execution!).
       - `ApprovalCheckpointRecovery` resolves `ResolvedToolCatalog` under `"triage"`, which includes `transfer_to_billing`!
       - `ApprovalCheckpointRecovery` executes `transfer_to_billing`; seeing it is a `HandoffTool` that succeeded, it appends `ProfileChangeEntry("billing")`, emits `AgentEvent.AgentHandoff`, marks `resumed.handoffTargetProfileId = "billing"`, and **skips `pending.remainingToolCalls()`** with the same synthetic handoff-skipped `ToolResultBlock`s instead of executing `tool_y`!
       - `AgentLoop` commits the paired `ToolMessage` and enters Step `k + 1` under `"billing"`!
   - **Case C — Profile removed in a rolling deployment before resume**:
     - If `BranchSnapshot.activeProfile().profileId()` references a profile ID no longer registered on Pod B (e.g., blue/green deployment deleted an old profile), log a warning and fall back cleanly to `runtime.defaultProfileId()` (or root config) instead of crashing `openSession()`.

---

### 4.5 `AgentEvent.AgentHandoff`, AG-UI, OTel, Eval & Harness Sync

#### 1. `AgentEvent.AgentHandoff` (`core/openhusky-core`)

```java
/**
 * Emitted when active control transfers between {@link dev.openhusky.core.handoff.AgentProfile}s
 * within the same session (or resets to the default/root profile on a new turn after a non-sticky profile).
 */
record AgentHandoff(
        String sessionId,
        String runId,
        String fromProfileId,
        String toProfileId,
        String reason,
        boolean sticky,
        int handoffCount,
        Instant timestamp
) implements AgentEvent {
    public AgentHandoff {
        handoffCount = Math.max(0, handoffCount);
        timestamp = timestamp != null ? timestamp : Instant.now();
    }
}
```
- `fromProfileId` / `toProfileId`: nullable only when representing the unnamed runtime root configuration.
- `handoffCount`: 1-based count of LLM-initiated handoffs in the current run (`0` for manual `session.setActiveProfile` or automatic `non_sticky_turn_reset`).

#### 2. AG-UI Mapping (`protocols/openhusky-agui`)

- **`AgUiEventMapper`**:
  - Maps `AgentEvent.AgentHandoff ah` → `AgUiEvent.Custom("openhusky:agent_handoff", value, ts, Map.of())`:
    ```json
    {
      "type": "CUSTOM",
      "name": "openhusky:agent_handoff",
      "value": {
        "fromProfile": "triage",
        "toProfile": "billing",
        "reason": "Customer requested invoice refund for order #1042",
        "sticky": true,
        "handoffCount": 1
      },
      "timestamp": 1765300000000
    }
    ```
    (Omits `fromProfile` / `toProfile` / `reason` keys only if `null`, or serializes `null` consistently with `openhusky:model_changed` — matching `AgUiEventMapper` convention, `LinkedHashMap` with non-null entries for optional `reason` and explicit `fromProfile`/`toProfile` values).
  - Does **NOT** emit `RUN_FINISHED` or close the SSE stream.
- **`AgUiRunner.extractRunId`**:
  - Adds `if (event instanceof AgentEvent.AgentHandoff e) { return e.runId(); }`.

#### 3. OpenTelemetry Tracing & Low-Cardinality Metrics (`protocols/openhusky-otel`)

- **`OtelRunState`**:
  - `ActiveRun` adds `AtomicReference<String> activeAgentName` (initialized from `config.agentName()`).
  - On `AgentEvent.AgentHandoff ah`:
    1. Updates `activeRun.activeAgentName.set(ah.toProfileId() != null ? ah.toProfileId() : config.agentName())`.
    2. Records lifecycle span event `"openhusky.agent.handoff"` on the `invoke_agent` run span with attributes:
       - `from_profile` (string, `""` if null)
       - `to_profile` (string, `""` if null)
       - `sticky` (boolean)
       - `handoff_count` (long)
       - `reason` (string, truncated to `config.maxCapturedChars()` — **ONLY recorded when `config.captureContent()` is `true`**, matching `steering_text` privacy hygiene!).
    3. Calls `metrics.recordAgentHandoff(ah.fromProfileId(), ah.toProfileId())`.
  - In `stepInterceptor()` and `toolInterceptor()`:
    - Resolves `String currentAgentName = activeAgentNameForRun(runId)` (falling back to `config.agentName()`).
    - If non-null and non-blank, sets `GEN_AI_AGENT_NAME` (`gen_ai.agent.name`) on the `chat` span and `execute_tool` span!
- **`OtelMetrics`** (strict low-cardinality discipline):
  - Adds `LongCounter agentHandoffs`:
    - Metric name: `openhusky.agent.handoffs`
    - Unit: `{handoff}`
    - Description: `"Count of same-session agent profile handoffs"`
    - Attributes:
      - `openhusky.handoff.from_profile` (bounded to `MAX_BOUNDED_LABEL_CHARS = 64`, `"root"` if null/blank)
      - `openhusky.handoff.to_profile` (bounded to `MAX_BOUNDED_LABEL_CHARS = 64`, `"root"` if null/blank)
      - `gen_ai.agent.name` (only if configured on `OpenHuskyOtelConfig`)
    - **NEVER** puts `reason`, `sessionId`, or `runId` on metric attributes!

#### 4. Eval & Harness Sync (`extensions/openhusky-eval`, `openhusky-harness`)

- **`TrajectoryRecorder`**: records `"AgentHandoff"` lifecycle event (`fromProfileId`, `toProfileId`, `reason`, `sticky`, `handoffCount`) in `ActiveTrajectory`.
- **`SessionTrajectoryImporter`**: maps `SessionEntry.ProfileChangeEntry` to `"AgentHandoff"` lifecycle event.
- **`HarnessSessionViewMapper`**: encodes `SessionEntry.ProfileChangeEntry` with `entryType = "profile_change"`, `profileId`, `previousProfileId`, `reason`, `sticky`.

---

## 5. Deliverable 2 — Lightweight Deterministic Orchestration (`extensions/openhusky-flow`)

### 5.1 Module Coordinates, Dependencies & ArchUnit Guardrail

- **Directory**: `extensions/openhusky-flow`
- **Maven Coordinates**: `dev.openhusky:openhusky-flow:${project.version}`
- **Compile Dependencies**: ONLY `dev.openhusky:openhusky-core` (0 third-party dependencies!).
- **Test Dependencies**: `junit-jupiter`, `logback-classic`, `archunit-junit5` (same as `extensions/openhusky-eval`).
- **Build Registration**:
  - Root `pom.xml`: add `<module>extensions/openhusky-flow</module>` right next to `<module>extensions/openhusky-eval</module>` (reactor total: 20 modules).
  - `openhusky-bom/pom.xml`: add `dev.openhusky:openhusky-flow` under `<dependencyManagement>` (17 published artifacts including BOM).
- **`FlowArchitectureGuardrailTest`**:
  - Enforces that `dev.openhusky.flow..` main classes MUST NEVER depend on:
    `io.opentelemetry..`, `org.springframework..`, `reactor..`, `io.netty..`, `jakarta.servlet..`, `javax.servlet..`, `jakarta.persistence..`, `javax.persistence..`, `org.hibernate..`, `java.sql..`, `javax.sql..`, `org.sqlite..`, `org.bsc.langgraph4j..`, `com.alibaba.ttl..`, `org.junit..`, `dev.openhusky.otel..`, `dev.openhusky.mcp..`, `dev.openhusky.agui..`, `dev.openhusky.a2a..`, `dev.openhusky.skills..`, `dev.openhusky.sandbox..`, `dev.openhusky.cluster..`, `dev.openhusky.session.jdbc..`, `dev.openhusky.session.sqlite..`, `dev.openhusky.eval..`, `dev.openhusky.spring..`, `dev.openhusky.harness..`.
- Also add `"dev.openhusky.flow.."` to `EvalArchitectureGuardrailTest` and `SpringStarterArchitectureGuardrailTest` so sibling isolation remains symmetric.

### 5.2 Core Package & Type Contracts (`dev.openhusky.flow`)

#### 1. `FlowStatus`, `FailurePolicy`, `SessionIsolation`

```java
package dev.openhusky.flow;

public enum FlowStatus {
    COMPLETED,
    SUSPENDED_WAITING_APPROVAL,
    ABORTED,
    FAILED
}

public enum FailurePolicy {
    /** Cancel sibling parallel branches immediately via linked AbortSignal on first non-COMPLETED branch. */
    FAIL_FAST,
    /** Allow all parallel branches to finish (unless parent AbortSignal fires) and collect every BranchResult. */
    COLLECT_ALL
}

public enum SessionIsolation {
    /** Reuse the current FlowContext sessionId (default for sequential top-level nodes). */
    SHARED,
    /** Always spawn a derived child session ID isolated from the parent session. */
    ISOLATED
}
```

#### 2. `FlowNode` & `FlowResult`

```java
package dev.openhusky.flow;

@FunctionalInterface
public interface FlowNode {

    /** Stable human-readable node name used for observers, branch keys, and derived child session IDs. */
    default String name() {
        return getClass().getSimpleName();
    }

    FlowResult execute(FlowContext context);
}

public record FlowResult(
        String nodeName,
        FlowStatus status,
        String output,
        Map<String, Object> outputs,
        TokenUsage totalUsage,
        long durationMs,
        Map<String, FlowResult> branchResults,
        PendingApprovalInfo pendingApproval,
        String suspendedSessionId,
        String suspendedNodeName,
        RunResult agentRunResult,
        Throwable error
) {
    // Canonical constructor normalizes nulls:
    // output = output != null ? output : ""
    // outputs = unmodifiable LinkedHashMap copy
    // totalUsage = totalUsage != null ? totalUsage : TokenUsage.ZERO
    // durationMs = Math.max(0L, durationMs)
    // branchResults = unmodifiable LinkedHashMap copy

    public boolean isCompleted() { return status == FlowStatus.COMPLETED; }
    public boolean isSuspended() { return status == FlowStatus.SUSPENDED_WAITING_APPROVAL; }
    public boolean isAborted()   { return status == FlowStatus.ABORTED; }
    public boolean isFailed()    { return status == FlowStatus.FAILED; }
    public Optional<PendingApprovalInfo> pendingApprovalOptional() {
        return Optional.ofNullable(pendingApproval);
    }
    public Optional<RunResult> agentRunResultOptional() {
        return Optional.ofNullable(agentRunResult);
    }
    public Optional<Throwable> errorOptional() {
        return Optional.ofNullable(error);
    }
}
```

> **Why `suspendedSessionId` + `suspendedNodeName` on `FlowResult`?**
> When a `Flows.parallel` branch or an `ISOLATED` `AgentFlowNode` hits `ApprovalMode.SUSPEND`, the `PendingApprovalEntry` lives on that **derived child session ID**, NOT the parent `sessionId`. Surfacing `suspendedSessionId` directly on `FlowResult` enables the caller to resume HITL cleanly via `runtime.openSession(result.suspendedSessionId(), principal).resumeApproval(approval.approvalId(), decision)`!

#### 3. `FlowContext` (Blackboard & Safe Branch Derivation)

```java
package dev.openhusky.flow;

public final class FlowContext {

    public static Builder builder(String sessionId) { ... }
    public static FlowContext of(String sessionId, String input) { ... }

    public String flowRunId();                      // auto-generated UUID (short 8-hex used in child session IDs)
    public String sessionId();                      // validated via SessionHeader.requireSafeSessionId
    public Principal principal();                   // defaults to Principal.anonymous()
    public AbortSignal abortSignal();               // defaults to AbortSignal.none()
    public RunOptions defaultRunOptions();          // defaults to RunOptions.empty()
    public Consumer<AgentEvent> eventListener();    // nullable
    public FlowObserver observer();                 // defaults to FlowObserver.NOOP
    public ExecutorService executor();              // nullable (ParallelNode creates & closes virtual executor if null)
    public String input();                          // initial flow input
    public String lastOutput();                     // output of last completed node (initially input)
    public int loopIteration();                     // 0 outside loops, 1-based inside Flows.loop

    // Thread-safe (ReentrantLock) blackboard accessors
    public Object get(String key);
    public String getString(String key);
    public <T> Optional<T> get(String key, Class<T> type);
    public Map<String, Object> variables();         // immutable snapshot
    public void put(String key, Object value);      // writes into current scope (branch-local if inside parallel!)
}
```

**Critical Concurrency & Isolation Invariant for `FlowContext`**:
- `FlowContext` uses a `ReentrantLock` (never `synchronized`) around its mutable `LinkedHashMap<String, Object> variables` and `lastOutput`.
- When `ParallelNode` spawns branch `i` (named `branchName`), it calls package-private `context.deriveForBranch(branchSessionId, branchSignal)`:
  1. Takes a **frozen snapshot** of parent `variables` and `lastOutput` as the branch's initial readable state.
  2. Gives the branch its own independent `LinkedHashMap<String, Object> localWrites` — **zero writes to parent `FlowContext` while parallel branches are running**!
  3. Sets the branch's `sessionId` to:
     ```text
     <parentSessionId>-flow-<shortRunId8>-<sanitizedBranchName>-<index>
     ```
     where `<sanitizedBranchName>` strips non-`[a-zA-Z0-9_-]` characters to `_` and caps length to 24 chars — guaranteeing 100% compatibility with `SessionHeader.requireSafeSessionId(...)` AND Windows/Linux/macOS `JsonlSessionStore` filenames (no `:` characters!) AND JDBC/SQLite `VARCHAR(128)` session IDs! If nested parallel flows would push total length past 128 chars, truncate the prefix and append an 8-hex deterministic SHA-256 suffix so the derived ID is ALWAYS `<= 128` chars and collision-free.
  4. After all parallel branches finish/join, `ParallelNode` merges each completed branch's `localWrites` into the parent `FlowContext` **deterministically in branch declaration order**!
  5. **Fail-Fast Output Key Collision Guard**: At `Flows.parallel(...)` construction time (and on join for dynamic writes), if two sibling branches declare the same explicit `outputKey`, throw `IllegalArgumentException` immediately so race-dependent last-writer-wins bugs are impossible!

#### 4. `FlowObserver` SPI (Zero OTel Dependency)

```java
package dev.openhusky.flow;

public interface FlowObserver {

    FlowObserver NOOP = new FlowObserver() {};

    default void onFlowStarted(FlowEvent.FlowStarted event) {}
    default void onNodeStarted(FlowEvent.NodeStarted event) {}
    default void onNodeFinished(FlowEvent.NodeFinished event) {}
    default void onFlowFinished(FlowEvent.FlowFinished event) {}

    sealed interface FlowEvent permits
            FlowEvent.FlowStarted,
            FlowEvent.NodeStarted,
            FlowEvent.NodeFinished,
            FlowEvent.FlowFinished {

        String flowRunId();
        String sessionId();
        Instant timestamp();

        record FlowStarted(String flowRunId, String sessionId, String rootNodeName, Instant timestamp) implements FlowEvent {}
        record NodeStarted(String flowRunId, String sessionId, String nodeName, String nodeKind, int loopIteration, Instant timestamp) implements FlowEvent {}
        record NodeFinished(String flowRunId, String sessionId, String nodeName, String nodeKind, FlowStatus status, long durationMs, TokenUsage usage, Instant timestamp) implements FlowEvent {}
        record FlowFinished(String flowRunId, String sessionId, String rootNodeName, FlowStatus status, long durationMs, TokenUsage totalUsage, Instant timestamp) implements FlowEvent {}
    }
}
```
- Observer exceptions are caught and logged (never breaking flow execution), matching `AgentLoop.emit` resilience.

---

### 5.3 `Flows` Factory API & Node Semantics

```java
package dev.openhusky.flow;

public final class Flows {

    /** Runs a root FlowNode with top-level FlowStarted / FlowFinished observer bracketing. */
    public static FlowResult run(FlowNode root, FlowContext context);

    /** LLM Agent node wrapping an existing AgentRuntime. */
    public static AgentNodeBuilder agent(String name, AgentRuntime runtime);

    /** Pure Java deterministic transformation / API / validation node (0 LLM tokens). */
    public static FlowNode step(String name, Function<FlowContext, String> fn);
    public static FlowNode step(String name, String outputKey, Function<FlowContext, String> fn);

    /** Sequential pipeline: stops immediately on SUSPENDED_WAITING_APPROVAL, ABORTED, or FAILED. */
    public static FlowNode sequential(String name, FlowNode... nodes);
    public static FlowNode sequential(String name, List<FlowNode> nodes);

    /** Parallel fan-out/join on HuskyExecutors virtual threads with MANDATORY isolated child sessions. */
    public static FlowNode parallel(String name, FlowNode... branches); // defaults to FailurePolicy.FAIL_FAST
    public static FlowNode parallel(String name, FailurePolicy failurePolicy, FlowNode... branches);
    public static ParallelNodeBuilder parallelBuilder(String name);

    /** Deterministic or classifier-backed conditional router (Fail-Closed if no route & no fallback). */
    public static FlowNode route(
            String name,
            Function<FlowContext, String> selector,
            Map<String, FlowNode> routes,
            FlowNode fallback
    );

    /** Post-condition bounded loop (Draft -> Critique -> Revise). Rejects maxIterations < 1! */
    public static FlowNode loop(
            String name,
            FlowNode body,
            Predicate<FlowContext> continueCondition,
            int maxIterations
    );

    /** Pre-condition bounded loop. Rejects maxIterations < 1! */
    public static FlowNode whileLoop(
            String name,
            Predicate<FlowContext> continueCondition,
            FlowNode body,
            int maxIterations
    );
}
```

#### Detailed Node Semantics

1. **`AgentFlowNode` (`Flows.agent(name, runtime)`)**:
   - Builder options:
     - `.inputTemplate(String template)` — lightweight zero-dep `{{key}}` interpolation (`{{input}}`, `{{lastOutput}}`, or any blackboard variable `{{varName}}`; pre-compiled `static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{\\s*([a-zA-Z0-9_.-]+)\\s*\\}\\}")`; missing keys resolve to `""` unless `.strictTemplate(true)` is set).
     - `.inputMapper(Function<FlowContext, String> mapper)` — mutually exclusive with `inputTemplate` (defaults to `FlowContext::lastOutput` if neither is set).
     - `.outputKey(String outputKey)` — optional; stores `runResult.finalText()` under `outputKey` in `FlowContext`.
     - `.runOptions(RunOptions)` / `.runOptionsProvider(Function<FlowContext, RunOptions>)` — overrides `context.defaultRunOptions()` when provided.
     - `.sessionIsolation(SessionIsolation)` — default `SHARED` (inherits `context.sessionId()`; note that inside `Flows.parallel`, `context.sessionId()` is ALREADY the branch's isolated child session!).
     - `.inheritParentHistory(boolean)` — default `false`; if `sessionIsolation == ISOLATED` and `inheritParentHistory == true`, forks from parent session leaf if parent exists in `runtime.sessionStore()` (matching `SubagentTool` semantics!).
   - Execution:
     - Checks `context.abortSignal().isAborted()` before opening session → returns `FlowStatus.ABORTED` immediately.
     - Opens `AgentSession session = runtime.openSession(effectiveSessionId, context.principal())`.
     - Calls `session.promptWithParentSignal(Message.UserMessage.of(promptText), effectiveRunOptions, context.abortSignal(), inheritedAttrs, context.eventListener())` — passing `ToolContext.ATTR_INTERNAL_TRIGGER_SOURCE = "FLOW"` and `ToolContext.ATTR_INTERNAL_PARENT_SESSION_ID` when isolated so RFC-022 `QuotaPolicy` attributes cost cleanly!
     - **`RunTerminationReason` → `FlowStatus` Mapping**:
       - `COMPLETED` → `FlowStatus.COMPLETED` (updates `lastOutput` and `outputKey`).
       - `SUSPENDED_WAITING_APPROVAL` → `FlowStatus.SUSPENDED_WAITING_APPROVAL` (populates `pendingApproval`, `suspendedSessionId = effectiveSessionId`, `suspendedNodeName = name`, `agentRunResult`).
       - `ABORTED` → `FlowStatus.ABORTED` (populates `agentRunResult`).
       - `MAX_STEPS`, `TOKEN_BUDGET_EXHAUSTED`, `DURATION_BUDGET_EXHAUSTED`, `MODEL_MAX_TOKENS`, `NO_PROGRESS`, `GUARDRAIL_BLOCKED`, `QUOTA_EXCEEDED`, `ERROR`, `QUEUED` → `FlowStatus.FAILED` with `FlowExecutionException(name, runResult.terminationReason(), ...)` and `agentRunResult` attached!

2. **`StepFlowNode` (`Flows.step(name, [outputKey,] fn)`)**:
   - Checks `context.abortSignal().isAborted()` before and after `fn.apply(context)`.
   - Catches `AbortSignal.AbortedException` → `FlowStatus.ABORTED`; catches other `RuntimeException` → `FlowStatus.FAILED` with `error` attached.
   - Writes non-null result (normalized to `""` if null) to `lastOutput` and (if `outputKey != null`) blackboard `put(outputKey, output)`.

3. **`SequentialFlowNode` (`Flows.sequential(name, nodes)`)**:
   - Rejects empty `nodes` or null elements at construction time.
   - Executes nodes in order, accumulating `TokenUsage` and `outputs`.
   - Immediately stops and returns when any child returns `SUSPENDED_WAITING_APPROVAL`, `ABORTED`, or `FAILED`, preserving all `outputs` and `totalUsage` accumulated up to that point.

4. **`ParallelFlowNode` (`Flows.parallel(...)` / `Flows.parallelBuilder(...)`)**:
   - Rejects empty `branches`, null elements, duplicate branch names, or duplicate declared `outputKey`s across sibling branches at construction time.
   - Uses `context.executor()` if provided; otherwise creates a local `ExecutorService` via `HuskyExecutors.newVirtualOrCachedExecutor()` and closes it via `HuskyExecutors.close(exec)` in `finally`!
   - Creates a linked `AbortSignal.Controller parallelAbort = AbortSignal.createLinked(context.abortSignal())`.
   - Submits every branch `i` onto the executor with its own isolated `FlowContext` (`branchSessionId = parent + "-flow-" + shortRunId + "-" + sanitizedName + "-" + i`, linked `parallelAbort.signal()`, frozen snapshot of parent variables, isolated `localWrites`).
   - **FailurePolicy handling**:
     - **`FAIL_FAST`**: On the first branch completing with `FAILED`, `ABORTED`, or `SUSPENDED_WAITING_APPROVAL` (or throwing an unexpected exception), calls `parallelAbort.abort("Parallel branch '" + branchName + "' terminated with " + status)` to cancel all sibling branches cooperatively, awaits all branch futures cleanly before returning (preventing orphaned virtual threads or post-return writes!), and returns the triggering status (`SUSPENDED_WAITING_APPROVAL` / `ABORTED` / `FAILED`) with all `branchResults` captured so far.
     - **`COLLECT_ALL`**: Does NOT cancel siblings on single-branch failure/suspension (only parent `context.abortSignal()` cancels all); awaits every branch, merges `localWrites` of all `COMPLETED` branches in declaration order into parent `FlowContext`, aggregates `TokenUsage` across all branches, and determines aggregate status:
       1. If `context.abortSignal().isAborted()` or any branch `ABORTED` (when no `FAILED`) → `ABORTED`
       2. Else if any branch `FAILED` → `FAILED` (attaching first branch error + full `branchResults`)
       3. Else if any branch `SUSPENDED_WAITING_APPROVAL` → `SUSPENDED_WAITING_APPROVAL` (populating `pendingApproval` / `suspendedSessionId` from the first suspended branch in declaration order + full `branchResults`)
       4. Else → `COMPLETED` (computing combined `output` via optional `joinOutputCombiner`, defaulting to deterministic `branchName: output` joined by `\n\n` in declaration order, and updating parent `lastOutput`).

5. **`RouterFlowNode` (`Flows.route(name, selector, routes, fallback)`)**:
   - Checks `context.abortSignal().isAborted()`.
   - Evaluates `String key = selector.apply(context)`.
   - Looks up `FlowNode target = key != null ? routes.get(key) : null`; if null, uses `fallback`.
   - If `target == null` → Fail-Closed `FlowStatus.FAILED` (`IllegalStateException("Router '" + name + "' found no route for key '" + key + "' and no fallback was configured")`).
   - Otherwise executes `target.execute(context)` and returns its result (recording router node observer events).

6. **`LoopFlowNode` (`Flows.loop` / `Flows.whileLoop`)**:
   - **Mandatory guardrail**: `if (maxIterations < 1) throw new IllegalArgumentException("maxIterations must be >= 1")`.
   - Tracks 1-based `iteration` on `FlowContext` (`loopIteration()`, restored to previous value in `finally` to support nested loops cleanly!).
   - Checks `context.abortSignal().isAborted()` before each iteration.
   - Stops immediately on `SUSPENDED_WAITING_APPROVAL`, `ABORTED`, or `FAILED`.
   - Stops cleanly with `COMPLETED` once `continueCondition.test(context)` returns `false` or `iteration == maxIterations` (never throws on hitting `maxIterations`; returns last iteration's `output` + aggregated `totalUsage` + merged `outputs`).

#### Example: Wiring `FlowObserver` to OpenTelemetry in Host Application (~18 LOC, Zero Coupling)

```java
FlowObserver otelFlowObserver = new FlowObserver() {
    private final ConcurrentHashMap<String, Span> spans = new ConcurrentHashMap<>();
    @Override
    public void onNodeStarted(FlowEvent.NodeStarted e) {
        Span span = tracer.spanBuilder("openhusky.flow." + e.nodeKind() + " " + e.nodeName())
                .setAttribute("openhusky.flow.run_id", e.flowRunId())
                .setAttribute("openhusky.session.id", e.sessionId())
                .setAttribute("openhusky.flow.loop_iteration", (long) e.loopIteration())
                .startSpan();
        spans.put(e.flowRunId() + ":" + e.nodeName() + ":" + e.loopIteration(), span);
    }
    @Override
    public void onNodeFinished(FlowEvent.NodeFinished e) {
        Span span = spans.remove(e.flowRunId() + ":" + e.nodeName() + ":" + e.loopIteration());
        if (span != null) {
            span.setAttribute("openhusky.flow.status", e.status().name());
            if (e.status() == FlowStatus.FAILED) span.setStatus(StatusCode.ERROR);
            span.end();
        }
    }
};
```

---

## 6. Deliverable 3 — Lightweight `PlanToolkit` (`core/openhusky-core`, `dev.openhusky.core.plan`)

Replaces heavy object-oriented `PlanNotebook` engines with OpenHusky's native event-sourced `StatePatchEntry` architecture (`< 350 LOC`, 0 new deps, 0 protocol changes).

### 6.1 Package & Type Contracts (`dev.openhusky.core.plan`)

```java
package dev.openhusky.core.plan;

public enum PlanStepStatus {
    PENDING("pending"),
    IN_PROGRESS("in_progress"),
    COMPLETED("completed"),
    BLOCKED("blocked"),
    SKIPPED("skipped");

    public String wireValue();
    public static Optional<PlanStepStatus> fromWireValue(String raw);
}

public record PlanStep(
        String id,
        String title,
        PlanStepStatus status,
        String note
) {
    public Map<String, Object> toMap();
}

public record PlanSnapshot(
        String goal,
        List<PlanStep> steps,
        int revision,
        Instant updatedAt
) {
    /** Parses a typed PlanSnapshot from ToolContext.state("plan") or projectedState().get("plan"). */
    public static Optional<PlanSnapshot> fromState(Map<String, Object> planNamespaceState);

    /** Convenience parsing directly from full session state map (projectedState() / ToolContext.state()). */
    public static Optional<PlanSnapshot> fromSessionState(Map<String, Map<String, Object>> fullState);

    public int countByStatus(PlanStepStatus status);
    public boolean isAllTerminal(); // every step is COMPLETED or SKIPPED
}
```

### 6.2 `PlanToolkit` & `update_plan` Tool Semantics

```java
package dev.openhusky.core.plan;

public final class PlanToolkit {

    public static final String TOOL_UPDATE_PLAN = "update_plan";
    public static final String STATE_NAMESPACE = "plan";
    public static final int DEFAULT_MAX_STEPS = 32;
    public static final int MAX_STEPS_HARD_CAP = 128;

    /** Concise prompt guidance instructing the LLM when and how to call update_plan. */
    public static final String PLANNING_PROMPT_GUIDANCE = ...;

    /** Ready-to-use SKILL.md body compatible with protocols/openhusky-skills (zero module coupling). */
    public static final String PLANNING_SKILL_MARKDOWN = ...;

    public static Builder builder() { ... }
    public static List<AgentTool> tools() { return builder().build().tools(); }
    public static AgentTool updatePlanTool() { return builder().build().updatePlanTool(); }
    public static String guidance() { return PLANNING_PROMPT_GUIDANCE; }

    public List<AgentTool> tools();
    public AgentTool updatePlanTool();
}
```

#### `update_plan` Tool Contract
- **Execution Mode**: `ToolExecutionMode.SEQUENTIAL`, `readOnly() == false` (mutates durable session state).
- **JSON Schema**:
  - `goal` (optional `string`, max 500 chars): high-level task goal. If omitted on subsequent calls, automatically preserves the existing `goal` from `context.state("plan")`!
  - `steps` (required `array` of `1..maxSteps` objects):
    - `id` (required non-blank `string`, max 64 chars, unique across `steps`)
    - `title` (required non-blank `string`, max 240 chars)
    - `status` (required `enum`: `"pending"`, `"in_progress"`, `"completed"`, `"blocked"`, `"skipped"`)
    - `note` (optional `string`, max 500 chars)
- **Strict Validation (Self-Correcting `ToolResult.error(...)`)**:
  - Rejects missing/empty `steps`, `steps.size() > maxSteps`, duplicate `id`, blank `id` or `title`, invalid `status`, or oversized strings with clear actionable error messages so the LLM self-corrects on the next step.
  - Optional builder toggle `.singleInProgressStep(boolean)` (default `false` to avoid false rejections when an agent tracks parallel workstreams; when `true`, rejects `> 1` step in `in_progress`).
- **State Patch Written (`ToolResult.okWithState(summary, "plan", delta).withDetails(details)`)**:
  - `namespace = "plan"` (configurable via `PlanToolkit.builder().stateNamespace(...)`, default `"plan"`).
  - Keys in `stateDelta`:
    - `"goal"`: resolved goal string (if non-null)
    - `"steps"`: `List<Map<String, Object>>` (`[{id, title, status, note?}, ...]`)
    - `"revision"`: `priorRevision + 1` (read from `context.stateValue(namespace, "revision", Number.class)`)
    - `"updatedAt"`: `Instant.now().toString()`
    - `"summary"`: `Map.of("total", ..., "pending", ..., "inProgress", ..., "completed", ..., "blocked", ..., "skipped", ...)`
  - Automatic End-to-End Benefits (Zero Extra Plumbing):
    1. **Multi-Pod & Compaction Durability**: `BatchResultLedger` appends `StatePatchEntry(namespace = "plan")`, folded into `BranchSnapshot` and preserved inside `CompactionEntry.baseSnapshot()`.
    2. **Live Frontend Streaming**: `AgentLoop` emits `AgentEvent.StateDelta("plan", delta)` → `AgUiEventMapper` emits RFC 6902 `STATE_DELTA` JSON Patches (`/plan/goal`, `/plan/steps`, `/plan/revision`, `/plan/summary`) in real time!
    3. **Cross-Tool Visibility**: Any other tool in the same or subsequent step reads the typed plan via `PlanSnapshot.fromState(ctx.state("plan"))`!
    4. **UI Card Details**: `ToolResult.details` carries `{revision, summary}` for compact UI rendering.

---

## 7. Spring Boot Starter Compatibility (`integrations/openhusky-spring-boot-starter`)

1. **Zero Breaking Changes**:
   - `OpenHuskyProperties`, `OpenHuskyAutoConfiguration`, `OpenHuskyModelRegistry`, `OpenHuskyAgentRegistry`, `OpenHuskyAgUiAutoConfiguration`, and `OpenHuskyA2aAutoConfiguration` remain 100% source- and binary-compatible.
   - `openhusky-spring-boot-starter` does **NOT** add a dependency on `extensions/openhusky-flow` (users add `dev.openhusky:openhusky-flow` only when they want Java flow composition, injecting `AgentRuntime` / `OpenHuskyAgentRegistry` beans cleanly!).
   - `AgentProfile`s and `PlanToolkit` integrate seamlessly with existing `AgentRuntimeCustomizer` / `NamedAgentRuntimeCustomizer` beans (RFC-023):
     ```java
     @Bean
     AgentRuntimeCustomizer triageProfilesCustomizer(BillingTools billingTools) {
         return builder -> builder
                 .profile(AgentProfile.builder("triage")
                         .description("Front-door triage assistant")
                         .systemPrompt("Route billing issues to billing.")
                         .handoffTargets("billing")
                         .build())
                 .profile(AgentProfile.builder("billing")
                         .description("Billing & refund specialist")
                         .toolsFrom(billingTools)
                         .handoffTargets("triage")
                         .build())
                 .defaultProfileId("triage")
                 .tools(PlanToolkit.tools());
     }
     ```
2. **Additive Micrometer Parity**:
   - `OpenHuskyMicrometerAutoConfiguration` handles `AgentEvent.AgentHandoff` to increment a low-cardinality counter `openhusky.agent.handoffs` tagged with `openhusky.handoff.from_profile`, `openhusky.handoff.to_profile` (+ optional `gen_ai.agent.name`), matching `OtelMetrics` parity from RFC-023.
3. **ArchUnit Guardrail Update**:
   - Add `"dev.openhusky.flow.."` to `SpringStarterArchitectureGuardrailTest` to preserve strict decoupling between the Spring Starter and `extensions/openhusky-flow`.

---

## 8. Security & Architectural Invariants Checklist

1. **ArchUnit Guardrails**:
   - New `FlowArchitectureGuardrailTest` (`extensions/openhusky-flow`): enforces pure JDK 17+, zero Spring/Reactor/Netty/Servlet/JDBC/SQLite/JPA/OTel/LangGraph4j/TTL/JUnit-in-main, and zero dependencies on sibling `protocols/*`, `sandbox/*`, `cluster/*`, `extensions/openhusky-eval`, `integrations/*`, `openhusky-harness`.
   - `EvalArchitectureGuardrailTest` & `SpringStarterArchitectureGuardrailTest`: add `"dev.openhusky.flow.."` prohibition.
   - `ArchitectureGuardrailTest` (`openhusky-core`): continues verifying zero Spring/Reactor/LangGraph/TTL/OTel/JDBC in `dev.openhusky.core..` (covering new `dev.openhusky.core.handoff` & `dev.openhusky.core.plan` packages).
2. **Privilege & Anti-Loop Safety**:
   - `AgentProfile.handoffTargets` is an explicit allowlist; an LLM can NEVER transfer to an unlisted profile or self-transfer.
   - `AgentRuntime.maxHandoffsPerRun` (default `5`, carried across `PendingApprovalEntry.metadata`) stops infinite A ↔ B ping-pong handoffs gracefully.
   - `PermissionPolicy.strictest(profilePolicy, runOptionsPolicy)` ensures neither a profile switch nor a `RunOptions` override can weaken a stricter permission rule.
   - `AgentProfile.historyFilter` is strictly read-only (never mutates `SessionStore`) and always followed by `ToolPairSanitizer.sanitize(...)` so provider wire invariants can never be broken.
   - `Flows.loop` / `Flows.whileLoop` reject `maxIterations < 1` fail-fast.
   - `Flows.parallel` enforces isolated child session IDs and rejects colliding sibling `outputKey`s fail-fast.
3. **Virtual-Thread & JDK 17 Discipline**:
   - Zero `synchronized` across I/O; `ReentrantLock` for `FlowContext` and `EagerToolDispatcher`.
   - All thread execution via `HuskyExecutors.newVirtualOrCachedExecutor()` + `HuskyExecutors.close(...)`.
   - Zero JDK 18–21+ APIs (`List.getFirst()`, `Thread.ofVirtual()`, `switch` pattern matching, etc.).

---

## 9. Phased Implementation Plan

### Phase 1 — Session Layer (`core/openhusky-session`, `openhusky-session-jdbc`, `openhusky-session-sqlite`)
- Add `SessionEntry.ProfileChangeEntry` to `SessionEntry` and `SessionJsonCodec` (`entryType = "profile_change"`).
- Extend `BranchSnapshot` & `SessionProjection` with `activeProfile` (+ backward-compatible constructors) and update `SessionProjector` (`foldNonMessageEntries`, `searchableText`).
- Update `JdbcSessionStore.entryTypeName` and `SqliteSessionStore.entryTypeName` (0 DDL changes!).
- Update `HarnessSessionViewMapper.encodeEntryForUi` for `ProfileChangeEntry`.
- Add offline serialization, backward-compat deserialization (old `BranchSnapshot` JSON without `activeProfile`), compaction-baseSnapshot preservation, SQLite, and H2 JDBC tests.

### Phase 2 — Same-Session `Handoff` Runtime (`core/openhusky-core`)
- Add `PermissionPolicy.evaluateExplicitRule(String)` and `PermissionPolicy.strictest(PermissionPolicy, PermissionPolicy)`.
- Implement `dev.openhusky.core.handoff.*` (`AgentProfile`, package-private `HandoffTool`, `ProfileResolver`).
- Add `AgentEvent.AgentHandoff`.
- Wire `AgentRuntime.Builder` (`.profile`, `.profiles`, `.defaultProfileId`, `.maxHandoffsPerRun`), `AgentSession` (`activeProfileId`, `setActiveProfile`), `AgentLoop` (non-sticky turn reset, active profile state, `handoffCount`), `ModelStepExecutor` (per-step profile prompt/tools/policy/model/historyFilter resolution), `ResolvedToolCatalog` (profile tools + generated `transfer_to_*`), `EagerToolDispatcher` (`seenHandoffCall` barrier), `ToolBatchExecutor` (barrier ordering + post-handoff trailing tool skip), `BatchResultLedger` (`recordHandoffSkipped`), and `ApprovalCheckpointRecovery` (both post-handoff resume and suspended `transfer_to_*` resume!).
- Add comprehensive offline unit & multi-Pod resume tests (`AgentProfileHandoffTest`).

### Phase 3 — `PlanToolkit` (`core/openhusky-core`)
- Implement `dev.openhusky.core.plan.*` (`PlanStepStatus`, `PlanStep`, `PlanSnapshot`, `PlanToolkit`).
- Add offline unit tests verifying validation, goal preservation, revision increment, `StatePatchEntry("plan")` compaction survival, `ToolContext.state("plan")` readability by sibling tools, and AG-UI `STATE_DELTA` emission (`PlanToolkitTest`).

### Phase 4 — Downstream Protocol, Telemetry & Eval Sync (`openhusky-agui`, `openhusky-otel`, `openhusky-eval`, `openhusky-spring-boot-starter`)
- `protocols/openhusky-agui`: `AgUiEventMapper` (`openhusky:agent_handoff`) + `AgUiRunner.extractRunId`.
- `protocols/openhusky-otel`: `OtelRunState` (dynamic `gen_ai.agent.name` + `openhusky.agent.handoff` span event) + `OtelMetrics` (`openhusky.agent.handoffs` low-cardinality counter).
- `extensions/openhusky-eval`: `TrajectoryRecorder` + `SessionTrajectoryImporter` (`AgentHandoff` lifecycle events).
- `integrations/openhusky-spring-boot-starter`: `OpenHuskyMicrometerAutoConfiguration` (`openhusky.agent.handoffs` counter).
- Add offline tests in each module (`AgUiEventMapperTest`, `OpenHuskyOtelTest`, `TrajectoryRecorderTest`, `OpenHuskyMicrometerAutoConfigurationTest`).

### Phase 5 — `extensions/openhusky-flow` (NEW Module) + Docs & Verification
- Create `extensions/openhusky-flow/pom.xml`, register in root `pom.xml` and `openhusky-bom/pom.xml`.
- Implement `dev.openhusky.flow.*` (`FlowStatus`, `FailurePolicy`, `SessionIsolation`, `FlowExecutionException`, `FlowObserver`, `FlowResult`, `FlowContext`, `FlowNode`, `Flows`, `AgentFlowNode`, `StepFlowNode`, `SequentialFlowNode`, `ParallelFlowNode`, `RouterFlowNode`, `LoopFlowNode`).
- Add `FlowArchitectureGuardrailTest`, update `EvalArchitectureGuardrailTest`, `SpringStarterArchitectureGuardrailTest`, and `AGENTS.md`.
- Add comprehensive offline flow tests (`FlowsOrchestrationTest`, `ParallelFlowIsolationAndAbortTest`).
- Run full `./mvnw -B -ntp test` on **both JDK 17 and JDK 21**.

---

## 10. Verification & Offline Test Matrix

All tests MUST run **100% offline** under `./mvnw -B -ntp test` on **both JDK 17 and JDK 21**:

| Deliverable | Test Suite | Mandatory Offline Assertions |
| :--- | :--- | :--- |
| **1. `ProfileChangeEntry` & 0 DDL** | `SessionProjectorTest`, `JsonlSessionStoreTest`, `SqliteSessionStoreTest`, `JdbcSessionStoreTest`, `HarnessSessionViewMapperTest` | (1) `ProfileChangeEntry` JSON roundtrip (`entryType = "profile_change"`), `BranchSnapshot.apply` & `isSnapshotMutating`, `searchableText`; (2) Pre-RFC-025 `BranchSnapshot` JSON (without `activeProfile`) deserializes cleanly with `activeProfile == null`; (3) Active profile survives `CompactionEntry.baseSnapshot()` & `loadActiveWindow` O(window) reload; (4) SQLite & H2 JDBC persist/reload with 0 DDL changes; (5) `HarnessSessionViewMapper` encodes `ProfileChangeEntry` without throwing. |
| **2. Same-Session `Handoff`** | `AgentProfileHandoffTest` | (1) Builder fail-fast checks (invalid ID, self-handoff, unknown target, unknown defaultProfileId, tool name collision, cross-provider model without client/resolver); (2) Same-turn zero-re-narration handoff switches systemPrompt, tools, PermissionPolicy, ModelSpec, and read-only `historyFilter` (verifying `SessionStore` is never mutated & `ToolPairSanitizer` repairs broken filters); (3) Same-batch safety: `[tool_x (PARALLEL_SAFE), transfer_to_billing, tool_y (PARALLEL_SAFE)]` runs `tool_x`, executes handoff, skips `tool_y` with paired `ToolResultBlock` — even with `eagerToolExecution(true)`!; (4) `maxHandoffsPerRun` anti-ping-pong returns graceful `ToolResult.error` without switching profile; (5) `sticky = true` persists across Turn 2 vs `sticky = false` auto-resets at Turn 2 with persisted `ProfileChangeEntry`; (6) Multi-Pod `ApprovalMode.SUSPEND` resume on a fresh `AgentRuntime` instance both *after* handoff AND when `transfer_to_billing` itself requires approval (including skipping `remainingToolCalls` on resume and preserving `handoffCount`); (7) `PermissionPolicy.strictest` prevents privilege escalation when both `AgentProfile` and `RunOptions` set policies. |
| **3. `PlanToolkit`** | `PlanToolkitTest`, `AgUiEventMapperTest` | (1) Schema validation (empty steps, duplicate IDs, invalid status, `> maxSteps`, optional `singleInProgressStep`); (2) `goal` preservation across partial updates & monotonic `revision` increment; (3) `StatePatchEntry("plan")` survives `StructuredCompactor` & Pod reload; (4) Sibling tool reads typed `PlanSnapshot` via `ToolContext.state("plan")`; (5) `AgUiEventMapper` emits RFC 6902 `STATE_DELTA` JSON patches for `/plan/*`. |
| **4. Protocol & Telemetry Sync** | `AgUiEventMapperTest`, `AgUiRunnerTest`, `OpenHuskyOtelTest`, `TrajectoryRecorderTest`, `OpenHuskyMicrometerAutoConfigurationTest` | (1) `AgUiEventMapper` emits `CUSTOM` (`openhusky:agent_handoff`) without closing SSE stream; `AgUiRunner` indexes `runId`; (2) `OtelRunState` updates `gen_ai.agent.name` on post-handoff `chat`/`execute_tool` spans, emits `openhusky.agent.handoff` span event (respecting `captureContent` for `reason`), increments low-cardinality `openhusky.agent.handoffs` counter; (3) `TrajectoryRecorder` & `SessionTrajectoryImporter` capture `AgentHandoff`; (4) Micrometer increments `openhusky.agent.handoffs`. |
| **5. `extensions/openhusky-flow`** | `FlowsOrchestrationTest`, `ParallelFlowIsolationAndAbortTest`, `FlowArchitectureGuardrailTest` | (1) `Flows.sequential`, `Flows.step` + `Flows.agent` mixing, `{{var}}` template interpolation, `outputKey` propagation, `TokenUsage` aggregation; (2) `Flows.parallel` (`FAIL_FAST` cancels siblings via linked `AbortSignal`; `COLLECT_ALL` gathers all `branchResults`); **asserts distinct derived child session IDs & zero parent `SessionStore` contention under concurrent stress**; rejects colliding sibling `outputKey`s; (3) `Flows.route` matched route, fallback, and Fail-Closed when unmatched without fallback; (4) `Flows.loop` / `Flows.whileLoop` stops on condition or `maxIterations`, rejects `maxIterations <= 0`; (5) End-to-end `SUSPENDED_WAITING_APPROVAL` passthrough (both sequential and parallel) with `suspendedSessionId` resumption; (6) `FlowObserver` receives ordered lifecycle events and isolates observer exceptions; (7) `FlowArchitectureGuardrailTest` and all existing ArchUnit tests green on JDK 17 & JDK 21. |

---

## 11. Coordinator Sign-Off & Locked Defaults

All four recommended defaults below are **Approved** for implementation:

1. **Permission Policy Default for Host-Declared `transfer_to_<id>` Handoff Tools (§4.3)**:
   - *Recommended Default*: **Explicit-rule override, default `ALLOW`** — because the host explicitly whitelisted `<id>` in `AgentProfile.handoffTargets(...)`, `transfer_to_<id>` is allowed unless the effective `PermissionPolicy` explicitly matches it with `deny(...)` or `requireApproval(...)` (e.g., `requireApproval("transfer_to_refund")` or `deny("transfer_to_vip")`).
   - *Alternative*: Subject `transfer_to_<id>` to `writeDefault` (so `PermissionPolicy.failClosed()` / `readOnly()` would deny or require approval for every handoff unless the user also adds `.allow("transfer_to_*")`).
   - *Rationale for Recommended Default*: Eliminates a guaranteed DX footgun on `PermissionPolicy.readOnly()` and `requireApprovalForWrites()`, while preserving 100% explicit enterprise `requireApproval` and multi-tenant `deny` control.

2. **Default Value of `AgentProfile.inheritRuntimeTools` (§4.2)**:
   - *Recommended Default*: **`false`** (least-privilege specialist tool surface by default; profiles explicitly opt in via `.inheritRuntimeTools(true)` if they want all shared runtime tools).
   - *Rationale*: Keeps specialist prompts small, preserves Prompt Cache prefix stability per specialist, and prevents a triage/billing agent from accidentally retaining unrelated tools.

3. **Auto-Reset Persistence for `sticky = false` Profiles (§4.4 #4)**:
   - *Recommended Default*: Persist a `ProfileChangeEntry(..., reason = "non_sticky_turn_reset")` at the start of the next genuine user turn (before Step 1) and emit `AgentEvent.AgentHandoff(..., handoffCount = 0)`.
   - *Rationale*: Guarantees deterministic multi-Pod `ApprovalMode.SUSPEND` recovery if the new turn suspends on Step 1 before another handoff occurs.

4. **Synthetic `ToolResultBlock.isError` for Same-Batch Trailing Tools Skipped After Handoff (§4.4 #3)**:
   - *Recommended Default*: **`isError = false`** with text `"Skipped because conversation was handed off to '<toProfileId>'."` (unlike steering skips which set `isError = true`).
   - *Rationale*: A handoff is an intentional normal control transfer initiated by the model itself, not a tool failure; setting `isError = false` avoids false-positive `tool_error` OTel alerts and doom-loop error counters while preserving 100% `tool_use`/`tool_result` pairing across Anthropic, OpenAI, and Gemini.
