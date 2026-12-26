package dev.openhusky.agui;

import com.sun.net.httpserver.HttpServer;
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

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class AgUiInteractionHttpTest {

    private static final ModelSpec MODEL = new ModelSpec(
            "m", "t", ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
            8192, 4096, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO);
    private static final Principal ALICE = Principal.of("alice", "tenant-a");
    private static final Principal BOB = Principal.of("bob", "tenant-a");

    @Test
    void jdkHttpEndpointsEnforceAuthFolded404DupKeysBodyLimitAndRoundTrip() throws Exception {
        AtomicInteger step = new AtomicInteger();
        LlmClient client = LlmClient.of((dev.openhusky.ai.provider.LlmProvider) (req, sig, onEvent) -> {
            TokenUsage u = new TokenUsage(5, 5, 0, 0);
            if (step.getAndIncrement() == 0) {
                return new ChatResponse(
                        new Message.AssistantMessage(List.of(new ContentBlock.ToolCallBlock(
                                "c1", "ask_user",
                                "{\"prompt\":\"Enter reason\",\"fields\":[{\"id\":\"reason\",\"type\":\"text\",\"label\":\"Reason\"}]}")),
                                StopReason.TOOL_USE, u, java.util.Map.of()),
                        StopReason.TOOL_USE, u, MODEL.id());
            }
            return new ChatResponse(
                    new Message.AssistantMessage(List.of(new ContentBlock.TextBlock("Done!")), StopReason.END_TURN, u, java.util.Map.of()),
                    StopReason.END_TURN, u, MODEL.id());
        });

        InMemorySessionStore ss = new InMemorySessionStore();
        InMemorySessionLeaseManager lm = new InMemorySessionLeaseManager();
        InMemoryApprovalStore as = new InMemoryApprovalStore();
        InMemoryTurnStore ts = new InMemoryTurnStore(lm, ss, as, Clock.systemUTC());
        InMemoryToolExecutionJournal journal = new InMemoryToolExecutionJournal(ts, ss);
        InMemoryEventStreamLog eventLog = new InMemoryEventStreamLog();

        AgentRuntime runtime = AgentRuntime.builder()
                .model(MODEL).llmClient(client)
                .sessionStore(ss).leaseManager(lm).approvalStore(as).turnStore(ts).toolExecutionJournal(journal)
                .permissionPolicy(PermissionPolicy.failClosed().allow("ask_user").build())
                .interactionConfig(InteractionConfig.builder().enabled(true).build())
                .tool(new AskUserTool())
                .build();

        try (DurableTurnRuntime dtr = DurableTurnRuntime.builder(runtime)
                .turnStore(ts).toolExecutionJournal(journal).approvalStore(as).workerEnabled(false).build()) {
            DurableAgUiStreamBridge bridge = DurableAgUiStreamBridge.create(eventLog, ts, true);
            dtr.addObserver(bridge);

            TurnRecord turn = dtr.submit(ALICE, TurnSubmission.builder("agui-s1", "help").build());
            assertTrue(dtr.processNextTurnOnce());
            String interId = ts.findOpenInteraction(turn.turnId(), turn.executionIncarnation())
                    .orElseThrow().interactionId();

            AgUiRunner runner = AgUiRunner.builder(runtime)
                    .eventStreamLog(eventLog)
                    .durableTurnRuntime(dtr)
                    .durableStreamBridge(bridge)
                    .build();

            // Thread status reports SUSPENDED_WAITING_INTERACTION without form content
            ThreadStatus st = runner.getThreadStatus("agui-s1", ALICE);
            assertEquals(ThreadStatus.State.SUSPENDED_WAITING_INTERACTION, st.state());
            assertEquals(turn.turnId(), st.activeRunId());
            assertNull(st.pendingApproval());

            // Stream contains best-effort openhusky.interaction.pending hint without prompt text
            var events = eventLog.readAfter(turn.turnId(), 0, 100);
            assertTrue(events.stream().anyMatch(e -> e.event() instanceof AgUiEvent.Custom c
                    && "openhusky.interaction.pending".equals(c.name())
                    && !c.value().toString().contains("Enter reason")));

            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            AgUiJdkHttpHandler handler = AgUiJdkHttpHandler.builder(runner)
                    .principalResolver(ex -> {
                        String u = ex.getRequestHeaders().getFirst("X-User");
                        if ("alice".equals(u)) return ALICE;
                        if ("bob".equals(u)) return BOB;
                        if ("anon".equals(u)) return Principal.anonymous();
                        return null;
                    })
                    .build();
            server.createContext("/agui", handler);
            server.start();
            try {
                String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/agui";
                HttpClient hc = HttpClient.newHttpClient();

                // Anonymous -> 401
                var r401 = hc.send(HttpRequest.newBuilder(URI.create(base + "/turns/" + turn.turnId() + "/interaction"))
                        .header("X-User", "anon").GET().build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(401, r401.statusCode());

                // Wrong user vs missing -> IDENTICAL 404
                var rWrong = hc.send(HttpRequest.newBuilder(URI.create(base + "/turns/" + turn.turnId() + "/interaction"))
                        .header("X-User", "bob").GET().build(), HttpResponse.BodyHandlers.ofString());
                var rMiss = hc.send(HttpRequest.newBuilder(URI.create(base + "/turns/does-not-exist/interaction"))
                        .header("X-User", "alice").GET().build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(404, rWrong.statusCode());
                assertEquals(404, rMiss.statusCode());
                assertEquals(rWrong.body(), rMiss.body());

                // Authorized GET -> 200 with question
                var rOk = hc.send(HttpRequest.newBuilder(URI.create(base + "/turns/" + turn.turnId() + "/interaction"))
                        .header("X-User", "alice").GET().build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(200, rOk.statusCode());
                assertTrue(rOk.body().contains("Enter reason"));

                // Duplicate JSON key -> 400
                String dupBody = "{\"interactionId\":\"" + interId + "\",\"requestId\":\"r1\",\"answer\":{\"reason\":\"a\",\"reason\":\"b\"}}";
                var rDup = hc.send(HttpRequest.newBuilder(URI.create(base + "/turns/" + turn.turnId() + "/interaction/answer"))
                        .header("X-User", "alice")
                        .POST(HttpRequest.BodyPublishers.ofString(dupBody)).build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(400, rDup.statusCode());

                // Trailing token -> 400
                String trailBody = "{\"interactionId\":\"" + interId + "\",\"requestId\":\"r1\",\"answer\":{\"reason\":\"a\"}} {}";
                var rTrail = hc.send(HttpRequest.newBuilder(URI.create(base + "/turns/" + turn.turnId() + "/interaction/answer"))
                        .header("X-User", "alice")
                        .POST(HttpRequest.BodyPublishers.ofString(trailBody)).build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(400, rTrail.statusCode());

                // Body > 128 KiB -> 413
                String huge = "{\"interactionId\":\"" + interId + "\",\"requestId\":\"r1\",\"answer\":{\"reason\":\""
                        + "x".repeat(132_000) + "\"}}";
                var r413 = hc.send(HttpRequest.newBuilder(URI.create(base + "/turns/" + turn.turnId() + "/interaction/answer"))
                        .header("X-User", "alice")
                        .POST(HttpRequest.BodyPublishers.ofString(huge, StandardCharsets.UTF_8)).build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(413, r413.statusCode());
                var chunked = HttpRequest.BodyPublishers.ofInputStream(() ->
                        new java.io.ByteArrayInputStream(huge.getBytes(StandardCharsets.UTF_8)));
                assertEquals(-1, chunked.contentLength());
                var largeStream = hc.send(HttpRequest.newBuilder(URI.create(base + "/turns/" + turn.turnId()
                                + "/interaction/answer")).header("X-User", "alice").POST(chunked).build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(413, largeStream.statusCode());

                // Valid answer -> 202 + replay 202 + conflict 409
                String valid = "{\"interactionId\":\"" + interId + "\",\"requestId\":\"r1\",\"answer\":{\"reason\":\"wrong size\"}}";
                var r202 = hc.send(HttpRequest.newBuilder(URI.create(base + "/turns/" + turn.turnId() + "/interaction/answer"))
                        .header("X-User", "alice")
                        .POST(HttpRequest.BodyPublishers.ofString(valid)).build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(202, r202.statusCode());
                var rReplay = hc.send(HttpRequest.newBuilder(URI.create(base + "/turns/" + turn.turnId() + "/interaction/answer"))
                        .header("X-User", "alice")
                        .POST(HttpRequest.BodyPublishers.ofString(valid)).build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(202, rReplay.statusCode());
                assertEquals(r202.body(), rReplay.body());

                String diff = "{\"interactionId\":\"" + interId + "\",\"requestId\":\"r1\",\"answer\":{\"reason\":\"changed\"}}";
                var r409 = hc.send(HttpRequest.newBuilder(URI.create(base + "/turns/" + turn.turnId() + "/interaction/answer"))
                        .header("X-User", "alice")
                        .POST(HttpRequest.BodyPublishers.ofString(diff)).build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(409, r409.statusCode());

                // No pending left -> 204
                var r204 = hc.send(HttpRequest.newBuilder(URI.create(base + "/turns/" + turn.turnId() + "/interaction"))
                        .header("X-User", "alice").GET().build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(204, r204.statusCode());

                assertTrue(dtr.processNextTurnOnce());
                assertEquals(TurnStatus.COMPLETED, ts.getTurn(turn.turnId()).orElseThrow().status());
                assertEquals(1, eventLog.readAfter(turn.turnId(), 0, 100).stream()
                        .filter(e -> e.event() instanceof AgUiEvent.Custom c
                                && "openhusky.interaction.resolved".equals(c.name())
                                && !c.value().toString().contains("wrong size")).count());
            } finally {
                server.stop(0);
                bridge.close();
            }
        }
    }
}
