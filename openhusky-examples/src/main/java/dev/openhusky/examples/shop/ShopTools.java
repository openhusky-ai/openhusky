package dev.openhusky.examples.shop;

import dev.openhusky.core.tool.Tool;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolParam;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.examples.common.HttpJsonSupport;
import dev.openhusky.examples.shop.ShopDomain.CartState;
import dev.openhusky.examples.shop.ShopDomain.Order;
import dev.openhusky.examples.shop.ShopDomain.Product;
import dev.openhusky.examples.shop.ShopDomain.Review;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Annotated {@code @Tool} bean for the HuskyGear Shop Copilot.
 * Read-only tools run in {@link ToolExecutionMode#PARALLEL_SAFE} while stateful mutations
 * emit AG-UI {@code STATE_DELTA} patches under the {@code storefront} namespace.
 */
public final class ShopTools {

    private final ShopStoreService store;
    private final Duration simulatedDelay;

    public ShopTools(ShopStoreService store, Duration simulatedDelay) {
        this.store = store;
        this.simulatedDelay = simulatedDelay == null ? Duration.ZERO : simulatedDelay;
    }

    @Tool(
            name = "search_catalog",
            description = "Search HuskyGear products by optional keyword query, category (Running, Audio, Desk Tech), and maximum price.",
            mode = ToolExecutionMode.PARALLEL_SAFE,
            readOnly = true
    )
    public ToolResult searchCatalog(
            ToolContext ctx,
            @ToolParam(name = "query", description = "Search keywords (empty for all)", required = false) Optional<String> query,
            @ToolParam(name = "category", description = "Optional category filter", required = false) Optional<String> category,
            @ToolParam(name = "maxPrice", description = "Optional maximum price USD", required = false) Optional<Double> maxPrice
    ) {
        ctx.emitProgress("Searching HuskyGear catalog"
                + maxPrice.map(p -> " under $" + Math.round(p)).orElse("") + "...");
        pauseForStreaming(ctx);
        List<Product> results = store.search(query.orElse(""), category.orElse(""), maxPrice.orElse(null));
        return toJsonResult(Map.of("count", results.size(), "products", results));
    }

    @Tool(
            name = "get_product_reviews",
            description = "Fetch verified customer reviews and rating summary for a SKU.",
            mode = ToolExecutionMode.PARALLEL_SAFE,
            readOnly = true
    )
    public ToolResult getProductReviews(
            ToolContext ctx,
            @ToolParam(name = "sku", description = "Product SKU, e.g. HG-RUN-PACE") String sku
    ) {
        ctx.emitProgress("Reading verified buyer reviews for " + sku + "...");
        pauseForStreaming(ctx);
        Optional<Product> product = store.findProduct(sku);
        if (product.isEmpty()) {
            return ToolResult.error("Unknown SKU: " + sku);
        }
        List<Review> reviews = store.reviewsFor(sku);
        return toJsonResult(Map.of(
                "sku", product.get().sku(),
                "title", product.get().title(),
                "rating", product.get().rating(),
                "reviewCount", product.get().reviewCount(),
                "reviews", reviews
        ));
    }

    @Tool(
            name = "check_inventory",
            description = "Check real-time warehouse stock and shipping availability for a SKU.",
            mode = ToolExecutionMode.PARALLEL_SAFE,
            readOnly = true
    )
    public ToolResult checkInventory(
            ToolContext ctx,
            @ToolParam(name = "sku", description = "Product SKU") String sku
    ) {
        ctx.emitProgress("Checking live warehouse inventory for " + sku + "...");
        pauseForStreaming(ctx);
        Optional<Product> product = store.findProduct(sku);
        if (product.isEmpty()) {
            return ToolResult.error("Unknown SKU: " + sku);
        }
        Product p = product.get();
        return toJsonResult(Map.of(
                "sku", p.sku(),
                "inStock", p.stock() > 0,
                "stock", p.stock(),
                "dispatch", p.stock() > 0 ? "Ships today (2-day free delivery)" : "Backordered"
        ));
    }

    @Tool(
            name = "highlight_products",
            description = "Highlight recommended product SKUs on the live storefront with a Copilot Pick badge and reason.",
            mode = ToolExecutionMode.SEQUENTIAL,
            readOnly = false
    )
    public ToolResult highlightProducts(
            ToolContext ctx,
            @ToolParam(name = "skus", description = "List of SKUs to highlight") List<String> skus,
            @ToolParam(name = "reason", description = "Short badge rationale shown on the storefront") String reason
    ) {
        List<String> updated = store.highlightSkus(skus, reason);
        Map<String, Object> patch = new LinkedHashMap<>();
        patch.put("highlightedSkus", updated);
        patch.put("highlightReason", reason == null ? "" : reason);
        return ToolResult.okWithState(
                "Highlighted SKUs on storefront: " + String.join(", ", updated),
                "storefront",
                patch
        );
    }

    @Tool(
            name = "add_to_cart",
            description = "Add a product SKU to the user's live shopping cart and sync storefront state.",
            mode = ToolExecutionMode.SEQUENTIAL,
            readOnly = false
    )
    public ToolResult addToCart(
            ToolContext ctx,
            @ToolParam(name = "sku", description = "Product SKU to add") String sku,
            @ToolParam(name = "quantity", description = "Quantity (default 1)", required = false) Optional<Integer> quantity
    ) {
        CartState cart = store.addToCart(sku, quantity.orElse(1));
        return ToolResult.okWithState(
                "Added " + sku + " to cart. Cart items: " + cart.itemCount() + ", total: $" + String.format("%.2f", cart.total()),
                "storefront",
                Map.of("cart", cart)
        );
    }

    @Tool(
            name = "remove_from_cart",
            description = "Remove a product SKU from the user's live shopping cart.",
            mode = ToolExecutionMode.SEQUENTIAL,
            readOnly = false
    )
    public ToolResult removeFromCart(
            ToolContext ctx,
            @ToolParam(name = "sku", description = "Product SKU to remove") String sku
    ) {
        CartState cart = store.removeFromCart(sku);
        return ToolResult.okWithState(
                "Removed " + sku + " from cart. Remaining items: " + cart.itemCount(),
                "storefront",
                Map.of("cart", cart)
        );
    }

    @Tool(
            name = "place_order",
            description = "Submit checkout and charge the customer's saved payment method for the current cart (high-risk; requires HITL confirmation).",
            mode = ToolExecutionMode.SEQUENTIAL,
            readOnly = false
    )
    public ToolResult placeOrder(
            ToolContext ctx,
            @ToolParam(name = "shippingAddress", description = "Delivery address", required = false) Optional<String> shippingAddress,
            @ToolParam(name = "note", description = "Optional order note", required = false) Optional<String> note
    ) {
        Order order = store.placeOrder(shippingAddress.orElse(null), note.orElse(null));
        Map<String, Object> patch = new LinkedHashMap<>();
        patch.put("cart", store.getCart());
        patch.put("orders", store.getOrders());
        return ToolResult.okWithState(
                "Order " + order.orderId() + " confirmed for $" + String.format("%.2f", order.total()),
                "storefront",
                patch
        );
    }

    private void pauseForStreaming(ToolContext ctx) {
        long ms = simulatedDelay.toMillis();
        if (ms <= 0) {
            return;
        }
        long elapsed = 0;
        long slice = 50;
        while (elapsed < ms) {
            ctx.abortSignal().throwIfAborted();
            long sleep = Math.min(slice, ms - elapsed);
            try {
                Thread.sleep(sleep);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                ctx.abortSignal().throwIfAborted();
                return;
            }
            elapsed += sleep;
        }
    }

    private static ToolResult toJsonResult(Object payload) {
        try {
            return ToolResult.ok(HttpJsonSupport.mapper().writeValueAsString(payload));
        } catch (Exception ex) {
            return ToolResult.error("Serialization failure: " + ex.getMessage());
        }
    }
}
