package dev.openhusky.otel;

import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.ApprovalMode;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.testing.junit5.OpenTelemetryExtension;
import io.opentelemetry.sdk.trace.data.EventData;
import io.opentelemetry.sdk.trace.data.SpanData;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class OpenHuskyOtelByokAndHitlTest {

    @RegisterExtension
    static final OpenTelemetryExtension OTEL = OpenTelemetryExtension.create();

    private static final ModelSpec BYOK_MODEL = new ModelSpec(
            "claude-sonnet-byok",
            "anthropic",
            ModelSpec.Protocol.ANTHROPIC_MESSAGES,
            200_000,
            8_192,
            ModelSpec.Capabilities.full(),
            ModelSpec.Pricing.ZERO
    );

    @BeforeEach
    void clear() {
        OTEL.clearSpans();
    }

    @Test
    void recordsResolvedByokModelAndModifiedApprovalAttribute() {
        AtomicInteger step = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            if (step.incrementAndGet() == 1) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("tc-1", "write_note", "{\"text\":\"orig\"}")),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, new TokenUsage(10, 5, 0, 0), BYOK_MODEL.id());
            }
            return new ChatResponse(
                    Message.AssistantMessage.text("ok"),
                    StopReason.END_TURN, new TokenUsage(20, 5, 0, 0), BYOK_MODEL.id());
        };

        AgentTool writeTool = new AgentTool() {
            @Override
            public ToolSpec spec() {
                return new ToolSpec("write_note", "Write note",
                        ProviderConfig.sharedObjectMapper().createObjectNode().put("type", "object"));
            }

            @Override
            public boolean readOnly() {
                return false;
            }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                return ToolResult.ok("saved:" + arguments.get("text"));
            }
        };

        AgentRuntime.Builder builder = AgentRuntime.builder()
                .tool(writeTool)
                .permissionPolicy(PermissionPolicy.failClosed().requireApproval("write_note").build())
                .approvalHandler((req, sig) ->
                        ApprovalDecision.approveOnceWithModifiedArgs(Map.of("text", "edited")));
        OpenHuskyOtel.install(builder, OTEL.getOpenTelemetry(), OpenHuskyOtelConfig.builder()
                .agentName("byok-agent")
                .build());

        AgentRuntime runtime = builder.build();
        AgentSession session = runtime.openSession("otel-byok-1", Principal.of("u1", "t1"));
        session.prompt("save note",
                RunOptions.builder()
                        .llmClient(LlmClient.of(provider))
                        .model(BYOK_MODEL)
                        .build(),
                null);

        List<SpanData> spans = OTEL.getSpans();
        SpanData invokeSpan = spans.stream()
                .filter(s -> s.getName().equals("invoke_agent byok-agent"))
                .findFirst().orElseThrow();
        assertEquals("anthropic", invokeSpan.getAttributes().get(AttributeKey.stringKey("gen_ai.provider.name")));
        assertEquals("claude-sonnet-byok", invokeSpan.getAttributes().get(AttributeKey.stringKey("gen_ai.request.model")));

        EventData resolvedEvent = invokeSpan.getEvents().stream()
                .filter(e -> "openhusky.approval_resolved".equals(e.getName()))
                .findFirst().orElseThrow();
        assertEquals(Boolean.TRUE, resolvedEvent.getAttributes().get(AttributeKey.booleanKey("approved")));
        assertEquals(Boolean.TRUE, resolvedEvent.getAttributes().get(AttributeKey.booleanKey("modified")));
        assertEquals("COMPLETED", invokeSpan.getAttributes().get(AttributeKey.stringKey("openhusky.run.termination_reason")));
        assertEquals(Boolean.FALSE, invokeSpan.getAttributes().get(AttributeKey.booleanKey("openhusky.run.suspended")));
    }

    @Test
    void recordsSuspendedTerminationReasonAndSuspendedAttributeOnSuspendHitlRun() {
        LlmProvider provider = (req, sig, onEvent) -> new ChatResponse(
                new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("tc-susp-1", "refund_order", "{\"orderId\":\"ORD-7\"}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                StopReason.TOOL_USE, new TokenUsage(15, 7, 0, 0), BYOK_MODEL.id());

        AgentTool refundTool = new AgentTool() {
            @Override
            public ToolSpec spec() {
                return new ToolSpec("refund_order", "Refund order",
                        ProviderConfig.sharedObjectMapper().createObjectNode().put("type", "object"));
            }

            @Override
            public boolean readOnly() {
                return false;
            }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                return ToolResult.ok("refunded:" + arguments.get("orderId"));
            }
        };

        AgentRuntime.Builder builder = AgentRuntime.builder()
                .provider(provider)
                .model(BYOK_MODEL)
                .tool(refundTool)
                .approvalMode(ApprovalMode.SUSPEND)
                .permissionPolicy(PermissionPolicy.failClosed().requireApproval("refund_order").build());
        OpenHuskyOtel.install(builder, OTEL.getOpenTelemetry(), OpenHuskyOtelConfig.builder()
                .agentName("suspend-agent")
                .build());

        AgentRuntime runtime = builder.build();
        AgentSession session = runtime.openSession("otel-suspend-1", Principal.of("u1", "t1"));
        RunResult result = session.prompt("Refund ORD-7");

        assertEquals(RunTerminationReason.SUSPENDED_WAITING_APPROVAL, result.terminationReason());
        assertTrue(result.pendingApproval().isPresent());

        SpanData invokeSpan = OTEL.getSpans().stream()
                .filter(s -> s.getName().equals("invoke_agent suspend-agent"))
                .findFirst().orElseThrow();
        assertEquals("SUSPENDED_WAITING_APPROVAL",
                invokeSpan.getAttributes().get(AttributeKey.stringKey("openhusky.termination.reason")));
        assertEquals("SUSPENDED_WAITING_APPROVAL",
                invokeSpan.getAttributes().get(AttributeKey.stringKey("openhusky.run.termination_reason")));
        assertEquals(Boolean.TRUE,
                invokeSpan.getAttributes().get(AttributeKey.booleanKey("openhusky.run.suspended")));
        assertNotEquals(StatusCode.ERROR, invokeSpan.getStatus().getStatusCode());
    }
}
