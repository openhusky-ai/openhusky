package dev.openhusky.spring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.openhusky.a2a.codec.A2aJsonRpcCodec;
import dev.openhusky.a2a.codec.A2aJsonRpcError;
import dev.openhusky.a2a.model.A2aMessage;
import dev.openhusky.a2a.model.A2aPart;
import dev.openhusky.a2a.model.A2aSendParams;
import dev.openhusky.a2a.server.A2aAuthException;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.StreamEvent;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.Tool;
import dev.openhusky.core.tool.ToolParam;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class OpenHuskyA2aMvcControllerTest {

    private static final ObjectMapper MAPPER = A2aJsonRpcCodec.objectMapper();

    private final WebApplicationContextRunner webContextRunner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    DispatcherServletAutoConfiguration.class,
                    WebMvcAutoConfiguration.class,
                    OpenHuskyAutoConfiguration.class,
                    OpenHuskyA2aAutoConfiguration.class,
                    OpenHuskyA2aMvcAutoConfiguration.class
            ));

    @Test
    void agentCardDiscoveryMessageSendStreamGetAndCancelWorkEndToEnd() throws Exception {
        CountDownLatch slowStarted = new CountDownLatch(1);
        LlmProvider provider = (req, sig, onEvent) -> {
            String userText = latestUserText(req.messages());
            if (userText.contains("slow")) {
                slowStarted.countDown();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (!sig.isAborted() && System.nanoTime() < deadline) {
                    try {
                        Thread.sleep(15);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
                sig.throwIfAborted();
            }
            String reply = "Echo: " + userText;
            onEvent.accept(new StreamEvent.TextDelta(reply));
            return new ChatResponse(
                    Message.AssistantMessage.text(reply),
                    StopReason.END_TURN,
                    new TokenUsage(12, 6, 0, 0),
                    "gpt-4.1"
            );
        };

        webContextRunner
                .withPropertyValues(
                        "openhusky.a2a.agent-name=support-agent",
                        "openhusky.a2a.agent-description=Customer Support A2A Agent",
                        "openhusky.a2a.agent-version=1.2.3",
                        "openhusky.a2a.allow-anonymous=true",
                        "openhusky.a2a.heartbeat-interval=0s"
                )
                .withBean(LlmProvider.class, () -> provider)
                .run(context -> {
                    MockMvc mockMvc = MockMvcBuilders.webAppContextSetup(context).build();

                    // 1. Discovery: canonical /.well-known/agent-card.json and legacy /.well-known/agent.json
                    mockMvc.perform(get("/.well-known/agent-card.json"))
                            .andExpect(status().isOk())
                            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                            .andExpect(jsonPath("$.name").value("support-agent"))
                            .andExpect(jsonPath("$.description").value("Customer Support A2A Agent"))
                            .andExpect(jsonPath("$.version").value("1.2.3"))
                            .andExpect(jsonPath("$.url").value("http://localhost/a2a"))
                            .andExpect(jsonPath("$.capabilities.streaming").value(true));

                    mockMvc.perform(get("/.well-known/agent.json"))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.name").value("support-agent"))
                            .andExpect(jsonPath("$.url").value("http://localhost/a2a"));

                    // 2. message/send (async DeferredResult releasing Servlet thread)
                    String sendReq = A2aJsonRpcCodec.writeRequest(
                            "req-1",
                            A2aJsonRpcCodec.METHOD_MESSAGE_SEND,
                            A2aSendParams.of(A2aMessage.userText("hello world", "ctx-1", null))
                    );
                    MvcResult sendAsync = mockMvc.perform(post("/a2a")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(sendReq))
                            .andExpect(request().asyncStarted())
                            .andReturn();
                    sendAsync.getAsyncResult(5000);
                    MvcResult sendResult = mockMvc.perform(asyncDispatch(sendAsync))
                            .andExpect(status().isOk())
                            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                            .andExpect(jsonPath("$.jsonrpc").value("2.0"))
                            .andExpect(jsonPath("$.id").value("req-1"))
                            .andExpect(jsonPath("$.result.contextId").value("ctx-1"))
                            .andExpect(jsonPath("$.result.status.state").value("completed"))
                            .andExpect(jsonPath("$.result.artifacts[0].parts[0].text").value("Echo: hello world"))
                            .andReturn();

                    JsonNode sendJson = MAPPER.readTree(sendResult.getResponse().getContentAsString());
                    String completedTaskId = sendJson.path("result").path("id").asText();
                    assertThat(completedTaskId).isNotBlank();

                    // 3. tasks/get on completed task
                    String getReq = A2aJsonRpcCodec.writeRequest(
                            "req-2",
                            A2aJsonRpcCodec.METHOD_TASKS_GET,
                            Map.of("id", completedTaskId, "historyLength", 1)
                    );
                    mockMvc.perform(post("/a2a")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(getReq))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.result.id").value(completedTaskId))
                            .andExpect(jsonPath("$.result.status.state").value("completed"));

                    // 4. tasks/cancel on already terminal task -> -32002 Task not cancelable
                    String cancelCompletedReq = A2aJsonRpcCodec.writeRequest(
                            "req-3",
                            A2aJsonRpcCodec.METHOD_TASKS_CANCEL,
                            Map.of("id", completedTaskId)
                    );
                    mockMvc.perform(post("/a2a")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(cancelCompletedReq))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.error.code").value(A2aJsonRpcError.TASK_NOT_CANCELABLE));

                    // 5. message/stream -> SSE frames
                    String streamReq = A2aJsonRpcCodec.writeRequest(
                            "req-4",
                            A2aJsonRpcCodec.METHOD_MESSAGE_STREAM,
                            A2aSendParams.of(A2aMessage.userText("stream please", "ctx-stream", null))
                    );
                    MvcResult streamStarted = mockMvc.perform(post("/a2a")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .accept(MediaType.TEXT_EVENT_STREAM)
                                    .content(streamReq))
                            .andExpect(request().asyncStarted())
                            .andReturn();
                    streamStarted.getAsyncResult(5000);

                    MvcResult streamDone = mockMvc.perform(asyncDispatch(streamStarted))
                            .andExpect(status().isOk())
                            .andExpect(header().string("X-Accel-Buffering", "no"))
                            .andExpect(header().string("Cache-Control", "no-cache"))
                            .andReturn();
                    String sseBody = streamDone.getResponse().getContentAsString();
                    assertThat(sseBody).contains("\"state\":\"working\"");
                    assertThat(sseBody).contains("Echo: stream please");
                    assertThat(sseBody).contains("\"state\":\"completed\"");
                    assertThat(sseBody).contains("\"final\":true");

                    // 6. Slow message/stream + concurrent tasks/cancel -> canceled
                    String slowStreamReq = A2aJsonRpcCodec.writeRequest(
                            "req-5",
                            A2aJsonRpcCodec.METHOD_MESSAGE_STREAM,
                            A2aSendParams.of(A2aMessage.userText("slow work", "ctx-slow", null))
                    );
                    MvcResult slowMvc = mockMvc.perform(post("/a2a")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(slowStreamReq))
                            .andExpect(request().asyncStarted())
                            .andReturn();
                    assertThat(slowStarted.await(3, TimeUnit.SECONDS)).isTrue();

                    String slowTaskId = context.getBean(dev.openhusky.a2a.server.A2aTaskRunner.class)
                            .taskStore()
                            .findLatestByContextId("ctx-slow")
                            .orElseThrow()
                            .id();

                    String cancelSlowReq = A2aJsonRpcCodec.writeRequest(
                            "req-6",
                            A2aJsonRpcCodec.METHOD_TASKS_CANCEL,
                            Map.of("id", slowTaskId, "reason", "user aborted")
                    );
                    mockMvc.perform(post("/a2a")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(cancelSlowReq))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.result.id").value(slowTaskId))
                            .andExpect(jsonPath("$.result.status.state").value("canceled"));

                    slowMvc.getAsyncResult(5000);
                    MvcResult slowDone = mockMvc.perform(asyncDispatch(slowMvc))
                            .andExpect(status().isOk())
                            .andReturn();
                    assertThat(slowDone.getResponse().getContentAsString()).contains("\"state\":\"canceled\"");

                    // 7. Standard JSON-RPC 2.0 error codes (-32700, -32600, -32601, -32602, -32001)
                    mockMvc.perform(post("/a2a")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{invalid-json"))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.error.code").value(A2aJsonRpcError.PARSE_ERROR));

                    mockMvc.perform(post("/a2a")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"jsonrpc\":\"1.0\",\"id\":1,\"method\":\"message/send\"}"))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.error.code").value(A2aJsonRpcError.INVALID_REQUEST));

                    mockMvc.perform(post("/a2a")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(A2aJsonRpcCodec.writeRequest(7, "unknown/method", Map.of())))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.id").value(7))
                            .andExpect(jsonPath("$.error.code").value(A2aJsonRpcError.METHOD_NOT_FOUND));

                    mockMvc.perform(post("/a2a")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(A2aJsonRpcCodec.writeRequest(8, A2aJsonRpcCodec.METHOD_TASKS_GET, Map.of())))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.error.code").value(A2aJsonRpcError.INVALID_PARAMS));

                    mockMvc.perform(post("/a2a")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(A2aJsonRpcCodec.writeRequest(9, A2aJsonRpcCodec.METHOD_TASKS_GET,
                                            Map.of("id", "missing-task-id"))))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.error.code").value(A2aJsonRpcError.TASK_NOT_FOUND));
                });
    }

    @Test
    void inputRequiredHitlSuspendAndResumeViaDataPartWithModifiedArgs() throws Exception {
        AtomicInteger callCount = new AtomicInteger();
        AtomicReference<String> observedToolResult = new AtomicReference<>();
        LlmProvider provider = (req, sig, onEvent) -> {
            int turn = callCount.incrementAndGet();
            if (turn == 1) {
                ContentBlock.ToolCallBlock tc = new ContentBlock.ToolCallBlock(
                        "call-refund-1", "issue_refund", "{\"orderId\":\"ORD-9\",\"amount\":150}");
                return new ChatResponse(
                        new Message.AssistantMessage(List.of(tc), StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE,
                        TokenUsage.ZERO,
                        "gpt-4.1"
                );
            }
            req.messages().stream()
                    .filter(Message.ToolMessage.class::isInstance)
                    .map(Message.ToolMessage.class::cast)
                    .flatMap(tm -> tm.toolResults().stream())
                    .forEach(tr -> observedToolResult.set(tr.plainText()));
            String finalText = "Refund processed: " + observedToolResult.get();
            return new ChatResponse(
                    Message.AssistantMessage.text(finalText),
                    StopReason.END_TURN,
                    TokenUsage.ZERO,
                    "gpt-4.1"
            );
        };

        webContextRunner
                .withPropertyValues(
                        "openhusky.a2a.allow-anonymous=true",
                        "openhusky.a2a.heartbeat-interval=0s",
                        "openhusky.cluster.approval-mode=suspend",
                        "openhusky.permissions.mode=FAIL_CLOSED",
                        "openhusky.permissions.require-approval[0]=issue_refund"
                )
                .withBean(LlmProvider.class, () -> provider)
                .withUserConfiguration(HitlToolsConfig.class)
                .run(context -> {
                    MockMvc mockMvc = MockMvcBuilders.webAppContextSetup(context).build();

                    // Step 1: message/send triggers sensitive tool -> suspends in input-required
                    String startReq = A2aJsonRpcCodec.writeRequest(
                            "hitl-1",
                            A2aJsonRpcCodec.METHOD_MESSAGE_SEND,
                            A2aSendParams.of(A2aMessage.userText("Refund order ORD-9 for $150", "ctx-hitl", null))
                    );
                    MvcResult startAsync = mockMvc.perform(post("/a2a")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(startReq))
                            .andExpect(request().asyncStarted())
                            .andReturn();
                    startAsync.getAsyncResult(5000);
                    MvcResult startRes = mockMvc.perform(asyncDispatch(startAsync))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.result.status.state").value("input-required"))
                            .andReturn();

                    JsonNode startJson = MAPPER.readTree(startRes.getResponse().getContentAsString());
                    String taskId = startJson.path("result").path("id").asText();
                    JsonNode parts = startJson.path("result").path("status").path("message").path("parts");
                    String approvalId = null;
                    for (JsonNode part : parts) {
                        if (part.has("data") && part.get("data").has("approvalId")) {
                            approvalId = part.get("data").get("approvalId").asText();
                            assertThat(part.get("data").get("toolName").asText()).isEqualTo("issue_refund");
                        }
                    }
                    assertThat(approvalId).isNotBlank();

                    // Step 2: resume via DataPart with APPROVE_ONCE + modifiedArguments
                    Map<String, Object> decisionData = new LinkedHashMap<>();
                    decisionData.put("approvalId", approvalId);
                    decisionData.put("kind", "APPROVE_ONCE");
                    decisionData.put("modifiedArguments", Map.of("orderId", "ORD-9", "amount", 75));

                    A2aMessage resumeMsg = A2aMessage.user(
                            List.of(A2aPart.data(decisionData)), "ctx-hitl", taskId);
                    String resumeReq = A2aJsonRpcCodec.writeRequest(
                            "hitl-2",
                            A2aJsonRpcCodec.METHOD_MESSAGE_SEND,
                            A2aSendParams.of(resumeMsg)
                    );
                    MvcResult resumeAsync = mockMvc.perform(post("/a2a")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(resumeReq))
                            .andExpect(request().asyncStarted())
                            .andReturn();
                    resumeAsync.getAsyncResult(5000);
                    MvcResult resumeRes = mockMvc.perform(asyncDispatch(resumeAsync))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.result.id").value(taskId))
                            .andExpect(jsonPath("$.result.status.state").value("completed"))
                            .andReturn();
                    String artifactText = MAPPER.readTree(resumeRes.getResponse().getContentAsString())
                            .path("result").path("artifacts").get(0).path("parts").get(0).path("text").asText();
                    assertThat(artifactText)
                            .contains("Approved with user-modified arguments")
                            .contains("REFUNDED ORD-9:75");
                });
    }

    @Test
    void principalResolverEnforces401And403AndRunOptionsResolverApplies() throws Exception {
        AtomicReference<String> capturedSystemPrompt = new AtomicReference<>();
        LlmProvider provider = (req, sig, onEvent) -> {
            capturedSystemPrompt.set(req.systemPrompt());
            return new ChatResponse(
                    Message.AssistantMessage.text("secure-ok"),
                    StopReason.END_TURN,
                    TokenUsage.ZERO,
                    "gpt-4.1"
            );
        };

        SpringA2aPrincipalResolver principalResolver = req -> {
            String auth = req.getHeader("Authorization");
            if (auth == null || auth.isBlank()) {
                throw A2aAuthException.unauthorized("Missing Authorization header");
            }
            if ("Bearer acme-alice".equals(auth)) {
                return Principal.of("alice", "acme");
            }
            if ("Bearer globex-bob".equals(auth)) {
                return Principal.of("bob", "globex");
            }
            if ("Bearer forbidden".equals(auth)) {
                throw A2aAuthException.forbidden("Suspended account");
            }
            if ("Bearer null".equals(auth)) {
                return null;
            }
            throw A2aAuthException.unauthorized("Invalid token");
        };

        SpringA2aRunOptionsResolver runOptionsResolver = (req, params, principal) ->
                RunOptions.builder()
                        .systemPrompt("Tenant=" + (principal != null ? principal.tenantId() : "none"))
                        .build();

        webContextRunner
                .withPropertyValues(
                        "openhusky.a2a.public-agent-card=false",
                        "openhusky.a2a.rpc-path=/custom-a2a",
                        "openhusky.a2a.heartbeat-interval=0s"
                )
                .withBean(LlmProvider.class, () -> provider)
                .withBean(SpringA2aPrincipalResolver.class, () -> principalResolver)
                .withBean(SpringA2aRunOptionsResolver.class, () -> runOptionsResolver)
                .run(context -> {
                    MockMvc mockMvc = MockMvcBuilders.webAppContextSetup(context).build();

                    // Private agent card requires auth -> 401 when unauthenticated, 200 when authenticated
                    mockMvc.perform(get("/.well-known/agent-card.json"))
                            .andExpect(status().isUnauthorized())
                            .andExpect(jsonPath("$.error").value("Missing Authorization header"));

                    mockMvc.perform(get("/.well-known/agent-card.json")
                                    .header("Authorization", "Bearer acme-alice"))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.url").value("http://localhost/custom-a2a"));

                    String sendReq = A2aJsonRpcCodec.writeRequest(
                            "auth-1",
                            A2aJsonRpcCodec.METHOD_MESSAGE_SEND,
                            A2aSendParams.of(A2aMessage.userText("hello", "ctx-acme", null))
                    );

                    // Unauthenticated -> 401
                    mockMvc.perform(post("/custom-a2a")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(sendReq))
                            .andExpect(status().isUnauthorized())
                            .andExpect(jsonPath("$.error").value("Missing Authorization header"));

                    // Null principal -> fail-closed 401
                    mockMvc.perform(post("/custom-a2a")
                                    .header("Authorization", "Bearer null")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(sendReq))
                            .andExpect(status().isUnauthorized());

                    // Forbidden token -> 403
                    mockMvc.perform(post("/custom-a2a")
                                    .header("Authorization", "Bearer forbidden")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(sendReq))
                            .andExpect(status().isForbidden())
                            .andExpect(jsonPath("$.error").value("Suspended account"));

                    // Authorized acme-alice -> 200 + RunOptions applied (async DeferredResult)
                    MvcResult aliceAsync = mockMvc.perform(post("/custom-a2a")
                                    .header("Authorization", "Bearer acme-alice")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(sendReq))
                            .andExpect(request().asyncStarted())
                            .andReturn();
                    aliceAsync.getAsyncResult(5000);
                    MvcResult aliceRes = mockMvc.perform(asyncDispatch(aliceAsync))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.result.status.state").value("completed"))
                            .andReturn();
                    assertThat(capturedSystemPrompt.get()).isEqualTo("Tenant=acme");

                    String aliceTaskId = MAPPER.readTree(aliceRes.getResponse().getContentAsString())
                            .path("result").path("id").asText();

                    // Cross-tenant globex-bob attempting tasks/get on alice's task -> 403
                    String stealReq = A2aJsonRpcCodec.writeRequest(
                            "auth-2",
                            A2aJsonRpcCodec.METHOD_TASKS_GET,
                            Map.of("id", aliceTaskId)
                    );
                    mockMvc.perform(post("/custom-a2a")
                                    .header("Authorization", "Bearer globex-bob")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(stealReq))
                            .andExpect(status().isForbidden())
                            .andExpect(jsonPath("$.error.code").value(-32000));
                });
    }

    private static String latestUserText(List<Message> messages) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i) instanceof Message.UserMessage um) {
                return um.plainText();
            }
        }
        return "";
    }

    @Configuration(proxyBeanMethods = false)
    static class HitlToolsConfig {
        @Bean
        RefundTools refundTools() {
            return new RefundTools();
        }
    }

    @OpenHuskyTools
    static class RefundTools {
        @Tool(name = "issue_refund", description = "Issue customer refund")
        public String issueRefund(
                @ToolParam(description = "Order ID") String orderId,
                @ToolParam(description = "Amount in USD") int amount
        ) {
            return "REFUNDED " + orderId + ":" + amount;
        }
    }
}
