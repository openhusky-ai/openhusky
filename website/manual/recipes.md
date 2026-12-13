# End-to-End Production Recipes

Six verified, copy-paste architectural recipes built directly on OpenHusky `0.7.2` APIs. Each recipe solves a real production scenario cleanly without boilerplate.

---

## Recipe 1: Crash-Resilient Order Refund with Unknown-Effect Reconciliation

Combines `JdbcCluster`, `DurableTurnRuntime`, `ToolContext.idempotencyKey()`, `ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION`, `ApprovalMode.SUSPEND`, and `TurnReconciliationPolicy` operator RBAC so mid-payment crashes (`kill -9`) **never** double-charge or double-refund (see [DurableOrderRefundDemoServer](/durable/demo) for the full HTTP/SSE service).

```java
import dev.openhusky.cluster.jdbc.JdbcCluster;
import dev.openhusky.core.durable.*;
import dev.openhusky.core.policy.*;
import dev.openhusky.core.runtime.*;
import dev.openhusky.core.tool.*;

import java.time.Duration;
import java.util.List;
import java.util.Map;

public final class BillingOpsTools {
    @Tool(name = "lookup_order", description = "Fetch order details", readOnly = true)
    public Map<String, Object> lookupOrder(@ToolParam(name = "orderId") String orderId) {
        return orderGateway.find(orderId);
    }

    // Default recoveryPolicy for non-readOnly tools is SUSPEND_FOR_RECONCILIATION
    @Tool(name = "charge_card", description = "Charge customer card idempotently", readOnly = false)
    public ToolResult chargeCard(ToolContext ctx,
                                 @ToolParam(name = "orderId") String orderId,
                                 @ToolParam(name = "amountUsd") int amountUsd) {
        // Stable 69-char key ("ohv1:<sha256>") shared across crash/recovery attempts
        String receipt = paymentGateway.charge(orderId, amountUsd, ctx.idempotencyKey());
        return ToolResult.ok("{\"charged\":true,\"receipt\":\"" + receipt + "\"}");
    }

    @Tool(name = "refund_order", description = "Issue refund after human approval", readOnly = false)
    public ToolResult refundOrder(ToolContext ctx, @ToolParam(name = "orderId") String orderId) {
        String refundRef = paymentGateway.refund(orderId, ctx.idempotencyKey());
        return ToolResult.okWithState(
                "{\"refunded\":true,\"refund_ref\":\"" + refundRef + "\"}",
                "billing", Map.of("lastRefundRef", refundRef));
    }
}

try (JdbcCluster cluster = JdbcCluster.builder(dataSource).schemaAutoInit(false).build();
     AgentRuntime runtime = AgentRuntime.builder()
             .llmClient(llmClient)
             .model(model)
             .sessionStore(cluster.sessionStore())
             .leaseManager(cluster.leaseManager())
             .controlPlane(cluster.controlPlane())
             .turnStore(cluster.turnStore())
             .toolExecutionJournal(cluster.toolExecutionJournal())
             .approvalStore(cluster.approvalStore())
             .sessionAccessPolicy(SessionAccessPolicy.TENANT_ISOLATED)
             .approvalMode(ApprovalMode.SUSPEND)
             .permissionPolicy(PermissionPolicy.failClosed()
                     .allow("lookup_order", "charge_card")
                     .requireApproval("refund_order")
                     .build())
             .toolsFrom(new BillingOpsTools())
             .build();
     DurableTurnRuntime durableRuntime = DurableTurnRuntime.builder(runtime)
             .reconciliationPolicy((operator, turn, unknownEffect, resolution) ->
                     operator.roles().contains("OPS_ADMIN")
                             && operator.tenantId().equals(turn.tenantId()))
             .maxConcurrentTurns(16)
             .build()) {

    Principal caller = Principal.of("alice", "acme-corp");
    TurnRecord submitted = durableRuntime.submit(caller, TurnSubmission.builder("order-777", "Charge ORD-777 $45")
            .idempotencyKey("charge-ord-777-v1")
            .build());

    // Suppose the worker crashes mid-charge_card -> turn parks in SUSPENDED_UNKNOWN_EFFECT
    TurnRecord current = durableRuntime.getTurn(caller, submitted.turnId()).orElseThrow();
    if (current.status() == TurnStatus.SUSPENDED_UNKNOWN_EFFECT) {
        Principal opsAdmin = new Principal("sre-1", "acme-corp", java.util.Set.of("OPS_ADMIN"));
        List<UnknownEffectInfo> effects = durableRuntime.listUnknownEffects(opsAdmin, current.turnId());
        for (UnknownEffectInfo effect : effects) {
            // Query paymentGateway ledger using effect.durableIdempotencyKey()
            String verifiedReceipt = paymentGateway.findReceiptByIdempotencyKey(effect.durableIdempotencyKey());
            ReconciliationResolution resolution = verifiedReceipt != null
                    ? ReconciliationResolution.supplyResult(
                            JournalResultPayload.fromToolResult(
                                    ToolResult.ok("{\"charged\":true,\"receipt\":\"" + verifiedReceipt + "\"}"), null),
                            "Verified existing ledger charge")
                    : ReconciliationResolution.allowRetry("Confirmed absent in payment ledger");
            durableRuntime.reconcileUnknownEffect(opsAdmin, current.turnId(), effect.invocationId(), resolution);
        }
    }

    TurnRecord completed = durableRuntime.awaitCompletion(caller, submitted.turnId(), Duration.ofSeconds(30));
}
```

---

## Recipe 2: Governed Enterprise SaaS Copilot

Combines `ToolContextKey`, dynamic `ToolProvider`, input PII redaction, streaming output secret masking, tenant quotas, artifact spill + slice reading, cross-session memory, RAG citations, and structured `PlanToolkit`.

```java
import dev.openhusky.cluster.jdbc.JdbcCluster;
import dev.openhusky.core.artifact.*;
import dev.openhusky.core.guardrail.*;
import dev.openhusky.core.interceptor.OutputOffloadToolInterceptor;
import dev.openhusky.core.knowledge.*;
import dev.openhusky.core.memory.*;
import dev.openhusky.core.plan.PlanToolkit;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.quota.InMemoryTenantQuotaPolicy;
import dev.openhusky.core.runtime.*;
import dev.openhusky.core.tool.*;

public static final ToolContextKey<String> DEPLOY_REGION =
        ToolContextKey.of("deployRegion", String.class, "us-east-1");

InMemoryTenantQuotaPolicy quota = InMemoryTenantQuotaPolicy.builder()
        .maxConcurrentRuns(4)
        .requestsPerMinute(60)
        .tokensPerMinute(100_000)
        .maxDailyCostUsd(10.0)
        .build();

KnowledgeRetriever retriever = req -> knowledgeIndex.search(
        req.principal().tenantId(), req.query(), req.topK(), req.filters());

try (JdbcCluster cluster = JdbcCluster.builder(dataSource).build();
     AgentRuntime runtime = AgentRuntime.builder()
             .llmClient(llmClient)
             .model(model)
             .sessionStore(cluster.sessionStore())
             .leaseManager(cluster.leaseManager())
             .controlPlane(cluster.controlPlane())
             .systemPrompt("You are an enterprise cloud operations copilot.\n" + PlanToolkit.guidance())
             .quotaPolicy(quota)
             .inputGuardrail(RegexPiiGuardrail.builder().mode(RegexPiiGuardrail.Mode.REDACT).build())
             .outputStreamGuardrail(KeywordBlocklistGuardrail.builder()
                     .keywords("INTERNAL_SECRET", "PROD_MASTER_KEY")
                     .mode(KeywordBlocklistGuardrail.Mode.MASK)
                     .maskText("[REDACTED]")
                     .build())
             .tools(PlanToolkit.tools())
             .tools(ArtifactToolkit.tools(cluster.artifactStore()))
             .tools(MemoryToolkit.tools(cluster.memoryStore()))
             .tool(KnowledgeToolkit.builder(retriever)
                     .allowedFilterKeys(Set.of("region", "tier"))
                     .build().tool())
             .toolInterceptor(OutputOffloadToolInterceptor.spillingTo(cluster.artifactStore(), 16_384))
             .permissionPolicy(PermissionPolicy.failClosed()
                     .allow(PlanToolkit.TOOL_UPDATE_PLAN, KnowledgeToolkit.DEFAULT_TOOL_NAME,
                            MemoryToolkit.TOOL_REMEMBER, MemoryToolkit.TOOL_RECALL,
                            ArtifactToolkit.TOOL_READ_ARTIFACT, ArtifactToolkit.TOOL_LIST_ARTIFACTS)
                     .build())
             .build()) {

    AgentSession session = runtime.openSession("ops-42", Principal.of("alice", "acme-corp"));
    RunResult res = session.prompt(
            "Audit our DR posture and save my primary region preference.",
            RunOptions.builder().toolAttribute(DEPLOY_REGION, "eu-central-1").build(),
            event -> {
                if (event instanceof AgentEvent.ToolCallFinished tf) {
                    List<Citation> citations = Citation.extractFromDetails(tf.details());
                    // Forward citations to frontend UI
                }
            });
}
```

---

## Recipe 3: Triage → Billing Handoff with Cross-Pod `SUSPEND` HITL

Frontline `triage` transfers seamlessly to `billing` inside the **same session** (`ProfileChangeEntry`, 0 extra DDL). When `billing` invokes `issue_refund`, the runtime suspends on Pod A, releases its lease, and resumes cleanly on Pod B with edited approval arguments.

```java
AgentProfile triage = AgentProfile.builder("triage")
        .displayName("Frontline Triage")
        .description("Routes customer requests to billing or technical specialists.")
        .systemPrompt("Classify the customer request and call transfer_to_billing when billing action is needed.")
        .handoffTarget("billing")
        .build();

AgentProfile billing = AgentProfile.builder("billing")
        .displayName("Billing Specialist")
        .description("Inspects invoices and issues approved refunds.")
        .systemPrompt("Verify the invoice via lookup_invoice before calling issue_refund.")
        .toolsFrom(new BillingTools()) // lookup_invoice (readOnly), issue_refund (write)
        .handoffTarget("triage")
        .sticky(true)
        .build();

try (JdbcCluster cluster = JdbcCluster.builder(dataSource).build();
     AgentRuntime runtime = AgentRuntime.builder()
             .llmClient(llmClient)
             .model(model)
             .sessionStore(cluster.sessionStore())
             .leaseManager(cluster.leaseManager())
             .controlPlane(cluster.controlPlane())
             .approvalMode(ApprovalMode.SUSPEND)
             .profiles(List.of(triage, billing))
             .defaultProfileId("triage")
             .maxHandoffsPerRun(4)
             .permissionPolicy(PermissionPolicy.failClosed()
                     .allow("transfer_to_billing", "transfer_to_triage", "lookup_invoice")
                     .requireApproval("issue_refund")
                     .build())
             .build()) {

    // --- Pod A: Initial customer request ---
    Principal customer = Principal.of("cust-900", "acme-corp");
    RunResult suspended = runtime.openSession("ticket-88", customer)
            .prompt("Invoice INV-88 charged me twice ($450). Please refund it.");

    if (suspended.terminationReason() == RunTerminationReason.SUSPENDED_WAITING_APPROVAL) {
        String approvalId = suspended.pendingApproval().orElseThrow().approvalId();
        // Notify finance manager in Slack/Web UI; Pod A thread & lease are already freed!

        // --- Pod B (minutes later): Finance manager approves with adjusted amount ---
        RunResult finalRes = runtime.openSession("ticket-88", customer)
                .resumeApproval(approvalId, ApprovalDecision.approveOnceWithModifiedArgs(
                        Map.of("invoiceId", "INV-88", "amountUsd", 450.00, "approvedBy", "fin-lead")));
    }
}
```

> **Tip:** `JdbcCluster` wires `sessionStore` with `leaseManager.fencingGuard()` automatically. If you assemble individual store builders manually for per-store tuning, always attach `.fencingGuard(leaseManager.fencingGuard())` to `JdbcSessionStore`.

---

## Recipe 4: Isolated Parallel Research & Critique Loop (`openhusky-flow`)

Fans out two analyst agents concurrently on isolated child sessions (`<=128` chars), routes by risk score, and runs a bounded 3-iteration refinement loop — with zero extra framework dependencies.

```java
import dev.openhusky.flow.*;

FlowNode parallelResearch = Flows.parallelBuilder("parallel_research")
        .failurePolicy(FailurePolicy.FAIL_FAST)
        .branch(Flows.agent("billing_analyst", billingRuntime)
                .inputTemplate("Verify duplicate charges for {{ticket}}")
                .outputKey("billingEvidence")
                .build())
        .branch(Flows.agent("fraud_analyst", fraudRuntime)
                .inputTemplate("Check payment gateway anomalies for {{ticket}}")
                .outputKey("riskReport")
                .build())
        .build();

FlowNode draftAndCritique = Flows.loop(
        "critique_loop",
        Flows.sequential("draft_critique_step",
                Flows.agent("drafter", drafterRuntime)
                        .inputTemplate("Draft refund memo (iter {{loopIteration}}): {{billingEvidence}} / {{riskReport}}")
                        .outputKey("memo")
                        .build(),
                Flows.agent("critic", criticRuntime)
                        .inputTemplate("Reply PASS or REVISE with feedback for:\n{{memo}}")
                        .outputKey("verdict")
                        .build()),
        ctx -> !ctx.getString("verdict").startsWith("PASS"),
        3
);

FlowNode pipeline = Flows.sequential("dispute_flow",
        Flows.step("normalize", "ticket", ctx -> ctx.input().trim().toUpperCase()),
        parallelResearch,
        Flows.route("risk_router",
                ctx -> ctx.getString("riskReport").contains("HIGH") ? "HIGH" : "LOW",
                Map.of("HIGH", draftAndCritique, "LOW", autoApproveNode),
                autoApproveNode)
);

FlowResult result = Flows.run(pipeline, FlowContext.builder("dispute-88")
        .principal(Principal.of("ops-1", "acme-corp"))
        .input("INV-2026-88")
        .build());
```

---

## Recipe 5: Offline CI Regression Gate (`EvalSet` + `LlmJudgeGrader` + HTML Diff)

Runs in JUnit 5 or GitHub Actions to catch tool-call regressions, state bugs, and quality drops before merging prompt or model changes:

```java
import dev.openhusky.eval.*;

@Test
void ciRegressionGateMustHaveZeroRegressions() {
    EvalSet suite = EvalSetLoader.fromResource("evals/refund-regression.json");

    EvalSetReport baseline = EvalSetRunner.builder(buildBaselineRuntime())
            .judge(judgeClient, judgeModel)
            .candidateLabel("main-baseline")
            .build()
            .run(suite);

    EvalSetReport candidate = EvalSetRunner.builder(buildCandidateRuntime())
            .judge(judgeClient, judgeModel)
            .candidateLabel("pr-candidate")
            .build()
            .run(suite);

    EvalSetDiff diff = EvalSetDiff.compute(baseline, candidate, EvalSetDiff.GateMode.PASS_POWER_K);
    HtmlEvalReportRenderer.writeDiff(Path.of("target/eval-diff.html"), baseline, candidate);

    assertFalse(diff.hasRegressions(),
            () -> "Regressions detected: " + diff.regressions() + " (see target/eval-diff.html)");
}
```

---

## Recipe 6: Expose Java `@Tool`s & `AgentRuntime` to Claude Code / Cursor via MCP

Turn your existing Java domain services and specialist agents into a compliant MCP `2025-11-25` server over Streamable HTTP or stdio in ~25 lines:

```java
import dev.openhusky.mcp.server.*;

McpServer mcpServer = McpServer.builder()
        .serverInfo("acme-platform-mcp", "0.7.2")
        .instructions("Use catalog tools for SKU lookups and pricing_advisor for volume quotes.")
        .toolsFrom(new CatalogTools())
        .agentTool("pricing_advisor", "Consult Acme's enterprise pricing agent.", pricingRuntime)
        .resource(McpServerResource.text(
                "runbook://sla/tier1", "Tier-1 SLA", "Enterprise SLA terms",
                "text/markdown", () -> Files.readString(Path.of("docs/sla.md"))))
        .permissionPolicy(PermissionPolicy.failClosed()
                .allow("lookup_sku", "pricing_advisor")
                .build())
        .stateless(true)
        .build();

// Option A: Streamable HTTP (for remote IDE clients / Kubernetes)
try (McpHttpServer server = McpHttpServer.builder(mcpServer)
        .host("127.0.0.1")
        .port(8088)
        .start()) {
    System.err.println("MCP HTTP ready at " + server.endpointUrl());
    Thread.currentThread().join();
}

// Option B: Stdio (for local Claude Code / Cursor mcpServers config)
// try (StdioMcpServerTransport stdio = StdioMcpServerTransport.builder(mcpServer).build()) {
//     stdio.runBlocking();
// }
```

Register in Claude Code / Cursor (`mcp.json`):
```json
{
  "mcpServers": {
    "acme-platform": {
      "url": "http://127.0.0.1:8088/mcp"
    }
  }
}
```

## Next Steps

- [Durable End-to-End Demo](/durable/demo) — Run `DurableOrderRefundDemoServer` to test crash recovery and reconciliation over HTTP/SSE.
- [Production Handbook](/manual/production-handbook) — Deploy these recipes on Kubernetes with Flyway `V1–V5`, graceful drain, and Prometheus alerts.
- [Testing & Troubleshooting Manual](/manual/testing-and-troubleshooting) — Offline test harnesses and full error taxonomy.
