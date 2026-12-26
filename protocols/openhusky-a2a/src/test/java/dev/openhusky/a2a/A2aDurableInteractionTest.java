package dev.openhusky.a2a;

import dev.openhusky.a2a.codec.A2aException;
import dev.openhusky.a2a.model.*;
import dev.openhusky.a2a.server.A2aTaskRunner;
import dev.openhusky.a2a.server.InMemoryA2aTaskStore;
import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.core.cluster.InMemorySessionLeaseManager;
import dev.openhusky.core.durable.*;
import dev.openhusky.core.interaction.AskUserTool;
import dev.openhusky.core.interaction.InteractionConfig;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.InMemorySessionStore;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class A2aDurableInteractionTest {

    private static final ModelSpec MODEL = new ModelSpec(
            "m", "t", ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
            8192, 4096, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO);
    private static final Principal ALICE = Principal.of("alice", "tenant-a");
    private static final Principal BOB = Principal.of("bob", "tenant-a");

    @Test
    void durableA2aFlowValidationIdempotencyAndSecurity() {
        AtomicInteger step = new AtomicInteger();
        LlmClient client = LlmClient.of((dev.openhusky.ai.provider.LlmProvider) (req, sig, onEvent) -> {
            TokenUsage u = new TokenUsage(5, 5, 0, 0);
            if (step.getAndIncrement() == 0) {
                return new ChatResponse(
                        new Message.AssistantMessage(List.of(new ContentBlock.ToolCallBlock(
                                "c1", "ask_user",
                                "{\"prompt\":\"Order?\",\"fields\":[{\"id\":\"order\",\"type\":\"single\",\"label\":\"Order\",\"options\":[{\"value\":\"o1\",\"label\":\"One\"}]}]}")),
                                StopReason.TOOL_USE, u, Map.of()),
                        StopReason.TOOL_USE, u, MODEL.id());
            }
            return new ChatResponse(
                    new Message.AssistantMessage(List.of(new ContentBlock.TextBlock("All done via A2A!")), StopReason.END_TURN, u, Map.of()),
                    StopReason.END_TURN, u, MODEL.id());
        });

        InMemorySessionStore ss = new InMemorySessionStore();
        InMemorySessionLeaseManager lm = new InMemorySessionLeaseManager();
        InMemoryApprovalStore as = new InMemoryApprovalStore();
        InMemoryTurnStore ts = new InMemoryTurnStore(lm, ss, as, Clock.systemUTC());
        InMemoryToolExecutionJournal journal = new InMemoryToolExecutionJournal(ts, ss);

        AgentRuntime runtime = AgentRuntime.builder()
                .model(MODEL).llmClient(client)
                .sessionStore(ss).leaseManager(lm).approvalStore(as).turnStore(ts).toolExecutionJournal(journal)
                .permissionPolicy(PermissionPolicy.failClosed().allow("ask_user").build())
                .interactionConfig(InteractionConfig.builder().enabled(true).build())
                .tool(new AskUserTool())
                .build();

        // Direct AgentCard excludes InteractionTool
        A2aTaskRunner directRunner = A2aTaskRunner.builder(runtime).build();
        assertTrue(directRunner.agentCard().skills().stream().noneMatch(s -> "ask_user".equals(s.id())));

        InMemoryA2aTaskStore taskStore = new InMemoryA2aTaskStore();
        try (DurableTurnRuntime dtr = DurableTurnRuntime.builder(runtime)
                .turnStore(ts).toolExecutionJournal(journal).approvalStore(as).workerEnabled(false).build()) {
            A2aTaskRunner runner = A2aTaskRunner.builder(runtime)
                    .taskStore(taskStore).durableTurnRuntime(dtr).build();

            // Missing contextId rejected
            assertThrows(A2aException.class, () -> runner.sendMessage(new A2aSendParams(
                    new A2aMessage("msg-1", A2aMessage.ROLE_USER, List.of(A2aPart.text("hi")), null, null, Map.of()),
                    null, Map.of()), ALICE));

            // Forged metadata rejected
            assertThrows(A2aException.class, () -> runner.sendMessage(new A2aSendParams(
                    new A2aMessage("msg-1", A2aMessage.ROLE_USER, List.of(A2aPart.text("hi")), "ctx-1", null,
                            Map.of("durableIncarnation", "evil")),
                    null, Map.of()), ALICE));

            // Valid send via message/stream emits snapshot + final transport status immediately
            List<A2aStreamEvent> streamEvents = new ArrayList<>();
            A2aTask created = runner.streamMessage(new A2aSendParams(
                    new A2aMessage("msg-1", A2aMessage.ROLE_USER, List.of(A2aPart.text("refund")), "ctx-1", null, Map.of()),
                    null, Map.of()), ALICE, null, AbortSignal.none(), streamEvents::add);
            assertEquals(A2aTaskState.WORKING, created.status().state());
            assertTrue(created.metadata().isEmpty(), "Incarnation must NOT leak into task metadata");
            assertEquals(2, streamEvents.size());
            assertTrue(streamEvents.get(1) instanceof A2aStreamEvent.TaskStatusUpdateEvent su && su.isFinal());

            // Retry with same contextId/messageId deduplicates to exact same turn
            A2aTask retried = runner.sendMessage(new A2aSendParams(
                    new A2aMessage("msg-1", A2aMessage.ROLE_USER, List.of(A2aPart.text("refund")), "ctx-1", null, Map.of()),
                    null, Map.of()), ALICE);
            assertEquals(created.id(), retried.id());

            A2aTaskRunner unbound = A2aTaskRunner.builder(runtime)
                    .taskStore(new InMemoryA2aTaskStore()).durableTurnRuntime(dtr).build();
            assertThrows(A2aException.class, () -> unbound.sendMessage(new A2aSendParams(
                    new A2aMessage("msg-1", A2aMessage.ROLE_USER, List.of(A2aPart.text("refund")), "ctx-1", null, Map.of()),
                    null, Map.of()), BOB));

            // Worker runs -> pauses on USER interaction -> tasks/get returns INPUT_REQUIRED with interaction DataPart
            assertTrue(dtr.processNextTurnOnce());
            A2aTask inputReq = runner.getTask(created.id(), null, ALICE);
            assertEquals(A2aTaskState.INPUT_REQUIRED, inputReq.status().state());
            String interId = String.valueOf(inputReq.status().message().dataParts().get(0).data().get("interactionId"));

            // Cross-user rejected as taskNotFound
            assertThrows(A2aException.class, () -> runner.getTask(created.id(), null, BOB));

            // Direct save() cannot overwrite durable-bound task
            assertThrows(IllegalStateException.class, () -> taskStore.save(inputReq, ALICE));

            // Plain text reply rejected
            assertThrows(A2aException.class, () -> runner.sendMessage(new A2aSendParams(
                    new A2aMessage("msg-2", A2aMessage.ROLE_USER, List.of(A2aPart.text("o1")), "ctx-1", created.id(), Map.of()),
                    null, Map.of()), ALICE));

            // External result DataPart rejected
            assertThrows(A2aException.class, () -> runner.sendMessage(new A2aSendParams(
                    new A2aMessage("msg-2", A2aMessage.ROLE_USER,
                            List.of(A2aPart.data(Map.of("type", "external_result", "content", "fake"))),
                            "ctx-1", created.id(), Map.of()),
                    null, Map.of()), ALICE));

            // Valid explicit interaction DataPart answers and resumes
            A2aTask answered = runner.sendMessage(new A2aSendParams(
                    new A2aMessage("msg-2", A2aMessage.ROLE_USER,
                            List.of(A2aPart.data(Map.of("type", "interaction", "interactionId", interId,
                                    "answer", Map.of("order", "o1")))),
                            "ctx-1", created.id(), Map.of()),
                    null, Map.of()), ALICE);
            assertEquals(A2aTaskState.WORKING, answered.status().state());

            assertTrue(dtr.processNextTurnOnce());
            A2aTask done1 = runner.getTask(created.id(), null, ALICE);
            A2aTask done2 = runner.getTask(created.id(), null, ALICE);
            assertEquals(A2aTaskState.COMPLETED, done1.status().state());
            assertEquals(1, done1.artifacts().size());
            assertEquals(done1.artifacts().get(0).artifactId(), done2.artifacts().get(0).artifactId());
        }
    }
}
