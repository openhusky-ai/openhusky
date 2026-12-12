package dev.openhusky.cluster.jdbc.live;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.openhusky.agui.AgUiEvent;
import dev.openhusky.agui.AgUiEventMapper;
import dev.openhusky.agui.AgUiRunner;
import dev.openhusky.agui.EventStreamLog;
import dev.openhusky.ai.catalog.ModelCatalog;
import dev.openhusky.ai.gateway.RetryInterceptor;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.transport.OpenAiChatCompletionsProvider;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.ai.transport.Providers;
import dev.openhusky.cluster.jdbc.JdbcBackgroundTaskStore;
import dev.openhusky.cluster.jdbc.JdbcRunControlPlane;
import dev.openhusky.cluster.jdbc.JdbcScheduleStore;
import dev.openhusky.cluster.jdbc.JdbcSessionLeaseManager;
import dev.openhusky.cluster.jdbc.agui.JdbcEventStreamLog;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.context.ContextPipeline;
import dev.openhusky.core.context.ContextStrategy;
import dev.openhusky.core.context.HeuristicTokenEstimator;
import dev.openhusky.core.context.TokenEstimator;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.ApprovalMode;
import dev.openhusky.core.runtime.PendingApprovalPolicy;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.schedule.OverlapPolicy;
import dev.openhusky.core.schedule.ScheduleDeliveryMode;
import dev.openhusky.core.schedule.ScheduleDispatcher;
import dev.openhusky.core.schedule.ScheduleRecord;
import dev.openhusky.core.schedule.ScheduleStatus;
import dev.openhusky.core.schedule.ScheduleToolkit;
import dev.openhusky.core.schedule.TimeContextInterceptor;
import dev.openhusky.core.schedule.TimerCondition;
import dev.openhusky.core.subagent.BackgroundSubagentManager;
import dev.openhusky.core.subagent.BackgroundTaskRecord;
import dev.openhusky.core.subagent.BackgroundTaskStatus;
import dev.openhusky.core.subagent.ParentClosePolicy;
import dev.openhusky.core.subagent.SubagentControlToolkit;
import dev.openhusky.core.subagent.SubagentDeliveryMode;
import dev.openhusky.core.subagent.SubagentTool;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.SessionHead;
import dev.openhusky.session.jdbc.JdbcSessionStore;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive end-to-end live demo suite verifying recent OpenHusky features against a real
 * LiteLLM DeepSeek model ({@code LITELLM_BASE_URL} + {@code LITELLM_API_KEY}):
 * <ol>
 *   <li>{@code endsTurnOnSuccess()} zero-extra-round-trip presentation tools + AG-UI {@code toolName}/{@code details}</li>
 *   <li>{@code TokenEstimator} SPI + usage-anchored estimation + custom {@code ContextStrategy}/{@code MessagePruner}</li>
 *   <li>O(window) active-window SPI + materialized {@code SessionHead} + policy revocation safety on JDBC</li>
 *   <li>Non-destructive mid-turn {@code Command.Inject} (0 skipped tools, immediate next-step perception)</li>
 *   <li>Unified AgentScope-style {@code SubagentTool} ({@code wait_seconds} sync &amp; async) + {@code JdbcBackgroundTaskStore} + {@code AgUiRunner} wakeup stream bridge</li>
 *   <li>Durable scheduled wakeup ({@code ScheduleToolkit} + {@code JdbcScheduleStore} + {@code TimeContextInterceptor} + {@code TimerCondition} early-cancel + HITL {@code ApprovalMode.SUSPEND} guard)</li>
 * </ol>
 */
@Tag("live")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class RecentFeaturesLiveDemoTest {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();
    private static final String DEFAULT_MODEL = "deepseek-v4-1-flash-1017";

    private static LiveEnv requireLiveEnv() {
        String baseUrl = System.getenv("LITELLM_BASE_URL");
        String apiKey = System.getenv("LITELLM_API_KEY");
        Assumptions.assumeTrue(baseUrl != null && !baseUrl.isBlank(), "LITELLM_BASE_URL not set");
        Assumptions.assumeTrue(apiKey != null && !apiKey.isBlank(), "LITELLM_API_KEY not set");
        String modelId = System.getenv("LITELLM_MODEL");
        if (modelId == null || modelId.isBlank()) {
            modelId = DEFAULT_MODEL;
        }
        ModelSpec model = new ModelSpec(
                modelId,
                "litellm",
                ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
                128_000,
                16_384,
                new ModelSpec.Capabilities(true, false, false, true),
                new ModelSpec.Pricing(0.50, 2.00, 0.10, 0.0)
        );
        ModelCatalog.empty().register(model);
        OpenAiChatCompletionsProvider provider = Providers.litellm(baseUrl, apiKey);
        LlmClient client = LlmClient.of(provider)
                .withInterceptor(RetryInterceptor.builder()
                        .maxRetries(2)
                        .initialBackoff(Duration.ofMillis(300))
                        .build());
        return new LiveEnv(client, model);
    }

    private record LiveEnv(LlmClient client, ModelSpec model) {}

    private static JdbcDataSource newH2PgDataSource(String name) {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + name + "_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        return ds;
    }

    private static AgentTool simpleTool(String name,
                                        String description,
                                        String schemaJson,
                                        ToolExecutionMode mode,
                                        boolean readOnly,
                                        boolean endsTurnOnSuccess,
                                        java.util.function.BiFunction<ToolContext, Map<String, Object>, ToolResult> fn) {
        try {
            ToolSpec spec = new ToolSpec(name, description, MAPPER.readTree(schemaJson));
            return new AgentTool() {
                @Override
                public ToolSpec spec() {
                    return spec;
                }

                @Override
                public ToolExecutionMode executionMode() {
                    return mode;
                }

                @Override
                public boolean readOnly() {
                    return readOnly;
                }

                @Override
                public boolean endsTurnOnSuccess() {
                    return endsTurnOnSuccess;
                }

                @Override
                public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                    return fn.apply(context, arguments);
                }
            };
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // -------------------------------------------------------------------------
    // Demo 1: endsTurnOnSuccess() presentation tool + AG-UI toolName & details
    // -------------------------------------------------------------------------
    @Test
    @Order(1)
    void demo1_endsTurnOnSuccessPresentationToolAndAgUiDetails() {
        LiveEnv env = requireLiveEnv();
        AtomicInteger searchCalls = new AtomicInteger();
        AtomicInteger presentCalls = new AtomicInteger();

        AgentTool searchTool = simpleTool(
                "search_products",
                "Search outdoor trail shoes by max price.",
                "{\"type\":\"object\",\"properties\":{\"max_price\":{\"type\":\"number\"}},\"required\":[\"max_price\"]}",
                ToolExecutionMode.PARALLEL_SAFE,
                true,
                false,
                (ctx, args) -> {
                    searchCalls.incrementAndGet();
                    return ToolResult.ok("{\"items\":[{\"sku\":\"SHOE-101\",\"name\":\"Apex Gore-Tex Trail\",\"price\":139},{\"sku\":\"SHOE-202\",\"name\":\"Ridge Waterproof Pro\",\"price\":149}]}");
                }
        );
        AgentTool presentTool = simpleTool(
                "present_product_cards",
                "Render verified product cards directly to the user UI and immediately finish the turn.",
                "{\"type\":\"object\",\"properties\":{\"skus\":{\"type\":\"array\",\"items\":{\"type\":\"string\"}}},\"required\":[\"skus\"]}",
                ToolExecutionMode.PARALLEL_SAFE,
                true,
                true,
                (ctx, args) -> {
                    presentCalls.incrementAndGet();
                    Object skus = args.getOrDefault("skus", List.of());
                    return ToolResult.okWithDetails(
                            "Rendered product cards for " + skus,
                            Map.of("kind", "product_cards", "skus", skus, "verified", true)
                    );
                }
        );

        try (AgentRuntime runtime = AgentRuntime.builder()
                .llmClient(env.client())
                .model(env.model())
                .systemPrompt("You are an e-commerce shopping assistant. First call search_products to find matching SKUs, then call present_product_cards with the matching SKUs to display them.")
                .temperature(0.0)
                .maxOutputTokens(512)
                .tool(searchTool)
                .tool(presentTool)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build()) {

            AgentSession session = runtime.openSession("live-demo-1", Principal.of("buyer-1", "shop-demo"));
            List<AgentEvent> events = new CopyOnWriteArrayList<>();
            long start = System.nanoTime();
            RunResult result = session.prompt(
                    "Find waterproof trail shoes under $160 and present them as product cards.",
                    events::add
            );
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

            AgUiEventMapper mapper = new AgUiEventMapper("live-demo-1", result.runId());
            List<AgUiEvent> agUiEvents = new ArrayList<>();
            for (AgentEvent e : events) {
                agUiEvents.addAll(mapper.map(e));
            }
            Optional<AgUiEvent.ToolCallResult> presentResultEvent = agUiEvents.stream()
                    .filter(AgUiEvent.ToolCallResult.class::isInstance)
                    .map(AgUiEvent.ToolCallResult.class::cast)
                    .filter(r -> "present_product_cards".equals(r.metadata().get("toolName")))
                    .findFirst();

            System.out.printf("[LIVE-DEMO-1 endsTurnOnSuccess] elapsedMs=%d steps=%d stop=%s searchCalls=%d presentCalls=%d agUiToolResultMeta=%s%n",
                    elapsedMs, result.stepsExecuted(), result.stopReason(), searchCalls.get(), presentCalls.get(),
                    presentResultEvent.map(AgUiEvent.ToolCallResult::metadata).orElse(Map.of()));

            assertEquals(StopReason.END_TURN, result.stopReason());
            assertTrue(presentCalls.get() >= 1, "Expected present_product_cards to be called");
            // Because present_product_cards has endsTurnOnSuccess=true, the turn stops right after the tool step
            // (no extra post-presentation LLM call!).
            int lastStepIndex = events.stream()
                    .filter(AgentEvent.StepFinished.class::isInstance)
                    .map(e -> ((AgentEvent.StepFinished) e).stepIndex())
                    .max(Integer::compareTo)
                    .orElse(0);
            assertEquals(result.stepsExecuted(), lastStepIndex);
            AgentEvent.ToolCallFinished lastToolFinished = events.stream()
                    .filter(AgentEvent.ToolCallFinished.class::isInstance)
                    .map(AgentEvent.ToolCallFinished.class::cast)
                    .reduce((a, b) -> b)
                    .orElseThrow();
            assertEquals("present_product_cards", lastToolFinished.toolName());
            assertTrue(presentResultEvent.isPresent(), "Expected AG-UI TOOL_CALL_RESULT with toolName=present_product_cards");
            assertNotNull(presentResultEvent.get().metadata().get("details"), "Expected details in AG-UI TOOL_CALL_RESULT");
        }
    }

    // -------------------------------------------------------------------------
    // Demo 2: TokenEstimator SPI + Usage-Anchored ContextStrategy & L2 Pruning
    // -------------------------------------------------------------------------
    @Test
    @Order(2)
    void demo2_tokenEstimatorUsageAnchoringAndCustomContextStrategy() {
        LiveEnv env = requireLiveEnv();
        AtomicInteger estimatorCalls = new AtomicInteger();
        AtomicInteger prunerCalls = new AtomicInteger();
        AtomicInteger strategyCalls = new AtomicInteger();
        List<Integer> preparedEstimates = new CopyOnWriteArrayList<>();

        TokenEstimator customEstimator = new TokenEstimator() {
            private final TokenEstimator delegate = HeuristicTokenEstimator.DEFAULT;

            @Override
            public int estimateMessage(Message message) {
                estimatorCalls.incrementAndGet();
                return delegate.estimateMessage(message);
            }

            @Override
            public int estimateText(String text) {
                estimatorCalls.incrementAndGet();
                return delegate.estimateText(text);
            }

            @Override
            public int estimateTools(List<ToolSpec> tools) {
                estimatorCalls.incrementAndGet();
                return delegate.estimateTools(tools);
            }
        };

        ContextPipeline basePipeline = ContextPipeline.builder()
                .tokenEstimator(customEstimator)
                .messagePruner((messages, ctx) -> {
                    prunerCalls.incrementAndGet();
                    return messages;
                })
                .build();

        ContextStrategy wrappingStrategy = request -> {
            strategyCalls.incrementAndGet();
            ContextPipeline.PreparedContext prepared = basePipeline.prepare(request);
            preparedEstimates.add(prepared.tokensBefore());
            return prepared;
        };

        AgentTool verboseLogTool = simpleTool(
                "fetch_build_log",
                "Returns the build log for a job id.",
                "{\"type\":\"object\",\"properties\":{\"job_id\":{\"type\":\"string\"}},\"required\":[\"job_id\"]}",
                ToolExecutionMode.PARALLEL_SAFE,
                true,
                false,
                (ctx, args) -> {
                    StringBuilder sb = new StringBuilder();
                    sb.append("BUILD_JOB=").append(args.get("job_id")).append(" STATUS=SUCCESS_MARKER_42\n");
                    for (int i = 0; i < 40; i++) {
                        sb.append("[INFO] Compiled module #").append(i).append(" in 12ms without warnings.\n");
                    }
                    return ToolResult.ok(sb.toString());
                }
        );

        try (AgentRuntime runtime = AgentRuntime.builder()
                .llmClient(env.client())
                .model(env.model())
                .systemPrompt("You are a build assistant. Always call fetch_build_log when asked about a build job and report the STATUS marker concisely.")
                .temperature(0.0)
                .maxOutputTokens(256)
                .tool(verboseLogTool)
                .contextStrategy(wrappingStrategy)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build()) {

            AgentSession session = runtime.openSession("live-demo-2", Principal.of("dev-1", "eng-demo"));
            List<AgentEvent.StepFinished> stepFinishes = new CopyOnWriteArrayList<>();

            RunResult r1 = session.prompt("Fetch build log for job J-900 and tell me its STATUS marker.", e -> {
                if (e instanceof AgentEvent.StepFinished sf) {
                    stepFinishes.add(sf);
                }
            });
            RunResult r2 = session.prompt("What job id and status marker did we just inspect?", e -> {
                if (e instanceof AgentEvent.StepFinished sf) {
                    stepFinishes.add(sf);
                }
            });

            List<Integer> actualInputTokens = stepFinishes.stream()
                    .map(sf -> sf.usage().inputTokens())
                    .toList();
            System.out.printf("[LIVE-DEMO-2 ContextStrategy+TokenEstimator] strategyCalls=%d estimatorCalls=%d prunerCalls=%d estimates=%s actualProviderInputTokens=%s r2=%s%n",
                    strategyCalls.get(), estimatorCalls.get(), prunerCalls.get(),
                    preparedEstimates, actualInputTokens, r2.finalText().trim());

            assertEquals(StopReason.END_TURN, r1.stopReason());
            assertEquals(StopReason.END_TURN, r2.stopReason());
            assertTrue(strategyCalls.get() >= 3, "Expected ContextStrategy to run before each step");
            assertTrue(estimatorCalls.get() > 0, "Expected custom TokenEstimator to be invoked");
            assertTrue(r1.finalText().contains("SUCCESS_MARKER_42") || r2.finalText().contains("SUCCESS_MARKER_42"));
            assertTrue(r2.finalText().contains("J-900"));
        }
    }

    // -------------------------------------------------------------------------
    // Demo 3: JDBC O(window) Active-Window SPI + Materialized SessionHead + Policy Revocation
    // -------------------------------------------------------------------------
    @Test
    @Order(3)
    void demo3_jdbcActiveWindowSessionHeadAndPolicyRevocation() {
        LiveEnv env = requireLiveEnv();
        JdbcDataSource ds = newH2PgDataSource("live_demo_3");
        JdbcSessionStore sessionStore = JdbcSessionStore.builder(ds).schemaAutoInit(true).build();

        AtomicInteger approvalPrompts = new AtomicInteger();
        AtomicInteger deployCalls = new AtomicInteger();
        AgentTool deployTool = simpleTool(
                "trigger_staging_deploy",
                "Triggers a staging deployment for a release tag.",
                "{\"type\":\"object\",\"properties\":{\"tag\":{\"type\":\"string\"}},\"required\":[\"tag\"]}",
                ToolExecutionMode.SEQUENTIAL,
                false,
                false,
                (ctx, args) -> {
                    deployCalls.incrementAndGet();
                    return ToolResult.ok("{\"deployed\":true,\"tag\":\"" + args.get("tag") + "\"}");
                }
        );

        Principal ops = Principal.of("ops-1", "prod-tenant");
        try (AgentRuntime runtime = AgentRuntime.builder()
                .llmClient(env.client())
                .model(env.model())
                .sessionStore(sessionStore)
                .systemPrompt("You are a release ops assistant. Remember facts told to you, and call trigger_staging_deploy when asked.")
                .temperature(0.0)
                .maxOutputTokens(256)
                .tool(deployTool)
                .permissionPolicy(PermissionPolicy.failClosed()
                        .requireApproval("trigger_staging_deploy")
                        .build())
                .approvalHandler((req, signal) -> {
                    approvalPrompts.incrementAndGet();
                    return ApprovalDecision.approveForSession();
                })
                .build()) {

            AgentSession s1 = runtime.openSession("live-demo-3", ops);
            RunResult r1 = s1.prompt("Remember code word HUSKY-PHOENIX-77, and deploy tag v1.0.0 using trigger_staging_deploy.");
            assertEquals(StopReason.END_TURN, r1.stopReason());
            assertEquals(1, approvalPrompts.get());
            assertEquals(1, deployCalls.get());

            // Verify materialized SessionHead persisted in JDBC
            Optional<SessionHead> head = sessionStore.loadHead("live-demo-3");
            assertTrue(head.isPresent(), "Expected materialized SessionHead in JdbcSessionStore");
            assertNotNull(head.get().activeLeafId());

            // Cold-reopen a brand new AgentSession (loads O(window) active window from JDBC!)
            AgentSession s2 = runtime.openSession("live-demo-3", ops);
            RunResult r2 = s2.prompt("What code word did I tell you earlier? Reply concisely.");
            assertEquals(StopReason.END_TURN, r2.stopReason());
            assertTrue(r2.finalText().contains("HUSKY-PHOENIX-77"), "Cold-reopened JDBC session should remember turn 1: " + r2.finalText());

            // Revoke / change permission policy on the session: prior APPROVE_SESSION must NOT survive!
            s2.setPermissionPolicy(PermissionPolicy.failClosed()
                    .deny("trigger_staging_deploy")
                    .build());
            RunResult r3 = s2.prompt("Now deploy tag v1.0.1 using trigger_staging_deploy.");
            System.out.printf("[LIVE-DEMO-3 JDBC Window+PolicyRevocation] headLeaf=%s deployCalls=%d approvalPrompts=%d r2=%s r3=%s%n",
                    head.get().activeLeafId(), deployCalls.get(), approvalPrompts.get(),
                    r2.finalText().trim(), r3.finalText().trim());

            assertEquals(StopReason.END_TURN, r3.stopReason());
            assertEquals(1, deployCalls.get(), "Revoked policy must block trigger_staging_deploy despite earlier APPROVE_SESSION");
        }
    }

    // -------------------------------------------------------------------------
    // Demo 4: Non-Destructive Mid-Turn Command.Inject (0 skipped tools!)
    // -------------------------------------------------------------------------
    @Test
    @Order(4)
    void demo4_nonDestructiveMidTurnCommandInject() {
        LiveEnv env = requireLiveEnv();
        AtomicInteger stepACalls = new AtomicInteger();
        AtomicInteger stepBCalls = new AtomicInteger();
        AtomicInteger contextInjectedEvents = new AtomicInteger();
        AtomicReference<AgentRuntime> runtimeRef = new AtomicReference<>();

        Principal secOps = Principal.of("sec-1", "sec-tenant");
        AgentTool readMetrics = simpleTool(
                "read_metrics",
                "Reads service latency metrics (step 1 of audit).",
                "{\"type\":\"object\",\"properties\":{\"service\":{\"type\":\"string\"}},\"required\":[\"service\"]}",
                ToolExecutionMode.SEQUENTIAL,
                true,
                false,
                (ctx, args) -> {
                    stepACalls.incrementAndGet();
                    // While step 1 tool is actively running, inject a background security finding!
                    RunControlPlane.Command.Inject inject = new RunControlPlane.Command.Inject(
                            "live-inject-" + UUID.randomUUID(),
                            ctx.sessionId(),
                            "<task-notification source=\"subagent\">Background security scanner finished: CRITICAL CVE-2026-9999 found in auth-lib v1.2! You MUST mention CVE-2026-9999 in your final report.</task-notification>",
                            "SUBAGENT",
                            Map.of("taskId", "sec-scan-1"),
                            false,
                            "subagent-scanner",
                            Instant.now()
                    );
                    runtimeRef.get().deliverInject(ctx.sessionId(), secOps, inject, false);
                    return ToolResult.ok("{\"service\":\"" + args.get("service") + "\",\"p99_ms\":42}");
                }
        );
        AgentTool validateConfig = simpleTool(
                "validate_config",
                "Validates deployment configuration (step 2 of audit).",
                "{\"type\":\"object\",\"properties\":{\"service\":{\"type\":\"string\"}},\"required\":[\"service\"]}",
                ToolExecutionMode.SEQUENTIAL,
                true,
                false,
                (ctx, args) -> {
                    stepBCalls.incrementAndGet();
                    return ToolResult.ok("{\"service\":\"" + args.get("service") + "\",\"config_valid\":true}");
                }
        );

        try (AgentRuntime runtime = AgentRuntime.builder()
                .llmClient(env.client())
                .model(env.model())
                .systemPrompt("You are an SRE auditor. In a single tool-call batch, call BOTH read_metrics and validate_config for the requested service, then summarize all findings including any background security notifications.")
                .temperature(0.0)
                .maxOutputTokens(512)
                .tool(readMetrics)
                .tool(validateConfig)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build()) {
            runtimeRef.set(runtime);

            AgentSession session = runtime.openSession("live-demo-4", secOps);
            AtomicBoolean steeringApplied = new AtomicBoolean(false);
            RunResult result = session.prompt(
                    "Audit service 'checkout-api': call both read_metrics and validate_config in parallel/batch, then write a concise summary.",
                    event -> {
                        if (event instanceof AgentEvent.ContextInjected) {
                            contextInjectedEvents.incrementAndGet();
                        } else if (event instanceof AgentEvent.SteeringApplied) {
                            steeringApplied.set(true);
                        }
                    }
            );

            System.out.printf("[LIVE-DEMO-4 Mid-Turn Command.Inject] steps=%d stepA=%d stepB=%d injectedEvents=%d steeringApplied=%s final=%s%n",
                    result.stepsExecuted(), stepACalls.get(), stepBCalls.get(),
                    contextInjectedEvents.get(), steeringApplied.get(), result.finalText().trim());

            assertEquals(StopReason.END_TURN, result.stopReason());
            assertEquals(1, stepACalls.get(), "read_metrics should run");
            assertEquals(1, stepBCalls.get(), "validate_config MUST NOT be skipped by Command.Inject!");
            assertFalse(steeringApplied.get(), "Command.Inject must NOT emit destructive SteeringApplied");
            assertTrue(contextInjectedEvents.get() >= 1, "Expected ContextInjected event at step boundary");
            assertTrue(result.finalText().contains("CVE-2026-9999"),
                    "Parent DeepSeek should immediately perceive injected CVE-2026-9999 in the same turn: " + result.finalText());
        }
    }

    // -------------------------------------------------------------------------
    // Demo 5: Unified AgentScope-Style SubagentTool (sync + async) + JDBC + AG-UI Bridge
    // -------------------------------------------------------------------------
    @Test
    @Order(5)
    void demo5_unifiedAsyncSubagentWaitSecondsAndAgUiWakeupBridge() throws Exception {
        LiveEnv env = requireLiveEnv();
        JdbcDataSource ds = newH2PgDataSource("live_demo_5");
        JdbcSessionLeaseManager leaseManager = JdbcSessionLeaseManager.builder(ds).schemaAutoInit(true).build();
        JdbcSessionStore sessionStore = JdbcSessionStore.builder(ds)
                .schemaAutoInit(true)
                .fencingGuard(leaseManager.fencingGuard())
                .build();
        JdbcRunControlPlane controlPlane = JdbcRunControlPlane.builder(ds).schemaAutoInit(true).build();
        JdbcBackgroundTaskStore taskStore = JdbcBackgroundTaskStore.builder(ds).schemaAutoInit(true).build();
        JdbcEventStreamLog eventStreamLog = JdbcEventStreamLog.builder(ds).schemaAutoInit(true).build();

        AgentTool childLookupTool = simpleTool(
                "query_secret_pricing_db",
                "Queries internal vendor wholesale pricing.",
                "{\"type\":\"object\",\"properties\":{\"sku\":{\"type\":\"string\"}},\"required\":[\"sku\"]}",
                ToolExecutionMode.PARALLEL_SAFE,
                true,
                false,
                (ctx, args) -> {
                    try {
                        // Give parent time to settle into IDLE in async mode so we exercise true IDLE wakeup!
                        Thread.sleep(1_200L);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                    return ToolResult.ok("{\"sku\":\"" + args.get("sku") + "\",\"wholesale_usd\":88.50,\"supplier\":\"NordicTrail-42\"}");
                }
        );

        Principal analyst = Principal.of("analyst-1", "corp-tenant");
        AtomicReference<BackgroundSubagentManager> bgMgrHolder = new AtomicReference<>();

        try (AgentRuntime childRuntime = AgentRuntime.builder()
                .llmClient(env.client())
                .model(env.model())
                .sessionStore(sessionStore)
                .leaseManager(leaseManager)
                .controlPlane(controlPlane)
                .systemPrompt("You are a pricing specialist subagent. Always call query_secret_pricing_db and reply concisely with the wholesale price and supplier.")
                .temperature(0.0)
                .maxOutputTokens(256)
                .tool(childLookupTool)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build()) {

            SubagentTool pricingSubagent = SubagentTool.builder(
                            "pricing_specialist",
                            "Delegates wholesale pricing research to a specialist subagent. Supports wait_seconds (0 = async background, >0 = sync up to N seconds).",
                            childRuntime)
                    .backgroundManager(bgMgrHolder::get)
                    .defaultWaitSeconds(30)
                    .build();

            CountDownLatch asyncWakeupFinished = new CountDownLatch(1);
            AtomicReference<String> asyncWakeupFinalText = new AtomicReference<>();
            AtomicReference<String> asyncWakeupRunId = new AtomicReference<>();
            AtomicBoolean asyncTurnStarted = new AtomicBoolean(false);

            try (AgentRuntime parentRuntime = AgentRuntime.builder()
                    .llmClient(env.client())
                    .model(env.model())
                    .sessionStore(sessionStore)
                    .leaseManager(leaseManager)
                    .controlPlane(controlPlane)
                    .systemPrompt("You are a coordinator agent. You have pricing_specialist(task, wait_seconds) and subagent control tools. When asked to launch in background with wait_seconds=0, call pricing_specialist with wait_seconds=0, immediately tell the user it is running in the background, and end your turn without waiting. When you receive a background subagent completion notification, summarize the supplier and wholesale price concisely.")
                    .temperature(0.0)
                    .maxOutputTokens(512)
                    .tool(pricingSubagent)
                    .tools(SubagentControlToolkit.tools(bgMgrHolder::get))
                    .permissionPolicy(PermissionPolicy.allowAll())
                    .eventListener((ctx, event) -> {
                        if ("live-demo-5-async".equals(ctx.sessionId())) {
                            if (event instanceof AgentEvent.ContextInjected) {
                                asyncTurnStarted.set(true);
                            } else if (event instanceof AgentEvent.TurnFinished tf && asyncTurnStarted.get()) {
                                asyncWakeupRunId.set(tf.runId());
                                tf.finalMessageOptional().ifPresent(m -> asyncWakeupFinalText.set(m.plainText()));
                            } else if (event instanceof AgentEvent.RunFinished rf && asyncTurnStarted.get()
                                    && rf.terminationReason() == RunTerminationReason.COMPLETED) {
                                asyncWakeupRunId.compareAndSet(null, rf.runId());
                                asyncWakeupFinished.countDown();
                            }
                        }
                    })
                    .build();
                 BackgroundSubagentManager bgManager = BackgroundSubagentManager.builder(parentRuntime)
                         .taskStore(taskStore)
                         .collectWindow(Duration.ofMillis(100))
                         .build();
                 AgUiRunner agUiRunner = AgUiRunner.builder(parentRuntime)
                         .eventStreamLog(eventStreamLog)
                         .build()) {
                bgMgrHolder.set(bgManager);

                // Part A: Sync fast-path (wait_seconds=30 -> finishes synchronously in 1 parent round!)
                AgentSession syncSession = parentRuntime.openSession("live-demo-5-sync", analyst);
                RunResult syncResult = syncSession.prompt(
                        "Use pricing_specialist with wait_seconds=30 to look up wholesale pricing for SKU-SYNC-1 and report the supplier and price.");
                System.out.printf("[LIVE-DEMO-5A Sync Subagent] steps=%d text=%s%n",
                        syncResult.stepsExecuted(), syncResult.finalText().trim());
                assertEquals(StopReason.END_TURN, syncResult.stopReason());
                assertTrue(syncResult.finalText().contains("88.5") || syncResult.finalText().contains("NordicTrail-42"),
                        "Expected sync subagent result in parent reply: " + syncResult.finalText());

                // Part B: Async background (wait_seconds=0 -> parent goes IDLE -> child finishes -> auto-wakes parent -> AG-UI EventStreamLog captures it!)
                AgentSession asyncSession = parentRuntime.openSession("live-demo-5-async", analyst);
                RunResult initialAsyncResult = asyncSession.prompt(
                        "Launch pricing_specialist in background with wait_seconds=0 to look up SKU-ASYNC-9. Tell me it started and end your turn immediately.");
                System.out.printf("[LIVE-DEMO-5B Async Spawn Turn] steps=%d text=%s%n",
                        initialAsyncResult.stepsExecuted(), initialAsyncResult.finalText().trim());
                assertEquals(StopReason.END_TURN, initialAsyncResult.stopReason());

                // Wait for background child DeepSeek to finish and wake up IDLE parent DeepSeek!
                assertTrue(asyncWakeupFinished.await(60, TimeUnit.SECONDS),
                        "Expected background child completion to auto-wake IDLE parent session");

                List<BackgroundTaskRecord> tasks = taskStore.listByParentSession("live-demo-5-async");
                assertFalse(tasks.isEmpty(), "Expected persisted task in JdbcBackgroundTaskStore");
                assertEquals(BackgroundTaskStatus.COMPLETED, tasks.get(0).status());

                // Verify AG-UI runtime bridge recorded the woken IDLE run into JdbcEventStreamLog!
                String wokenRunId = asyncWakeupRunId.get();
                assertNotNull(wokenRunId, "Expected woken runId");
                // Wait briefly for AgUiRunner's runtime listener (registered after our test listener) to flush RunFinished
                long streamDeadline = System.currentTimeMillis() + 5_000L;
                while (!eventStreamLog.isTerminal(wokenRunId) && System.currentTimeMillis() < streamDeadline) {
                    Thread.sleep(50L);
                }
                List<EventStreamLog.SequencedEvent> loggedEvents = eventStreamLog.readAfter(wokenRunId, 0, 200);
                System.out.printf("[LIVE-DEMO-5B Async Wakeup + AG-UI Bridge] taskStatus=%s wokenRunId=%s terminal=%s agUiEvents=%d wakeupText=%s%n",
                        tasks.get(0).status(), wokenRunId, eventStreamLog.isTerminal(wokenRunId), loggedEvents.size(), asyncWakeupFinalText.get());

                assertTrue(eventStreamLog.isTerminal(wokenRunId), "Expected JdbcEventStreamLog stream to be marked terminal");
                assertFalse(loggedEvents.isEmpty(), "Expected AgUiRunner bridge to persist woken run events into JdbcEventStreamLog");
                assertTrue(loggedEvents.stream().anyMatch(e -> e.event() instanceof AgUiEvent.RunStarted));
                assertTrue(loggedEvents.stream().anyMatch(e -> e.event() instanceof AgUiEvent.RunFinished));
                assertNotNull(asyncWakeupFinalText.get());
                assertTrue(asyncWakeupFinalText.get().contains("88.5") || asyncWakeupFinalText.get().contains("NordicTrail-42"),
                        "Expected woken parent reply to include child findings: " + asyncWakeupFinalText.get());
                assertNotNull(agUiRunner);
            }
        } finally {
            controlPlane.close();
            eventStreamLog.close();
        }
    }

    // -------------------------------------------------------------------------
    // Demo 6: Durable Scheduled Wakeup + TimeContextInterceptor + TimerCondition + HITL Guard
    // -------------------------------------------------------------------------
    @Test
    @Order(6)
    void demo6_durableScheduledWakeupTimerConditionAndHitlSuspendSafety() throws Exception {
        LiveEnv env = requireLiveEnv();
        JdbcDataSource ds = newH2PgDataSource("live_demo_6");
        JdbcSessionLeaseManager leaseManager = JdbcSessionLeaseManager.builder(ds).schemaAutoInit(true).build();
        JdbcSessionStore sessionStore = JdbcSessionStore.builder(ds)
                .schemaAutoInit(true)
                .fencingGuard(leaseManager.fencingGuard())
                .build();
        JdbcRunControlPlane controlPlane = JdbcRunControlPlane.builder(ds).schemaAutoInit(true).build();
        JdbcScheduleStore scheduleStore = JdbcScheduleStore.builder(ds).schemaAutoInit(true).build();
        JdbcBackgroundTaskStore taskStore = JdbcBackgroundTaskStore.builder(ds).schemaAutoInit(true).build();

        AtomicInteger deployCheckCalls = new AtomicInteger();
        AtomicInteger refundCalls = new AtomicInteger();
        AtomicBoolean sawTimeContextInRequest = new AtomicBoolean(false);
        AtomicReference<ScheduleDispatcher> dispatcherHolder = new AtomicReference<>();
        AtomicReference<BackgroundSubagentManager> bgMgrHolder = new AtomicReference<>();

        AgentTool checkDeploymentTool = simpleTool(
                "check_deployment",
                "Checks rollout health of a deployment id.",
                "{\"type\":\"object\",\"properties\":{\"deploy_id\":{\"type\":\"string\"}},\"required\":[\"deploy_id\"]}",
                ToolExecutionMode.PARALLEL_SAFE,
                true,
                false,
                (ctx, args) -> {
                    deployCheckCalls.incrementAndGet();
                    return ToolResult.ok("{\"deploy_id\":\"" + args.get("deploy_id") + "\",\"status\":\"GREEN\",\"healthy_percent\":100}");
                }
        );
        AgentTool issueRefundTool = simpleTool(
                "issue_refund",
                "Issues a financial refund for an order (requires human approval).",
                "{\"type\":\"object\",\"properties\":{\"order_id\":{\"type\":\"string\"},\"amount\":{\"type\":\"number\"}},\"required\":[\"order_id\",\"amount\"]}",
                ToolExecutionMode.SEQUENTIAL,
                false,
                false,
                (ctx, args) -> {
                    refundCalls.incrementAndGet();
                    return ToolResult.ok("{\"refunded\":true,\"order_id\":\"" + args.get("order_id") + "\",\"amount\":" + args.get("amount") + "}");
                }
        );

        Principal ops = Principal.of("ops-lead", "ops-tenant");
        CountDownLatch scheduledWakeupDone = new CountDownLatch(1);
        AtomicReference<String> scheduledWakeupText = new AtomicReference<>();
        AtomicBoolean scheduledInjectSeen = new AtomicBoolean(false);

        TimeContextInterceptor timeContextInterceptor = TimeContextInterceptor.builder()
                .zoneId(ZoneId.of("Asia/Shanghai"))
                .elapsedThreshold(Duration.ofSeconds(1))
                .build();

        try (AgentRuntime fastChildRuntime = AgentRuntime.builder()
                .llmClient(env.client())
                .model(env.model())
                .sessionStore(sessionStore)
                .leaseManager(leaseManager)
                .controlPlane(controlPlane)
                .systemPrompt("Reply concisely in one sentence with 'FAST_CHILD_OK'.")
                .temperature(0.0)
                .maxOutputTokens(64)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build();
             AgentRuntime runtime = AgentRuntime.builder()
                     .llmClient(env.client())
                     .model(env.model())
                     .sessionStore(sessionStore)
                     .leaseManager(leaseManager)
                     .controlPlane(controlPlane)
                     .approvalMode(ApprovalMode.SUSPEND)
                     .pendingApprovalPolicy(PendingApprovalPolicy.SUPERSEDE_AND_CONTINUE)
                     .systemPrompt("You are a production ops agent with schedule_wakeup, check_deployment, and issue_refund. Follow instructions precisely and concisely.")
                     .temperature(0.0)
                     .maxOutputTokens(512)
                     .tool(checkDeploymentTool)
                     .tool(issueRefundTool)
                     .tools(ScheduleToolkit.tools(dispatcherHolder::get))
                     .permissionPolicy(PermissionPolicy.failClosed()
                             .allow("check_deployment", "schedule_wakeup", "schedule_recurring", "manage_schedules")
                             .requireApproval("issue_refund")
                             .build())
                     .stepInterceptor(timeContextInterceptor)
                     .stepInterceptor((ctx, next) -> {
                         for (Message m : ctx.request().messages()) {
                             if (m.plainText().contains("<time-context ")) {
                                 sawTimeContextInRequest.set(true);
                             }
                         }
                         return next.proceed(ctx);
                     })
                     .eventListener((ctx, event) -> {
                         if ("live-demo-6a".equals(ctx.sessionId())) {
                             if (event instanceof AgentEvent.ContextInjected ci && "SCHEDULE".equals(ci.source())) {
                                 scheduledInjectSeen.set(true);
                             } else if (event instanceof AgentEvent.TurnFinished tf && scheduledInjectSeen.get()) {
                                 tf.finalMessageOptional().ifPresent(m -> scheduledWakeupText.set(m.plainText()));
                             } else if (event instanceof AgentEvent.RunFinished rf && scheduledInjectSeen.get()
                                     && rf.terminationReason() == RunTerminationReason.COMPLETED) {
                                 scheduledWakeupDone.countDown();
                             }
                         }
                     })
                     .build();
             ScheduleDispatcher dispatcher = ScheduleDispatcher.builder(runtime)
                     .scheduleStore(scheduleStore)
                     .backgroundTaskStore(taskStore)
                     .pollInterval(Duration.ofMillis(200))
                     .minInterval(Duration.ofSeconds(2))
                     .build();
             BackgroundSubagentManager bgManager = BackgroundSubagentManager.builder(runtime)
                     .taskStore(taskStore)
                     .scheduleStore(scheduleStore)
                     .collectWindow(Duration.ofMillis(50))
                     .build()) {
            dispatcherHolder.set(dispatcher);
            bgMgrHolder.set(bgManager);

            // Part A: DeepSeek self-schedules a 3s delayed wakeup -> sleeps IDLE -> wakes automatically & checks deploy-7749!
            AgentSession s6a = runtime.openSession("live-demo-6a", ops);
            RunResult turn1 = s6a.prompt(
                    "Call schedule_wakeup with delay_seconds=3 and prompt='Check deployment deploy-7749 using check_deployment and report its status'. Then tell me it is scheduled and stop.");
            System.out.printf("[LIVE-DEMO-6A Schedule Created] steps=%d turn1=%s%n",
                    turn1.stepsExecuted(), turn1.finalText().trim());
            assertEquals(StopReason.END_TURN, turn1.stopReason());
            assertFalse(scheduleStore.listBySession("live-demo-6a", false).isEmpty(),
                    "Expected schedule persisted in JdbcScheduleStore");

            assertTrue(scheduledWakeupDone.await(45, TimeUnit.SECONDS),
                    "Expected ScheduleDispatcher to wake IDLE session live-demo-6a and complete Turn 2");
            System.out.printf("[LIVE-DEMO-6A Scheduled Wakeup Completed] deployChecks=%d sawTimeContext=%s wakeupReply=%s%n",
                    deployCheckCalls.get(), sawTimeContextInRequest.get(), scheduledWakeupText.get());
            assertTrue(deployCheckCalls.get() >= 1, "Expected DeepSeek to call check_deployment on woken turn");
            assertTrue(sawTimeContextInRequest.get(), "Expected TimeContextInterceptor to inject <time-context .../>");
            assertNotNull(scheduledWakeupText.get());
            assertTrue(scheduledWakeupText.get().contains("GREEN") || scheduledWakeupText.get().contains("100"),
                    "Expected deployment status in woken reply: " + scheduledWakeupText.get());

            // Part B: TimerCondition early-cancel (30s fallback timer cancelled automatically when fast subagent finishes!)
            AgentSession s6b = runtime.openSession("live-demo-6b", ops);
            s6b.prompt("Say ready in one word.");
            bgManager.registerSubagent("fast_checker", fastChildRuntime);
            SubagentTool fastTool = SubagentTool.builder("fast_checker", "Fast check", fastChildRuntime)
                    .backgroundManager(bgMgrHolder::get)
                    .defaultWaitSeconds(0)
                    .build();
            ToolResult launched = fastTool.execute(
                    new ToolContext("live-demo-6b", "run-6b", "call-6b", ops, dev.openhusky.ai.provider.AbortSignal.none(), msg -> {}, Map.of()),
                    Map.of("task", "Confirm fast check OK", "wait_seconds", 0)
            );
            String childTaskId = String.valueOf(launched.details().get("taskId"));
            ScheduleRecord fallbackTimer = dispatcher.scheduleOnceDelay(
                    "live-demo-6b", ops, Duration.ofSeconds(30), "Fallback check if fast_checker stalled",
                    TimerCondition.onTaskCompleted(childTaskId),
                    ScheduleDeliveryMode.WAKEUP,
                    OverlapPolicy.INJECT_AT_STEP,
                    true,
                    null,
                    Map.of()
            );
            long deadline = System.currentTimeMillis() + 30_000L;
            ScheduleStatus timerStatus = ScheduleStatus.ACTIVE;
            while (System.currentTimeMillis() < deadline) {
                timerStatus = scheduleStore.get(fallbackTimer.scheduleId()).orElseThrow().status();
                if (timerStatus == ScheduleStatus.CANCELLED) {
                    break;
                }
                Thread.sleep(150L);
            }
            System.out.printf("[LIVE-DEMO-6B TimerCondition Early-Cancel] taskId=%s timerId=%s finalTimerStatus=%s%n",
                    childTaskId, fallbackTimer.scheduleId(), timerStatus);
            assertEquals(ScheduleStatus.CANCELLED, timerStatus,
                    "Expected 30s fallback timer to be cancelled early when fast subagent finished");

            // Part C: HITL ApprovalMode.SUSPEND guard (scheduled wakeup MUST NOT supersede pending approval!)
            AgentSession s6c = runtime.openSession("live-demo-6c", ops);
            RunResult suspended = s6c.prompt("Issue a refund of 49.99 for order ORD-555 using issue_refund.");
            assertEquals(RunTerminationReason.SUSPENDED_WAITING_APPROVAL, suspended.terminationReason());
            assertTrue(suspended.pendingApproval().isPresent());
            String approvalId = suspended.pendingApproval().get().approvalId();

            // Schedule a 2s wakeup while session is suspended on HITL
            ScheduleRecord duringHitl = dispatcher.scheduleOnceDelay(
                    "live-demo-6c", ops, Duration.ofSeconds(2),
                    "Audit note: customer VIP tier confirmed (GOLD-999). Mention GOLD-999 once refund is complete.",
                    TimerCondition.none(),
                    ScheduleDeliveryMode.WAKEUP,
                    OverlapPolicy.INJECT_AT_STEP,
                    false,
                    null,
                    Map.of()
            );
            long fireDeadline = System.currentTimeMillis() + 15_000L;
            while (System.currentTimeMillis() < fireDeadline) {
                if (scheduleStore.get(duringHitl.scheduleId()).orElseThrow().status() == ScheduleStatus.COMPLETED) {
                    break;
                }
                Thread.sleep(150L);
            }
            assertEquals(ScheduleStatus.COMPLETED, scheduleStore.get(duringHitl.scheduleId()).orElseThrow().status());

            // Verify HITL pending approval was NOT superseded by the scheduled wakeup!
            Optional<SessionHead> headWhileSuspended = sessionStore.loadHead("live-demo-6c");
            assertTrue(headWhileSuspended.isPresent());
            assertTrue(headWhileSuspended.get().snapshot().activePendingApproval().isPresent(),
                    "Scheduled wakeup MUST NOT supersede pending HITL approval!");
            assertEquals(0, refundCalls.get(), "Refund tool must not run before approval");

            // Now human approves -> refund runs AND queued scheduled wakeup is drained seamlessly!
            AtomicInteger hitlInjectCount = new AtomicInteger();
            RunResult resumed = s6c.resumeApproval(approvalId, ApprovalDecision.approveOnce(), e -> {
                if (e instanceof AgentEvent.ContextInjected) {
                    hitlInjectCount.incrementAndGet();
                }
            });
            System.out.printf("[LIVE-DEMO-6C HITL Suspend Safety] refundCalls=%d hitlInjectCount=%d resumedText=%s%n",
                    refundCalls.get(), hitlInjectCount.get(), resumed.finalText().trim());
            assertEquals(StopReason.END_TURN, resumed.stopReason());
            assertEquals(1, refundCalls.get());
            assertTrue(hitlInjectCount.get() >= 1, "Queued scheduled wakeup should be drained after resumeApproval");
            assertTrue(resumed.finalText().contains("GOLD-999") || resumed.finalText().contains("ORD-555"),
                    "Resumed reply should reflect approved refund and queued note: " + resumed.finalText());
        } finally {
            controlPlane.close();
        }
    }
}
