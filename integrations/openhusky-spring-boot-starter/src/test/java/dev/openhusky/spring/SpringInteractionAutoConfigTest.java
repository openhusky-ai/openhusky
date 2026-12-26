package dev.openhusky.spring;

import dev.openhusky.a2a.server.A2aTaskRunner;
import dev.openhusky.agui.AgUiRunner;
import dev.openhusky.agui.InMemoryEventStreamLog;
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
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class SpringInteractionAutoConfigTest {

    private static final ModelSpec MODEL = new ModelSpec(
            "m", "t", ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
            8192, 4096, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO);
    private static final Principal ALICE = Principal.of("alice", "tenant-a");
    private static final Principal BOB = Principal.of("bob", "tenant-a");

    @Test
    void defaultsAreDisabledAndA2aDurableFailsFastWithoutPrerequisites() {
        OpenHuskyProperties props = new OpenHuskyProperties();
        assertFalse(props.getDurable().getInteractions().isEnabled());
        assertFalse(props.getA2a().isDurableEnabled());

        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                        OpenHuskyAutoConfiguration.class,
                        OpenHuskyDurableAutoConfiguration.class,
                        OpenHuskyA2aAutoConfiguration.class))
                .withBean(AgentRuntime.class, () -> AgentRuntime.builder().model(MODEL).build())
                .withPropertyValues(
                        "openhusky.durable.enabled=false",
                        "openhusky.a2a.enabled=true",
                        "openhusky.a2a.durable-enabled=true")
                .run(ctx -> assertNotNull(ctx.getStartupFailure(),
                        "openhusky.a2a.durable-enabled=true must fail fast without DurableTurnRuntime"));
    }

    @Test
    void mvcInteractionEndpointsMatchJdkHandlerSemantics() throws Exception {
        AtomicInteger step = new AtomicInteger();
        LlmClient client = LlmClient.of((dev.openhusky.ai.provider.LlmProvider) (req, sig, onEvent) -> {
            TokenUsage u = new TokenUsage(5, 5, 0, 0);
            if (step.getAndIncrement() == 0) {
                return new ChatResponse(
                        new Message.AssistantMessage(List.of(new ContentBlock.ToolCallBlock(
                                "c1", "ask_user",
                                "{\"prompt\":\"Reason?\",\"fields\":[{\"id\":\"reason\",\"type\":\"text\",\"label\":\"Reason\"}]}")),
                                StopReason.TOOL_USE, u, java.util.Map.of()),
                        StopReason.TOOL_USE, u, MODEL.id());
            }
            return new ChatResponse(
                    new Message.AssistantMessage(List.of(new ContentBlock.TextBlock("Done")), StopReason.END_TURN, u, java.util.Map.of()),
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

        try (DurableTurnRuntime dtr = DurableTurnRuntime.builder(runtime)
                .turnStore(ts).toolExecutionJournal(journal).approvalStore(as).workerEnabled(false).build()) {
            TurnRecord turn = dtr.submit(ALICE, TurnSubmission.builder("mvc-s1", "help").build());
            assertTrue(dtr.processNextTurnOnce());
            String interId = ts.findOpenInteraction(turn.turnId(), turn.executionIncarnation())
                    .orElseThrow().interactionId();

            AgUiRunner runner = AgUiRunner.builder(runtime)
                    .eventStreamLog(new InMemoryEventStreamLog())
                    .durableTurnRuntime(dtr)
                    .build();
            SpringAgUiPrincipalResolver resolver = req -> {
                String u = req.getHeader("X-User");
                if ("alice".equals(u)) return ALICE;
                if ("bob".equals(u)) return BOB;
                if ("anon".equals(u)) return Principal.anonymous();
                return null;
            };
            OpenHuskyAgUiMvcController ctrl = new OpenHuskyAgUiMvcController(
                    OpenHuskyAgUiRunnerRegistry.single("support", runner, true),
                    resolver, new OpenHuskyProperties(), null);

            MockHttpServletRequest anonReq = new MockHttpServletRequest();
            anonReq.addHeader("X-User", "anon");
            assertEquals(HttpStatus.UNAUTHORIZED, ctrl.getInteraction(anonReq, turn.turnId()).getStatusCode());

            MockHttpServletRequest bobReq = new MockHttpServletRequest();
            bobReq.addHeader("X-User", "bob");
            MockHttpServletRequest missReq = new MockHttpServletRequest();
            missReq.addHeader("X-User", "alice");
            ResponseEntity<Object> bobResp = ctrl.getInteraction(bobReq, turn.turnId());
            ResponseEntity<Object> missResp = ctrl.getInteraction(missReq, "missing");
            assertEquals(HttpStatus.NOT_FOUND, bobResp.getStatusCode());
            assertEquals(HttpStatus.NOT_FOUND, missResp.getStatusCode());
            assertEquals(bobResp.getBody(), missResp.getBody());

            // Named agent prefix route works
            ResponseEntity<Object> okResp = ctrl.getInteractionForAgent("support", missReq, turn.turnId());
            assertEquals(HttpStatus.OK, okResp.getStatusCode());

            // Answer > 128 KiB -> 413
            MockHttpServletRequest hugeReq = new MockHttpServletRequest();
            hugeReq.addHeader("X-User", "alice");
            hugeReq.setContent(("{\"interactionId\":\"" + interId + "\",\"requestId\":\"r1\",\"answer\":{\"reason\":\""
                    + "a".repeat(132_000) + "\"}}").getBytes(StandardCharsets.UTF_8));
            assertEquals(HttpStatus.PAYLOAD_TOO_LARGE, ctrl.answerInteraction(hugeReq, turn.turnId()).getStatusCode());

            // Valid answer -> 202
            MockHttpServletRequest ansReq = new MockHttpServletRequest();
            ansReq.addHeader("X-User", "alice");
            ansReq.setContent(("{\"interactionId\":\"" + interId + "\",\"requestId\":\"r1\",\"answer\":{\"reason\":\"ok\"}}")
                    .getBytes(StandardCharsets.UTF_8));
            assertEquals(HttpStatus.ACCEPTED, ctrl.answerInteractionForAgent("support", ansReq, turn.turnId()).getStatusCode());
        }
    }
}
