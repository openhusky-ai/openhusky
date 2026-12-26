package dev.openhusky.spring;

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
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

import static dev.openhusky.core.policy.PermissionPolicy.Decision.ALLOW;
import static dev.openhusky.core.policy.PermissionPolicy.Decision.DENY;
import static org.assertj.core.api.Assertions.assertThat;

class SpringArgumentPolicyCustomizerTest {

    private static final ModelSpec MODEL = new ModelSpec(
            "stub-model", "stub", ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS, 128_000, 4096,
            ModelSpec.Capabilities.standard(), ModelSpec.Pricing.ZERO);

    @Test
    void agentRuntimeCustomizerAppliesArgumentPolicyWithoutNewConfigSwitches() {
        AtomicInteger execCount = new AtomicInteger();
        Queue<ChatResponse> responses = new ConcurrentLinkedQueue<>(List.of(
                new ChatResponse(new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("c1", "refund", "{\"amountInCents\":5000}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()), StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id()),
                new ChatResponse(new Message.AssistantMessage(
                        List.of(new ContentBlock.TextBlock("ok")), StopReason.END_TURN, TokenUsage.ZERO, Map.of()),
                        StopReason.END_TURN, TokenUsage.ZERO, MODEL.id()),
                new ChatResponse(new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("c2", "refund", "{\"amountInCents\":50000}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()), StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id()),
                new ChatResponse(new Message.AssistantMessage(
                        List.of(new ContentBlock.TextBlock("denied")), StopReason.END_TURN, TokenUsage.ZERO, Map.of()),
                        StopReason.END_TURN, TokenUsage.ZERO, MODEL.id())
        ));
        LlmProvider provider = (ChatRequest req, AbortSignal sig, java.util.function.Consumer<dev.openhusky.ai.model.StreamEvent> cb) -> responses.poll();
        LlmClient llm = new LlmClient(provider, List.of());
        AgentTool refund = new AgentTool() {
            @Override
            public ToolSpec spec() {
                return new ToolSpec("refund", "Refund",
                        ProviderConfig.sharedObjectMapper().createObjectNode().put("type", "object"));
            }

            @Override
            public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                execCount.incrementAndGet();
                return ToolResult.ok("ok");
            }
        };

        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(OpenHuskyAutoConfiguration.class))
                .withBean(LlmClient.class, () -> llm)
                .withBean(ModelSpec.class, () -> MODEL)
                .withBean(AgentTool.class, () -> refund)
                .withBean(AgentRuntimeCustomizer.class, () -> builder ->
                        builder.permissionPolicy(PermissionPolicy.failClosed()
                                .allow("refund")
                                .argumentPolicy("refund", "spring-v1", r -> r.requireLong("amountInCents") > 10_000 ? DENY : ALLOW)
                                .build()))
                .run(ctx -> {
                    AgentRuntime runtime = ctx.getBean(AgentRuntime.class);
                    assertThat(runtime.permissionPolicy().hasArgumentPolicies()).isTrue();
                    var session = runtime.openSession("s-spring-arg", Principal.of("alice", "t1"));
                    session.prompt("small");
                    assertThat(execCount.get()).isEqualTo(1);
                    session.prompt("large");
                    assertThat(execCount.get()).isEqualTo(1);
                });
    }

    @Test
    void namedAgentRuntimeCustomizerScopesArgumentPolicyToSpecificAgent() {
        LlmProvider provider = (ChatRequest req, AbortSignal sig, java.util.function.Consumer<dev.openhusky.ai.model.StreamEvent> cb) -> new ChatResponse(
                new Message.AssistantMessage(List.of(new ContentBlock.TextBlock("ok")), StopReason.END_TURN, TokenUsage.ZERO, Map.of()),
                StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        LlmClient llm = new LlmClient(provider, List.of());

        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(OpenHuskyAutoConfiguration.class))
                .withPropertyValues(
                        "openhusky.agents.billing.system-prompt=billing",
                        "openhusky.agents.chat.system-prompt=chat")
                .withBean(LlmClient.class, () -> llm)
                .withBean(ModelSpec.class, () -> MODEL)
                .withBean(NamedAgentRuntimeCustomizer.class, () -> (agentName, builder) -> {
                    if ("billing".equals(agentName)) {
                        builder.permissionPolicy(PermissionPolicy.failClosed()
                                .allow("refund")
                                .argumentPolicy("refund", "billing-v1", r -> DENY)
                                .build());
                    }
                })
                .run(ctx -> {
                    OpenHuskyAgentRegistry registry = ctx.getBean(OpenHuskyAgentRegistry.class);
                    assertThat(registry.find("billing").orElseThrow().permissionPolicy().hasArgumentPolicies()).isTrue();
                    assertThat(registry.find("chat").orElseThrow().permissionPolicy().hasArgumentPolicies()).isFalse();
                });
    }
}
