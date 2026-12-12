# 端到端场景配方

本手册提供 5 套经过源码核实的完整架构配方，覆盖企业多租户助手、同会话 Handoff + 跨 Pod 挂起审批、隔离并行研究与评审 Flow、CI 评测回归门禁以及纯 JDK MCP Server 对接 Claude Code / Cursor。所有示例均为纯 Java 17+，可直接照搬落地。

---

## 配方一：企业多租户运维助手（全量内核能力组合）

将动态 `ToolProvider`、`ToolContextKey`、输入/流式输出护栏、租户配额、产物溢出、长期记忆、带引用 RAG 与 `PlanToolkit` 组装为单一高可靠助手（完整离线可运行版见 `EnterpriseAssistantExample`）：

```java
public static final ToolContextKey<String> DEPLOY_REGION =
        ToolContextKey.of("deployRegion", String.class, "us-east-1");

InMemoryArtifactStore artifactStore = InMemoryArtifactStore.create();
InMemoryMemoryStore memoryStore = InMemoryMemoryStore.create();

InMemoryTenantQuotaPolicy quotaPolicy = InMemoryTenantQuotaPolicy.builder()
        .maxConcurrentRuns(4)
        .requestsPerMinute(60)
        .tokensPerMinute(100_000)
        .maxDailyCostUsd(10.0)
        .build();

// 仅在计划创建后才按部署区域动态暴露区域巡检工具
ToolProvider dynamicRegionTools = ctx -> {
    String region = ctx.require(DEPLOY_REGION);
    int rev = ctx.stateValue(PlanToolkit.STATE_NAMESPACE, "revision", Number.class)
            .map(Number::intValue).orElse(0);
    return rev < 1 ? List.of() : List.of(createRegionHealthTool(region));
};

AgentRuntime runtime = AgentRuntime.builder()
        .provider(provider)
        .model(model)
        .systemPrompt("你是企业云运维助手。\n" + PlanToolkit.guidance())
        .sessionStore(sessionStore)
        .quotaPolicy(quotaPolicy)
        .inputGuardrail(RegexPiiGuardrail.builder().mode(RegexPiiGuardrail.Mode.REDACT).build())
        .outputStreamGuardrail(KeywordBlocklistGuardrail.builder()
                .keyword("INTERNAL_SECRET_99")
                .mode(KeywordBlocklistGuardrail.Mode.MASK)
                .maskText("[MASKED]")
                .build())
        .tools(PlanToolkit.tools())
        .tools(ArtifactToolkit.tools(artifactStore))
        .tools(MemoryToolkit.tools(memoryStore))
        .tool(KnowledgeToolkit.tool(tenantKnowledgeRetriever))
        .toolProvider(dynamicRegionTools)
        .toolInterceptor(OutputOffloadToolInterceptor.spillingTo(artifactStore, 4_000))
        .permissionPolicy(PermissionPolicy.failClosed()
                .allow(
                        PlanToolkit.TOOL_UPDATE_PLAN,
                        KnowledgeToolkit.DEFAULT_TOOL_NAME,
                        MemoryToolkit.TOOL_REMEMBER,
                        MemoryToolkit.TOOL_RECALL,
                        ArtifactToolkit.TOOL_READ_ARTIFACT,
                        ArtifactToolkit.TOOL_LIST_ARTIFACTS,
                        "region_health_check"
                ).build())
        .build();
```

---

## 配方二：Triage → Billing 同会话 Handoff + 跨 Pod 挂起退款审批

一线分诊零复述转接账单专家；账单专家触发高危退款时进入 `SUSPEND` 挂起态并释放 Pod 线程，主管在审批后台通过并**将退款金额改写为审定额度**后，任意 Pod 无缝续跑：

```java
AgentProfile triage = AgentProfile.builder("triage")
        .displayName("一线分诊")
        .description("快速分类客户问题并转交对应专家")
        .systemPrompt("识别账单争议并立即调用 transfer_to_billing。")
        .handoffTargets("billing")
        .build();

AgentProfile billing = AgentProfile.builder("billing")
        .displayName("账单专家")
        .description("核查重复扣款并发起退款")
        .systemPrompt("先查账单，确认后调用 issue_refund。")
        .tool(lookupInvoiceTool)
        .tool(issueRefundTool)
        .handoffTarget("triage")
        .build();

try (JdbcCluster cluster = JdbcCluster.builder(dataSource).build();
     AgentRuntime runtime = AgentRuntime.builder()
             .provider(provider)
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

    // Pod A：发起对话，triage -> billing 后在 issue_refund 处挂起
    AgentSession sessionOnPodA = runtime.openSession("ticket-88", caller);
    RunResult suspended = sessionOnPodA.prompt("发票 INV-88 重复扣了 $450，请退回。");
    if (suspended.terminationReason() == RunTerminationReason.SUSPENDED_WAITING_APPROVAL) {
        String approvalId = suspended.pendingApproval().orElseThrow().approvalId();
        notifyFinanceApprover(approvalId, suspended.pendingApproval().orElseThrow());

        // Pod B（任意副本）：财务主管批准并将金额调整为 $400，无缝断点续跑
        AgentSession sessionOnPodB = runtime.openSession("ticket-88", caller);
        RunResult resumed = sessionOnPodB.resumeApproval(
                approvalId,
                ApprovalDecision.approveOnceWithModifiedArgs(Map.of(
                        "invoiceId", "INV-88",
                        "amountUsd", 400.00
                ))
        );
    }
}
```

> **提示：** `JdbcCluster` 会自动将 `leaseManager.fencingGuard()` 绑定到 `JdbcSessionStore` 并对齐表前缀与方言；如需按单组件做高级参数调优，仍可独立使用各组件 `Builder`（手动组合时请务必保留 `.fencingGuard(leaseManager.fencingGuard())`）。

---

## 配方三：隔离并行研究 + 风险路由 + 有界评审循环 Flow

使用 `openhusky-flow` 编排“工单标准化 → 账单/风控双分支隔离并行分析 → 高风险进入最多 3 轮起草评审循环，低风险自动通过”（完整版见 `MultiAgentHandoffAndFlowExample`）：

```java
FlowNode parallelAnalysis = Flows.parallel(
        "parallel_analysis",
        FailurePolicy.FAIL_FAST,
        Flows.agent("billing_analyst", billingRuntime)
                .inputTemplate("核查工单账单证据：{{normalizedTicket}}")
                .outputKey("billingSummary")
                .build(),
        Flows.agent("risk_analyst", riskRuntime)
                .inputTemplate("评估交易风控异常：{{normalizedTicket}}")
                .outputKey("riskAssessment")
                .build()
);

FlowNode highRiskLoop = Flows.loop(
        "escalation_refinement_loop",
        Flows.sequential(
                "draft_and_critique",
                Flows.agent("drafter", drafterRuntime)
                        .inputTemplate("第 {{loopIteration}} 轮方案起草：{{billingSummary}} / {{riskAssessment}}")
                        .outputKey("resolutionDraft")
                        .build(),
                Flows.agent("reviewer", reviewerRuntime)
                        .inputTemplate("评审方案是否合规，返回 PASS 或修改意见：{{resolutionDraft}}")
                        .outputKey("reviewResult")
                        .build()
        ),
        ctx -> !String.valueOf(ctx.getString("reviewResult")).contains("PASS"),
        3 // 硬上限：最多 3 轮
);

FlowNode rootFlow = Flows.sequential(
        "dispute_resolution_pipeline",
        Flows.step("normalize_ticket", "normalizedTicket", ctx -> ctx.input().trim().toUpperCase()),
        parallelAnalysis,
        Flows.route(
                "risk_router",
                ctx -> String.valueOf(ctx.getString("riskAssessment")).contains("HIGH") ? "HIGH" : "LOW",
                Map.of(
                        "HIGH", highRiskLoop,
                        "LOW", Flows.step("auto_approve", "resolutionDraft",
                                ctx -> "自动放行标准退款：" + ctx.getString("billingSummary"))
                ),
                null
        )
);

FlowResult result = Flows.run(rootFlow, FlowContext.builder("flow-88")
        .input("inv-2026-88")
        .principal(caller)
        .build());
```

---

## 配方四：CI 持续回归门禁（`EvalSet` + 3 票 LLM Judge + HTML A/B Diff）

在 JUnit 5 测试中对比上线前的 Baseline 与 Candidate，先跑零成本确定性断言，再跑 3 票多数投票 LLM Judge，产出单文件离线 HTML Diff 报告并在检测到任何退化时阻断合并（完整版见 `DevUiAndEvalLoopExample`）：

```java
@Test
void candidateMustNotRegressAgainstBaseline() {
    EvalSet suite = EvalSetLoader.fromResource("evals/refund-regression.json");

    EvalSetReport baseline = EvalSetRunner.builder(buildRuntime("v1-prompt"))
            .judge(judgeClient, judgeModel)
            .candidateLabel("v1-baseline")
            .build()
            .run(suite);

    EvalSetReport candidate = EvalSetRunner.builder(buildRuntime("v2-prompt"))
            .judge(judgeClient, judgeModel)
            .candidateLabel("v2-candidate")
            .build()
            .run(suite);

    EvalSetDiff diff = EvalSetDiff.compute(baseline, candidate);
    HtmlEvalReportRenderer.writeDiff(Path.of("target/eval-reports/refund-diff.html"), baseline, candidate);

    assertTrue(diff.regressions().isEmpty(),
            () -> "发现评测退化用例: " + diff.regressions());
}
```

---

## 配方五：通过纯 JDK MCP Server 把 Java 工具与 Agent 暴露给 Claude Code / Cursor

无需 Node.js、无需 Spring、无需 Servlet 容器，用纯 JDK 将内部 Java 业务逻辑、嵌入式专家 Agent、只读 Runbook 资源与 Prompt 模板直接暴露给 Claude Code / Cursor：

```java
McpServer server = McpServer.builder()
        .serverInfo("acme-platform-mcp", "0.7.1")
        .instructions("使用 lookup_sku 查询商品，使用 pricing_advisor 咨询折扣策略。")
        .toolsFrom(new CatalogMcpTools())
        .agentTool("pricing_advisor", "咨询内置企业定价专家 Agent", advisorRuntime)
        .resource(McpServerResource.text(
                "runbook://sla/tier1", "Tier-1 SLA", "核心 SLA 政策", "text/markdown",
                () -> "# Tier-1 SLA\n- Uptime: 99.99%\n"))
        .permissionPolicy(PermissionPolicy.failClosed()
                .allow("lookup_sku", "pricing_advisor")
                .build())
        .stateless(true)
        .build();

// 方式 1：Streamable HTTP 远程服务（供团队共享或远端 IDE 连接）
McpHttpServer http = McpHttpServer.builder(server)
        .host("127.0.0.1")
        .port(8088)
        .principalResolver(exchange -> resolveBearerPrincipal(exchange))
        .start();

// 方式 2：Stdio 本地子进程（配置到 Claude Code / Cursor 的 mcpServers）
// new StdioMcpServerTransport(server).serve();
```

在 Claude Code / Cursor 的 MCP 配置中即可直接接入：

```json
{
  "mcpServers": {
    "acme-platform": {
      "type": "http",
      "url": "http://127.0.0.1:8088/mcp",
      "headers": {
        "Authorization": "Bearer ${ACME_MCP_TOKEN}"
      }
    }
  }
}
```

## 下一步

- [生产部署与运维手册](/zh/manual/production-handbook) — 上线前的数据库迁移、停机排空、监控指标与成本调优指南
- [示例项目与 Harness 工作台](/zh/manual/examples-and-harness) — 一键运行以上配方对应的仓库源码示例
