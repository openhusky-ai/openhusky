package dev.openhusky.spring;

import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.core.guardrail.InputGuardrail;
import dev.openhusky.core.guardrail.OutputStreamGuardrail;
import dev.openhusky.core.guardrail.RegexPiiGuardrail;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.quota.QuotaExceededException;
import dev.openhusky.core.quota.QuotaPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.ApprovalMode;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.transport.ProviderConfig;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.NoUniqueBeanDefinitionException;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class SpringGuardrailAndQuotaTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(OpenHuskyAutoConfiguration.class));

    private final WebApplicationContextRunner webContextRunner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    DispatcherServletAutoConfiguration.class,
                    WebMvcAutoConfiguration.class,
                    OpenHuskyAutoConfiguration.class,
                    OpenHuskyAgUiAutoConfiguration.class,
                    OpenHuskyAgUiMvcAutoConfiguration.class
            ));

    @Configuration(proxyBeanMethods = false)
    static class GuardrailBeansConfig {
        @Bean
        LlmProvider mockProvider() {
            return (req, sig, onEvent) -> new ChatResponse(
                    new Message.AssistantMessage(List.of(new ContentBlock.TextBlock("ok")),
                            StopReason.END_TURN, new TokenUsage(5, 5, 0, 0), Map.of()),
                    StopReason.END_TURN, new TokenUsage(5, 5, 0, 0), "gpt-4.1");
        }

        @Bean
        @Order(1)
        InputGuardrail firstInputGuardrail() {
            return ctx -> InputGuardrail.Result.allow();
        }

        @Bean
        @Order(2)
        RegexPiiGuardrail piiDualGuardrail() {
            return RegexPiiGuardrail.defaults();
        }

        @Bean
        @Order(3)
        OutputStreamGuardrail extraOutputGuardrail() {
            return ctx -> new OutputStreamGuardrail.Session() {
                @Override
                public OutputStreamGuardrail.ChunkAction onChunk(OutputStreamGuardrail.Channel ch, String d) {
                    return OutputStreamGuardrail.ChunkAction.emit(d);
                }
                @Override
                public OutputStreamGuardrail.FinalAction onComplete(OutputStreamGuardrail.Channel ch) {
                    return OutputStreamGuardrail.FinalAction.pass();
                }
            };
        }

        @Bean
        QuotaPolicy quotaPolicy() {
            return QuotaPolicy.unlimited();
        }
    }

    @Test
    void autoConfigurationCollectsOrderedGuardrailAndQuotaBeansIntoAgentRuntime() {
        contextRunner
                .withUserConfiguration(GuardrailBeansConfig.class)
                .run(context -> {
                    AgentRuntime runtime = context.getBean(AgentRuntime.class);
                    assertThat(runtime.inputGuardrails()).hasSize(2);
                    assertThat(runtime.inputGuardrails().get(1)).isInstanceOf(RegexPiiGuardrail.class);
                    assertThat(runtime.outputStreamGuardrails()).hasSize(2);
                    assertThat(runtime.outputStreamGuardrails().get(0)).isInstanceOf(RegexPiiGuardrail.class);
                    assertThat(runtime.quotaPolicy()).isSameAs(QuotaPolicy.unlimited());
                });
    }

    @Test
    void agUiMvcControllerReturnsHttp429WithRetryAfterHeaderOnRunAndApprove() {
        AtomicBoolean rejectQuota = new AtomicBoolean(true);
        QuotaPolicy toggleQuota = req -> {
            if (rejectQuota.get()) {
                throw new QuotaExceededException("RPM", "Quota saturated", Duration.ofSeconds(23));
            }
            return QuotaPolicy.unlimited().acquireRun(req);
        };
        AgentTool writeTool = new AgentTool() {
            @Override public ToolSpec spec() {
                return new ToolSpec("write_doc", "write", ProviderConfig.sharedObjectMapper().createObjectNode().put("type", "object"));
            }
            @Override public boolean readOnly() { return false; }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) { return ToolResult.ok("ok"); }
        };
        LlmProvider provider = (req, sig, onEvent) -> {
            Message.AssistantMessage msg = new Message.AssistantMessage(
                    List.of(new ContentBlock.ToolCallBlock("c1", "write_doc", "{}")),
                    StopReason.TOOL_USE, new TokenUsage(5, 5, 0, 0), Map.of());
            return new ChatResponse(msg, StopReason.TOOL_USE, msg.usage(), "gpt-4.1");
        };

        webContextRunner
                .withPropertyValues(
                        "openhusky.agui.mvc.allow-anonymous=true",
                        "openhusky.cluster.approval-mode=SUSPEND"
                )
                .withBean(LlmProvider.class, () -> provider)
                .withBean(AgentTool.class, () -> writeTool)
                .withBean(PermissionPolicy.class, () -> PermissionPolicy.failClosed().requireApprovalForWrites().build())
                .withBean(QuotaPolicy.class, () -> toggleQuota)
                .run(context -> {
                    MockMvc mockMvc = MockMvcBuilders.webAppContextSetup(context).build();

                    // 1. POST /agui/run -> HTTP 429 + Retry-After: 23
                    mockMvc.perform(post("/agui/run")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"threadId\":\"mvc-429\",\"messages\":[{\"id\":\"1\",\"role\":\"user\",\"content\":\"hi\"}]}"))
                            .andExpect(status().isTooManyRequests())
                            .andExpect(header().string("Retry-After", "23"))
                            .andExpect(header().string("Access-Control-Expose-Headers", "Retry-After"));

                    // 2. Suspend a run while quota allows, then flip quota to reject -> POST /agui/approve JSON -> HTTP 429 + Retry-After: 23
                    AgentRuntime runtime = context.getBean(AgentRuntime.class);
                    assertThat(runtime.approvalMode()).isEqualTo(ApprovalMode.SUSPEND);
                    rejectQuota.set(false);
                    RunResult suspended = runtime.openSession("mvc-approve-429", Principal.anonymous()).prompt("write");
                    assertThat(suspended.terminationReason()).isEqualTo(RunTerminationReason.SUSPENDED_WAITING_APPROVAL);
                    String approvalId = suspended.pendingApproval().orElseThrow().approvalId();

                    rejectQuota.set(true);
                    MvcResult asyncResult = mockMvc.perform(post("/agui/approve")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .accept(MediaType.APPLICATION_JSON)
                                    .content("{\"threadId\":\"mvc-approve-429\",\"approvalId\":\"" + approvalId + "\",\"decision\":\"APPROVE_ONCE\"}"))
                            .andExpect(request().asyncStarted())
                            .andReturn();
                    mockMvc.perform(asyncDispatch(asyncResult))
                            .andExpect(status().isTooManyRequests())
                            .andExpect(header().string("Retry-After", "23"))
                            .andExpect(header().string("Access-Control-Expose-Headers", "Retry-After"));
                });
    }

    @Configuration(proxyBeanMethods = false)
    static class ProviderOnlyConfig {
        @Bean
        LlmProvider mockProvider() {
            return (req, sig, onEvent) -> new ChatResponse(
                    Message.AssistantMessage.text("ok"),
                    StopReason.END_TURN, new TokenUsage(5, 5, 0, 0), "gpt-4.1");
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class SingleRejectingQuotaConfig {
        @Bean
        QuotaPolicy rejectingQuotaPolicy() {
            return req -> {
                throw new QuotaExceededException("RPM", "single-quota-rejected", Duration.ofSeconds(5));
            };
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class DuplicateQuotaWithoutPrimaryConfig {
        @Bean
        QuotaPolicy quotaA() {
            return QuotaPolicy.unlimited();
        }

        @Bean
        QuotaPolicy quotaB() {
            return req -> {
                throw new QuotaExceededException("RPM", "quota-b-rejected", Duration.ofSeconds(5));
            };
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class DuplicateQuotaWithPrimaryConfig {
        @Bean
        QuotaPolicy secondaryQuota() {
            return QuotaPolicy.unlimited();
        }

        @Bean
        @Primary
        QuotaPolicy primaryRejectingQuota() {
            return req -> {
                throw new QuotaExceededException("RPM", "primary-quota-rejected", Duration.ofSeconds(11));
            };
        }
    }

    @Test
    void quotaPolicyResolutionHandlesZeroOneDuplicateWithoutPrimaryAndDuplicateWithPrimary() {
        // 0 QuotaPolicy beans -> starts cleanly with null quotaPolicy
        contextRunner
                .withUserConfiguration(ProviderOnlyConfig.class)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    AgentRuntime runtime = context.getBean(AgentRuntime.class);
                    assertThat(runtime.quotaPolicy()).isNull();
                    assertThat(runtime.openSession("q-zero", Principal.anonymous()).prompt("hi").finalText())
                            .isEqualTo("ok");
                });

        // 1 QuotaPolicy bean -> wired and rejects over-quota call
        contextRunner
                .withUserConfiguration(ProviderOnlyConfig.class, SingleRejectingQuotaConfig.class)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    AgentRuntime runtime = context.getBean(AgentRuntime.class);
                    assertThat(runtime.quotaPolicy()).isNotNull();
                    assertThatThrownBy(() -> runtime.openSession("q-one", Principal.anonymous()).prompt("hi"))
                            .isInstanceOf(QuotaExceededException.class)
                            .hasMessageContaining("single-quota-rejected");
                });

        // 2 QuotaPolicy beans without @Primary -> fails fast with actionable message & NoUniqueBeanDefinitionException
        contextRunner
                .withUserConfiguration(ProviderOnlyConfig.class, DuplicateQuotaWithoutPrimaryConfig.class)
                .run(context -> {
                    assertThat(context).hasFailed();
                    Throwable failure = context.getStartupFailure();
                    assertThat(failure)
                            .hasMessageContaining("QuotaPolicy")
                            .hasMessageContaining("@Primary")
                            .hasRootCauseInstanceOf(NoUniqueBeanDefinitionException.class);
                });

        // 2 QuotaPolicy beans with @Primary -> selects @Primary and rejects over-quota call
        contextRunner
                .withUserConfiguration(ProviderOnlyConfig.class, DuplicateQuotaWithPrimaryConfig.class)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    AgentRuntime runtime = context.getBean(AgentRuntime.class);
                    assertThatThrownBy(() -> runtime.openSession("q-primary", Principal.anonymous()).prompt("hi"))
                            .isInstanceOf(QuotaExceededException.class)
                            .hasMessageContaining("primary-quota-rejected");
                });
    }
}
