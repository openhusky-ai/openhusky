package dev.openhusky.agui;

import com.sun.net.httpserver.HttpServer;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.guardrail.GuardrailAction;
import dev.openhusky.core.guardrail.GuardrailDirection;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.quota.QuotaExceededException;
import dev.openhusky.core.quota.QuotaPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.ApprovalMode;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class AgUiGuardrailAndQuotaTest {

    private static final ModelSpec MODEL = ModelSpec.custom("mock-model", 32_000, 4_096);

    @Test
    void eventMapperClosesOpenTextAndSetsRetractedMessageIdAndMapsQuotaExceeded() {
        AgUiEventMapper mapper = new AgUiEventMapper("thread-1", "run-1");

        List<AgUiEvent> startText = mapper.map(new AgentEvent.TextDelta("thread-1", "run-1", "partial ", Instant.now()));
        AgUiEvent.TextMessageStart msgStart = assertInstanceOf(AgUiEvent.TextMessageStart.class, startText.get(0));
        String firstMsgId = msgStart.messageId();

        List<AgUiEvent> triggered = mapper.map(new AgentEvent.GuardrailTriggered(
                "thread-1", "run-1", GuardrailDirection.OUTPUT, "my-guard", "UNSAFE",
                "flagged", GuardrailAction.BLOCK, true, Instant.now()));
        assertEquals(2, triggered.size());
        AgUiEvent.TextMessageEnd closed = assertInstanceOf(AgUiEvent.TextMessageEnd.class, triggered.get(0));
        assertEquals(firstMsgId, closed.messageId());
        AgUiEvent.Custom custom = assertInstanceOf(AgUiEvent.Custom.class, triggered.get(1));
        assertEquals("openhusky:guardrail_triggered", custom.name());
        @SuppressWarnings("unchecked")
        Map<String, Object> val = (Map<String, Object>) custom.value();
        assertEquals("OUTPUT", val.get("direction"));
        assertEquals("BLOCK", val.get("action"));
        assertEquals(Boolean.TRUE, val.get("retractPrevious"));
        assertEquals(firstMsgId, val.get("retractedMessageId"));

        // Subsequent replacement TextDelta opens a fresh TextMessageStart with a NEW messageId
        List<AgUiEvent> replacement = mapper.map(new AgentEvent.TextDelta("thread-1", "run-1", "Safe refusal", Instant.now()));
        AgUiEvent.TextMessageStart newStart = assertInstanceOf(AgUiEvent.TextMessageStart.class, replacement.get(0));
        assertNotEquals(firstMsgId, newStart.messageId());

        // QuotaExceeded custom event
        List<AgUiEvent> quotaEvents = mapper.map(new AgentEvent.QuotaExceeded(
                "thread-1", "run-1", "TPM", "Tokens limit", Duration.ofSeconds(15), Instant.now()));
        assertEquals(1, quotaEvents.size());
        AgUiEvent.Custom quotaCustom = assertInstanceOf(AgUiEvent.Custom.class, quotaEvents.get(0));
        assertEquals("openhusky:quota_exceeded", quotaCustom.name());
        @SuppressWarnings("unchecked")
        Map<String, Object> qVal = (Map<String, Object>) quotaCustom.value();
        assertEquals("TPM", qVal.get("quotaType"));
        assertEquals(15_000L, qVal.get("retryAfterMs"));
    }

    @Test
    void httpProtocolMapsQuotaExceededWithCeilRetryAfterSeconds() {
        AgUiHttpProtocol.HttpError subSecond = AgUiHttpProtocol.mapException(
                new QuotaExceededException("RPM", "slow down", Duration.ofMillis(250)));
        assertEquals(429, subSecond.statusCode());
        assertEquals("1", subSecond.headers().get("Retry-After"));

        AgUiHttpProtocol.HttpError exact = AgUiHttpProtocol.mapException(
                new QuotaExceededException("DAILY_COST", "budget exhausted", Duration.ofSeconds(42)));
        assertEquals(429, exact.statusCode());
        assertEquals("42", exact.headers().get("Retry-After"));

        // Backward-compatible 2-arg HttpError still works
        AgUiHttpProtocol.HttpError legacy = new AgUiHttpProtocol.HttpError(400, "bad");
        assertTrue(legacy.headers().isEmpty());
    }

    @Test
    void jdkHttpHandlerReturns429WithRetryAfterOnRunAndApprove() throws Exception {
        AtomicBoolean rejectQuota = new AtomicBoolean(true);
        QuotaPolicy toggleQuota = req -> {
            if (rejectQuota.get()) {
                throw new QuotaExceededException("RPM", "Too many requests", Duration.ofSeconds(17));
            }
            return QuotaPolicy.unlimited().acquireRun(req);
        };

        AgentTool writeTool = new AgentTool() {
            @Override public ToolSpec spec() {
                return new ToolSpec("write_doc", "write", ProviderConfig.sharedObjectMapper().createObjectNode().put("type", "object"));
            }
            @Override public boolean readOnly() { return false; }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) { return ToolResult.ok("written"); }
        };

        LlmProvider provider = (req, sig, onEvent) -> {
            Message.AssistantMessage msg = new Message.AssistantMessage(
                    List.of(new ContentBlock.ToolCallBlock("c1", "write_doc", "{}")),
                    StopReason.TOOL_USE, new TokenUsage(5, 5, 0, 0), Map.of());
            return new ChatResponse(msg, StopReason.TOOL_USE, msg.usage(), MODEL.id());
        };

        AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .tool(writeTool)
                .permissionPolicy(PermissionPolicy.failClosed().requireApprovalForWrites().build())
                .approvalMode(ApprovalMode.SUSPEND)
                .quotaPolicy(toggleQuota)
                .build();
        AgUiRunner runner = AgUiRunner.builder(runtime).build();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/agui", AgUiJdkHttpHandler.builder(runner)
                .principalResolver(ex -> Principal.anonymous())
                .build());
        server.start();
        try {
            int port = server.getAddress().getPort();
            HttpClient client = HttpClient.newHttpClient();

            // 1. POST /agui/run -> HTTP 429 + Retry-After: 17 + Access-Control-Expose-Headers: Retry-After
            HttpResponse<String> runResp = client.send(HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:" + port + "/agui/run"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(
                            "{\"threadId\":\"t-429\",\"messages\":[{\"id\":\"m1\",\"role\":\"user\",\"content\":\"hi\"}]}"))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(429, runResp.statusCode());
            assertEquals("17", runResp.headers().firstValue("Retry-After").orElse(null));
            assertEquals("Retry-After", runResp.headers().firstValue("Access-Control-Expose-Headers").orElse(null));

            // 2. Suspend a run while quota allows, then flip quota to reject and POST /agui/approve -> HTTP 429 + Retry-After!
            rejectQuota.set(false);
            RunResult suspended = runtime.openSession("t-approve-429", Principal.anonymous()).prompt("write it");
            assertEquals(RunTerminationReason.SUSPENDED_WAITING_APPROVAL, suspended.terminationReason());
            String approvalId = suspended.pendingApproval().orElseThrow().approvalId();

            rejectQuota.set(true);
            HttpResponse<String> approveResp = client.send(HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:" + port + "/agui/approve"))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(
                            "{\"threadId\":\"t-approve-429\",\"approvalId\":\"" + approvalId + "\",\"decision\":\"APPROVE_ONCE\"}"))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(429, approveResp.statusCode());
            assertEquals("17", approveResp.headers().firstValue("Retry-After").orElse(null));
        } finally {
            server.stop(0);
            runner.close();
            runtime.close();
        }
    }
}
