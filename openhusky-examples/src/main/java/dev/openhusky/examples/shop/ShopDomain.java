package dev.openhusky.examples.shop;

import java.time.Instant;
import java.util.List;

/**
 * Immutable domain models for the HuskyGear Shop Copilot storefront and typed structured comparisons.
 */
public final class ShopDomain {

    private ShopDomain() {}

    public record Product(
            String sku,
            String title,
            String category,
            double price,
            double rating,
            int reviewCount,
            int stock,
            String badge,
            String description,
            String specs,
            String iconKey
    ) {
        public Product withStock(int newStock) {
            return new Product(sku, title, category, price, rating, reviewCount, newStock, badge, description, specs, iconKey);
        }
    }

    public record Review(
            String author,
            int stars,
            String title,
            String comment,
            String date
    ) {}

    public record CartItem(
            String sku,
            String title,
            double price,
            int quantity,
            double subtotal
    ) {}

    public record CartState(
            List<CartItem> items,
            double total,
            int itemCount
    ) {}

    public record Order(
            String orderId,
            String status,
            List<CartItem> items,
            double total,
            String shippingAddress,
            String note,
            Instant createdAt
    ) {}

    public record ComparisonRow(
            String sku,
            String title,
            double price,
            double rating,
            String keyStrength,
            String tradeoff,
            String bestFor
    ) {}

    public record ProductComparison(
            String summary,
            List<String> comparedSkus,
            List<ComparisonRow> rows,
            String winnerSku,
            String winnerReason
    ) {}

    public record StorefrontSnapshot(
            List<Product> catalog,
            CartState cart,
            List<Order> orders,
            List<String> highlightedSkus,
            String highlightReason
    ) {}
}
