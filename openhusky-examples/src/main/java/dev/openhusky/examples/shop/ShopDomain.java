package dev.openhusky.examples.shop;

import java.time.Instant;
import java.util.List;
import java.util.Map;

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
            double originalPrice,
            double rating,
            int reviewCount,
            int stock,
            String badge,
            String brandLine,
            String description,
            String specs,
            String iconKey,
            String imageUrl,
            List<String> colors,
            List<String> sizes,
            List<String> highlights,
            Map<String, String> specTable,
            String shippingEta,
            String warranty
    ) {
        public Product withStock(int newStock) {
            return new Product(
                    sku, title, category, price, originalPrice, rating, reviewCount, newStock,
                    badge, brandLine, description, specs, iconKey, imageUrl,
                    colors, sizes, highlights, specTable, shippingEta, warranty
            );
        }
    }

    public record Review(
            String author,
            int stars,
            String title,
            String comment,
            String date
    ) {}

    public record ProductDetail(
            Product product,
            List<Review> reviews,
            List<Product> relatedProducts
    ) {}

    public record CartItem(
            String sku,
            String title,
            double price,
            int quantity,
            double subtotal,
            String imageUrl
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
