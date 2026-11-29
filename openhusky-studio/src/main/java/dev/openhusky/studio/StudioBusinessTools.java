package dev.openhusky.studio;

import dev.openhusky.core.tool.Tool;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolParam;
import dev.openhusky.core.tool.ToolResult;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Pure Java {@code @Tool} business service for the {@code business-support} profile.
 * Zero shell or filesystem access.
 */
final class StudioBusinessTools {

    private record Product(String sku, String title, String category, double price, double rating, int stock) {}

    private static final List<Product> CATALOG = List.of(
            new Product("OPENHUSKY-RUN-01", "AeroStride Pro Running Shoes", "Footwear", 129.00, 4.9, 24),
            new Product("OPENHUSKY-RUN-02", "TrailGrip X Carbon Runners", "Footwear", 169.00, 4.8, 12),
            new Product("OPENHUSKY-AUDIO-01", "QuietWave ANC Headphones", "Electronics", 249.00, 4.7, 15),
            new Product("OPENHUSKY-JACKET-01", "AlpineShell Windbreaker", "Apparel", 145.00, 4.8, 30)
    );

    @Tool(
            name = "lookup_product",
            description = "Searches the e-commerce product catalog by keyword or SKU.",
            mode = ToolExecutionMode.PARALLEL_SAFE,
            readOnly = true
    )
    public ToolResult lookupProduct(
            @ToolParam(name = "query", description = "Search keyword or SKU") String query
    ) {
        String q = query == null ? "" : query.trim().toLowerCase();
        List<Map<String, Object>> matches = new ArrayList<>();
        for (Product p : CATALOG) {
            if (q.isEmpty()
                    || p.title().toLowerCase().contains(q)
                    || p.category().toLowerCase().contains(q)
                    || p.sku().toLowerCase().contains(q)
                    || (q.contains("shoe") && p.category().equalsIgnoreCase("Footwear"))) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("sku", p.sku());
                row.put("title", p.title());
                row.put("category", p.category());
                row.put("price", p.price());
                row.put("rating", p.rating());
                row.put("stock", p.stock());
                matches.add(row);
            }
        }
        if (matches.isEmpty()) {
            for (Product p : CATALOG) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("sku", p.sku());
                row.put("title", p.title());
                row.put("category", p.category());
                row.put("price", p.price());
                matches.add(row);
            }
        }
        return ToolResult.ok("Found " + matches.size() + " matching product(s): " + matches);
    }

    @Tool(
            name = "lookup_order",
            description = "Looks up customer order details, category, age in days, and total paid.",
            mode = ToolExecutionMode.PARALLEL_SAFE,
            readOnly = true
    )
    public ToolResult lookupOrder(
            @ToolParam(name = "orderId", description = "Order identifier such as ORD-1001") String orderId
    ) {
        String id = (orderId == null || orderId.isBlank()) ? "ORD-1001" : orderId.trim();
        if ("ORD-1002".equalsIgnoreCase(id)) {
            return ToolResult.ok("{\"orderId\":\"ORD-1002\",\"sku\":\"OPENHUSKY-AUDIO-01\",\"category\":\"Electronics\",\"amount\":249.00,\"ageDays\":22,\"status\":\"DELIVERED\"}");
        }
        return ToolResult.ok("{\"orderId\":\"" + id + "\",\"sku\":\"OPENHUSKY-RUN-01\",\"category\":\"Footwear\",\"amount\":469.00,\"ageDays\":12,\"tagsIntact\":true,\"status\":\"DELIVERED\"}");
    }

    @Tool(
            name = "add_to_cart",
            description = "Adds a product SKU to the customer's live shopping cart and emits a STATE_DELTA update.",
            mode = ToolExecutionMode.SEQUENTIAL,
            readOnly = false
    )
    public ToolResult addToCart(
            ToolContext context,
            @ToolParam(name = "sku", description = "Product SKU") String sku,
            @ToolParam(name = "quantity", description = "Quantity to add", required = false) Integer quantity
    ) {
        String effectiveSku = (sku == null || sku.isBlank()) ? "OPENHUSKY-RUN-01" : sku.trim();
        int qty = (quantity != null && quantity > 0) ? quantity : 1;
        Product product = CATALOG.stream()
                .filter(p -> p.sku().equalsIgnoreCase(effectiveSku))
                .findFirst()
                .orElse(CATALOG.getFirst());

        Map<String, Object> existingCart = readNamespaceState(context, "cart");
        int prevCount = existingCart.get("itemCount") instanceof Number n ? n.intValue() : 0;
        double prevTotal = existingCart.get("subtotal") instanceof Number n ? n.doubleValue() : 0.0;

        List<Map<String, Object>> items = copyMapList(existingCart.get("items"));
        Map<String, Object> newItem = new LinkedHashMap<>();
        newItem.put("sku", product.sku());
        newItem.put("title", product.title());
        newItem.put("quantity", qty);
        newItem.put("unitPrice", product.price());
        items.add(newItem);

        Map<String, Object> patch = new LinkedHashMap<>();
        patch.put("items", items);
        patch.put("lastAddedSku", product.sku());
        patch.put("itemCount", prevCount + qty);
        patch.put("subtotal", Math.round((prevTotal + product.price() * qty) * 100.0) / 100.0);
        patch.put("currency", "USD");

        return ToolResult.okWithState(
                "Added " + qty + "x " + product.title() + " (" + product.sku() + ") to cart.",
                "cart",
                patch
        );
    }

    @Tool(
            name = "issue_refund",
            description = "Issues a monetary refund for an eligible order and records it in the refunds state namespace.",
            mode = ToolExecutionMode.SEQUENTIAL,
            readOnly = false
    )
    public ToolResult issueRefund(
            ToolContext context,
            @ToolParam(name = "orderId", description = "Order identifier") String orderId,
            @ToolParam(name = "amount", description = "Refund amount in USD") Double amount,
            @ToolParam(name = "reason", description = "Refund justification") String reason
    ) {
        String effectiveOrderId = (orderId == null || orderId.isBlank()) ? "ORD-1001" : orderId.trim();
        double effectiveAmount = (amount != null && amount > 0) ? amount : 129.00;
        String effectiveReason = (reason == null || reason.isBlank()) ? "Customer return" : reason.trim();
        String refundId = "REF-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();

        Map<String, Object> existing = readNamespaceState(context, "refunds");
        List<Map<String, Object>> records = copyMapList(existing.get("records"));
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("refundId", refundId);
        entry.put("orderId", effectiveOrderId);
        entry.put("amount", effectiveAmount);
        entry.put("reason", effectiveReason);
        entry.put("status", "ISSUED");
        records.add(entry);

        Map<String, Object> patch = new LinkedHashMap<>();
        patch.put("lastRefundId", refundId);
        patch.put("lastOrderId", effectiveOrderId);
        patch.put("lastAmount", effectiveAmount);
        patch.put("records", records);

        return ToolResult.okWithState(
                "Issued refund " + refundId + " for order " + effectiveOrderId + " ($" + effectiveAmount + ").",
                "refunds",
                patch
        );
    }

    private static List<Map<String, Object>> copyMapList(Object rawList) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (rawList instanceof List<?> prev) {
            for (Object obj : prev) {
                if (obj instanceof Map<?, ?> m) {
                    Map<String, Object> copy = new LinkedHashMap<>();
                    m.forEach((k, v) -> copy.put(String.valueOf(k), v));
                    out.add(copy);
                }
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> readNamespaceState(ToolContext context, String namespace) {
        if (context == null || context.attributes() == null) {
            return Map.of();
        }
        Object projectedObj = context.attributes().get("projectedState");
        if (projectedObj instanceof Map<?, ?> projected) {
            Object nsObj = projected.get(namespace);
            if (nsObj instanceof Map<?, ?> nsMap) {
                return (Map<String, Object>) nsMap;
            }
        }
        return Map.of();
    }
}
