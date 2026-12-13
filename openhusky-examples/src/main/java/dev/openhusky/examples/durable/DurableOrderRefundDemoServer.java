package dev.openhusky.examples.durable;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.openhusky.agui.AgUiJdkHttpHandler;
import dev.openhusky.agui.AgUiRunner;
import dev.openhusky.agui.DurableAgUiStreamBridge;
import dev.openhusky.agui.InMemoryEventStreamLog;
import dev.openhusky.ai.gateway.RetryInterceptor;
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
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.ai.transport.Providers;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.cluster.InMemoryRunControlPlane;
import dev.openhusky.core.cluster.InMemorySessionLeaseManager;
import dev.openhusky.core.durable.DurableInfrastructureException;
import dev.openhusky.core.durable.DurableTurnRuntime;
import dev.openhusky.core.durable.InMemoryApprovalStore;
import dev.openhusky.core.durable.InMemoryToolExecutionJournal;
import dev.openhusky.core.durable.InMemoryTurnStore;
import dev.openhusky.core.durable.JournalResultPayload;
import dev.openhusky.core.durable.ReconciliationDeniedException;
import dev.openhusky.core.durable.ReconciliationOutcome;
import dev.openhusky.core.durable.ReconciliationResolution;
import dev.openhusky.core.durable.TurnRecord;
import dev.openhusky.core.durable.UnknownEffectInfo;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.ApprovalMode;
import dev.openhusky.core.runtime.SessionAccessPolicy;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.InMemorySessionStore;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Runnable reference HTTP/SSE service showcasing OpenHusky RFC-028 Lightweight Durable Turn Runtime.
 *
 * <p>Pure JDK 17+ (zero Spring, zero Reactor). Runs 100% offline with a deterministic scripted LLM
 * by default, or automatically connects to a real LiteLLM / OpenAI-compatible gateway when
 * {@code LITELLM_BASE_URL} and {@code LITELLM_API_KEY} are configured.</p>
 *
 * <p>Endpoints:</p>
 * <ul>
 *   <li>{@code POST /agui/turns} (JSON {@code 202} or {@code Accept: text/event-stream} live SSE)</li>
 *   <li>{@code GET /agui/turns/{turnId}} (sanitized {@code TurnView} with tenant isolation)</li>
 *   <li>{@code GET /agui/runs/{turnId}/stream} (resumable AG-UI SSE with {@code Last-Event-ID})</li>
 *   <li>{@code POST /demo/approvals} ({@code {"turnId","approvalId","approved":true}})</li>
 *   <li>{@code POST /demo/reconcile} ({@code {"turnId","receipt"}} — requires {@code X-User: ops-admin})</li>
 *   <li>{@code GET /demo/stats} (live tool execution counters)</li>
 * </ul>
 */
public final class DurableOrderRefundDemoServer implements AutoCloseable {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();

    private final HttpServer server;
    private final ExecutorService httpExecutor;
    private final AgentRuntime agentRuntime;
    private final DurableTurnRuntime durableRuntime;
    private final DurableAgUiStreamBridge streamBridge;
    private final AgUiRunner agUiRunner;
    private final AtomicInteger lookupCalls = new AtomicInteger();
    private final AtomicInteger refundCalls = new AtomicInteger();
    private final AtomicInteger chargeCalls = new AtomicInteger();
    private final AtomicBoolean crashNextCharge = new AtomicBoolean(false);
    private final boolean liveModel;
    private final String modelId;

    private DurableOrderRefundDemoServer(int port, LlmClient llmClient, ModelSpec model, boolean liveModel) throws IOException {
        this.liveModel = liveModel;
        this.modelId = model.id();

        Clock clock = Clock.systemUTC();
        InMemorySessionStore sessionStore = new InMemorySessionStore();
        InMemorySessionLeaseManager leaseManager = new InMemorySessionLeaseManager(clock, sessionStore);
        InMemoryRunControlPlane controlPlane = new InMemoryRunControlPlane();
        InMemoryApprovalStore approvalStore = new InMemoryApprovalStore(clock);
        InMemoryTurnStore turnStore = new InMemoryTurnStore(leaseManager, sessionStore, approvalStore, clock);
        InMemoryToolExecutionJournal journal = new InMemoryToolExecutionJournal(turnStore, sessionStore, clock);
        InMemoryEventStreamLog streamLog = new InMemoryEventStreamLog();

        AgentTool lookupOrder = new AgentTool() {
            @Override public ToolSpec spec() {
                return new ToolSpec("lookup_order", "Look up an order amount and status by order_id.",
                        schema("{\"type\":\"object\",\"properties\":{\"order_id\":{\"type\":\"string\"}},\"required\":[\"order_id\"]}"));
            }
            @Override public boolean readOnly() { return true; }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                lookupCalls.incrementAndGet();
                String orderId = String.valueOf(args.getOrDefault("order_id", "ORD-555"));
                return ToolResult.ok("{\"order_id\":\"" + orderId + "\",\"amount_usd\":180,\"status\":\"PAID\"}");
            }
        };

        AgentTool refundOrder = new AgentTool() {
            @Override public ToolSpec spec() {
                return new ToolSpec("refund_order", "Issue a full refund for an order (requires human approval).",
                        schema("{\"type\":\"object\",\"properties\":{\"order_id\":{\"type\":\"string\"}},\"required\":[\"order_id\"]}"));
            }
            @Override public boolean readOnly() { return false; }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                refundCalls.incrementAndGet();
                String orderId = String.valueOf(args.getOrDefault("order_id", "ORD-555"));
                return ToolResult.okWithState(
                        "{\"refunded\":true,\"order_id\":\"" + orderId + "\",\"refund_ref\":\"RF-DEMO-2026\"}",
                        "billing", Map.of("lastRefundRef", "RF-DEMO-2026"));
            }
        };

        AgentTool chargeCard = new AgentTool() {
            @Override public ToolSpec spec() {
                return new ToolSpec("charge_card", "Charge customer card for an order (fail-closed on mid-flight crash).",
                        schema("{\"type\":\"object\",\"properties\":{\"order_id\":{\"type\":\"string\"},\"amount_usd\":{\"type\":\"integer\"}},\"required\":[\"order_id\",\"amount_usd\"]}"));
            }
            @Override public boolean readOnly() { return false; }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                chargeCalls.incrementAndGet();
                if (crashNextCharge.compareAndSet(true, false)) {
                    throw new DurableInfrastructureException("Simulated process crash mid-payment", null);
                }
                return ToolResult.ok("{\"charged\":true,\"receipt\":\"RCP-DEMO-DIRECT\"}");
            }
        };

        PermissionPolicy policy = new PermissionPolicy.Builder()
                .allow("lookup_order", "charge_card")
                .requireApproval("refund_order")
                .build();

        this.agentRuntime = AgentRuntime.builder()
                .instanceId("durable-demo-pod")
                .llmClient(llmClient)
                .model(model)
                .temperature(0.0)
                .systemPrompt("You are a concise order & billing assistant. Always call the requested tool directly without preamble, then state all IDs/amounts/references clearly.")
                .sessionStore(sessionStore)
                .leaseManager(leaseManager)
                .controlPlane(controlPlane)
                .turnStore(turnStore)
                .toolExecutionJournal(journal)
                .approvalStore(approvalStore)
                .sessionAccessPolicy(SessionAccessPolicy.TENANT_ISOLATED)
                .permissionPolicy(policy)
                .approvalMode(ApprovalMode.SUSPEND)
                .tool(lookupOrder)
                .tool(refundOrder)
                .tool(chargeCard)
                .build();

        this.durableRuntime = DurableTurnRuntime.builder(agentRuntime)
                .instanceId("durable-demo-pod")
                .pollInterval(Duration.ofMillis(30))
                .baseRetryBackoff(Duration.ofMillis(50))
                .maxRetryBackoff(Duration.ofMillis(100))
                .reconciliationPolicy((op, turn, info, res) -> "ops-admin".equals(op.id()))
                .autoStart(true)
                .build();

        this.streamBridge = DurableAgUiStreamBridge.attach(durableRuntime, streamLog);
        this.agUiRunner = AgUiRunner.builder(agentRuntime)
                .eventStreamLog(streamLog)
                .durableTurnRuntime(durableRuntime)
                .durableStreamBridge(streamBridge)
                .build();

        AgUiJdkHttpHandler agUiHandler = AgUiJdkHttpHandler.builder(agUiRunner)
                .principalResolver(DurableOrderRefundDemoServer::resolvePrincipal)
                .heartbeatInterval(Duration.ZERO)
                .build();

        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        this.httpExecutor = HuskyExecutors.newVirtualOrCachedExecutor("durable-demo-http-");
        this.server.setExecutor(httpExecutor);
        this.server.createContext("/agui", agUiHandler);
        this.server.createContext("/demo/health", ex -> sendJson(ex, 200, MAPPER.writeValueAsString(Map.of(
                "status", "UP",
                "mode", liveModel ? "live" : "offline-scripted",
                "model", modelId
        ))));
        this.server.createContext("/demo/stats", ex -> sendJson(ex, 200, MAPPER.writeValueAsString(Map.of(
                "lookupCalls", lookupCalls.get(),
                "refundCalls", refundCalls.get(),
                "chargeCalls", chargeCalls.get()
        ))));
        this.server.createContext("/demo/approvals", this::handleApproval);
        this.server.createContext("/demo/reconcile", this::handleReconcile);
        this.server.start();
    }

    public static DurableOrderRefundDemoServer startOffline(int port) throws IOException {
        ModelSpec model = new ModelSpec(
                "scripted-durable-demo", "scripted", ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
                32_000, 2048,
                new ModelSpec.Capabilities(true, false, false, true),
                new ModelSpec.Pricing(0, 0, 0, 0));
        return new DurableOrderRefundDemoServer(port, LlmClient.of(scriptedProvider()), model, false);
    }

    public static DurableOrderRefundDemoServer startFromEnv(int port) throws IOException {
        String baseUrl = System.getenv("LITELLM_BASE_URL");
        String apiKey = System.getenv("LITELLM_API_KEY");
        if (baseUrl == null || baseUrl.isBlank() || apiKey == null || apiKey.isBlank()) {
            return startOffline(port);
        }
        String modelId = System.getenv().getOrDefault("LITELLM_MODEL", "deepseek-v4-1-flash-1017");
        ModelSpec model = new ModelSpec(
                modelId, "litellm", ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
                128_000, 16_384,
                new ModelSpec.Capabilities(true, false, false, true),
                new ModelSpec.Pricing(0.50, 2.00, 0.10, 0.0));
        LlmClient client = LlmClient.of(Providers.litellm(baseUrl, apiKey))
                .withInterceptor(RetryInterceptor.builder()
                        .maxRetries(3).initialBackoff(Duration.ofMillis(300)).build());
        return new DurableOrderRefundDemoServer(port, client, model, true);
    }

    public int port() {
        return server.getAddress().getPort();
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + port();
    }

    public void armNextChargeCrash() {
        crashNextCharge.set(true);
    }

    public int lookupCalls() { return lookupCalls.get(); }
    public int refundCalls() { return refundCalls.get(); }
    public int chargeCalls() { return chargeCalls.get(); }

    private void handleApproval(HttpExchange ex) throws IOException {
        Principal principal = resolvePrincipal(ex);
        if (principal == null) {
            sendJson(ex, 401, "{\"error\":\"Missing X-User header\"}");
            return;
        }
        try {
            JsonNode req = MAPPER.readTree(ex.getRequestBody());
            JsonNode turnIdNode = req != null ? req.get("turnId") : null;
            JsonNode approvalIdNode = req != null ? req.get("approvalId") : null;
            JsonNode approvedNode = req != null ? req.get("approved") : null;
            if (turnIdNode == null || !turnIdNode.isTextual() || turnIdNode.asText().isBlank()
                    || approvalIdNode == null || !approvalIdNode.isTextual() || approvalIdNode.asText().isBlank()
                    || approvedNode == null || !approvedNode.isBoolean()) {
                sendJson(ex, 400, "{\"error\":\"turnId, approvalId, and explicit boolean approved are required\"}");
                return;
            }
            String turnId = turnIdNode.asText();
            String approvalId = approvalIdNode.asText();
            boolean approved = approvedNode.asBoolean();
            ApprovalDecision decision = approved
                    ? ApprovalDecision.approveOnce()
                    : ApprovalDecision.reject("Rejected via demo endpoint");
            TurnRecord resumed = durableRuntime.resumeApproval(principal, turnId, approvalId, decision);
            sendJson(ex, 200, MAPPER.writeValueAsString(Map.of(
                    "turnId", resumed.turnId(),
                    "status", resumed.status().name()
            )));
        } catch (Exception e) {
            sendJson(ex, 400, MAPPER.writeValueAsString(Map.of("error", String.valueOf(e.getMessage()))));
        }
    }

    private void handleReconcile(HttpExchange ex) throws IOException {
        Principal principal = resolvePrincipal(ex);
        if (principal == null) {
            sendJson(ex, 401, "{\"error\":\"Missing X-User header\"}");
            return;
        }
        try {
            JsonNode req = MAPPER.readTree(ex.getRequestBody());
            String turnId = req.get("turnId").asText();
            String receipt = req.path("receipt").asText("RCP-RECONCILED-DEMO");
            List<UnknownEffectInfo> unknowns = durableRuntime.listUnknownEffects(principal, turnId);
            if (unknowns.isEmpty()) {
                sendJson(ex, 404, "{\"error\":\"No unknown effects for turn\"}");
                return;
            }
            UnknownEffectInfo u = unknowns.get(0);
            ReconciliationResolution resolution = ReconciliationResolution.supplyResult(
                    JournalResultPayload.fromToolResult(
                            ToolResult.ok("{\"charged\":true,\"receipt\":\"" + receipt + "\"}"), null),
                    "Verified in external payment ledger");
            ReconciliationOutcome outcome = durableRuntime.reconcileUnknownEffect(
                    principal, turnId, u.invocationId(), resolution);
            sendJson(ex, 200, MAPPER.writeValueAsString(Map.of(
                    "turnId", turnId,
                    "toolName", u.toolName(),
                    "turnResumed", outcome.turnResumed()
            )));
        } catch (ReconciliationDeniedException denied) {
            sendJson(ex, 403, MAPPER.writeValueAsString(Map.of("error", "Reconciliation denied")));
        } catch (Exception e) {
            sendJson(ex, 400, MAPPER.writeValueAsString(Map.of("error", String.valueOf(e.getMessage()))));
        }
    }

    private static Principal resolvePrincipal(HttpExchange ex) {
        String user = ex.getRequestHeaders().getFirst("X-User");
        String tenant = ex.getRequestHeaders().getFirst("X-Tenant");
        if (user == null || user.isBlank()) {
            return null;
        }
        return Principal.of(user, (tenant != null && !tenant.isBlank()) ? tenant : "acme");
    }

    private static void sendJson(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static ObjectNode schema(String json) {
        try {
            return (ObjectNode) MAPPER.readTree(json);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static LlmProvider scriptedProvider() {
        return (ChatRequest req, AbortSignal sig, Consumer<StreamEvent> onEvent) -> {
            String lastUser = "";
            ContentBlock.ToolResultBlock lastTool = null;
            for (Message m : req.messages()) {
                if (m instanceof Message.UserMessage um) {
                    lastUser = um.plainText();
                    lastTool = null;
                } else if (m instanceof Message.ToolMessage tm && !tm.toolResults().isEmpty()) {
                    List<ContentBlock.ToolResultBlock> results = tm.toolResults();
                    lastTool = results.get(results.size() - 1);
                }
            }
            if (lastTool != null) {
                String text = "Completed (" + lastTool.toolName() + "): " + lastTool.content();
                emitText(text, onEvent);
                return new ChatResponse(
                        new Message.AssistantMessage(List.of(new ContentBlock.TextBlock(text)),
                                StopReason.END_TURN, TokenUsage.ZERO, Map.of()),
                        StopReason.END_TURN, TokenUsage.ZERO, "scripted-durable-demo");
            }
            String lower = lastUser.toLowerCase();
            if (lower.contains("refund")) {
                return toolResponse("tc-refund", "refund_order", "{\"order_id\":\"ORD-555\"}", onEvent);
            }
            if (lower.contains("charge")) {
                return toolResponse("tc-charge", "charge_card", "{\"order_id\":\"ORD-777\",\"amount_usd\":45}", onEvent);
            }
            return toolResponse("tc-lookup", "lookup_order", "{\"order_id\":\"ORD-555\"}", onEvent);
        };
    }

    private static ChatResponse toolResponse(String id, String name, String argsJson, Consumer<StreamEvent> onEvent) {
        ContentBlock.ToolCallBlock block = new ContentBlock.ToolCallBlock(id, name, argsJson);
        if (onEvent != null) {
            onEvent.accept(new StreamEvent.ToolCallStart(0, id, name));
            onEvent.accept(new StreamEvent.ToolCallDelta(0, id, argsJson));
            onEvent.accept(new StreamEvent.ToolCallEnd(0, block));
        }
        return new ChatResponse(
                new Message.AssistantMessage(List.of(block),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                StopReason.TOOL_USE, TokenUsage.ZERO, "scripted-durable-demo");
    }

    private static void emitText(String text, Consumer<StreamEvent> onEvent) {
        if (onEvent != null) {
            onEvent.accept(new StreamEvent.TextDelta(text));
        }
    }

    @Override
    public void close() {
        server.stop(0);
        HuskyExecutors.close(httpExecutor);
        agUiRunner.close();
        streamBridge.close();
        durableRuntime.close();
        agentRuntime.close();
    }

    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(System.getenv().getOrDefault("DEMO_PORT", "18090"));
        try (DurableOrderRefundDemoServer demo = startFromEnv(port)) {
            System.out.println("DurableOrderRefundDemoServer listening on " + demo.baseUrl()
                    + " (mode=" + (demo.liveModel ? "live" : "offline-scripted") + ", model=" + demo.modelId + ")");
            System.out.flush();
            Thread.currentThread().join();
        }
    }
}
