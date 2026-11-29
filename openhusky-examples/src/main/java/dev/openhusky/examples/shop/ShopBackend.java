package dev.openhusky.examples.shop;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import dev.openhusky.agui.AgUiApprovalBroker;
import dev.openhusky.agui.AgUiJdkHttpHandler;
import dev.openhusky.agui.AgUiRunner;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.StructuredRunResult;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.examples.common.DemoProviderFactory;
import dev.openhusky.examples.common.DemoProviderFactory.ProviderSelection;
import dev.openhusky.examples.common.HttpJsonSupport;
import dev.openhusky.examples.shop.ShopDomain.Order;
import dev.openhusky.examples.shop.ShopDomain.ProductComparison;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Wires Demo 1 (HuskyGear Shop Copilot): {@link AgentRuntime}, {@link AgUiRunner},
 * {@link AgUiJdkHttpHandler}, and REST endpoints under {@code /shop/api/*} and {@code /shop/agui/*}.
 */
public final class ShopBackend implements AutoCloseable {

    private static final ModelSpec SCRIPTED_MODEL = ModelSpec.custom("husky-shop-scripted", 128_000, 4_096);

    private final ShopStoreService store;
    private final ProviderSelection selection;
    private final AgentRuntime runtime;
    private final AgUiApprovalBroker approvalBroker;
    private final AgUiRunner runner;
    private final AgUiJdkHttpHandler aguiHandler;

    public ShopBackend(boolean forceMock, Duration simulatedToolDelay) {
        this.store = new ShopStoreService();
        this.selection = DemoProviderFactory.select(
                forceMock,
                () -> new ScriptedShopLlmProvider(SCRIPTED_MODEL, store),
                SCRIPTED_MODEL
        );
        this.approvalBroker = new AgUiApprovalBroker(Duration.ofMinutes(5));
        ShopTools shopTools = new ShopTools(store, simulatedToolDelay);

        this.runtime = AgentRuntime.builder()
                .provider(selection.provider())
                .model(selection.model())
                .systemPrompt("""
                        You are the HuskyGear Shop Copilot embedded in an e-commerce storefront.
                        Always ground product advice in search_catalog, get_product_reviews, and check_inventory.
                        Use highlight_products to visually feature recommended SKUs and add_to_cart when requested.
                        Call place_order only when the user explicitly asks to place an order (it pauses for HITL approval).
                        """)
                .toolsFrom(shopTools)
                .permissionPolicy(PermissionPolicy.failClosed()
                        .allow("search_catalog", "get_product_reviews", "check_inventory",
                                "highlight_products", "add_to_cart", "remove_from_cart")
                        .requireApproval("place_order")
                        .build())
                .approvalHandler(approvalBroker)
                .build();

        this.runner = AgUiRunner.builder(runtime)
                .approvalBroker(approvalBroker)
                .build();

        this.aguiHandler = AgUiJdkHttpHandler.builder(runner)
                .heartbeatInterval(Duration.ofSeconds(15))
                .build();
    }

    public HttpHandler aguiHandler() {
        return aguiHandler;
    }

    public HttpHandler apiHandler() {
        return this::handleApi;
    }

    public ProviderSelection providerSelection() {
        return selection;
    }

    public ShopStoreService store() {
        return store;
    }

    private void handleApi(HttpExchange exchange) throws IOException {
        if (HttpJsonSupport.handlePreflight(exchange)) {
            return;
        }
        String method = exchange.getRequestMethod().toUpperCase();
        String relPath = HttpJsonSupport.relativePath(exchange);

        try {
            switch (relPath) {
                case "/state" -> {
                    if (!"GET".equals(method)) {
                        HttpJsonSupport.sendError(exchange, 405, "Method Not Allowed");
                        return;
                    }
                    HttpJsonSupport.sendJson(exchange, 200, store.snapshot());
                }
                case "/cart/add" -> {
                    if (!"POST".equals(method)) {
                        HttpJsonSupport.sendError(exchange, 405, "Method Not Allowed");
                        return;
                    }
                    JsonNode body = HttpJsonSupport.readJsonObject(exchange);
                    String sku = text(body, "sku");
                    int qty = body.hasNonNull("quantity") ? body.get("quantity").asInt(1) : 1;
                    store.addToCart(sku, qty);
                    HttpJsonSupport.sendJson(exchange, 200, store.snapshot());
                }
                case "/cart/remove" -> {
                    if (!"POST".equals(method)) {
                        HttpJsonSupport.sendError(exchange, 405, "Method Not Allowed");
                        return;
                    }
                    JsonNode body = HttpJsonSupport.readJsonObject(exchange);
                    store.removeFromCart(text(body, "sku"));
                    HttpJsonSupport.sendJson(exchange, 200, store.snapshot());
                }
                case "/cart/clear" -> {
                    if (!"POST".equals(method)) {
                        HttpJsonSupport.sendError(exchange, 405, "Method Not Allowed");
                        return;
                    }
                    store.clearCart();
                    HttpJsonSupport.sendJson(exchange, 200, store.snapshot());
                }
                case "/checkout" -> {
                    if (!"POST".equals(method)) {
                        HttpJsonSupport.sendError(exchange, 405, "Method Not Allowed");
                        return;
                    }
                    JsonNode body = HttpJsonSupport.readJsonObject(exchange);
                    Order order = store.placeOrder(text(body, "shippingAddress"), text(body, "note"));
                    Map<String, Object> resp = new LinkedHashMap<>();
                    resp.put("order", order);
                    resp.put("snapshot", store.snapshot());
                    HttpJsonSupport.sendJson(exchange, 200, resp);
                }
                case "/compare" -> {
                    if (!"POST".equals(method)) {
                        HttpJsonSupport.sendError(exchange, 405, "Method Not Allowed");
                        return;
                    }
                    handleCompare(exchange);
                }
                default -> HttpJsonSupport.sendError(exchange, 404, "Not Found: " + relPath);
            }
        } catch (IllegalArgumentException | IllegalStateException ex) {
            HttpJsonSupport.sendError(exchange, 400, ex.getMessage());
        } catch (Exception ex) {
            HttpJsonSupport.sendError(exchange, 500, ex.getMessage());
        }
    }

    private void handleCompare(HttpExchange exchange) throws IOException {
        JsonNode body = HttpJsonSupport.readJsonObject(exchange);
        List<String> skus = new ArrayList<>();
        if (body.has("skus") && body.get("skus").isArray()) {
            for (JsonNode n : body.get("skus")) {
                if (n.isTextual() && !n.asText().isBlank()) {
                    skus.add(n.asText().trim());
                }
            }
        }
        if (skus.size() < 2) {
            skus = List.of("HG-AUD-PULSE", "HG-AUD-STUDIO");
        }
        StringBuilder details = new StringBuilder();
        for (String sku : skus) {
            store.findProduct(sku).ifPresent(p -> details.append("- ")
                    .append(p.sku()).append(": ").append(p.title())
                    .append(" ($").append(p.price()).append(", ")
                    .append(p.rating()).append(" stars, ").append(p.specs()).append(")\n"));
        }

        String sessionId = "shop-compare-" + UUID.randomUUID();
        AgentSession session = runtime.openSession(sessionId, Principal.of("shopper", "shop"));
        StructuredRunResult<ProductComparison> structured = session.promptStructured(
                "Produce a concise structured comparison for SKUs " + String.join(", ", skus)
                        + " using these catalog specs:\n" + details,
                ProductComparison.class
        );

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("comparison", structured.value());
        response.put("stepsExecuted", structured.stepsExecuted());
        response.put("totalTokens", structured.totalUsage().totalTokens());
        HttpJsonSupport.sendJson(exchange, 200, response);
    }

    private static String text(JsonNode node, String field) {
        JsonNode child = node.get(field);
        return (child != null && child.isTextual()) ? child.asText() : null;
    }

    @Override
    public void close() {
        runtime.close();
    }
}
