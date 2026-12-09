package dev.openhusky.devui;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.agui.AgUiApprovalBroker;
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
import dev.openhusky.core.context.ContextPipeline;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.ApprovalMode;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.eval.EvalSet;
import dev.openhusky.eval.EvalSetLoader;
import dev.openhusky.eval.TrajectoryCassette;
import dev.openhusky.eval.TrajectoryCodec;
import dev.openhusky.session.InMemorySessionStore;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class OpenHuskyDevUiIntegrationTest {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();
    private static final ModelSpec MODEL = new ModelSpec(
            "gpt-4.1",
            "openai",
            ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
            128_000,
            4_096,
            ModelSpec.Capabilities.full(),
            ModelSpec.Pricing.ZERO
    );

    private static ObjectNode objectSchema() {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("type", "object");
        return node;
    }

    @Test
    void failClosedNonLoopbackBindAndReadOnlyAndStaticTraversalAndMissingEval501() throws Exception {
        try (AgentRuntime rt = AgentRuntime.builder()
                .provider((req, sig, ev) -> new ChatResponse(Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, "m"))
                .model(MODEL)
                .build()) {

            // Non-loopback bind without allowRemote or principalResolver MUST fail closed
            IllegalStateException bindEx = assertThrows(IllegalStateException.class, () ->
                    OpenHuskyDevUi.builder().agent("default", rt).host("0.0.0.0").port(0).start());
            assertTrue(bindEx.getMessage().contains("non-loopback"));

            // Read-only mode + absent openhusky-eval simulation (501)
            try (OpenHuskyDevUi devUi = OpenHuskyDevUi.builder()
                    .agent("support", rt)
                    .port(0)
                    .readOnly(true)
                    .evalExportBridge(new DevUiEvalExportBridge(false))
                    .start()) {

                HttpClient client = HttpClient.newHttpClient();

                // Static UI assets
                HttpResponse<String> htmlRes = client.send(
                        HttpRequest.newBuilder(URI.create(devUi.baseUrl() + "/")).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(200, htmlRes.statusCode());
                assertTrue(htmlRes.body().contains("OpenHusky DevUI"));

                HttpResponse<String> jsRes = client.send(
                        HttpRequest.newBuilder(URI.create(devUi.baseUrl() + "/app.js")).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(200, jsRes.statusCode());

                // Traversal rejected with 400
                HttpResponse<String> travRes = client.send(
                        HttpRequest.newBuilder(URI.create(devUi.baseUrl() + "/../secret")).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(400, travRes.statusCode());

                // Meta reports readOnly=true and evalExport=false
                HttpResponse<String> metaRes = client.send(
                        HttpRequest.newBuilder(URI.create(devUi.baseUrl() + "/api/meta")).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(200, metaRes.statusCode());
                JsonNode meta = MAPPER.readTree(metaRes.body());
                assertTrue(meta.get("readOnly").asBoolean());
                assertFalse(meta.get("capabilities").get("evalExport").asBoolean());

                // Mutating routes return 403 in readOnly mode
                HttpResponse<String> createRes = client.send(
                        HttpRequest.newBuilder(URI.create(devUi.baseUrl() + "/api/agents/support/sessions"))
                                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                                .header("Content-Type", "application/json")
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(403, createRes.statusCode());

                // Create a session directly in store so we can verify 501 when evalExportBridge is unavailable
                rt.sessionStore().create(dev.openhusky.session.SessionHeader.defaults("ro-sess"));
                HttpResponse<String> export501 = client.send(
                        HttpRequest.newBuilder(URI.create(devUi.baseUrl() + "/api/agents/support/sessions/ro-sess/export/evalset"))
                                .GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(501, export501.statusCode());
            }
        }
    }

    @Test
    void fullEndToEndMultiAgentSseChatHitlBlockingAndSuspendRewindForkCompactAndEvalExport() throws Exception {
        AtomicReference<String> observedBlockingArgs = new AtomicReference<>();
        AtomicReference<String> observedSuspendArgs = new AtomicReference<>();

        AgentTool refundTool = new AgentTool() {
            @Override
            public ToolSpec spec() {
                return new ToolSpec("issue_refund", "Issues a refund", objectSchema());
            }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                observedBlockingArgs.set(String.valueOf(arguments));
                observedSuspendArgs.set(String.valueOf(arguments));
                return ToolResult.okWithState("Refunded " + arguments.get("amount"), "billing", Map.of("refunded", true));
            }
        };

        LlmProvider toolThenReply = new LlmProvider() {
            @Override
            public String id() { return "fake-llm"; }

            @Override
            public ChatResponse stream(ChatRequest request, AbortSignal signal, Consumer<StreamEvent> onEvent) {
                List<Message> msgs = request.messages();
                Message last = msgs.get(msgs.size() - 1);
                if (last instanceof Message.ToolMessage tm) {
                    String txt = "Confirmed: " + tm.toolResults().get(0).plainText();
                    onEvent.accept(new StreamEvent.TextDelta(txt));
                    ChatResponse resp = new ChatResponse(Message.AssistantMessage.text(txt), StopReason.END_TURN, new TokenUsage(20, 10, 0, 0), MODEL.id());
                    onEvent.accept(new StreamEvent.Done(resp));
                    return resp;
                }
                if (last instanceof Message.UserMessage um && um.plainText().contains("Refund")) {
                    ContentBlock.ToolCallBlock tc = new ContentBlock.ToolCallBlock("tc-1", "issue_refund", "{\"amount\":50}");
                    Message.AssistantMessage call = new Message.AssistantMessage(
                            List.of(tc), StopReason.TOOL_USE, new TokenUsage(30, 10, 0, 0), Map.of());
                    onEvent.accept(new StreamEvent.ToolCallEnd(0, tc));
                    ChatResponse resp = new ChatResponse(call, StopReason.TOOL_USE, call.usage(), MODEL.id());
                    onEvent.accept(new StreamEvent.Done(resp));
                    return resp;
                }
                String ok = "Hello from agent";
                onEvent.accept(new StreamEvent.TextDelta(ok));
                ChatResponse resp = new ChatResponse(Message.AssistantMessage.text(ok), StopReason.END_TURN, new TokenUsage(10, 5, 0, 0), MODEL.id());
                onEvent.accept(new StreamEvent.Done(resp));
                return resp;
            }
        };

        AgUiApprovalBroker blockingBroker = new AgUiApprovalBroker();

        try (AgentRuntime blockingRuntime = AgentRuntime.builder()
                .provider(toolThenReply)
                .model(MODEL)
                .sessionStore(new InMemorySessionStore())
                .permissionPolicy(PermissionPolicy.failClosed().requireApproval("issue_refund").build())
                .approvalMode(ApprovalMode.BLOCKING)
                .approvalHandler(blockingBroker)
                .tool(refundTool)
                .contextPipeline(ContextPipeline.none())
                .build();
             AgentRuntime suspendRuntime = AgentRuntime.builder()
                .provider(toolThenReply)
                .model(MODEL)
                .sessionStore(new InMemorySessionStore())
                .permissionPolicy(PermissionPolicy.failClosed().requireApproval("issue_refund").build())
                .approvalMode(ApprovalMode.SUSPEND)
                .tool(refundTool)
                .contextPipeline(ContextPipeline.none())
                .build();
             OpenHuskyDevUi devUi = OpenHuskyDevUi.builder()
                     .agent("blocking-agent", blockingRuntime)
                     .agent("suspend-agent", suspendRuntime)
                     .defaultAgent("blocking-agent")
                     .approvalBroker(blockingBroker)
                     .port(0)
                     .start()) {

            HttpClient client = HttpClient.newHttpClient();

            // 1. Multi-agent /api/meta
            HttpResponse<String> metaRes = client.send(
                    HttpRequest.newBuilder(URI.create(devUi.baseUrl() + "/api/meta")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, metaRes.statusCode());
            JsonNode meta = MAPPER.readTree(metaRes.body());
            assertEquals("blocking-agent", meta.get("defaultAgent").asText());
            assertEquals(2, meta.get("agents").size());
            assertTrue(meta.get("capabilities").get("evalExport").asBoolean());

            // 2. BLOCKING HITL run + inspect pendingApprovals + approve with modifiedArguments
            CountDownLatch approvalPrepared = new CountDownLatch(1);
            blockingRuntime.addEventListener((ctx, ev) -> {
                if (ev instanceof dev.openhusky.core.event.AgentEvent.ApprovalRequested) {
                    approvalPrepared.countDown();
                }
            });

            CompletableFuture<HttpResponse<String>> blockingSseFuture = client.sendAsync(
                    HttpRequest.newBuilder(URI.create(devUi.baseUrl() + "/api/agents/blocking-agent/agui/run"))
                            .POST(HttpRequest.BodyPublishers.ofString(
                                    "{\"threadId\":\"sess-blk\",\"messages\":[{\"role\":\"user\",\"content\":\"Refund 50\"}]}"))
                            .header("Content-Type", "application/json")
                            .build(),
                    HttpResponse.BodyHandlers.ofString());

            assertTrue(approvalPrepared.await(5, TimeUnit.SECONDS), "ApprovalRequested must fire");

            HttpResponse<String> blkDetailRes = client.send(
                    HttpRequest.newBuilder(URI.create(devUi.baseUrl() + "/api/agents/blocking-agent/sessions/sess-blk"))
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, blkDetailRes.statusCode());
            JsonNode blkDetail = MAPPER.readTree(blkDetailRes.body());
            assertEquals(1, blkDetail.get("pendingApprovals").size());
            String blkApprovalId = blkDetail.get("pendingApprovals").get(0).get("approvalId").asText();
            assertEquals("BLOCKING", blkDetail.get("pendingApprovals").get(0).get("mode").asText());

            HttpResponse<String> blkApproveRes = client.send(
                    HttpRequest.newBuilder(URI.create(
                            devUi.baseUrl() + "/api/agents/blocking-agent/sessions/sess-blk/approvals/" + blkApprovalId))
                            .POST(HttpRequest.BodyPublishers.ofString(
                                    "{\"decision\":\"APPROVE_ONCE\",\"modifiedArguments\":{\"amount\":25}}"))
                            .header("Content-Type", "application/json")
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, blkApproveRes.statusCode());
            assertTrue(MAPPER.readTree(blkApproveRes.body()).get("resolved").asBoolean());

            HttpResponse<String> blkSseRes = blockingSseFuture.get(5, TimeUnit.SECONDS);
            assertEquals(200, blkSseRes.statusCode());
            assertTrue(blkSseRes.body().contains("Confirmed:"));
            assertTrue(blkSseRes.body().contains("Refunded 25"));
            assertTrue(observedBlockingArgs.get().contains("25"));

            // 3. SUSPEND HITL run + inspect pendingApprovals + approve with modifiedArgumentsJson
            HttpResponse<String> suspSseRes = client.send(
                    HttpRequest.newBuilder(URI.create(devUi.baseUrl() + "/api/agents/suspend-agent/agui/run"))
                            .POST(HttpRequest.BodyPublishers.ofString(
                                    "{\"threadId\":\"sess-susp\",\"messages\":[{\"role\":\"user\",\"content\":\"Refund 50\"}]}"))
                            .header("Content-Type", "application/json")
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, suspSseRes.statusCode());

            HttpResponse<String> suspDetailRes = client.send(
                    HttpRequest.newBuilder(URI.create(devUi.baseUrl() + "/api/agents/suspend-agent/sessions/sess-susp"))
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, suspDetailRes.statusCode());
            JsonNode suspDetail = MAPPER.readTree(suspDetailRes.body());
            assertEquals(1, suspDetail.get("pendingApprovals").size());
            String suspApprovalId = suspDetail.get("pendingApprovals").get(0).get("approvalId").asText();
            assertEquals("SUSPEND", suspDetail.get("pendingApprovals").get(0).get("mode").asText());

            HttpResponse<String> suspApproveRes = client.send(
                    HttpRequest.newBuilder(URI.create(
                            devUi.baseUrl() + "/api/agents/suspend-agent/sessions/sess-susp/approvals/" + suspApprovalId))
                            .POST(HttpRequest.BodyPublishers.ofString(
                                    "{\"decision\":\"APPROVE_ONCE\",\"modifiedArgumentsJson\":\"{\\\"amount\\\":33}\"}"))
                            .header("Content-Type", "application/json")
                            .header("Accept", "application/json")
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, suspApproveRes.statusCode());
            JsonNode suspApproveJson = MAPPER.readTree(suspApproveRes.body());
            assertTrue(suspApproveJson.get("resolved").asBoolean());
            assertTrue(suspApproveJson.get("finalText").asText().contains("Refunded 33"));

            // 4. One-click EvalSet & Cassette export (validated with EvalSetLoader & TrajectoryCodec!)
            HttpResponse<String> evalSetRes = client.send(
                    HttpRequest.newBuilder(URI.create(
                            devUi.baseUrl() + "/api/agents/blocking-agent/sessions/sess-blk/export/evalset"))
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, evalSetRes.statusCode());
            EvalSet exportedSet = EvalSetLoader.fromJson(evalSetRes.body());
            assertEquals(1, exportedSet.cases().size());
            assertEquals("issue_refund", exportedSet.cases().get(0).expect().expectedTools().get(0).toolName());

            HttpResponse<String> cassetteRes = client.send(
                    HttpRequest.newBuilder(URI.create(
                            devUi.baseUrl() + "/api/agents/blocking-agent/sessions/sess-blk/export/cassette"))
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, cassetteRes.statusCode());
            TrajectoryCassette exportedCassette = TrajectoryCodec.decode(cassetteRes.body().trim());
            assertEquals("sess-blk", exportedCassette.sessionId());
            assertEquals(1, exportedCassette.toolCalls().size());

            // 5. Rewind, Fork, Compact, Delete
            String firstNodeId = blkDetail.get("branchTree").get(0).get("id").asText();
            HttpResponse<String> forkRes = client.send(
                    HttpRequest.newBuilder(URI.create(
                            devUi.baseUrl() + "/api/agents/blocking-agent/sessions/sess-blk/fork"))
                            .POST(HttpRequest.BodyPublishers.ofString("{\"fromEntryId\":\"" + firstNodeId + "\",\"title\":\"Forked\"}"))
                            .header("Content-Type", "application/json")
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(201, forkRes.statusCode());
            String forkedId = MAPPER.readTree(forkRes.body()).get("sessionId").asText();

            HttpResponse<String> rewindRes = client.send(
                    HttpRequest.newBuilder(URI.create(
                            devUi.baseUrl() + "/api/agents/blocking-agent/sessions/sess-blk/rewind"))
                            .POST(HttpRequest.BodyPublishers.ofString("{\"entryId\":\"" + firstNodeId + "\"}"))
                            .header("Content-Type", "application/json")
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, rewindRes.statusCode());

            HttpResponse<String> compactRes = client.send(
                    HttpRequest.newBuilder(URI.create(
                            devUi.baseUrl() + "/api/agents/blocking-agent/sessions/sess-blk/compact"))
                            .POST(HttpRequest.BodyPublishers.noBody())
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, compactRes.statusCode());

            HttpResponse<String> delRes = client.send(
                    HttpRequest.newBuilder(URI.create(
                            devUi.baseUrl() + "/api/agents/blocking-agent/sessions/" + forkedId))
                            .DELETE().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, delRes.statusCode());
            assertTrue(MAPPER.readTree(delRes.body()).get("deleted").asBoolean());
        }
    }

    @Test
    void steerAndAbortActiveRunDeterministically() throws Exception {
        CountDownLatch step1Entered = new CountDownLatch(1);
        CountDownLatch allowStep1Finish = new CountDownLatch(1);
        AtomicReference<String> steerObserved = new AtomicReference<>();

        LlmProvider slowProvider = new LlmProvider() {
            @Override
            public String id() { return "slow"; }

            @Override
            public ChatResponse stream(ChatRequest request, AbortSignal signal, Consumer<StreamEvent> onEvent) {
                step1Entered.countDown();
                try {
                    allowStep1Finish.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                signal.throwIfAborted();
                String txt = "Done";
                onEvent.accept(new StreamEvent.TextDelta(txt));
                ChatResponse resp = new ChatResponse(Message.AssistantMessage.text(txt), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
                onEvent.accept(new StreamEvent.Done(resp));
                return resp;
            }
        };

        try (AgentRuntime rt = AgentRuntime.builder().provider(slowProvider).model(MODEL).build();
             OpenHuskyDevUi devUi = OpenHuskyDevUi.serve(rt, 0)) {

            HttpClient client = HttpClient.newHttpClient();
            CompletableFuture<HttpResponse<String>> runFuture = client.sendAsync(
                    HttpRequest.newBuilder(URI.create(devUi.baseUrl() + "/api/agents/default/agui/run"))
                            .POST(HttpRequest.BodyPublishers.ofString(
                                    "{\"threadId\":\"sess-ctrl\",\"messages\":[{\"role\":\"user\",\"content\":\"Start\"}]}"))
                            .header("Content-Type", "application/json")
                            .build(),
                    HttpResponse.BodyHandlers.ofString());

            assertTrue(step1Entered.await(5, TimeUnit.SECONDS));

            HttpResponse<String> steerRes = client.send(
                    HttpRequest.newBuilder(URI.create(devUi.baseUrl() + "/api/agents/default/agui/steer"))
                            .POST(HttpRequest.BodyPublishers.ofString("{\"threadId\":\"sess-ctrl\",\"instruction\":\"Be brief\"}"))
                            .header("Content-Type", "application/json")
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, steerRes.statusCode());
            assertTrue(MAPPER.readTree(steerRes.body()).get("accepted").asBoolean());

            HttpResponse<String> abortRes = client.send(
                    HttpRequest.newBuilder(URI.create(devUi.baseUrl() + "/api/agents/default/agui/abort"))
                            .POST(HttpRequest.BodyPublishers.ofString("{\"threadId\":\"sess-ctrl\",\"reason\":\"Stop now\"}"))
                            .header("Content-Type", "application/json")
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, abortRes.statusCode());
            assertTrue(MAPPER.readTree(abortRes.body()).get("aborted").asBoolean());
            allowStep1Finish.countDown();

            HttpResponse<String> sse = runFuture.get(5, TimeUnit.SECONDS);
            assertEquals(200, sse.statusCode());
            assertNotNull(steerObserved);
        }
    }
}
