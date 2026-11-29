package dev.openhusky.examples.shop;

import dev.openhusky.examples.shop.ShopDomain.CartItem;
import dev.openhusky.examples.shop.ShopDomain.CartState;
import dev.openhusky.examples.shop.ShopDomain.Order;
import dev.openhusky.examples.shop.ShopDomain.Product;
import dev.openhusky.examples.shop.ShopDomain.Review;
import dev.openhusky.examples.shop.ShopDomain.StorefrontSnapshot;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Thread-safe in-memory catalog, review, inventory, cart, and order store for HuskyGear.
 */
public final class ShopStoreService {

    private final Map<String, Product> catalog = new LinkedHashMap<>();
    private final Map<String, List<Review>> reviewsBySku = new LinkedHashMap<>();
    private final Map<String, Integer> cartQuantities = new LinkedHashMap<>();
    private final List<Order> orders = new ArrayList<>();
    private final List<String> highlightedSkus = new ArrayList<>();
    private String highlightReason = "";
    private final AtomicInteger orderSeq = new AtomicInteger(1000);

    public ShopStoreService() {
        seedCatalog();
    }

    public synchronized List<Product> search(String query, String category, Double maxPrice) {
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        String cat = category == null ? "" : category.trim().toLowerCase(Locale.ROOT);
        return catalog.values().stream()
                .filter(p -> cat.isEmpty() || p.category().toLowerCase(Locale.ROOT).equals(cat))
                .filter(p -> maxPrice == null || p.price() <= maxPrice)
                .filter(p -> q.isEmpty()
                        || p.title().toLowerCase(Locale.ROOT).contains(q)
                        || p.description().toLowerCase(Locale.ROOT).contains(q)
                        || p.specs().toLowerCase(Locale.ROOT).contains(q)
                        || p.category().toLowerCase(Locale.ROOT).contains(q)
                        || p.sku().toLowerCase(Locale.ROOT).contains(q))
                .sorted(Comparator.comparingDouble(Product::rating).reversed()
                        .thenComparingDouble(Product::price))
                .toList();
    }

    public synchronized Optional<Product> findProduct(String sku) {
        if (sku == null || sku.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(catalog.get(sku.trim().toUpperCase(Locale.ROOT)));
    }

    public synchronized List<Review> reviewsFor(String sku) {
        if (sku == null || sku.isBlank()) {
            return List.of();
        }
        return List.copyOf(reviewsBySku.getOrDefault(sku.trim().toUpperCase(Locale.ROOT), List.of()));
    }

    public synchronized CartState addToCart(String sku, int quantity) {
        String key = sku == null ? "" : sku.trim().toUpperCase(Locale.ROOT);
        Product product = catalog.get(key);
        if (product == null) {
            throw new IllegalArgumentException("Unknown SKU: " + sku);
        }
        int qty = Math.max(1, quantity);
        int nextQty = cartQuantities.getOrDefault(key, 0) + qty;
        if (nextQty > product.stock()) {
            throw new IllegalArgumentException("Requested quantity (" + nextQty + ") exceeds stock (" + product.stock() + ") for " + key);
        }
        cartQuantities.put(key, nextQty);
        return getCart();
    }

    public synchronized CartState removeFromCart(String sku) {
        if (sku != null) {
            cartQuantities.remove(sku.trim().toUpperCase(Locale.ROOT));
        }
        return getCart();
    }

    public synchronized CartState clearCart() {
        cartQuantities.clear();
        return getCart();
    }

    public synchronized CartState getCart() {
        List<CartItem> items = new ArrayList<>();
        double total = 0.0;
        int count = 0;
        for (Map.Entry<String, Integer> entry : cartQuantities.entrySet()) {
            Product product = catalog.get(entry.getKey());
            if (product == null || entry.getValue() <= 0) {
                continue;
            }
            double subtotal = round2(product.price() * entry.getValue());
            items.add(new CartItem(product.sku(), product.title(), product.price(), entry.getValue(), subtotal));
            total += subtotal;
            count += entry.getValue();
        }
        return new CartState(List.copyOf(items), round2(total), count);
    }

    public synchronized List<String> highlightSkus(List<String> skus, String reason) {
        highlightedSkus.clear();
        if (skus != null) {
            for (String raw : skus) {
                if (raw != null && !raw.isBlank()) {
                    String key = raw.trim().toUpperCase(Locale.ROOT);
                    if (catalog.containsKey(key) && !highlightedSkus.contains(key)) {
                        highlightedSkus.add(key);
                    }
                }
            }
        }
        this.highlightReason = reason == null ? "" : reason.trim();
        return List.copyOf(highlightedSkus);
    }

    public synchronized Order placeOrder(String shippingAddress, String note) {
        CartState current = getCart();
        if (current.items().isEmpty()) {
            throw new IllegalStateException("Cannot place order with an empty cart");
        }
        for (CartItem item : current.items()) {
            Product p = catalog.get(item.sku());
            if (p == null || p.stock() < item.quantity()) {
                throw new IllegalStateException("Insufficient stock for " + item.sku());
            }
        }
        for (CartItem item : current.items()) {
            Product p = catalog.get(item.sku());
            catalog.put(item.sku(), p.withStock(p.stock() - item.quantity()));
        }
        String orderId = "ORD-HG-" + orderSeq.incrementAndGet();
        String address = (shippingAddress == null || shippingAddress.isBlank())
                ? "742 Evergreen Way, Seattle, WA 98101"
                : shippingAddress.trim();
        Order order = new Order(
                orderId,
                "CONFIRMED",
                current.items(),
                current.total(),
                address,
                note == null ? "" : note.trim(),
                Instant.now()
        );
        orders.add(0, order);
        cartQuantities.clear();
        return order;
    }

    public synchronized List<Order> getOrders() {
        return List.copyOf(orders);
    }

    public synchronized StorefrontSnapshot snapshot() {
        return new StorefrontSnapshot(
                List.copyOf(catalog.values()),
                getCart(),
                getOrders(),
                List.copyOf(highlightedSkus),
                highlightReason
        );
    }

    private void seedCatalog() {
        addProduct(new Product("HG-RUN-PACE", "Strider Pace Pro", "Running", 189.00, 4.8, 312, 14,
                "Best Value", "Lightweight nitrogen-infused daily trainer built for tempo & 10K blocks.",
                "224g · 8mm drop · PEBAX midsole", "shoe"),
                List.of(
                        new Review("Jordan K.", 5, "Best under-$200 trainer", "Snappy forefoot transition and zero heel slip on tempo runs.", "2026-11-10"),
                        new Review("Priya S.", 5, "Ridiculous value", "Feels like a $240 racer at $189.", "2026-11-16")
                ));
        addProduct(new Product("HG-RUN-CLOUD", "CloudStride Max Cushion", "Running", 229.00, 4.9, 488, 9,
                "Top Rated", "Plush dual-density marathon trainer engineered for effortless long miles.",
                "258g · 6mm drop · Dual-stack foam", "shoe"),
                List.of(
                        new Review("Liam R.", 5, "Zero knee fatigue", "Put 180 miles on these and the bounce feels brand new.", "2026-11-12"),
                        new Review("Nadia T.", 5, "Cloud-like recovery runs", "Worth every penny for half-marathon prep.", "2026-11-19")
                ));
        addProduct(new Product("HG-RUN-TRAIL", "TerraGrip Trail X", "Running", 165.00, 4.6, 176, 19,
                "All-Terrain", "4.5mm Vibram lugs and rock-plate protection for wet technical singletrack.",
                "272g · 4.5mm lugs · Ripstop upper", "shoe"),
                List.of(
                        new Review("Devon M.", 5, "Locks onto wet granite", "Best budget trail shoe in my rotation.", "2026-11-04")
                ));
        addProduct(new Product("HG-RUN-AERO", "AeroCarbon Marathon", "Running", 275.00, 4.9, 204, 5,
                "Race Day", "Full-length carbon spoon plate with supercritical race foam.",
                "196g · Carbon plate · 8mm drop", "shoe"),
                List.of(
                        new Review("Hannah L.", 5, "PR'd my marathon by 6 mins", "Pure race-day propulsion.", "2026-11-14")
                ));
        addProduct(new Product("HG-AUD-PULSE", "HuskyAudio Pulse ANC", "Audio", 199.00, 4.8, 540, 18,
                "Editor Pick", "Hybrid -45dB adaptive ANC over-ear headphones with 48-hour battery.",
                "48h battery · Multipoint BT 5.4 · USB-C lossless", "headphones"),
                List.of(
                        new Review("Samir P.", 5, "Silences flights & open offices", "Warm balanced tuning and super plush earcups.", "2026-11-15"),
                        new Review("Chloe W.", 5, "Multipoint actually works", "Switches between MacBook and phone seamlessly.", "2026-11-21")
                ));
        addProduct(new Product("HG-AUD-STUDIO", "AcousticPro Studio Buds", "Audio", 149.00, 4.7, 289, 22,
                "Pocket ANC", "IPX5 sweat-proof true wireless buds with spatial audio & crisp call mics.",
                "32h case · IPX5 · 6-mic beamforming", "earbuds"),
                List.of(
                        new Review("Toby G.", 5, "Stays put during intervals", "Clear call quality even in windy runs.", "2026-11-09")
                ));
        addProduct(new Product("HG-AUD-OPEN", "AeroBone OpenRun Sport", "Audio", 129.00, 4.5, 163, 12,
                "Open-Ear", "Featherweight titanium open-ear conduction headset for road safety.",
                "26g · IP67 · 10h battery", "earbuds"),
                List.of(
                        new Review("Kira B.", 4, "Great traffic awareness", "Bass is lighter than in-ears, safety is unmatched.", "2026-11-02")
                ));
        addProduct(new Product("HG-DSK-KEY80", "KeyForge 75 Mechanical", "Desk Tech", 159.00, 4.9, 410, 11,
                "Fan Favorite", "Gasket-mounted CNC aluminum 75% keyboard with hot-swap tactile switches.",
                "QMK/VIA · Tri-mode wireless · PBT keycaps", "keyboard"),
                List.of(
                        new Review("Alex V.", 5, "Thocky right out of the box", "Zero ping, tank-like aluminum chassis.", "2026-11-18")
                ));
        addProduct(new Product("HG-DSK-DOCK", "ThunderHub 12-in-1 Dock", "Desk Tech", 219.00, 4.7, 195, 7,
                "Pro Setup", "Single-cable 96W PD Thunderbolt 4 hub driving dual 4K60 displays & 2.5GbE.",
                "96W PD · Dual 4K60 · SD 4.0 · 2.5GbE", "dock"),
                List.of(
                        new Review("Rohan D.", 5, "One cable to rule my desk", "Runs cool even under dual monitor load.", "2026-11-11")
                ));
        addProduct(new Product("HG-DSK-LAMP", "HaloBar Pro Lightbar", "Desk Tech", 89.00, 4.8, 330, 26,
                "Glare-Free", "Asymmetric optical monitor lightbar with wireless rotary dimmer puck.",
                "CRI 97+ · 2700K-6500K · Zero screen glare", "lamp"),
                List.of(
                        new Review("Emma Z.", 5, "Saved my eyes at night", "The wireless puck feels like high-end hi-fi gear.", "2026-11-20")
                ));
    }

    private void addProduct(Product product, List<Review> reviews) {
        catalog.put(product.sku(), product);
        reviewsBySku.put(product.sku(), reviews);
    }

    private static double round2(double value) {
        return Math.round(value * 100.0) / 100.0;
    }
}
