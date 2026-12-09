package dev.openhusky.spring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.StreamEvent;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.tool.Tool;
import dev.openhusky.core.tool.ToolParam;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import javax.sql.DataSource;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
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

class OpenHuskyAgUiMvcDistributedTest {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();

    private final WebApplicationContextRunner webContextRunner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    DispatcherServletAutoConfiguration.class,
                    WebMvcAutoConfiguration.class,
                    OpenHuskyClusterAutoConfiguration.class,
                    OpenHuskyAutoConfiguration.class,
                    OpenHuskyAgUiAutoConfiguration.class,
                    OpenHuskyAgUiMvcAutoConfiguration.class
            ));

    private static DataSource newH2DataSource(String name) {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + name + "_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        return ds;
    }

    @Test
    void suspendResumeApproveSupportsSseAndJsonAcceptAndConflictAndThreadStatus() throws Exception {
        DataSource ds = newH2DataSource("mvc_suspend");
        AtomicInteger callCount = new AtomicInteger();
        AtomicReference<String> observedPrompt = new AtomicReference<>();

        LlmProvider provider = (req, sig, onEvent) -> {
            observedPrompt.set(req.systemPrompt());
            int n = callCount.incrementAndGet();
            if (n == 1 || n == 3) {
                String orderId = n == 1 ? "ORD-100" : "ORD-200";
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("tc-" + n, "refund_order",
                                        "{\"orderId\":\"" + orderId + "\"}")),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, "gpt-4.1"
                );
            }
            String reply = "Refund done #" + n;
            onEvent.accept(new StreamEvent.TextDelta(reply));
            return new ChatResponse(
                    Message.AssistantMessage.text(reply),
                    StopReason.END_TURN, TokenUsage.ZERO, "gpt-4.1"
            );
        };

        webContextRunner
                .withPropertyValues(
                        "openhusky.cluster.mode=jdbc",
                        "openhusky.cluster.schema-auto-init=true",
                        "openhusky.cluster.approval-mode=suspend",
                        "openhusky.agui.mvc.allow-anonymous=true",
                        "openhusky.agui.mvc.heartbeat-interval=0s",
                        "openhusky.permissions.mode=FAIL_CLOSED",
                        "openhusky.permissions.require-approval[0]=refund_order"
                )
                .withBean(DataSource.class, () -> ds)
                .withBean(LlmProvider.class, () -> provider)
                .withBean(SpringAgUiRunOptionsResolver.class, () -> (req, input, principal) -> {
                    String header = req.getHeader("X-Resume-Prompt");
                    return header != null
                            ? RunOptions.builder().systemPrompt(header).build()
                            : RunOptions.empty();
                })
                .withUserConfiguration(RefundToolsConfig.class)
                .run(context -> {
                    MockMvc mockMvc = MockMvcBuilders.webAppContextSetup(context).build();

                    // Initial status -> IDLE
                    mockMvc.perform(get("/agui/threads/t-susp-1/status"))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.threadId").value("t-susp-1"))
                            .andExpect(jsonPath("$.state").value("IDLE"));

                    // Turn 1 suspends waiting approval, emitting id: <seq> SSE frames
                    MvcResult run1 = mockMvc.perform(post("/agui/run")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"threadId\":\"t-susp-1\",\"runId\":\"run-s1\",\"messages\":[{\"role\":\"user\",\"content\":\"refund 100\"}]}"))
                            .andExpect(request().asyncStarted())
                            .andReturn();
                    run1.getAsyncResult(5000);
                    MvcResult run1Done = mockMvc.perform(asyncDispatch(run1))
                            .andExpect(status().isOk())
                            .andExpect(header().string("X-Accel-Buffering", "no"))
                            .andReturn();
                    String run1Sse = run1Done.getResponse().getContentAsString();
                    assertThat(run1Sse).contains("id:1");
                    assertThat(run1Sse).contains("SUSPENDED_WAITING_APPROVAL");

                    // GET /threads/{id}/status reports SUSPENDED_WAITING_APPROVAL with approvalId
                    MvcResult statusRes = mockMvc.perform(get("/agui/threads/t-susp-1/status"))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.state").value("SUSPENDED_WAITING_APPROVAL"))
                            .andExpect(jsonPath("$.pendingApproval.toolName").value("refund_order"))
                            .andReturn();
                    JsonNode statusJson = MAPPER.readTree(statusRes.getResponse().getContentAsString());
                    String approvalId1 = statusJson.get("pendingApproval").get("approvalId").asText();
                    assertThat(approvalId1).isNotBlank();

                    // Unknown approvalId -> 404
                    mockMvc.perform(post("/agui/approve")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"approvalId\":\"does-not-exist\",\"decision\":\"APPROVE_ONCE\"}"))
                            .andExpect(status().isNotFound());

                    // Resume via SSE (default Accept)
                    MvcResult approveSse = mockMvc.perform(post("/agui/approve")
                                    .header("X-Resume-Prompt", "resumed-sse-prompt")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(MAPPER.writeValueAsString(Map.of(
                                            "threadId", "t-susp-1",
                                            "approvalId", approvalId1,
                                            "decision", "APPROVE_ONCE"
                                    ))))
                            .andExpect(request().asyncStarted())
                            .andReturn();
                    approveSse.getAsyncResult(5000);
                    MvcResult approveSseDone = mockMvc.perform(asyncDispatch(approveSse))
                            .andExpect(status().isOk())
                            .andExpect(header().string("X-Accel-Buffering", "no"))
                            .andReturn();
                    String resumeBody = approveSseDone.getResponse().getContentAsString();
                    assertThat(resumeBody).contains("id:1");
                    assertThat(resumeBody).contains("Refund done #2");
                    assertThat(observedPrompt.get()).isEqualTo("resumed-sse-prompt");

                    // Duplicate /approve -> 409 Conflict
                    mockMvc.perform(post("/agui/approve")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(MAPPER.writeValueAsString(Map.of(
                                            "threadId", "t-susp-1",
                                            "approvalId", approvalId1,
                                            "decision", "APPROVE_ONCE"
                                    ))))
                            .andExpect(status().isConflict())
                            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                            .andExpect(jsonPath("$.error").exists());

                    // Turn 2 suspends again -> resume with Accept: application/json -> 200 OK JSON
                    MvcResult run2 = mockMvc.perform(post("/agui/run")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"threadId\":\"t-susp-2\",\"runId\":\"run-s2\",\"messages\":[{\"role\":\"user\",\"content\":\"refund 200\"}]}"))
                            .andExpect(request().asyncStarted())
                            .andReturn();
                    run2.getAsyncResult(5000);
                    mockMvc.perform(asyncDispatch(run2)).andExpect(status().isOk());

                    MvcResult status2 = mockMvc.perform(get("/agui/threads/t-susp-2/status"))
                            .andExpect(status().isOk())
                            .andReturn();
                    String approvalId2 = MAPPER.readTree(status2.getResponse().getContentAsString())
                            .get("pendingApproval").get("approvalId").asText();

                    MvcResult approveJsonAsync = mockMvc.perform(post("/agui/approve")
                                    .accept(MediaType.APPLICATION_JSON)
                                    .header("X-Resume-Prompt", "resumed-json-prompt")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(MAPPER.writeValueAsString(Map.of(
                                            "approvalId", approvalId2,
                                            "decision", "APPROVE_ONCE"
                                    ))))
                            .andExpect(request().asyncStarted())
                            .andReturn();
                    approveJsonAsync.getAsyncResult(5000);
                    mockMvc.perform(asyncDispatch(approveJsonAsync))
                            .andExpect(status().isOk())
                            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                            .andExpect(jsonPath("$.resolved").value(true))
                            .andExpect(jsonPath("$.threadId").value("t-susp-2"))
                            .andExpect(jsonPath("$.terminationReason").value("COMPLETED"))
                            .andExpect(jsonPath("$.finalText").value("Refund done #4"));
                    assertThat(observedPrompt.get()).isEqualTo("resumed-json-prompt");

                    // Duplicate JSON /approve -> 409 Conflict (async DeferredResult)
                    MvcResult dupJsonAsync = mockMvc.perform(post("/agui/approve")
                                    .accept(MediaType.APPLICATION_JSON)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(MAPPER.writeValueAsString(Map.of(
                                            "threadId", "t-susp-2",
                                            "approvalId", approvalId2,
                                            "decision", "APPROVE_ONCE"
                                    ))))
                            .andExpect(request().asyncStarted())
                            .andReturn();
                    dupJsonAsync.getAsyncResult(5000);
                    mockMvc.perform(asyncDispatch(dupJsonAsync))
                            .andExpect(status().isConflict());
                });
    }

    @Test
    void streamRunReplaysFromLastEventIdAndQueryParam() throws Exception {
        DataSource ds = newH2DataSource("mvc_stream_replay");
        LlmProvider provider = (req, sig, onEvent) -> {
            onEvent.accept(new StreamEvent.TextDelta("chunk-A "));
            onEvent.accept(new StreamEvent.TextDelta("chunk-B"));
            return new ChatResponse(
                    Message.AssistantMessage.text("chunk-A chunk-B"),
                    StopReason.END_TURN, TokenUsage.ZERO, "gpt-4.1"
            );
        };

        webContextRunner
                .withPropertyValues(
                        "openhusky.cluster.mode=jdbc",
                        "openhusky.cluster.schema-auto-init=true",
                        "openhusky.agui.mvc.allow-anonymous=true",
                        "openhusky.agui.mvc.heartbeat-interval=0s"
                )
                .withBean(DataSource.class, () -> ds)
                .withBean(LlmProvider.class, () -> provider)
                .run(context -> {
                    MockMvc mockMvc = MockMvcBuilders.webAppContextSetup(context).build();

                    // Run completes and populates JdbcEventStreamLog
                    MvcResult run = mockMvc.perform(post("/agui/run")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"threadId\":\"t-replay\",\"runId\":\"run-replay-1\",\"messages\":[{\"role\":\"user\",\"content\":\"go\"}]}"))
                            .andExpect(request().asyncStarted())
                            .andReturn();
                    run.getAsyncResult(5000);
                    MvcResult runDone = mockMvc.perform(asyncDispatch(run))
                            .andExpect(status().isOk())
                            .andReturn();
                    String fullSse = runDone.getResponse().getContentAsString();
                    assertThat(fullSse).contains("id:1");
                    assertThat(fullSse).contains("chunk-A ");
                    assertThat(fullSse).contains("chunk-B");

                    // Replay using Last-Event-ID: 2 (skips seq 1 & 2, replays remaining including RUN_FINISHED)
                    MvcResult replayHeader = mockMvc.perform(get("/agui/runs/run-replay-1/stream")
                                    .header("Last-Event-ID", "2"))
                            .andExpect(request().asyncStarted())
                            .andReturn();
                    replayHeader.getAsyncResult(5000);
                    MvcResult replayHeaderDone = mockMvc.perform(asyncDispatch(replayHeader))
                            .andExpect(status().isOk())
                            .andExpect(header().string("X-Accel-Buffering", "no"))
                            .andReturn();
                    String partialSse = replayHeaderDone.getResponse().getContentAsString();
                    assertThat(partialSse).doesNotContain("id:1\n");
                    assertThat(partialSse).doesNotContain("id:2\n");
                    assertThat(partialSse).contains("id:3");
                    assertThat(partialSse).contains("RUN_FINISHED");

                    // Replay using ?afterSeq=0 query param
                    MvcResult replayQuery = mockMvc.perform(get("/agui/runs/run-replay-1/stream")
                                    .param("afterSeq", "0"))
                            .andExpect(request().asyncStarted())
                            .andReturn();
                    replayQuery.getAsyncResult(5000);
                    MvcResult replayQueryDone = mockMvc.perform(asyncDispatch(replayQuery))
                            .andExpect(status().isOk())
                            .andReturn();
                    assertThat(replayQueryDone.getResponse().getContentAsString()).contains("id:1");

                    // Invalid cursor -> 400
                    mockMvc.perform(get("/agui/runs/run-replay-1/stream").header("Last-Event-ID", "abc"))
                            .andExpect(status().isBadRequest());

                    // Unknown run without threadId -> 404
                    mockMvc.perform(get("/agui/runs/unknown-run-id/stream"))
                            .andExpect(status().isNotFound());
                });
    }

    @Test
    void followUpQueuedRunAndShuttingDownReturn202And503() throws Exception {
        CountDownLatch firstRunEntered = new CountDownLatch(1);
        CountDownLatch releaseFirstRun = new CountDownLatch(1);
        List<String> userMessagesSeen = new CopyOnWriteArrayList<>();

        LlmProvider provider = (req, sig, onEvent) -> {
            String latest = req.messages().stream()
                    .filter(Message.UserMessage.class::isInstance)
                    .map(Message.UserMessage.class::cast)
                    .map(Message.UserMessage::plainText)
                    .reduce((a, b) -> b)
                    .orElse("");
            userMessagesSeen.add(latest);
            if (latest.contains("first")) {
                firstRunEntered.countDown();
                try {
                    releaseFirstRun.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            onEvent.accept(new StreamEvent.TextDelta("ack:" + latest));
            return new ChatResponse(
                    Message.AssistantMessage.text("ack:" + latest),
                    StopReason.END_TURN, TokenUsage.ZERO, "gpt-4.1"
            );
        };

        webContextRunner
                .withPropertyValues(
                        "openhusky.cluster.concurrent-run-policy=follow-up",
                        "openhusky.cluster.graceful-shutdown-timeout=100ms",
                        "openhusky.agui.mvc.allow-anonymous=true",
                        "openhusky.agui.mvc.heartbeat-interval=0s"
                )
                .withBean(LlmProvider.class, () -> provider)
                .run(context -> {
                    MockMvc mockMvc = MockMvcBuilders.webAppContextSetup(context).build();

                    // Start first active run
                    MvcResult firstMvc = mockMvc.perform(post("/agui/run")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"threadId\":\"t-queue\",\"runId\":\"r-q1\",\"messages\":[{\"role\":\"user\",\"content\":\"first\"}]}"))
                            .andExpect(request().asyncStarted())
                            .andReturn();
                    assertThat(firstRunEntered.await(3, TimeUnit.SECONDS)).isTrue();

                    // Thread status reports RUNNING
                    mockMvc.perform(get("/agui/threads/t-queue/status"))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.state").value("RUNNING"))
                            .andExpect(jsonPath("$.activeRunId").value("r-q1"));

                    // Concurrent POST /run under FOLLOW_UP policy -> 202 Accepted JSON
                    mockMvc.perform(post("/agui/run")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"threadId\":\"t-queue\",\"messages\":[{\"role\":\"user\",\"content\":\"second-via-run\"}]}"))
                            .andExpect(status().isAccepted())
                            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                            .andExpect(jsonPath("$.status").value("queued"))
                            .andExpect(jsonPath("$.mode").value("follow_up"));

                    // Explicit POST /follow-up -> 202 Accepted JSON
                    mockMvc.perform(post("/agui/follow-up")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"threadId\":\"t-queue\",\"message\":\"third-via-endpoint\"}"))
                            .andExpect(status().isAccepted())
                            .andExpect(jsonPath("$.status").value("queued"))
                            .andExpect(jsonPath("$.accepted").value(true));

                    // Release first run and let follow-ups drain cleanly
                    releaseFirstRun.countDown();
                    firstMvc.getAsyncResult(5000);
                    mockMvc.perform(asyncDispatch(firstMvc)).andExpect(status().isOk());

                    assertThat(userMessagesSeen).contains("first", "second-via-run", "third-via-endpoint");

                    // Trigger graceful shutdown -> POST /run and POST /follow-up return 503 Service Unavailable
                    SmartLifecycle lifecycle = context.getBean(
                            "openHuskyRuntimeGracefulShutdownLifecycle", SmartLifecycle.class);
                    lifecycle.stop();

                    mockMvc.perform(post("/agui/run")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"threadId\":\"t-after-stop\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"))
                            .andExpect(status().isServiceUnavailable())
                            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                            .andExpect(jsonPath("$.error").exists());

                    mockMvc.perform(post("/agui/follow-up")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"threadId\":\"t-after-stop\",\"message\":\"hi\"}"))
                            .andExpect(status().isServiceUnavailable())
                            .andExpect(jsonPath("$.error").exists());
                });
    }

    @Test
    void concurrentRunUnderRejectPolicyReturns409Conflict() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        LlmProvider provider = (req, sig, onEvent) -> {
            entered.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new ChatResponse(Message.AssistantMessage.text("done"), StopReason.END_TURN, TokenUsage.ZERO, "gpt-4.1");
        };

        webContextRunner
                .withPropertyValues(
                        "openhusky.cluster.concurrent-run-policy=reject",
                        "openhusky.agui.mvc.allow-anonymous=true",
                        "openhusky.agui.mvc.heartbeat-interval=0s"
                )
                .withBean(LlmProvider.class, () -> provider)
                .run(context -> {
                    MockMvc mockMvc = MockMvcBuilders.webAppContextSetup(context).build();

                    MvcResult active = mockMvc.perform(post("/agui/run")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"threadId\":\"t-reject\",\"messages\":[{\"role\":\"user\",\"content\":\"one\"}]}"))
                            .andExpect(request().asyncStarted())
                            .andReturn();
                    assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();

                    mockMvc.perform(post("/agui/run")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"threadId\":\"t-reject\",\"messages\":[{\"role\":\"user\",\"content\":\"two\"}]}"))
                            .andExpect(status().isConflict())
                            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                            .andExpect(jsonPath("$.error").exists());

                    release.countDown();
                    active.getAsyncResult(5000);
                    mockMvc.perform(asyncDispatch(active)).andExpect(status().isOk());
                });
    }

    @Configuration
    static class RefundToolsConfig {
        @Bean
        RefundTools refundTools() {
            return new RefundTools();
        }
    }

    @OpenHuskyTools
    static class RefundTools {
        @Tool(description = "Refund an order")
        public String refundOrder(@ToolParam(description = "Order ID") String orderId) {
            return "refunded:" + orderId;
        }
    }
}
