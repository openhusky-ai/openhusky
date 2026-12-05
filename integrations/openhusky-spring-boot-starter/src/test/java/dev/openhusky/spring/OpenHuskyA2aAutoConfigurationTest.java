package dev.openhusky.spring;

import dev.openhusky.a2a.model.AgentCard;
import dev.openhusky.a2a.server.A2aTaskRunner;
import dev.openhusky.a2a.server.A2aTaskStore;
import dev.openhusky.a2a.server.InMemoryA2aTaskStore;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.Tool;
import dev.openhusky.core.tool.ToolParam;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class OpenHuskyA2aAutoConfigurationTest {

    private final WebApplicationContextRunner webContextRunner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    DispatcherServletAutoConfiguration.class,
                    WebMvcAutoConfiguration.class,
                    OpenHuskyAutoConfiguration.class,
                    OpenHuskyA2aAutoConfiguration.class,
                    OpenHuskyA2aMvcAutoConfiguration.class
            ));

    private static LlmProvider stubProvider() {
        return (req, sig, onEvent) -> new ChatResponse(
                Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, "gpt-4.1");
    }

    @Test
    void failClosedByDefaultWiresRunnerButOmitsMvcControllerWithoutPrincipalResolver() {
        webContextRunner
                .withBean(LlmProvider.class, OpenHuskyA2aAutoConfigurationTest::stubProvider)
                .withUserConfiguration(SampleToolsConfig.class)
                .run(context -> {
                    assertThat(context).hasSingleBean(AgentCard.class);
                    assertThat(context).hasSingleBean(A2aTaskStore.class);
                    assertThat(context).hasSingleBean(A2aTaskRunner.class);
                    assertThat(context).doesNotHaveBean(OpenHuskyA2aMvcController.class);

                    AgentCard card = context.getBean(AgentCard.class);
                    assertThat(card.name()).isEqualTo("openhusky-agent");
                    assertThat(card.description()).isEqualTo("OpenHusky AI Agent");
                    assertThat(card.version()).isEqualTo("1.0.0");
                    assertThat(card.url()).isEqualTo("/a2a");
                    assertThat(card.capabilities().streaming()).isTrue();
                    assertThat(card.skills()).extracting(s -> s.id()).contains("lookup_invoice");
                });
    }

    @Test
    void bindsPropertiesAndWiresMvcControllerWhenAllowAnonymousIsTrue() {
        webContextRunner
                .withBean(LlmProvider.class, OpenHuskyA2aAutoConfigurationTest::stubProvider)
                .withPropertyValues(
                        "openhusky.a2a.agent-name=billing-agent",
                        "openhusky.a2a.agent-description=Billing & Refunds Agent",
                        "openhusky.a2a.agent-version=2.1.0",
                        "openhusky.a2a.rpc-path=/rpc/a2a",
                        "openhusky.a2a.public-url=https://billing.example.com/rpc/a2a",
                        "openhusky.a2a.streaming-enabled=false",
                        "openhusky.a2a.public-agent-card=false",
                        "openhusky.a2a.allow-anonymous=true",
                        "openhusky.a2a.heartbeat-interval=30s",
                        "openhusky.a2a.sse-timeout=2m"
                )
                .run(context -> {
                    assertThat(context).hasSingleBean(OpenHuskyA2aMvcController.class);

                    OpenHuskyProperties.A2a props = context.getBean(OpenHuskyProperties.class).getA2a();
                    assertThat(props.isEnabled()).isTrue();
                    assertThat(props.isMvcEnabled()).isTrue();
                    assertThat(props.getRpcPath()).isEqualTo("/rpc/a2a");
                    assertThat(props.getAgentName()).isEqualTo("billing-agent");
                    assertThat(props.getAgentDescription()).isEqualTo("Billing & Refunds Agent");
                    assertThat(props.getAgentVersion()).isEqualTo("2.1.0");
                    assertThat(props.getPublicUrl()).isEqualTo("https://billing.example.com/rpc/a2a");
                    assertThat(props.isStreamingEnabled()).isFalse();
                    assertThat(props.isPublicAgentCard()).isFalse();
                    assertThat(props.isAllowAnonymous()).isTrue();
                    assertThat(props.getHeartbeatInterval()).isEqualTo(Duration.ofSeconds(30));
                    assertThat(props.getSseTimeout()).isEqualTo(Duration.ofMinutes(2));

                    AgentCard card = context.getBean(AgentCard.class);
                    assertThat(card.name()).isEqualTo("billing-agent");
                    assertThat(card.description()).isEqualTo("Billing & Refunds Agent");
                    assertThat(card.version()).isEqualTo("2.1.0");
                    assertThat(card.url()).isEqualTo("https://billing.example.com/rpc/a2a");
                    assertThat(card.capabilities().streaming()).isFalse();
                });
    }

    @Test
    void enabledFalseOptsOutCompletely() {
        webContextRunner
                .withBean(LlmProvider.class, OpenHuskyA2aAutoConfigurationTest::stubProvider)
                .withBean(SpringA2aPrincipalResolver.class, () -> req -> Principal.of("alice", "acme"))
                .withPropertyValues("openhusky.a2a.enabled=false")
                .run(context -> {
                    assertThat(context).hasSingleBean(AgentRuntime.class);
                    assertThat(context).doesNotHaveBean(AgentCard.class);
                    assertThat(context).doesNotHaveBean(A2aTaskStore.class);
                    assertThat(context).doesNotHaveBean(A2aTaskRunner.class);
                    assertThat(context).doesNotHaveBean(OpenHuskyA2aMvcController.class);
                });
    }

    @Test
    void mvcEnabledFalseKeepsRunnerButOmitsController() {
        webContextRunner
                .withBean(LlmProvider.class, OpenHuskyA2aAutoConfigurationTest::stubProvider)
                .withBean(SpringA2aPrincipalResolver.class, () -> req -> Principal.of("alice", "acme"))
                .withPropertyValues("openhusky.a2a.mvc-enabled=false")
                .run(context -> {
                    assertThat(context).hasSingleBean(A2aTaskRunner.class);
                    assertThat(context).doesNotHaveBean(OpenHuskyA2aMvcController.class);
                });
    }

    @Test
    void userCustomAgentCardAndTaskStoreBeansTakePrecedence() {
        AgentCard customCard = AgentCard.builder("custom-agent")
                .description("Custom Card")
                .version("9.9.9")
                .url("https://custom.internal/a2a")
                .build();
        InMemoryA2aTaskStore customStore = new InMemoryA2aTaskStore(128);

        webContextRunner
                .withBean(LlmProvider.class, OpenHuskyA2aAutoConfigurationTest::stubProvider)
                .withBean(AgentCard.class, () -> customCard)
                .withBean(A2aTaskStore.class, () -> customStore)
                .withBean(SpringA2aPrincipalResolver.class, () -> req -> Principal.of("alice", "acme"))
                .run(context -> {
                    A2aTaskRunner runner = context.getBean(A2aTaskRunner.class);
                    assertThat(runner.agentCard()).isSameAs(customCard);
                    assertThat(runner.taskStore()).isSameAs(customStore);
                    assertThat(context).hasSingleBean(OpenHuskyA2aMvcController.class);
                });
    }

    @Test
    void startsCleanlyWhenOpenHuskyA2aIsAbsentFromClasspath() {
        webContextRunner
                .withClassLoader(new FilteredClassLoader("dev.openhusky.a2a"))
                .withBean(LlmProvider.class, OpenHuskyA2aAutoConfigurationTest::stubProvider)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(AgentRuntime.class);
                });
    }

    @Configuration(proxyBeanMethods = false)
    static class SampleToolsConfig {
        @Bean
        InvoiceTools invoiceTools() {
            return new InvoiceTools();
        }
    }

    @OpenHuskyTools
    static class InvoiceTools {
        @Tool(name = "lookup_invoice", description = "Look up invoice status", readOnly = true)
        public String lookupInvoice(@ToolParam(description = "Invoice ID") String invoiceId) {
            return "Invoice " + invoiceId + ": PAID";
        }
    }
}
