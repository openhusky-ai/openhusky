package dev.openhusky.core.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolDiscoveryConfig;
import dev.openhusky.core.tool.ToolSearchRequest;
import dev.openhusky.core.tool.ToolDiscoveryConfig.Exposure;
import dev.openhusky.core.tool.ToolResult;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Fixed 500-tool progressive discovery benchmark (RFC-032 §5).
 *
 * <p>Measures compact JSON UTF-8 bytes for tools + catalog appendix (not provider token counts,
 * cache hit rates, or end-to-end latency, which require live provider credentials).</p>
 */
class ToolDiscoveryBenchmarkTest {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();
    private static final ModelSpec MODEL = ModelSpec.custom("gpt-4o-mini", 128_000, 4_096);
    private static final Principal USER = Principal.of("bench-user", "bench-tenant");

    private record QueryCase(String query, String expectedTool) {
    }

    @Test
    void benchmark500LowFrequencyTools() throws Exception {
        List<AgentTool> tools = build500ToolCorpus();
        assertEquals(500, tools.size());

        List<QueryCase> queries = List.of(
                // English queries (12)
                new QueryCase("github pull request create", "github_create_pull_request"),
                new QueryCase("github list issues", "github_list_issues"),
                new QueryCase("stripe create refund", "stripe_create_refund"),
                new QueryCase("stripe invoice payment", "stripe_get_invoice"),
                new QueryCase("slack channel message send", "slack_send_message"),
                new QueryCase("jira sprint ticket create", "jira_create_ticket"),
                new QueryCase("aws s3 bucket upload", "aws_s3_upload_object"),
                new QueryCase("datadog latency metrics query", "datadog_query_metrics"),
                new QueryCase("postgres backup snapshot", "postgres_create_snapshot"),
                new QueryCase("email newsletter campaign send", "mail_send_campaign"),
                new QueryCase("kubernetes pod restart", "k8s_restart_pod"),
                new QueryCase("zendesk support escalate", "zendesk_escalate_ticket"),
                // Chinese queries (12)
                new QueryCase("创建拉取请求", "github_create_pull_request"),
                new QueryCase("退款处理", "stripe_create_refund"),
                new QueryCase("发送频道消息", "slack_send_message"),
                new QueryCase("查询指标延迟", "datadog_query_metrics"),
                new QueryCase("数据库快照备份", "postgres_create_snapshot"),
                new QueryCase("重启容器", "k8s_restart_pod"),
                new QueryCase("升级客服工单", "zendesk_escalate_ticket"),
                new QueryCase("上传对象存储", "aws_s3_upload_object"),
                new QueryCase("创建冲刺任务", "jira_create_ticket"),
                new QueryCase("查询订单物流", "logistics_track_shipment"),
                new QueryCase("导出财务报表", "finance_export_ledger"),
                new QueryCase("审批采购申请", "erp_approve_purchase_order")
        );
        assertTrue(queries.size() >= 20);

        List<ToolDiscoveryIndex.Candidate> candidates = new ArrayList<>(tools.size());
        for (int i = 0; i < tools.size(); i++) {
            AgentTool t = tools.get(i);
            String group = t.spec().name().substring(0, t.spec().name().indexOf('_'));
            candidates.add(new ToolDiscoveryIndex.Candidate(t, Exposure.deferred(group), i));
        }

        var bm25 = ToolDiscoveryConfig.defaults().searchStrategy();
        var projected = ToolDiscoveryIndex.toSearchCandidates(candidates, Map.of());
        int hits = 0;
        for (QueryCase qc : queries) {
            List<String> top8 = bm25.search(new ToolSearchRequest(qc.query(), 8, projected, USER, "bench", null));
            if (top8.contains(qc.expectedTool())) {
                hits++;
            }
        }
        double hitRate = (double) hits / queries.size();
        System.out.printf("RFC-032 Benchmark [500 tools, %d queries]: Top-8 hit rate = %d/%d (%.1f%%)%n",
                queries.size(), hits, queries.size(), hitRate * 100.0);
        assertTrue(hitRate >= 0.95, "Expected Top-8 hit rate >= 95%, got " + (hitRate * 100.0) + "%");

        // Compare full vs progressive on the same task: find & call stripe_create_refund
        ToolDiscoveryConfig cfg = ToolDiscoveryConfig.builder()
                .classifier(t -> {
                    String n = t.spec().name();
                    String group = n.substring(0, n.indexOf('_'));
                    return Exposure.deferred(group);
                })
                .build();

        // Full mode
        List<ChatRequest> fullRequests = new CopyOnWriteArrayList<>();
        AtomicInteger fullBizCalls = new AtomicInteger();
        List<AgentTool> fullTools = wrapCounter(tools, "stripe_create_refund", fullBizCalls);
        try (AgentRuntime fullRt = AgentRuntime.builder()
                .model(MODEL)
                .provider((req, s, k) -> {
                    fullRequests.add(req);
                    if (fullRequests.size() == 1) {
                        return toolCall("c1", "stripe_create_refund", "{\"targetId\":\"ch_1\",\"reason\":\"dup\"}");
                    }
                    return text("refunded");
                })
                .systemPrompt("Assistant")
                .tools(fullTools)
                .contextStrategy(dev.openhusky.core.context.ContextPipeline.none())
                .permissionPolicy(PermissionPolicy.allowAll())
                .build()) {
            fullRt.openSession("bench-full", USER).prompt("refund charge ch_1");
        }

        // Progressive mode
        List<ChatRequest> progRequests = new CopyOnWriteArrayList<>();
        AtomicInteger progBizCalls = new AtomicInteger();
        List<AgentTool> progTools = wrapCounter(tools, "stripe_create_refund", progBizCalls);
        try (AgentRuntime progRt = AgentRuntime.builder()
                .model(MODEL)
                .provider((req, s, k) -> {
                    progRequests.add(req);
                    if (progRequests.size() == 1) {
                        return toolCall("c1", "search_tools", "{\"query\":\"stripe create refund\",\"limit\":4}");
                    }
                    if (progRequests.size() == 2) {
                        return toolCall("c2", "stripe_create_refund", "{\"targetId\":\"ch_1\",\"reason\":\"dup\"}");
                    }
                    return text("refunded");
                })
                .systemPrompt("Assistant")
                .tools(progTools)
                .contextStrategy(dev.openhusky.core.context.ContextPipeline.none())
                .permissionPolicy(PermissionPolicy.allowAll())
                .toolDiscovery(cfg)
                .build()) {
            progRt.openSession("bench-prog", USER).prompt("refund charge ch_1");
        }

        assertEquals(2, fullRequests.size());
        assertEquals(3, progRequests.size());
        assertEquals(500, fullRequests.get(0).tools().size());
        assertEquals(List.of("search_tools"), progRequests.get(0).tools().stream().map(ToolSpec::name).toList());
        assertTrue(progRequests.get(1).tools().stream().anyMatch(t -> t.name().equals("stripe_create_refund")));
        assertEquals(1, fullBizCalls.get());
        assertEquals(1, progBizCalls.get());

        int fullFirstTurnBytes = payloadBytes(fullRequests.get(0));
        int progFirstTurnBytes = payloadBytes(progRequests.get(0));
        int progPostHitBytes = payloadBytes(progRequests.get(1));
        double reduction = 1.0 - ((double) progFirstTurnBytes / fullFirstTurnBytes);

        System.out.printf("RFC-032 Benchmark [500 tools payload bytes]: full_round1=%d, prog_round1=%d (%.1f%% reduction), "
                        + "prog_post_hit=%d, full_rounds=%d, prog_rounds=%d%n",
                fullFirstTurnBytes, progFirstTurnBytes, reduction * 100.0,
                progPostHitBytes, fullRequests.size(), progRequests.size());
        assertTrue(reduction >= 0.80,
                String.format("Expected >= 80%% first-turn byte reduction, got %.1f%%", reduction * 100.0));
    }

    private static int payloadBytes(ChatRequest req) throws Exception {
        int toolBytes = MAPPER.writeValueAsBytes(req.tools()).length;
        int sysBytes = req.systemPrompt().getBytes(StandardCharsets.UTF_8).length;
        return toolBytes + sysBytes;
    }

    static List<AgentTool> build500ToolCorpus() {
        List<AgentTool> result = new ArrayList<>(500);
        // 15 anchor domain tools (real English + Chinese descriptions)
        Map<String, String> anchors = new LinkedHashMap<>();
        anchors.put("github_create_pull_request", "Create a GitHub pull request 创建拉取请求 for a repository branch");
        anchors.put("github_list_issues", "List GitHub repository issues 查询仓库问题列表 with status filters");
        anchors.put("stripe_create_refund", "Create a Stripe refund 退款处理 for an existing payment charge");
        anchors.put("stripe_get_invoice", "Fetch Stripe invoice payment details 查询发票支付详情");
        anchors.put("slack_send_message", "Send a message to a Slack channel 发送频道消息 with optional thread");
        anchors.put("jira_create_ticket", "Create a Jira sprint ticket 创建冲刺任务 with priority and assignee");
        anchors.put("aws_s3_upload_object", "Upload an object file to an AWS S3 bucket 上传对象存储");
        anchors.put("datadog_query_metrics", "Query Datadog latency and error metrics 查询指标延迟");
        anchors.put("postgres_create_snapshot", "Create a PostgreSQL backup snapshot 数据库快照备份");
        anchors.put("mail_send_campaign", "Send an email newsletter campaign 发送营销邮件活动");
        anchors.put("k8s_restart_pod", "Restart a Kubernetes pod container 重启容器");
        anchors.put("zendesk_escalate_ticket", "Escalate a Zendesk support ticket 升级客服工单");
        anchors.put("logistics_track_shipment", "Track order shipment status 查询订单物流轨迹");
        anchors.put("finance_export_ledger", "Export finance ledger report 导出财务报表");
        anchors.put("erp_approve_purchase_order", "Approve an ERP purchase order 审批采购申请");

        for (Map.Entry<String, String> entry : anchors.entrySet()) {
            result.add(richTool(entry.getKey(), entry.getValue()));
        }

        // 485 low-frequency filler tools across 25 groups with realistic parameter schemas
        String[] groups = {
                "crm", "hr", "wiki", "docs", "billing", "cdn", "dns", "iam", "vault", "queue",
                "search", "video", "audio", "analytics", "feature", "webhook", "audit", "backup", "cache", "ci",
                "deploy", "env", "flag", "notify", "report"
        };
        String[] verbs = {"get", "list", "create", "update", "delete", "sync", "verify", "archive", "export", "import"};
        int idx = 0;
        while (result.size() < 500) {
            String g = groups[idx % groups.length];
            String v = verbs[(idx / groups.length) % verbs.length];
            String name = g + "_" + v + "_resource_" + idx;
            String desc = "Perform " + v + " operation on " + g + " resource #" + idx + " with structured parameters";
            result.add(richTool(name, desc));
            idx++;
        }
        return result;
    }

    static AgentTool richTool(String name, String description) {
        ObjectNode schema = MAPPER.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");
        props.putObject("targetId").put("type", "string").put("description", "Unique resource identifier for " + name);
        props.putObject("reason").put("type", "string").put("description", "Audit reason or summary note");
        props.putObject("dryRun").put("type", "boolean").put("description", "Whether to simulate without side effects");
        props.putObject("limit").put("type", "integer").put("description", "Maximum number of records to process");
        ObjectNode meta = props.putObject("metadata");
        meta.put("type", "object");
        meta.put("description", "Optional key-value metadata tags");
        schema.putArray("required").add("targetId");
        ToolSpec spec = new ToolSpec(name, description, schema);
        return new AgentTool() {
            @Override
            public ToolSpec spec() {
                return spec;
            }

            @Override
            public boolean readOnly() {
                return true;
            }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                return ToolResult.ok("executed:" + name);
            }
        };
    }

    static List<AgentTool> wrapCounter(List<AgentTool> tools, String targetName, AtomicInteger counter) {
        List<AgentTool> out = new ArrayList<>(tools.size());
        for (AgentTool t : tools) {
            if (targetName.equals(t.spec().name())) {
                out.add(new AgentTool() {
                    @Override
                    public ToolSpec spec() {
                        return t.spec();
                    }

                    @Override
                    public boolean readOnly() {
                        return t.readOnly();
                    }

                    @Override
                    public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                        counter.incrementAndGet();
                        return t.execute(context, arguments);
                    }
                });
            } else {
                out.add(t);
            }
        }
        return out;
    }

    static ChatResponse toolCall(String id, String name, String argsJson) {
        return new ChatResponse(
                new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock(id, name, argsJson)),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
    }

    static ChatResponse text(String text) {
        return new ChatResponse(
                new Message.AssistantMessage(
                        List.of(new ContentBlock.TextBlock(text)),
                        StopReason.END_TURN, TokenUsage.ZERO, Map.of()),
                StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
    }
}
