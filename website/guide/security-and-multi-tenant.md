# Security, Authorization & Multi-Tenancy

OpenHusky applies **Fail-Closed Authorization & Human-in-the-Loop (HITL)** by default across tool execution, session persistence, and HTTP endpoints.

---

## Fail-Closed `PermissionPolicy`

Every `AgentRuntime` evaluates each tool call against `PermissionPolicy` (`dev.openhusky.core.policy.PermissionPolicy`) before execution—and filters `DENY` tools out of the `ToolSpec` list sent to the LLM.

### Evaluation Precedence

`PermissionPolicy.evaluate(AgentTool)` resolves decisions deterministically in the following order:

1. **`deny` patterns** → `Decision.DENY`
2. **`requireApproval` patterns** → `Decision.REQUIRE_APPROVAL`
3. **`allow` patterns** → `Decision.ALLOW`
4. **Default fallback** → `readOnlyDefault` (if `tool.readOnly() == true`) or `writeDefault` (if `tool.readOnly() == false`). Both default to **`Decision.DENY`** in `PermissionPolicy.failClosed()`.

Patterns support exact tool names (e.g., `"refund_order"`) and prefix wildcards ending with `*` (e.g., `"mcp__docs__*"` or `"*"`).

```java
PermissionPolicy policy = PermissionPolicy.failClosed()
        .allowReadOnlyTools()                 // Sets readOnlyDefault = ALLOW
        .allow("remember_customer_fact")      // Explicit write-capable allowlist
        .allow("mcp__kb__*")                  // Prefix wildcard allowlist
        .requireApproval("issue_refund", "grant_account_credit", "escalate_to_human")
        .deny("shell_exec")                   // Explicit deny overrides allow/approval
        .build();
```

### Built-In Presets

| Preset | `readOnlyDefault` | `writeDefault` | Intended Use |
|---|---|---|---|
| `PermissionPolicy.failClosed().build()` *(default)* | `DENY` | `DENY` | Base builder requiring explicit `allow(...)` / `requireApproval(...)` rules. |
| `PermissionPolicy.readOnly()` | `ALLOW` | `DENY` | Strictly read-only research agents and subagents. |
| `PermissionPolicy.requireApprovalForWrites()` | `ALLOW` | `REQUIRE_APPROVAL` | Interactive copilots where all mutating tools require human confirmation. |
| `PermissionPolicy.allowAll()` | `ALLOW` | `ALLOW` | Ephemeral tests or strictly isolated L2/L3 execution sandboxes. |

---

## Human-in-the-Loop (`ApprovalDecision.Handler`)

When a tool evaluates to `REQUIRE_APPROVAL`, `ToolInvocationRunner` executes a race-free HITL protocol on the session's virtual thread:

1. Calls `approvalHandler.prepareApproval(request)` **before** emitting `AgentEvent.ApprovalRequested`, allowing async brokers such as `AgUiApprovalBroker` to register `approvalId` before any client receives the SSE event.
2. Emits `AgentEvent.ApprovalRequested(sessionId, runId, approvalId, toolCallId, toolName, argumentsJson, reason, timestamp)`.
3. Suspends on `approvalHandler.requestApproval(request, signal)` (bounded by `AgentRuntime.approvalTimeout()` if configured, and linked to `AbortSignal` so cancellation invokes `cancelApproval(...)` immediately).
4. Emits `AgentEvent.ApprovalResolved` and proceeds or returns a rejection error to the LLM:
   - `ApprovalDecision.approveOnce()` — executes this single invocation.
   - `ApprovalDecision.approveOnceWithModifiedArgs(String json)` / `(Map<String, Object>)` — validates the modified JSON object fail-closed (invalid or non-object JSON rejects without executing the tool), executes the tool with the edited arguments while leaving the original `ToolCallBlock` intact for auditability, prepends `[Approved with user-modified arguments: ...]` to the `ToolResult` sent back to the LLM, emits `ApprovalResolved(modified=true, effectiveArgumentsJson=...)`, and persists `approvalModifications` on `Message.ToolMessage.metadata()`.
   - `ApprovalDecision.approveForSession()` — executes this invocation and caches session-scoped approval for the tool name (automatically cleared if `session.setPermissionPolicy(...)` is called, and strictly isolated per `RunOptions.permissionPolicy()` generation).
   - `ApprovalDecision.reject(reason)` — skips execution and returns a structured error result to the model so it can adjust its plan.

```java
ApprovalDecision.Handler cliHandler = (req, signal) -> {
    System.out.printf("Approve tool '%s' with args %s? [y/N]: ", req.toolName(), req.arguments());
    return promptUserConfirmation(signal)
            ? ApprovalDecision.approveOnce()
            : ApprovalDecision.reject("Denied by operator");
};
```

For web and SSE applications, use `AgUiApprovalBroker` (`ApprovalMode.BLOCKING`) for single-node deployments, or **`ApprovalMode.SUSPEND`** (RFC-014) for stateless multi-pod Kubernetes deployments:

- **`ApprovalMode.SUSPEND` (Zero-Secret Cross-Pod HITL)**: When a tool requires approval, `ToolBatchExecutor` appends a zero-secret `SessionEntry.PendingApprovalEntry` checkpoint (never persisting `LlmClient`, API keys, or bearer tokens), returns `RunTerminationReason.SUSPENDED_WAITING_APPROVAL`, and immediately releases the virtual thread, SSE stream, and session lease. Any pod in the cluster later resumes execution via `AgentSession.resumeApproval(...)` after claiming `approvalId` exactly once (`RunControlPlane.tryClaimApproval`), re-resolving BYOK `RunOptions`, and re-evaluating `PermissionPolicy` fail-closed.
- **`PendingApprovalPolicy`**: Defaults to `SUPERSEDE_AND_CONTINUE` (automatically marking ignored approvals `SUPERSEDED` and closing dangling tool batches if the user sends a new prompt) or `REJECT_UNTIL_RESOLVED` to block new turns until resolved.
- **Cluster-Wide `APPROVE_SESSION` Isolation**: Session-scoped grants persist as `SessionEntry.ApprovalGrantEntry` tagged with `policyFingerprint`, preventing cross-policy leakage even across pod hops. See [Multi-Pod Cluster & JDBC](/integrations/cluster).

---

## Multi-Tenant Isolation (`Principal` & `SessionAccessPolicy`)

Every `AgentSession` is bound to an immutable `Principal(id, tenantId)`. When multiple tenants or users share a `SessionStore` (for example `SqliteSessionStore` or PostgreSQL), `AgentRuntime` enforces `SessionAccessPolicy` on every `openSession`, `prompt`, `compactNow`, `fork`, `rewindTo`, and `listSessions` call:

| `SessionAccessPolicy` | Enforcement Rule |
|---|---|
| `TENANT_ISOLATED` *(default)* | Caller's `principal.tenantId()` must match `SessionHeader.tenantId()`. |
| `PRINCIPAL_ISOLATED` | Both `tenantId` and `principalId` must match the session owner. |
| `UNRESTRICTED` | Disables tenant/principal verification (for single-tenant embedded use only). |

### Anti-Enumeration Design & Scoped Listing

- Cross-tenant or cross-principal access throws `SessionAccessDeniedException(sessionId, policy)`. Its error message **intentionally omits** the owning `tenantId` and `principalId` to prevent tenant metadata leakage.
- `AgentRuntime.listSessions(Principal, SessionQuery)` automatically injects the caller's `tenantId` (and `principalId` under `PRINCIPAL_ISOLATED`) and throws `SessionAccessDeniedException` if a caller explicitly passes a mismatched tenant or principal in `SessionQuery`.

---

### BYOK Multi-Tenant `RunOptions` (Shared Runtime, Per-Run Overrides)

A single `AgentRuntime` may be constructed **without** a default `llmClient` or `model` for pure BYOK multi-tenant deployments. Supply per-run credentials, models, policies, budgets, and tool attributes via `RunOptions`:

```java
AgentRuntime sharedRuntime = AgentRuntime.builder()
        .sessionStore(store)
        .toolsFrom(orderTools)
        .permissionPolicy(PermissionPolicy.failClosed().build())
        .build();

AgentSession session = sharedRuntime.openSession(threadId, Principal.of(userId, tenantId));

RunOptions tenantRun = RunOptions.builder()
        .llmClient(tenantLlmClient)
        .model(tenantModel)
        .permissionPolicy(tenantPolicy) // Isolated APPROVE_SESSION generation per run
        .systemPrompt("Tenant policy: " + tenantRules)
        .maxRecentTurns(12)
        .toolAttribute("region", "eu-west-1")
        .build();

RunResult res = session.prompt("Summarize recent orders", tenantRun, event -> { ... });
```

Key invariants:
- `AgentSession` fails fast with `IllegalStateException` **before** writing any `SessionHeader` or `SessionEntry` if effective `llmClient` or `model` is `null` at `prompt(...)` or `compactNow()` time.
- Per-run `RunOptions` overrides never mutate `AgentSession`'s persistent binding or emit `ModelChangeEntry`.
- Each non-null `RunOptions.permissionPolicy()` receives a fresh monotonic `policyGenerationSeq`, ensuring `APPROVE_SESSION` approvals never leak across runs with different per-run policies or back to the default session policy.
- `RunOptions.toolAttributes()` is merged into `ToolContext.attributes()` (typed lookup via `context.attribute("region", String.class)`), while internal `"projectedState"` can never be overridden.

---

## HTTP Authentication SPIs (`401` / `403` Pre-Stream Enforcement)

Never trust unauthenticated client headers in production. Derive `Principal` from verified JWTs, OAuth2 tokens, or Spring Security `Authentication` objects via:

- **`AgUiHttpPrincipalResolver`** & **`A2aHttpPrincipalResolver`** (`openhusky-agui` / `openhusky-a2a` for JDK `HttpServer`)
- **`SpringAgUiPrincipalResolver`** & **`SpringA2aPrincipalResolver`** (`openhusky-spring-boot-starter` for Spring MVC — both fail-closed by default until registered or `allow-anonymous=true` is explicitly enabled)

```java
AgUiHttpPrincipalResolver resolver = exchange -> {
    String auth = exchange.getRequestHeaders().getFirst("Authorization");
    if (auth == null || !auth.startsWith("Bearer ")) {
        throw AgUiAuthException.unauthorized("Missing Bearer token");
    }
    JwtClaims claims = jwtVerifier.verify(auth.substring(7).trim());
    if (!tenantRegistry.isActive(claims.tenantId())) {
        throw AgUiAuthException.forbidden("Tenant suspended");
    }
    return Principal.of(claims.subject(), claims.tenantId());
};
```

- Returning `null` or throwing `AgUiAuthException.unauthorized(...)` returns HTTP `401 Unauthorized` **before** SSE streaming begins.
- Throwing `AgUiAuthException.forbidden(...)` or `SessionAccessDeniedException` returns HTTP `403 Forbidden`.
- `AgUiRunner` verifies `SessionAccessPolicy` not only on `/run`, but also on `/steer`, `/abort`, and `/approve` (checking active sessions and persisted `SessionHeader`s), preventing cross-tenant run hijacking or approval spoofing.

---

## Production Security Checklist

1. Keep `PermissionPolicy.failClosed()` (or `requireApprovalForWrites()`) in production; never use `PermissionPolicy.allowAll()` outside isolated L2/L3 sandboxes.
2. Mark mutating `@Tool` methods with `readOnly = false` (default) and `mode = ToolExecutionMode.SEQUENTIAL`.
3. Inject `Principal` and `ToolContext` directly into `@Tool` signatures instead of accepting `userId` or `tenantId` as LLM-controlled `@ToolParam` strings.
4. Keep `SessionAccessPolicy.TENANT_ISOLATED` or `PRINCIPAL_ISOLATED` enabled on shared stores.
5. Configure a `SpringAgUiPrincipalResolver` or `AgUiHttpPrincipalResolver` bean; note that `OpenHuskyAgUiMvcAutoConfiguration` is fail-closed and refuses to expose MVC endpoints without one unless `openhusky.agui.mvc.allow-anonymous=true` is explicitly set.
6. Keep `openhusky-otel` on `ContentCaptureMode.NO_CONTENT` (`openhusky.otel.capture-content=false` default) unless PII-redacted tracing is approved, and keep `openhusky-eval`'s default `DefaultSensitiveKeyRedactor` enabled when recording production trajectories.
7. For MCP servers, keep `trustReadOnlyHint = false` (default) unless the remote MCP server is trusted to self-report read-only tools accurately.
8. In multi-pod deployments, keep `ApprovalMode.SUSPEND` + `openhusky.cluster.schema-auto-init=false` and never persist BYOK secrets inside `SessionEntry` or `SandboxHandle`.
