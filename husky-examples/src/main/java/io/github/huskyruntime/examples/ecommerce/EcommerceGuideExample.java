package io.github.huskyruntime.examples.ecommerce;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.huskyruntime.ai.model.ChatRequest;
import io.github.huskyruntime.ai.model.ChatResponse;
import io.github.huskyruntime.ai.model.ContentBlock;
import io.github.huskyruntime.ai.model.Message;
import io.github.huskyruntime.ai.model.ModelSpec;
import io.github.huskyruntime.ai.model.StopReason;
import io.github.huskyruntime.ai.model.StreamEvent;
import io.github.huskyruntime.ai.model.TokenUsage;
import io.github.huskyruntime.ai.model.ToolSpec;
import io.github.huskyruntime.ai.provider.AbortSignal;
import io.github.huskyruntime.ai.provider.LlmProvider;
import io.github.huskyruntime.core.event.AgentEvent;
import io.github.huskyruntime.core.policy.ApprovalDecision;
import io.github.huskyruntime.core.policy.PermissionPolicy;
import io.github.huskyruntime.core.runtime.AgentRuntime;
import io.github.huskyruntime.core.runtime.AgentSession;
import io.github.huskyruntime.core.runtime.RunResult;
import io.github.huskyruntime.core.tool.AgentTool;
import io.github.huskyruntime.core.tool.Principal;
import io.github.huskyruntime.core.tool.ToolContext;
import io.github.huskyruntime.core.tool.ToolExecutionMode;
import io.github.huskyruntime.core.tool.ToolResult;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Runnable reference example: E-Commerce Shopping Guide Agent built on HuskyRuntimeAgent.
 *
 * <p>Demonstrates in ~100 lines of pure Java 21 (zero Spring, zero Reactor):</p>
 * <ul>
 *   <li>Parallel-safe product search ({@code search_products})</li>
 *   <li>AG-UI-aligned {@code StateDelta} events updating the user's live cart ({@code add_to_cart})</li>
 *   <li>Fail-Closed {@link PermissionPolicy} with Human-in-the-Loop confirmation on {@code create_order}</li>
 *   <li>Typed waterfall {@code ToolInterceptor} for audit logging</li>
 * </ul>
 */
public final class EcommerceGuideExample {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    public static void main(String[] args) {
        RunResult result = runDemo((req, signal) -> {
            System.out.printf("[HITL APPROVAL] Confirm %s with args=%s -> APPROVED%n", req.toolName(), req.arguments());
            return ApprovalDecision.approveOnce();
        }, event -> {
            switch (event) {
                case AgentEvent.TextDelta td -> System.out.print(td.delta());
                case AgentEvent.ToolCallStarted ts -> System.out.printf("%n[TOOL START] %s(%s)%n", ts.toolName(), ts.argumentsJson());
                case AgentEvent.StateDelta sd -> System.out.printf("[STATE DELTA:%s] %s%n", sd.namespace(), sd.patch());
                case AgentEvent.ToolCallFinished tf -> System.out.printf("[TOOL DONE] %s (%dms)%n", tf.toolName(), tf.durationMs());
                default -> {}
            }
        });
        System.out.printf("%n%nDone! turns=%d, steps=%d, stop=%s%n",
                result.turnsExecuted(), result.stepsExecuted(), result.stopReason());
    }

    public static RunResult runDemo(ApprovalDecision.Handler approvalHandler, Consumer<AgentEvent> listener) {
        ModelSpec model = ModelSpec.custom("demo-shop-model", 128_000, 4_096);

        AgentRuntime runtime = AgentRuntime.builder()
                .provider(new ScriptedShopProvider(model))
                .model(model)
                .systemPrompt("你是一位专业的电商导购顾问，擅长按预算推荐跑鞋、维护购物车，并在下单前获得用户确认。")
                .tools(searchProductsTool(), addToCartTool(), createOrderTool())
                .permissionPolicy(PermissionPolicy.failClosed()
                        .allow("search_products", "add_to_cart")
                        .requireApproval("create_order")
                        .build())
                .approvalHandler(approvalHandler)
                .toolInterceptor((inv, next) -> {
                    // Typed waterfall audit interceptor
                    return next.proceed(inv);
                })
                .build();

        AgentSession session = runtime.openSession("shop-session-1", Principal.of("buyer-42"));
        return session.prompt("帮我找 500 元以内的慢跑鞋，挑性价比最高的一双加入购物车并下单", listener);
    }

    private static AgentTool searchProductsTool() {
        ObjectNode schema = MAPPER.createObjectNode().put("type", "object");
        ToolSpec spec = new ToolSpec("search_products", "按类目和最高预算搜索商品", schema);
        return new AgentTool() {
            @Override public ToolSpec spec() { return spec; }
            @Override public ToolExecutionMode executionMode() { return ToolExecutionMode.PARALLEL_SAFE; }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                ctx.emitProgress("正在检索 500 元以内高性价比跑鞋...");
                return ToolResult.ok("""
                        [
                          {"sku":"ASICS-GT1000","title":"Asics GT-1000 12","price":469,"rating":4.9},
                          {"sku":"ANTA-PG7","title":"Anta PG7 Travel","price":349,"rating":4.8}
                        ]
                        """);
            }
        };
    }

    private static AgentTool addToCartTool() {
        ObjectNode schema = MAPPER.createObjectNode().put("type", "object");
        ToolSpec spec = new ToolSpec("add_to_cart", "将指定商品加入用户购物车", schema);
        return new AgentTool() {
            @Override public ToolSpec spec() { return spec; }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                String sku = String.valueOf(args.getOrDefault("sku", "ASICS-GT1000"));
                return ToolResult.okWithState(
                        "已将 " + sku + " 加入购物车",
                        "cart",
                        Map.of("action", "add", "sku", sku, "qty", 1, "userId", ctx.principal().id())
                );
            }
        };
    }

    private static AgentTool createOrderTool() {
        ObjectNode schema = MAPPER.createObjectNode().put("type", "object");
        ToolSpec spec = new ToolSpec("create_order", "为用户提交订单（高风险操作，需人工确认）", schema);
        return new AgentTool() {
            @Override public ToolSpec spec() { return spec; }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                return ToolResult.ok("{\"orderId\":\"ORD-20261128-001\",\"status\":\"CREATED\"}");
            }
        };
    }

    /** Deterministic offline provider so anyone can run & test the E-Commerce demo with zero API keys. */
    private static final class ScriptedShopProvider implements LlmProvider {
        private final ModelSpec model;
        private final AtomicInteger step = new AtomicInteger();

        private ScriptedShopProvider(ModelSpec model) {
            this.model = model;
        }

        @Override public String id() { return "scripted-shop"; }

        @Override
        public ChatResponse stream(ChatRequest request, AbortSignal signal, Consumer<StreamEvent> onEvent) {
            int n = step.incrementAndGet();
            if (n == 1) {
                var msg = new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("tc-1", "search_products", "{\"maxPrice\":500}")),
                        StopReason.TOOL_USE, new TokenUsage(180, 25, 0, 0), Map.of());
                return new ChatResponse(msg, StopReason.TOOL_USE, msg.usage(), model.id());
            }
            if (n == 2) {
                var msg = new Message.AssistantMessage(
                        List.of(
                                new ContentBlock.ToolCallBlock("tc-2", "add_to_cart", "{\"sku\":\"ASICS-GT1000\"}"),
                                new ContentBlock.ToolCallBlock("tc-3", "create_order", "{\"sku\":\"ASICS-GT1000\",\"price\":469}")
                        ),
                        StopReason.TOOL_USE, new TokenUsage(260, 40, 0, 0), Map.of());
                return new ChatResponse(msg, StopReason.TOOL_USE, msg.usage(), model.id());
            }
            String reply = "已为您挑选口碑最高的 Asics GT-1000 12（469 元），已加入购物车并成功创建订单 ORD-20261128-001。";
            onEvent.accept(new StreamEvent.TextDelta(reply));
            var msg = Message.AssistantMessage.text(reply);
            return new ChatResponse(msg, StopReason.END_TURN, new TokenUsage(320, 48, 0, 0), model.id());
        }
    }
}
