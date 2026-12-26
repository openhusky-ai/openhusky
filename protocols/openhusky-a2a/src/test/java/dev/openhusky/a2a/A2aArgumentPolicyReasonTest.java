package dev.openhusky.a2a;

import dev.openhusky.a2a.model.A2aPart;
import dev.openhusky.a2a.model.A2aTask;
import dev.openhusky.a2a.model.A2aTaskState;
import dev.openhusky.a2a.server.A2aTaskRunner;
import dev.openhusky.a2a.server.InMemoryA2aTaskStore;
import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.durable.DurableTurnRuntime;
import dev.openhusky.core.durable.InMemoryApprovalStore;
import dev.openhusky.core.durable.InMemoryToolExecutionJournal;
import dev.openhusky.core.durable.InMemoryTurnStore;
import dev.openhusky.core.durable.TurnRecord;
import dev.openhusky.core.durable.TurnStatus;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.SessionEntry;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static dev.openhusky.core.policy.PermissionPolicy.Decision.ALLOW;
import static dev.openhusky.core.policy.PermissionPolicy.Decision.REQUIRE_APPROVAL;
import static org.junit.jupiter.api.Assertions.*;

class A2aArgumentPolicyReasonTest {

    private static final ModelSpec MODEL = new ModelSpec(
            "stub-model", "stub", ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS, 128_000, 4096,
            ModelSpec.Capabilities.standard(), ModelSpec.Pricing.ZERO);

    @Test
    void durableA2aApprovalDataPartIncludesSafeReasonOnlyAndNeverExposesMetadata() {
        InMemorySessionStore ss = new InMemorySessionStore();
        InMemoryApprovalStore as = new InMemoryApprovalStore();
        InMemoryTurnStore ts = new InMemoryTurnStore(
                new dev.openhusky.core.cluster.InMemorySessionLeaseManager(), ss, as, java.time.Clock.systemUTC());
        InMemoryToolExecutionJournal j = new InMemoryToolExecutionJournal(ts, ss);
        InMemoryA2aTaskStore taskStore = new InMemoryA2aTaskStore();

        LlmProvider provider = (ChatRequest req, AbortSignal sig, java.util.function.Consumer<dev.openhusky.ai.model.StreamEvent> cb) -> new ChatResponse(
                new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("c1", "refund", "{\"amountInCents\":50000}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
        LlmClient llm = new LlmClient(provider, List.of());

        AgentTool refund = new AgentTool() {
            @Override
            public ToolSpec spec() {
                return new ToolSpec("refund", "Refund order",
                        ProviderConfig.sharedObjectMapper().createObjectNode().put("type", "object"));
            }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                return ToolResult.ok("refunded");
            }
        };

        PermissionPolicy policy = PermissionPolicy.failClosed()
                .allow("refund")
                .argumentPolicy("refund", "refund-a2a-v1", r -> r.requireLong("amountInCents") > 10_000 ? REQUIRE_APPROVAL : ALLOW)
                .build();

        try (AgentRuntime runtime = AgentRuntime.builder()
                .llmClient(llm)
                .model(MODEL)
                .sessionStore(ss)
                .turnStore(ts)
                .approvalStore(as)
                .toolExecutionJournal(j)
                .permissionPolicy(policy)
                .approvalMode(dev.openhusky.core.runtime.ApprovalMode.SUSPEND)
                .interactionConfig(dev.openhusky.core.interaction.InteractionConfig.builder().enabled(true).build())
                .tool(refund)
                .build();
             DurableTurnRuntime dtr = DurableTurnRuntime.builder(runtime).workerEnabled(false).build()) {
            A2aTaskRunner runner = A2aTaskRunner.builder(runtime)
                    .taskStore(taskStore)
                    .durableTurnRuntime(dtr)
                    .build();

            Principal alice = Principal.of("alice", "t1");
            A2aTask submitted = runner.sendMessage(
                    dev.openhusky.a2a.model.A2aSendParams.of(
                            dev.openhusky.a2a.model.A2aMessage.userText("refund 500", "ctx-a2a", null)),
                    alice);
            assertTrue(dtr.processNextTurnOnce());

            TurnRecord paused = dtr.getTurn(alice, submitted.id()).orElseThrow();
            assertEquals(TurnStatus.SUSPENDED_WAITING_APPROVAL, paused.status());

            A2aTask fetched = runner.getTask(submitted.id(), 0, alice);
            assertEquals(A2aTaskState.INPUT_REQUIRED, fetched.status().state());
            A2aPart.DataPart dataPart = fetched.status().message().parts().stream()
                    .filter(p -> p instanceof A2aPart.DataPart)
                    .map(p -> (A2aPart.DataPart) p)
                    .findFirst()
                    .orElseThrow();

            Map<String, Object> data = dataPart.data();
            assertEquals("approval", data.get("type"));
            assertEquals(paused.checkpoint().activeApprovalId(), data.get("approvalId"));
            assertNotNull(data.get("reason"));
            String reason = data.get("reason").toString();
            assertTrue(reason.contains("refund-a2a-v1"));
            assertTrue(reason.contains("one-time"));
            assertFalse(reason.contains("50000"));
            assertFalse(data.containsKey("metadata"));
            assertFalse(data.containsKey("openhusky.argPolicy.version"));

            // If a mismatched incarnation is written on PendingApprovalEntry, reason MUST NOT be exposed
            SessionEntry.PendingApprovalEntry pa = ss.loadHead("ctx-a2a").orElseThrow().snapshot().activePendingApproval().orElseThrow();
            ss.appendToLeaf("ctx-a2a", p -> new SessionEntry.PendingApprovalEntry(
                    UUID.randomUUID().toString(), p, Instant.now(),
                    pa.approvalId(), pa.runId(), pa.turnIndex(), pa.stepIndex(), pa.stepInTurn(),
                    SessionEntry.PendingApprovalEntry.STATUS_PENDING, pa.assistantMessageEntryId(),
                    pa.pendingToolCallId(), pa.pendingToolName(), pa.pendingToolArgumentsJson(),
                    pa.reason(), pa.remainingToolCalls(), pa.completedResults(),
                    pa.completedToolDetails(), pa.completedApprovalModifications(),
                    pa.modelId(), pa.providerId(), pa.policyFingerprint(),
                    Map.of(
                            "openhusky.durable.turnId", pa.metadata().get("openhusky.durable.turnId"),
                            "openhusky.durable.executionIncarnation", "wrong-incarnation",
                            "openhusky.argPolicy.version", "1")));

            A2aTask mismatched = runner.getTask(submitted.id(), 0, alice);
            A2aPart.DataPart mismatchPart = mismatched.status().message().parts().stream()
                    .filter(p -> p instanceof A2aPart.DataPart)
                    .map(p -> (A2aPart.DataPart) p)
                    .findFirst()
                    .orElseThrow();
            assertFalse(mismatchPart.data().containsKey("reason"),
                    "Reason must not be exposed when executionIncarnation does not match");
        }
    }
}
