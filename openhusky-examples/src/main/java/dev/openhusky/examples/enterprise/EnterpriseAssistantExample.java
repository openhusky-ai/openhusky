package dev.openhusky.examples.enterprise;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.StreamEvent;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.artifact.ArtifactMetadata;
import dev.openhusky.core.artifact.ArtifactScope;
import dev.openhusky.core.artifact.ArtifactToolkit;
import dev.openhusky.core.artifact.InMemoryArtifactStore;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.guardrail.KeywordBlocklistGuardrail;
import dev.openhusky.core.guardrail.RegexPiiGuardrail;
import dev.openhusky.core.interceptor.OutputOffloadToolInterceptor;
import dev.openhusky.core.knowledge.Citation;
import dev.openhusky.core.knowledge.KnowledgeChunk;
import dev.openhusky.core.knowledge.KnowledgeRetriever;
import dev.openhusky.core.knowledge.KnowledgeToolkit;
import dev.openhusky.core.memory.InMemoryMemoryStore;
import dev.openhusky.core.memory.MemoryRecord;
import dev.openhusky.core.memory.MemoryScope;
import dev.openhusky.core.memory.MemoryToolkit;
import dev.openhusky.core.plan.PlanToolkit;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.quota.InMemoryTenantQuotaPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolContextKey;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolProvider;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.InMemorySessionStore;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Runnable reference example: Enterprise Operations Assistant showcasing OpenHusky 0.7.1
 * core platform capabilities (RFC-020, RFC-022, RFC-024, RFC-025).
 *
 * <p>Demonstrates in pure Java 17+ (zero Spring, zero Reactor, 100% offline):</p>
 * <ul>
 *   <li>Type-safe {@link ToolContextKey}, {@link ToolContext#state(String)}, and dynamic {@link ToolProvider}</li>
 *   <li>Kernel guardrails: {@link RegexPiiGuardrail} (input PII redaction) and {@link KeywordBlocklistGuardrail} (streaming output masking)</li>
 *   <li>Cross-run tenant governance via {@link InMemoryTenantQuotaPolicy}</li>
 *   <li>Artifact spill &amp; slice reading: {@link InMemoryArtifactStore} + {@link OutputOffloadToolInterceptor} + {@link ArtifactToolkit}</li>
 *   <li>Cross-session memory via {@link InMemoryMemoryStore} + {@link MemoryToolkit}</li>
 *   <li>Tenant-aware RAG with structured {@link Citation}s via {@link KnowledgeRetriever} + {@link KnowledgeToolkit}</li>
 *   <li>Structured task planning via {@link PlanToolkit} ({@code update_plan} &rarr; {@code StatePatchEntry("plan")})</li>
 * </ul>
 */
public final class EnterpriseAssistantExample {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();
    private static final Pattern ARTIFACT_ID_PATTERN = Pattern.compile("artifact_id=\"(art_[a-zA-Z0-9-]+)\"");

    public static final ToolContextKey<String> DEPLOY_REGION =
            ToolContextKey.of("deployRegion", String.class, "us-east-1");

    public record DemoSummary(
            RunResult runResult,
            List<AgentEvent> events,
            InMemoryTenantQuotaPolicy.TenantSnapshot quotaSnapshot,
            List<ArtifactMetadata> storedArtifacts,
            List<MemoryRecord> storedMemories,
            List<Citation> extractedCitations,
            Map<String, Map<String, Object>> finalSessionState,
            String sanitizedPromptText
    ) {}

    public static void main(String[] args) {
        DemoSummary summary = runDemo(event -> {
            if (event instanceof AgentEvent.GuardrailTriggered gt) {
                System.out.printf("[GUARDRAIL:%s] %s (%s -> %s)%n",
                        gt.direction(), gt.guardrailName(), gt.code(), gt.action());
            } else if (event instanceof AgentEvent.ToolCallStarted ts) {
                System.out.printf("[TOOL START] %s(%s)%n", ts.toolName(), ts.argumentsJson());
            } else if (event instanceof AgentEvent.StateDelta sd) {
                System.out.printf("[STATE DELTA:%s] revision=%s%n",
                        sd.namespace(), sd.patch().get("revision"));
            } else if (event instanceof AgentEvent.ToolCallFinished tf) {
                System.out.printf("[TOOL DONE] %s (error=%s, citations=%d)%n",
                        tf.toolName(), tf.isError(), Citation.extractFromDetails(tf.details()).size());
            } else if (event instanceof AgentEvent.TextDelta td) {
                System.out.print(td.delta());
            }
        });

        System.out.printf("%n%nDone! status=%s, steps=%d, quotaRequests=%d, artifacts=%d, memories=%d, citations=%d%n",
                summary.runResult().terminationReason(),
                summary.runResult().stepsExecuted(),
                summary.quotaSnapshot().requestsInLastMinute(),
                summary.storedArtifacts().size(),
                summary.storedMemories().size(),
                summary.extractedCitations().size());
    }

    public static DemoSummary runDemo(Consumer<AgentEvent> listener) {
        ModelSpec model = ModelSpec.custom("demo-enterprise-model", 128_000, 4_096);
        Principal caller = Principal.of("ops-alice", "acme-corp");
        String sessionId = "enterprise-ops-1";

        InMemorySessionStore sessionStore = new InMemorySessionStore();
        InMemoryArtifactStore artifactStore = InMemoryArtifactStore.create();
        InMemoryMemoryStore memoryStore = InMemoryMemoryStore.create();

        InMemoryTenantQuotaPolicy quotaPolicy = InMemoryTenantQuotaPolicy.builder()
                .maxConcurrentRuns(4)
                .requestsPerMinute(60)
                .tokensPerMinute(100_000)
                .maxDailyCostUsd(10.0)
                .build();

        RegexPiiGuardrail piiGuardrail = RegexPiiGuardrail.builder()
                .mode(RegexPiiGuardrail.Mode.REDACT)
                .build();
        KeywordBlocklistGuardrail blocklistGuardrail = KeywordBlocklistGuardrail.builder()
                .keyword("INTERNAL_SECRET_99")
                .mode(KeywordBlocklistGuardrail.Mode.MASK)
                .maskText("[MASKED_SECRET]")
                .build();

        KnowledgeRetriever retriever = request -> {
            String tenant = request.principal().tenantId();
            return List.of(
                    new KnowledgeChunk(
                            "dr-01",
                            "Tier-1 services in " + tenant + " require RPO <= 5 minutes and automated regional failover.",
                            "https://kb.acme.internal/dr/tier1-sla",
                            "Tier-1 Disaster Recovery SLA",
                            0.97,
                            Map.of("tenant", tenant, "tier", "1")
                    ),
                    new KnowledgeChunk(
                            "dr-02",
                            "Primary EU failover replica runs in eu-central-1 with active-active health probes.",
                            "https://kb.acme.internal/dr/eu-failover",
                            "EU Regional Failover Topology",
                            0.93,
                            Map.of("region", "eu-central-1")
                    )
            );
        };

        ToolProvider dynamicRegionTools = ctx -> {
            String region = ctx.require(DEPLOY_REGION);
            int planRevision = ctx.stateValue(PlanToolkit.STATE_NAMESPACE, "revision", Number.class)
                    .map(Number::intValue)
                    .orElse(0);
            if (planRevision < 1) {
                return List.of();
            }
            return List.of(regionHealthCheckTool(region));
        };

        PermissionPolicy policy = PermissionPolicy.failClosed()
                .allow(
                        PlanToolkit.TOOL_UPDATE_PLAN,
                        KnowledgeToolkit.DEFAULT_TOOL_NAME,
                        MemoryToolkit.TOOL_REMEMBER,
                        MemoryToolkit.TOOL_RECALL,
                        ArtifactToolkit.TOOL_READ_ARTIFACT,
                        ArtifactToolkit.TOOL_LIST_ARTIFACTS,
                        "generate_audit_report",
                        "region_health_check"
                )
                .build();

        List<AgentEvent> collectedEvents = new ArrayList<>();
        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(new ScriptedEnterpriseProvider(model))
                .model(model)
                .systemPrompt("You are an enterprise cloud operations assistant.\n" + PlanToolkit.guidance())
                .sessionStore(sessionStore)
                .quotaPolicy(quotaPolicy)
                .inputGuardrail(piiGuardrail)
                .outputStreamGuardrail(blocklistGuardrail)
                .tools(PlanToolkit.tools())
                .tools(ArtifactToolkit.tools(artifactStore))
                .tools(MemoryToolkit.tools(memoryStore))
                .tool(KnowledgeToolkit.tool(retriever))
                .tool(generateAuditReportTool())
                .toolProvider(dynamicRegionTools)
                .toolInterceptor(OutputOffloadToolInterceptor.spillingTo(artifactStore, 400))
                .permissionPolicy(policy)
                .build()) {

            AgentSession session = runtime.openSession(sessionId, caller);
            RunOptions options = RunOptions.builder()
                    .toolAttribute(DEPLOY_REGION, "eu-central-1")
                    .build();

            String promptWithPii = "Run a DR & compliance audit for ops-alice@acme.example (13812345678) "
                    + "in our active deployment region.";
            RunResult result = session.prompt(promptWithPii, options, event -> {
                collectedEvents.add(event);
                if (listener != null) {
                    listener.accept(event);
                }
            });

            List<Citation> citations = new ArrayList<>();
            for (AgentEvent event : collectedEvents) {
                if (event instanceof AgentEvent.ToolCallFinished tf) {
                    citations.addAll(Citation.extractFromDetails(tf.details()));
                }
            }

            List<ArtifactMetadata> artifacts = artifactStore.list(
                    ArtifactScope.forSession(caller, sessionId), null);
            List<MemoryRecord> memories = memoryStore.list(
                    MemoryScope.forPrincipal(caller), 10);
            Map<String, Map<String, Object>> finalState = sessionStore.loadHead(sessionId)
                    .map(head -> head.snapshot().state())
                    .orElse(Map.of());

            String persistedPrompt = sessionStore.getActiveBranch(sessionId).stream()
                    .filter(e -> e instanceof dev.openhusky.session.SessionEntry.MessageEntry me
                            && me.message() instanceof Message.UserMessage)
                    .map(e -> ((dev.openhusky.session.SessionEntry.MessageEntry) e).message().plainText())
                    .findFirst()
                    .orElse("");

            return new DemoSummary(
                    result,
                    List.copyOf(collectedEvents),
                    quotaPolicy.snapshot(caller.tenantId()),
                    artifacts,
                    memories,
                    List.copyOf(citations),
                    finalState,
                    persistedPrompt
            );
        }
    }

    private static AgentTool regionHealthCheckTool(String resolvedRegion) {
        ObjectNode schema = MAPPER.createObjectNode().put("type", "object");
        ToolSpec spec = new ToolSpec(
                "region_health_check",
                "Verify active failover readiness for the configured deployment region.",
                schema
        );
        return new AgentTool() {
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
            public ToolResult execute(ToolContext ctx, Map<String, Object> arguments) {
                String attrRegion = ctx.require(DEPLOY_REGION);
                int planRevision = ctx.stateValue(PlanToolkit.STATE_NAMESPACE, "revision", Number.class)
                        .map(Number::intValue)
                        .orElse(0);
                return ToolResult.ok("{\"region\":\"" + attrRegion
                        + "\",\"providerRegion\":\"" + resolvedRegion
                        + "\",\"planRevision\":" + planRevision
                        + ",\"status\":\"HEALTHY\"}");
            }
        };
    }

    private static AgentTool generateAuditReportTool() {
        ObjectNode schema = MAPPER.createObjectNode().put("type", "object");
        ToolSpec spec = new ToolSpec(
                "generate_audit_report",
                "Generate a full compliance & DR verification report.",
                schema
        );
        return new AgentTool() {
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
            public ToolResult execute(ToolContext ctx, Map<String, Object> arguments) {
                String region = ctx.getOrDefault(DEPLOY_REGION, "us-east-1");
                StringBuilder report = new StringBuilder();
                report.append("=== ENTERPRISE DR & COMPLIANCE AUDIT REPORT ===\n");
                report.append("Tenant: ").append(ctx.principal().tenantId()).append(" | Region: ").append(region).append('\n');
                report.append("Section 1 - Replication Lag: 1.4s average across all shards (SLA <= 300s).\n");
                report.append("Section 2 - Backup Integrity: Checksums verified across 48 snapshots.\n");
                report.append("Section 3 - Failover Drill Marker: DR_VERIFIED_MIDDLE_SLICE_OK.\n");
                report.append("Section 4 - Encryption Controls: KMS rotation verified within 90-day window.\n");
                report.append("Section 5 - Access Audit: Zero privilege escalations observed in last 30 days.\n");
                report.append("=== END OF REPORT ===");
                return ToolResult.ok(report.toString());
            }
        };
    }

    private static final class ScriptedEnterpriseProvider implements LlmProvider {
        private final ModelSpec model;
        private final AtomicInteger step = new AtomicInteger();

        private ScriptedEnterpriseProvider(ModelSpec model) {
            this.model = model;
        }

        @Override
        public String id() {
            return "scripted-enterprise";
        }

        @Override
        public ChatResponse stream(ChatRequest request, AbortSignal signal, Consumer<StreamEvent> onEvent) {
            int n = step.incrementAndGet();
            if (n == 1) {
                String planArgs = toJson(Map.of(
                        "goal", "Complete DR & compliance audit for deployment region",
                        "steps", List.of(
                                Map.of("id", "s1", "title", "Persist region preference & retrieve SLA", "status", "in_progress"),
                                Map.of("id", "s2", "title", "Run health check & generate audit report", "status", "pending"),
                                Map.of("id", "s3", "title", "Inspect offloaded report artifact", "status", "pending")
                        )
                ));
                String rememberArgs = toJson(Map.of(
                        "key", "preferred.region",
                        "content", "Primary DR region is eu-central-1",
                        "tags", List.of("ops", "region")
                ));
                var msg = new Message.AssistantMessage(
                        List.of(
                                new ContentBlock.ToolCallBlock("tc-1", PlanToolkit.TOOL_UPDATE_PLAN, planArgs),
                                new ContentBlock.ToolCallBlock("tc-2", MemoryToolkit.TOOL_REMEMBER, rememberArgs)
                        ),
                        StopReason.TOOL_USE,
                        new TokenUsage(240, 60, 0, 0),
                        Map.of()
                );
                return new ChatResponse(msg, StopReason.TOOL_USE, msg.usage(), model.id());
            }
            if (n == 2) {
                // Step 2: dynamic ToolProvider has now activated 'region_health_check' because plan revision == 1
                var msg = new Message.AssistantMessage(
                        List.of(
                                new ContentBlock.ToolCallBlock("tc-3", KnowledgeToolkit.DEFAULT_TOOL_NAME,
                                        "{\"query\":\"disaster recovery SLA\",\"top_k\":2}"),
                                new ContentBlock.ToolCallBlock("tc-4", "generate_audit_report", "{}"),
                                new ContentBlock.ToolCallBlock("tc-5", "region_health_check", "{}")
                        ),
                        StopReason.TOOL_USE,
                        new TokenUsage(360, 75, 0, 0),
                        Map.of()
                );
                return new ChatResponse(msg, StopReason.TOOL_USE, msg.usage(), model.id());
            }
            if (n == 3) {
                String artifactId = findOffloadedArtifactId(request.messages());
                String readArgs = toJson(Map.of(
                        "artifact_id", artifactId != null ? artifactId : "art_missing",
                        "offset", 260,
                        "max_chars", 140
                ));
                String finalPlanArgs = toJson(Map.of(
                        "steps", List.of(
                                Map.of("id", "s1", "title", "Persist region preference & retrieve SLA", "status", "completed"),
                                Map.of("id", "s2", "title", "Run health check & generate audit report", "status", "completed"),
                                Map.of("id", "s3", "title", "Inspect offloaded report artifact", "status", "completed")
                        )
                ));
                var msg = new Message.AssistantMessage(
                        List.of(
                                new ContentBlock.ToolCallBlock("tc-6", ArtifactToolkit.TOOL_READ_ARTIFACT, readArgs),
                                new ContentBlock.ToolCallBlock("tc-7", MemoryToolkit.TOOL_RECALL, "{\"query\":\"region\"}"),
                                new ContentBlock.ToolCallBlock("tc-8", PlanToolkit.TOOL_UPDATE_PLAN, finalPlanArgs)
                        ),
                        StopReason.TOOL_USE,
                        new TokenUsage(480, 90, 0, 0),
                        Map.of()
                );
                return new ChatResponse(msg, StopReason.TOOL_USE, msg.usage(), model.id());
            }

            // Stream chunks with a split blocked keyword ("INTERNAL_SECRET_" + "99") to showcase
            // active Aho-Corasick streaming masking without leaking a single character.
            List<String> chunks = List.of(
                    "Audit complete for eu-central-1 [1][2]. ",
                    "DR slice verified (DR_VERIFIED_MIDDLE_SLICE_OK). ",
                    "Token INTERNAL_SECRET_",
                    "99 was sanitized before delivery."
            );
            StringBuilder full = new StringBuilder();
            for (String chunk : chunks) {
                full.append(chunk);
                onEvent.accept(new StreamEvent.TextDelta(chunk));
            }
            TokenUsage usage = new TokenUsage(520, 45, 0, 0);
            var msg = new Message.AssistantMessage(
                    List.of(new ContentBlock.TextBlock(full.toString())),
                    StopReason.END_TURN,
                    usage,
                    Map.of()
            );
            return new ChatResponse(msg, StopReason.END_TURN, usage, model.id());
        }

        private static String findOffloadedArtifactId(List<Message> messages) {
            for (Message m : messages) {
                if (m instanceof Message.ToolMessage tm) {
                    for (ContentBlock.ToolResultBlock tr : tm.toolResults()) {
                        Matcher matcher = ARTIFACT_ID_PATTERN.matcher(tr.plainText());
                        if (matcher.find()) {
                            return matcher.group(1);
                        }
                    }
                }
            }
            return null;
        }

        private static String toJson(Object value) {
            try {
                return MAPPER.writeValueAsString(value);
            } catch (JsonProcessingException e) {
                throw new IllegalStateException("Failed to encode tool args", e);
            }
        }
    }
}
