package dev.openhusky.spring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.openhusky.agui.AgUiApprovalBroker;
import dev.openhusky.agui.AgUiRunner;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.StreamEvent;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.tool.Tool;
import dev.openhusky.core.tool.ToolParam;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class OpenHuskyAgUiMvcDxTest {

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
    void wiresRunOptionsResolverSetsAccelHeaderAndSupportsModifiedApprove() throws Exception {
        AtomicInteger step = new AtomicInteger();
        AtomicReference<String> executedCity = new AtomicReference<>();
        AtomicReference<String> seenSystemPrompt = new AtomicReference<>();

        LlmProvider defaultProvider = (req, sig, onEvent) -> {
            throw new AssertionError("Default provider should have been overridden by SpringAgUiRunOptionsResolver");
        };
        LlmProvider tenantProvider = (req, sig, onEvent) -> {
            seenSystemPrompt.set(req.systemPrompt());
            if (step.incrementAndGet() == 1) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("tc-mvc-1", "ship_order", "{\"city\":\"Seattle\"}")),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, "tenant-model");
            }
            onEvent.accept(new StreamEvent.TextDelta("Shipped to " + executedCity.get()));
            return new ChatResponse(
                    Message.AssistantMessage.text("Shipped to " + executedCity.get()),
                    StopReason.END_TURN, TokenUsage.ZERO, "tenant-model");
        };

        AtomicReference<String> capturedApprovalId = new AtomicReference<>();
        CountDownLatch approvalLatch = new CountDownLatch(1);
        AgentRuntimeCustomizer approvalListener = builder -> builder.eventListener(event -> {
            if (event instanceof AgentEvent.ApprovalRequested req) {
                capturedApprovalId.set(req.approvalId());
                approvalLatch.countDown();
            }
        });

        webContextRunner
                .withPropertyValues(
                        "openhusky.agui.mvc.allow-anonymous=true",
                        "openhusky.agui.mvc.heartbeat-interval=0s"
                )
                .withBean(LlmProvider.class, () -> defaultProvider)
                .withBean(ShippingTools.class, () -> new ShippingTools(executedCity))
                .withBean(AgentRuntimeCustomizer.class, () -> approvalListener)
                .withBean(SpringAgUiRunOptionsResolver.class, () -> (req, input, principal) -> RunOptions.builder()
                        .llmClient(LlmClient.of(tenantProvider))
                        .model(ModelSpec.custom("tenant-model", 64_000, 2_048))
                        .systemPrompt("tenant-header:" + req.getHeader("X-Tenant-Prompt"))
                        .permissionPolicy(PermissionPolicy.failClosed().requireApproval("ship_order").build())
                        .build())
                .run(context -> {
                    assertThat(context).hasSingleBean(OpenHuskyAgUiMvcController.class);
                    assertThat(context).hasSingleBean(AgUiRunner.class);
                    MockMvc mockMvc = MockMvcBuilders.webAppContextSetup(context).build();

                    // Invalid /approve payloads must return 400
                    mockMvc.perform(post("/agui/approve")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"approvalId\":\"a1\",\"decision\":\"REJECT\",\"modifiedArguments\":{\"city\":\"NY\"}}"))
                            .andExpect(status().isBadRequest());
                    mockMvc.perform(post("/agui/approve")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"approvalId\":\"a1\",\"decision\":\"APPROVE_ONCE\",\"modifiedArgumentsJson\":\"[1]\"}"))
                            .andExpect(status().isBadRequest());

                    AgUiApprovalBroker broker = context.getBean(AgUiApprovalBroker.class);
                    // Start SSE run
                    MvcResult pendingMvc = mockMvc.perform(post("/agui/run")
                                    .header("X-Tenant-Prompt", "vip")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("""
                                            {
                                              "threadId": "mvc-mod-1",
                                              "runId": "r-1",
                                              "messages": [{"id":"1","role":"user","content":"ship"}]
                                            }
                                            """))
                            .andExpect(request().asyncStarted())
                            .andReturn();

                    assertThat(approvalLatch.await(3, TimeUnit.SECONDS)).isTrue();
                    String approvalId = capturedApprovalId.get();
                    assertThat(approvalId).isNotBlank();
                    assertThat(broker.hasPending(approvalId)).isTrue();

                    mockMvc.perform(post("/agui/approve")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"approvalId\":\"" + approvalId + "\",\"decision\":\"APPROVE_ONCE\",\"modifiedArgumentsJson\":\"{\\\"city\\\":\\\"Tokyo\\\"}\"}"))
                            .andExpect(status().isOk());

                    pendingMvc.getAsyncResult(5000);
                    MvcResult completed = mockMvc.perform(asyncDispatch(pendingMvc))
                            .andExpect(status().isOk())
                            .andExpect(header().string("X-Accel-Buffering", "no"))
                            .andReturn();

                    String body = completed.getResponse().getContentAsString();
                    assertThat(body).contains("Shipped to Tokyo");
                    assertThat(executedCity.get()).isEqualTo("Tokyo");
                    assertThat(seenSystemPrompt.get()).isEqualTo("tenant-header:vip");
                });
    }

    @Configuration
    @OpenHuskyTools
    static class ShippingTools {
        private final AtomicReference<String> executedCity;

        ShippingTools(AtomicReference<String> executedCity) {
            this.executedCity = executedCity;
        }

        @Tool(name = "ship_order", description = "Ship order to city", readOnly = false)
        public String shipOrder(@ToolParam(name = "city", description = "Destination city") String city) {
            executedCity.set(city);
            return "shipped:" + city;
        }
    }
}
