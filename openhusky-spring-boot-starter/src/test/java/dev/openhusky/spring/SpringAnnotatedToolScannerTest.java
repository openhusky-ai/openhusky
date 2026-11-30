package dev.openhusky.spring;

import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.Tool;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolParam;
import dev.openhusky.core.tool.ToolResult;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.EnableAspectJAutoProxy;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SpringAnnotatedToolScannerTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(OpenHuskyAutoConfiguration.class));

    @Test
    void scansPlainOpenHuskyToolsBeanAndExecutesViaRuntime() {
        AtomicInteger step = new AtomicInteger();
        LlmProvider scripted = (req, sig, onEvent) -> {
            if (step.incrementAndGet() == 1) {
                assertThat(req.tools()).anyMatch(t -> "greet_user".equals(t.name()));
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("c1", "greet_user", "{\"name\":\"Alice\"}")),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, "gpt-4.1"
                );
            }
            boolean sawToolResult = req.messages().stream()
                    .filter(Message.ToolMessage.class::isInstance)
                    .map(Message.ToolMessage.class::cast)
                    .flatMap(tm -> tm.toolResults().stream())
                    .anyMatch(tr -> tr.plainText().contains("Hello, Alice!"));
            assertThat(sawToolResult).isTrue();
            return new ChatResponse(Message.AssistantMessage.text("Greeted Alice."), StopReason.END_TURN, TokenUsage.ZERO, "gpt-4.1");
        };

        contextRunner
                .withPropertyValues("openhusky.permissions.mode=ALLOW_ALL")
                .withBean(LlmProvider.class, () -> scripted)
                .withUserConfiguration(PlainToolsConfig.class)
                .run(context -> {
                    AgentRuntime runtime = context.getBean(AgentRuntime.class);
                    RunResult result = runtime.openSession("s-plain", Principal.of("u1")).prompt("Say hi");
                    assertThat(result.finalText()).isEqualTo("Greeted Alice.");
                });
    }

    @Test
    void scansCglibProxiedBeanAndExecutesSpringAopAdvice() {
        AtomicInteger aspectCalls = new AtomicInteger();
        AtomicInteger step = new AtomicInteger();
        LlmProvider scripted = (req, sig, onEvent) -> {
            if (step.incrementAndGet() == 1) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("c1", "compute_quote", "{\"sku\":\"SKU-42\"}")),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, "gpt-4.1"
                );
            }
            boolean sawInterceptedResult = req.messages().stream()
                    .filter(Message.ToolMessage.class::isInstance)
                    .map(Message.ToolMessage.class::cast)
                    .flatMap(tm -> tm.toolResults().stream())
                    .anyMatch(tr -> tr.plainText().equals("[AOP]quote:SKU-42:alice"));
            assertThat(sawInterceptedResult).isTrue();
            return new ChatResponse(Message.AssistantMessage.text("Quote ready."), StopReason.END_TURN, TokenUsage.ZERO, "gpt-4.1");
        };

        contextRunner
                .withPropertyValues("openhusky.permissions.mode=ALLOW_ALL")
                .withBean(LlmProvider.class, () -> scripted)
                .withBean("aspectCalls", AtomicInteger.class, () -> aspectCalls)
                .withUserConfiguration(CglibAopConfig.class)
                .run(context -> {
                    Object bean = context.getBean(CglibQuotedTools.class);
                    assertThat(AopUtils.isCglibProxy(bean)).isTrue();

                    List<AgentTool> scanned = SpringAnnotatedToolScanner.scan(bean);
                    assertThat(scanned).extracting(t -> t.spec().name())
                            .containsExactlyInAnyOrder("abortable_tool", "compute_quote");

                    AgentRuntime runtime = context.getBean(AgentRuntime.class);
                    RunResult result = runtime.openSession("s-cglib", Principal.of("alice"))
                            .prompt("Compute quote");
                    assertThat(result.finalText()).isEqualTo("Quote ready.");
                    assertThat(aspectCalls.get()).isEqualTo(1);

                    // Verify AbortSignal.AbortedException propagates cleanly through AOP proxy
                    AgentTool abortTool = scanned.stream()
                            .filter(t -> "abortable_tool".equals(t.spec().name()))
                            .findFirst()
                            .orElseThrow();
                    ToolContext ctx = new ToolContext("s", "r", "tc", Principal.anonymous(), AbortSignal.none(), null, Map.of());
                    assertThatThrownBy(() -> abortTool.execute(ctx, Map.of()))
                            .isInstanceOf(AbortSignal.AbortedException.class);
                });
    }

    @Test
    void scansJdkDynamicProxiedBeanAndExecutesSpringAopAdvice() {
        AtomicInteger aspectCalls = new AtomicInteger();

        contextRunner
                .withPropertyValues("openhusky.permissions.mode=ALLOW_ALL")
                .withBean(LlmProvider.class, () -> (req, sig, onEvent) -> new ChatResponse(
                        Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, "gpt-4.1"))
                .withBean("aspectCalls", AtomicInteger.class, () -> aspectCalls)
                .withUserConfiguration(JdkAopConfig.class)
                .run(context -> {
                    InventoryService bean = context.getBean(InventoryService.class);
                    assertThat(AopUtils.isJdkDynamicProxy(bean)).isTrue();

                    List<AgentTool> scanned = SpringAnnotatedToolScanner.scan(bean);
                    assertThat(scanned).hasSize(1);
                    AgentTool checkStock = scanned.getFirst();
                    assertThat(checkStock.spec().name()).isEqualTo("check_stock");

                    ToolContext ctx = new ToolContext("s", "r", "tc", Principal.of("bob"), AbortSignal.none(), null, Map.of());
                    ToolResult res = checkStock.execute(ctx, Map.of("item", "keyboard"));
                    assertThat(res.isError()).isFalse();
                    assertThat(res.plainText()).isEqualTo("[AOP]stock:keyboard=7");
                    assertThat(aspectCalls.get()).isEqualTo(1);
                });
    }

    @Test
    void rejectsDuplicateToolNamesAcrossProxiedAndPlainBeans() {
        assertThatThrownBy(() -> SpringAnnotatedToolScanner.scan(new PlainTools(), new DuplicatePlainTools()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("greet_user");
    }

    @Target(ElementType.METHOD)
    @Retention(RetentionPolicy.RUNTIME)
    @interface AuditedTool {}

    @Configuration
    static class PlainToolsConfig {
        @Bean
        PlainTools plainTools() {
            return new PlainTools();
        }
    }

    @OpenHuskyTools
    static class PlainTools {
        @Tool(description = "Greet a user", readOnly = true)
        public String greetUser(@ToolParam(description = "User name") String name) {
            return "Hello, " + name + "!";
        }
    }

    static class DuplicatePlainTools {
        @Tool(name = "greet_user", description = "Duplicate")
        public String duplicate() {
            return "dup";
        }
    }

    @Configuration
    @EnableAspectJAutoProxy(proxyTargetClass = true)
    static class CglibAopConfig {
        @Bean
        CglibQuotedTools cglibQuotedTools() {
            return new CglibQuotedTools();
        }

        @Bean
        ToolAuditAspect toolAuditAspect(AtomicInteger aspectCalls) {
            return new ToolAuditAspect(aspectCalls);
        }
    }

    @OpenHuskyTools
    static class CglibQuotedTools {
        @AuditedTool
        @Tool(description = "Compute price quote")
        public String computeQuote(
                @ToolParam(description = "Product SKU") String sku,
                Principal principal
        ) {
            return "quote:" + sku + ":" + principal.id();
        }

        @Tool(description = "Throws AbortedException")
        public String abortableTool() {
            throw new AbortSignal.AbortedException("aborted inside proxy");
        }
    }

    @Configuration
    @EnableAspectJAutoProxy(proxyTargetClass = false)
    static class JdkAopConfig {
        @Bean
        InventoryService inventoryService() {
            return new InventoryServiceImpl();
        }

        @Bean
        ToolAuditAspect toolAuditAspect(AtomicInteger aspectCalls) {
            return new ToolAuditAspect(aspectCalls);
        }
    }

    interface InventoryService {
        String checkStock(String item);
    }

    @OpenHuskyTools
    static class InventoryServiceImpl implements InventoryService {
        @Override
        @AuditedTool
        @Tool(description = "Check inventory stock", readOnly = true)
        public String checkStock(@ToolParam(description = "Item name") String item) {
            return "stock:" + item + "=7";
        }
    }

    @Aspect
    static class ToolAuditAspect {
        private final AtomicInteger counter;

        ToolAuditAspect(AtomicInteger counter) {
            this.counter = counter;
        }

        @Around("@annotation(dev.openhusky.spring.SpringAnnotatedToolScannerTest.AuditedTool)")
        public Object around(ProceedingJoinPoint pjp) throws Throwable {
            counter.incrementAndGet();
            Object result = pjp.proceed();
            return "[AOP]" + result;
        }
    }
}
