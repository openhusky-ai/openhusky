package dev.openhusky.spring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.openhusky.agui.AgUiApprovalBroker;
import dev.openhusky.agui.AgUiAuthException;
import dev.openhusky.agui.AgUiRunner;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.StreamEvent;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.event.AgentEvent;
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

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class OpenHuskyAgUiMvcAutoConfigurationTest {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();

    private final WebApplicationContextRunner webContextRunner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    DispatcherServletAutoConfiguration.class,
                    WebMvcAutoConfiguration.class,
                    OpenHuskyAutoConfiguration.class,
                    OpenHuskyAgUiAutoConfiguration.class,
                    OpenHuskyAgUiMvcAutoConfiguration.class
            ));

    @Test
    void failClosedByDefaultOmitsMvcControllerWithoutPrincipalResolver() {
        LlmProvider provider = (req, sig, onEvent) -> new ChatResponse(
                Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, "gpt-4.1");

        webContextRunner
                .withBean(LlmProvider.class, () -> provider)
                .run(context -> {
                    assertThat(context).hasSingleBean(AgUiApprovalBroker.class);
                    assertThat(context).hasSingleBean(AgUiRunner.class);
                    assertThat(context).doesNotHaveBean(OpenHuskyAgUiMvcController.class);
                });
    }

    @Test
    void allowAnonymousStreamsSseAndSupportsSteerAndAbort() throws Exception {
        CountDownLatch slowRunStarted = new CountDownLatch(1);
        LlmProvider provider = (req, sig, onEvent) -> {
            String userText = req.messages().stream()
                    .filter(Message.UserMessage.class::isInstance)
                    .map(Message.UserMessage.class::cast)
                    .map(Message.UserMessage::plainText)
                    .reduce((a, b) -> b)
                    .orElse("");
            if (userText.contains("slow")) {
                slowRunStarted.countDown();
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
            onEvent.accept(new StreamEvent.TextDelta("Hello from MVC"));
            return new ChatResponse(
                    Message.AssistantMessage.text("Hello from MVC"),
                    StopReason.END_TURN,
                    new TokenUsage(10, 5, 0, 0),
                    "gpt-4.1"
            );
        };

        webContextRunner
                .withPropertyValues(
                        "openhusky.agui.mvc.allow-anonymous=true",
                        "openhusky.agui.mvc.heartbeat-interval=0s"
                )
                .withBean(LlmProvider.class, () -> provider)
                .run(context -> {
                    assertThat(context).hasSingleBean(OpenHuskyAgUiMvcController.class);
                    MockMvc mockMvc = MockMvcBuilders.webAppContextSetup(context).build();

                    // Normal SSE run
                    MvcResult runResult = mockMvc.perform(post("/agui/run")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"threadId\":\"t-anon-1\",\"runId\":\"r-1\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"))
                            .andExpect(request().asyncStarted())
                            .andReturn();
                    runResult.getAsyncResult(5000);

                    MvcResult completed = mockMvc.perform(asyncDispatch(runResult))
                            .andExpect(status().isOk())
                            .andReturn();
                    String sseBody = completed.getResponse().getContentAsString();
                    assertThat(sseBody).contains("\"type\":\"RUN_STARTED\"");
                    assertThat(sseBody).contains("\"type\":\"TEXT_MESSAGE_CONTENT\"");
                    assertThat(sseBody).contains("Hello from MVC");
                    assertThat(sseBody).contains("\"type\":\"RUN_FINISHED\"");

                    // Invalid input -> 400 JSON
                    mockMvc.perform(post("/agui/run")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"threadId\":\"t-bad\",\"messages\":[]}"))
                            .andExpect(status().isBadRequest())
                            .andExpect(jsonPath("$.error").exists());

                    // Slow run + steer + abort
                    MvcResult slowMvc = mockMvc.perform(post("/agui/run")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"threadId\":\"t-slow\",\"messages\":[{\"role\":\"user\",\"content\":\"slow\"}]}"))
                            .andExpect(request().asyncStarted())
                            .andReturn();
                    assertThat(slowRunStarted.await(3, TimeUnit.SECONDS)).isTrue();

                    mockMvc.perform(post("/agui/steer")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"threadId\":\"t-slow\",\"instruction\":\"pivot\"}"))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.accepted").value(true));

                    mockMvc.perform(post("/agui/abort")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"threadId\":\"t-slow\",\"reason\":\"user cancelled\"}"))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.aborted").value(true));

                    slowMvc.getAsyncResult(5000);
                    MvcResult slowDone = mockMvc.perform(asyncDispatch(slowMvc))
                            .andExpect(status().isOk())
                            .andReturn();
                    assertThat(slowDone.getResponse().getContentAsString()).contains("\"type\":\"RUN_FINISHED\"");
                });
    }

    @Test
    void principalResolverEnforces401And403AndCrossTenantIsolation() throws Exception {
        LlmProvider provider = (req, sig, onEvent) -> {
            onEvent.accept(new StreamEvent.TextDelta("tenant-ok"));
            return new ChatResponse(
                    Message.AssistantMessage.text("tenant-ok"), StopReason.END_TURN, TokenUsage.ZERO, "gpt-4.1");
        };

        SpringAgUiPrincipalResolver resolver = request -> {
            String auth = request.getHeader("Authorization");
            if (auth == null || auth.isBlank()) {
                throw AgUiAuthException.unauthorized("Missing Authorization header");
            }
            return switch (auth) {
                case "Bearer acme-alice" -> Principal.of("alice", "acme");
                case "Bearer globex-bob" -> Principal.of("bob", "globex");
                case "Bearer forbidden" -> throw AgUiAuthException.forbidden("Account suspended");
                case "Bearer null" -> null;
                default -> throw AgUiAuthException.unauthorized("Invalid token");
            };
        };

        webContextRunner
                .withPropertyValues("openhusky.agui.mvc.heartbeat-interval=0s")
                .withBean(LlmProvider.class, () -> provider)
                .withBean(SpringAgUiPrincipalResolver.class, () -> resolver)
                .run(context -> {
                    MockMvc mockMvc = MockMvcBuilders.webAppContextSetup(context).build();

                    // Missing token with strict Accept: text/event-stream -> still 401 JSON (never 406)
                    mockMvc.perform(post("/agui/run")
                                    .accept(MediaType.TEXT_EVENT_STREAM)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"threadId\":\"t-sec\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"))
                            .andExpect(status().isUnauthorized())
                            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                            .andExpect(jsonPath("$.error").value("Missing Authorization header"));

                    // Null principal -> fail-closed 401
                    mockMvc.perform(post("/agui/steer")
                                    .header("Authorization", "Bearer null")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"threadId\":\"t-sec\",\"instruction\":\"go\"}"))
                            .andExpect(status().isUnauthorized());

                    // Forbidden token -> 403
                    mockMvc.perform(post("/agui/run")
                                    .header("Authorization", "Bearer forbidden")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"threadId\":\"t-sec\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"))
                            .andExpect(status().isForbidden())
                            .andExpect(jsonPath("$.error").value("Account suspended"));

                    // Valid acme-alice run -> 200 SSE
                    MvcResult aliceRun = mockMvc.perform(post("/agui/run")
                                    .header("Authorization", "Bearer acme-alice")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"threadId\":\"t-acme-1\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"))
                            .andExpect(request().asyncStarted())
                            .andReturn();
                    aliceRun.getAsyncResult(5000);
                    MvcResult aliceDone = mockMvc.perform(asyncDispatch(aliceRun))
                            .andExpect(status().isOk())
                            .andReturn();
                    assertThat(aliceDone.getResponse().getContentAsString()).contains("tenant-ok");

                    // Cross-tenant globex-bob attempting to reuse acme's threadId -> 403 JSON
                    mockMvc.perform(post("/agui/run")
                                    .header("Authorization", "Bearer globex-bob")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"threadId\":\"t-acme-1\",\"messages\":[{\"role\":\"user\",\"content\":\"hijack\"}]}"))
                            .andExpect(status().isForbidden())
                            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                            .andExpect(jsonPath("$.error").exists());
                });
    }

    @Test
    void hitlApprovalRoundTripOverRunAndApproveSucceeds() throws Exception {
        AtomicInteger step = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            if (step.incrementAndGet() == 1) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("tc-refund", "refund_order", "{\"orderId\":\"ORD-9\"}")),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, "gpt-4.1"
                );
            }
            boolean approvedExecuted = req.messages().stream()
                    .filter(Message.ToolMessage.class::isInstance)
                    .map(Message.ToolMessage.class::cast)
                    .flatMap(tm -> tm.toolResults().stream())
                    .anyMatch(tr -> tr.plainText().contains("refunded:ORD-9"));
            assertThat(approvedExecuted).isTrue();
            onEvent.accept(new StreamEvent.TextDelta("Refund completed."));
            return new ChatResponse(
                    Message.AssistantMessage.text("Refund completed."),
                    StopReason.END_TURN, TokenUsage.ZERO, "gpt-4.1"
            );
        };

        AtomicReference<String> capturedApprovalId = new AtomicReference<>();
        CountDownLatch approvalRequestedLatch = new CountDownLatch(1);
        AgentRuntimeCustomizer approvalListener = builder -> builder.eventListener(event -> {
            if (event instanceof AgentEvent.ApprovalRequested req) {
                capturedApprovalId.set(req.approvalId());
                approvalRequestedLatch.countDown();
            }
        });

        webContextRunner
                .withPropertyValues(
                        "openhusky.agui.mvc.allow-anonymous=true",
                        "openhusky.agui.mvc.heartbeat-interval=0s",
                        "openhusky.permissions.mode=FAIL_CLOSED",
                        "openhusky.permissions.require-approval[0]=refund_order"
                )
                .withBean(LlmProvider.class, () -> provider)
                .withBean(AgentRuntimeCustomizer.class, () -> approvalListener)
                .withUserConfiguration(HitlToolsConfig.class)
                .run(context -> {
                    MockMvc mockMvc = MockMvcBuilders.webAppContextSetup(context).build();

                    MvcResult runMvc = mockMvc.perform(post("/agui/run")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"threadId\":\"t-hitl\",\"messages\":[{\"role\":\"user\",\"content\":\"Refund ORD-9\"}]}"))
                            .andExpect(request().asyncStarted())
                            .andReturn();

                    assertThat(approvalRequestedLatch.await(3, TimeUnit.SECONDS)).isTrue();
                    String approvalId = capturedApprovalId.get();
                    assertThat(approvalId).isNotBlank();

                    mockMvc.perform(post("/agui/approve")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(MAPPER.writeValueAsString(Map.of(
                                            "approvalId", approvalId,
                                            "decision", "APPROVE_ONCE"
                                    ))))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.resolved").value(true));

                    runMvc.getAsyncResult(5000);
                    MvcResult done = mockMvc.perform(asyncDispatch(runMvc))
                            .andExpect(status().isOk())
                            .andReturn();

                    String sseBody = done.getResponse().getContentAsString();
                    assertThat(sseBody).contains("openhusky:approval_requested");
                    assertThat(sseBody).contains("openhusky:approval_resolved");
                    assertThat(sseBody).contains("Refund completed.");
                    assertThat(sseBody).contains("\"type\":\"RUN_FINISHED\"");
                });
    }

    @Test
    void contextCloseAbortsActiveAgUiRunsGracefully() {
        CountDownLatch runStarted = new CountDownLatch(1);
        CountDownLatch abortedSignal = new CountDownLatch(1);
        LlmProvider blockingProvider = (req, sig, onEvent) -> {
            runStarted.countDown();
            try {
                AutoCloseable reg = sig.onAbort(abortedSignal::countDown);
                try {
                    abortedSignal.await(5, TimeUnit.SECONDS);
                } finally {
                    reg.close();
                }
            } catch (Exception ignored) {
            }
            sig.throwIfAborted();
            return new ChatResponse(Message.AssistantMessage.text("never"), StopReason.END_TURN, TokenUsage.ZERO, "gpt-4.1");
        };

        webContextRunner
                .withPropertyValues(
                        "openhusky.agui.approval-timeout=30s",
                        "openhusky.cluster.graceful-shutdown-timeout=100ms"
                )
                .withBean(LlmProvider.class, () -> blockingProvider)
                .run(context -> {
                    AgUiRunner runner = context.getBean(AgUiRunner.class);
                    HuskyExecutors.startThread(() -> {
                        try {
                            runner.run(
                                    dev.openhusky.agui.AgUiRunInput.fromJson(
                                            "{\"threadId\":\"t-shutdown\",\"messages\":[{\"role\":\"user\",\"content\":\"wait\"}]}"),
                                    null,
                                    event -> {}
                            );
                        } catch (Exception ignored) {
                        }
                    });
                    assertThat(runStarted.await(3, TimeUnit.SECONDS)).isTrue();
                    context.close();
                    assertThat(abortedSignal.await(3, TimeUnit.SECONDS)).isTrue();
                });
    }

    @Configuration
    static class HitlToolsConfig {
        @Bean
        HitlTools hitlTools() {
            return new HitlTools();
        }
    }

    @OpenHuskyTools
    static class HitlTools {
        @Tool(description = "Refund an order")
        public String refundOrder(@ToolParam(description = "Order ID") String orderId) {
            return "refunded:" + orderId;
        }
    }
}
