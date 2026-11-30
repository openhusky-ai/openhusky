package dev.openhusky.examples.shop;

import dev.openhusky.examples.shop.ShopDomain.CartItem;
import dev.openhusky.examples.shop.ShopDomain.CartState;
import dev.openhusky.examples.shop.ShopDomain.Order;
import dev.openhusky.examples.shop.ShopDomain.Product;
import dev.openhusky.examples.shop.ShopDomain.ProductDetail;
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
                        || p.sku().toLowerCase(Locale.ROOT).contains(q)
                        || p.brandLine().toLowerCase(Locale.ROOT).contains(q))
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

    public synchronized Optional<ProductDetail> productDetail(String sku) {
        Optional<Product> found = findProduct(sku);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        Product product = found.get();
        List<Product> related = catalog.values().stream()
                .filter(p -> !p.sku().equals(product.sku()))
                .sorted(Comparator.comparing((Product p) -> !p.category().equals(product.category()))
                        .thenComparing(Comparator.comparingDouble(Product::rating).reversed()))
                .limit(3)
                .toList();
        return Optional.of(new ProductDetail(product, reviewsFor(product.sku()), related));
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

    public synchronized CartState setCartQuantity(String sku, int quantity) {
        String key = sku == null ? "" : sku.trim().toUpperCase(Locale.ROOT);
        Product product = catalog.get(key);
        if (product == null) {
            throw new IllegalArgumentException("Unknown SKU: " + sku);
        }
        if (quantity <= 0) {
            cartQuantities.remove(key);
            return getCart();
        }
        if (quantity > product.stock()) {
            throw new IllegalArgumentException("Requested quantity (" + quantity + ") exceeds stock (" + product.stock() + ") for " + key);
        }
        cartQuantities.put(key, quantity);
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
            items.add(new CartItem(
                    product.sku(),
                    product.title(),
                    product.price(),
                    entry.getValue(),
                    subtotal,
                    product.imageUrl()
            ));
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
        addProduct(new Product(
                "HG-RUN-PACE", "Strider Pace Pro", "Running", 189.00, 219.00, 4.8, 312, 14,
                "Best Value", "HuskyGear Run Lab",
                "Lightweight nitrogen-infused daily trainer built for tempo blocks, track repeats, and fast 10K racing.",
                "224g · 8mm drop · PEBAX midsole", "shoe", "/images/hg-run-pace.webp",
                List.of("Glacier / Cobalt", "Obsidian / Volt", "Chalk / Slate"),
                List.of("US 8", "US 9", "US 9.5", "US 10", "US 11", "US 12"),
                List.of(
                        "Supercritical nitrogen-infused PEBAX midsole returns 84% impact energy",
                        "Engineered monofilament mesh locks the midfoot with zero hot spots",
                        "High-abrasion carbon rubber pods rated for 450+ road miles",
                        "Snappy forefoot rocker transitions cleanly from 8:30/mi easy to 6:15/mi tempo"
                ),
                orderedMap("Weight", "224 g (US 9)", "Heel-to-Toe Drop", "8 mm (35 / 27 mm)",
                        "Midsole Foam", "Nitrogen-Infused PEBAX", "Surface", "Road / Track", "Upper", "Breathable Mono-Mesh"),
                "Free 2-Day Express · Ships Today",
                "30-Day Road Trial · 1-Year Warranty"
        ), List.of(
                new Review("Jordan K.", 5, "Best under-$200 trainer", "Snappy forefoot transition and zero heel slip on tempo runs. Already 110 miles in and outsole looks fresh.", "2026-11-10"),
                new Review("Priya S.", 5, "Ridiculous value", "Feels like a $240 carbon racer at $189 without beating up my calves on daily runs.", "2026-11-16"),
                new Review("Marcus W.", 4, "Runs true to size", "Breathability is fantastic in warm weather. Toe box has just enough room for 15K+ runs.", "2026-11-22")
        ));

        addProduct(new Product(
                "HG-RUN-CLOUD", "CloudStride Max Cushion", "Running", 229.00, 249.00, 4.9, 488, 9,
                "Top Rated", "HuskyGear Run Lab",
                "Plush dual-density marathon trainer engineered to protect legs through effortless 20-mile Sunday long runs.",
                "258g · 6mm drop · Dual-stack foam", "shoe", "/images/hg-run-cloud.webp",
                List.of("Slate / Sand", "Cloud White", "Midnight Moss"),
                List.of("US 8", "US 9", "US 10", "US 10.5", "US 11", "US 12"),
                List.of(
                        "41mm dual-density rocker stack absorbs repetitive concrete impact",
                        "Plush gusseted knit collar prevents Achilles rub on marathon builds",
                        "Wide stable landing platform supports neutral and mild-overpronation strides",
                        "APMA-aligned geometry praised by high-mileage runners recovering from knee strain"
                ),
                orderedMap("Weight", "258 g (US 9)", "Heel-to-Toe Drop", "6 mm (41 / 35 mm)",
                        "Midsole Foam", "Dual-Density AeroCloud", "Surface", "Road / Long Distance", "Upper", "Adaptive 3D Knit"),
                "Free 2-Day Express · Ships Today",
                "30-Day Road Trial · 1-Year Warranty"
        ), List.of(
                new Review("Liam R.", 5, "Zero knee fatigue", "Put 180 miles on these and the bounce feels brand new. Saved my marathon block.", "2026-11-12"),
                new Review("Nadia T.", 5, "Cloud-like recovery runs", "Worth every penny for half-marathon prep. Plush without feeling mushy.", "2026-11-19"),
                new Review("Elena G.", 5, "All-day comfort", "Even wear them on 12-hour travel days after my morning shakeout run.", "2026-11-25")
        ));

        addProduct(new Product(
                "HG-RUN-TRAIL", "TerraGrip Trail X", "Running", 165.00, 185.00, 4.6, 176, 19,
                "All-Terrain", "HuskyGear Trail Division",
                "4.5mm Vibram-style lugs and flexible forefoot rock-plate protection built for wet technical singletrack.",
                "272g · 4.5mm lugs · Ripstop upper", "shoe", "/images/hg-run-trail.webp",
                List.of("Olive Moss / Terracotta", "Basalt Charcoal", "Canyon Rust"),
                List.of("US 8", "US 9", "US 10", "US 11", "US 12"),
                List.of(
                        "4.5mm multi-directional traction lugs bite into mud, wet roots, and alpine granite",
                        "Ballistic ripstop mesh drains water rapidly and shrugs off scree abrasions",
                        "Segmented TPU rock plate shields metatarsals without sacrificing trail feel",
                        "Reinforced toe bumper + lace garage keeps debris out on technical descents"
                ),
                orderedMap("Weight", "272 g (US 9)", "Lug Depth", "4.5 mm Wet-Grip Compound",
                        "Protection", "Forefoot TPU Rock Plate", "Surface", "Technical Trail / Mud", "Upper", "DWR Ripstop Mesh"),
                "Free 2-Day Express · Ships Today",
                "30-Day Trail Trial · 1-Year Warranty"
        ), List.of(
                new Review("Devon M.", 5, "Locks onto wet granite", "Best budget trail shoe in my rotation. Confident descending slick Pacific NW roots.", "2026-11-04"),
                new Review("Sora K.", 4, "Tough upper, great drainage", "Crossed three streams on a 25K loop and they dried within twenty minutes.", "2026-11-17")
        ));

        addProduct(new Product(
                "HG-RUN-AERO", "AeroCarbon Marathon", "Running", 275.00, 295.00, 4.9, 204, 5,
                "Race Day", "HuskyGear Elite Lab",
                "Full-length sculpted carbon spoon plate paired with ultra-light supercritical race foam for marathon PRs.",
                "196g · Carbon plate · 8mm drop", "shoe", "/images/hg-run-aero.webp",
                List.of("Coral / Electric Volt", "Arctic Pearl"),
                List.of("US 8.5", "US 9", "US 9.5", "US 10", "US 11"),
                List.of(
                        "Full-length winged carbon-fiber plate maximizes propulsion at race cadence",
                        "Featherweight 196g build with translucent VaporWeave race upper",
                        "Race-legal 39.5mm heel stack with supercritical PEBA rebound foam",
                        "Notched racing laces stay securely tied through aid-station water splashes"
                ),
                orderedMap("Weight", "196 g (US 9)", "Heel-to-Toe Drop", "8 mm (39.5 / 31.5 mm)",
                        "Plate", "Full-Length Winged Carbon", "Surface", "Marathon / Half-Marathon", "Upper", "Translucent VaporWeave"),
                "Priority Express · Only 5 Left",
                "30-Day Trial · Authenticity Guaranteed"
        ), List.of(
                new Review("Hannah L.", 5, "PR'd my marathon by 6 mins", "Pure race-day propulsion from mile 18 to 26.2 when legs normally fade.", "2026-11-14"),
                new Review("Carlos V.", 5, "Ridiculously light", "Feels effortless holding sub-6:30 pace. Best super-shoe fit for normal-width feet.", "2026-11-23")
        ));

        addProduct(new Product(
                "HG-AUD-PULSE", "HuskyAudio Pulse ANC", "Audio", 199.00, 249.00, 4.8, 540, 18,
                "Editor Pick", "HuskyAudio Acoustic Lab",
                "Flagship hybrid -45dB adaptive ANC over-ear headphones with 48-hour battery and USB-C lossless DAC.",
                "48h battery · Multipoint BT 5.4 · USB-C lossless", "headphones", "/images/hg-aud-pulse.webp",
                List.of("Obsidian / Titanium", "Warm Silver", "Midnight Navy"),
                List.of("Standard Edition", "Travel Bundle (+Hard Case)"),
                List.of(
                        "8-mic hybrid adaptive ANC cancels up to -45dB of jet engine & open-office hum",
                        "48-hour battery (ANC on) + 10-minute USB-C fast charge yields 6 hours playback",
                        "Seamless Multipoint Bluetooth 5.4 + wired 24-bit/96kHz USB-C lossless mode",
                        "40mm beryllium-coated dynamic drivers wrapped in cooling memory-foam cushions"
                ),
                orderedMap("Noise Cancellation", "Hybrid Adaptive -45 dB", "Battery Life", "48h ANC On / 65h Off",
                        "Connectivity", "BT 5.4 Multipoint · USB-C DAC · 3.5mm", "Driver", "40 mm Beryllium Dynamic", "Weight", "254 g"),
                "Free 2-Day Express · Ships Today",
                "30-Day Listening Trial · 2-Year Warranty"
        ), List.of(
                new Review("Samir P.", 5, "Silences flights & open offices", "Warm balanced tuning and super plush earcups. Wore them 9 hours SFO→LHR with zero clamping pain.", "2026-11-15"),
                new Review("Chloe W.", 5, "Multipoint actually works", "Switches between MacBook Zoom calls and iPhone podcasts instantaneously.", "2026-11-21"),
                new Review("Kenji T.", 5, "USB-C lossless is a hidden gem", "Plugged straight into my laptop DAC for studio mixing and the detail is crisp.", "2026-11-26")
        ));

        addProduct(new Product(
                "HG-AUD-STUDIO", "AcousticPro Studio Buds", "Audio", 149.00, 179.00, 4.7, 289, 22,
                "Pocket ANC", "HuskyAudio Acoustic Lab",
                "IPX5 sweat-proof true wireless ANC earbuds with spatial audio, wireless Qi case, and 6-mic call clarity.",
                "32h case · IPX5 · 6-mic beamforming", "earbuds", "/images/hg-aud-studio.webp",
                List.of("Pearl Silver", "Graphite Matte"),
                List.of("Standard (4 Ear-Tip Sizes)"),
                List.of(
                        "Compact 4.9g ergonomic acoustic shell locks securely during intervals & commutes",
                        "6-mic AI wind-noise beamforming isolates voice on gusty outdoor calls",
                        "32 hours total playback with Qi wireless & USB-C fast charging pebble case",
                        "IPX5 sweat & rain resistance plus customizable 8-band EQ in companion profile"
                ),
                orderedMap("Battery Life", "8h Buds / 32h Total Case", "Water Resistance", "IPX5 Sweat & Splash",
                        "Microphones", "6-Mic AI Beamforming", "Codecs", "AAC · LDAC · LC3", "Charging", "USB-C + Qi Wireless"),
                "Free 2-Day Express · Ships Today",
                "30-Day Listening Trial · 2-Year Warranty"
        ), List.of(
                new Review("Toby G.", 5, "Stays put during intervals", "Clear call quality even in windy runs. Case disappears in a running short pocket.", "2026-11-09"),
                new Review("Mei L.", 5, "Shockingly strong ANC for buds", "Blocks subway rumble easily and transparency mode sounds completely natural.", "2026-11-20")
        ));

        addProduct(new Product(
                "HG-AUD-OPEN", "AeroBone OpenRun Sport", "Audio", 129.00, 149.00, 4.5, 163, 12,
                "Open-Ear", "HuskyAudio Sport",
                "Featherweight 26g titanium open-ear bone-conduction headset built for city road awareness and trail safety.",
                "26g · IP67 · 10h battery", "earbuds", "/images/hg-aud-open.webp",
                List.of("Graphite / Cyan", "Stealth Black"),
                List.of("Standard Fit", "Compact Fit"),
                List.of(
                        "Open-ear acoustic geometry keeps ears completely clear for cyclists & traffic",
                        "Full-wrap memory titanium frame weighs just 26g and fits cleanly under sunglasses",
                        "IP67 waterproof sealing withstands torrential downpours and post-run rinses",
                        "10-hour battery with magnetic 5-minute quick charge for a full 90-minute run"
                ),
                orderedMap("Weight", "26 g Titanium Frame", "Waterproof Rating", "IP67 Submersible",
                        "Battery Life", "10h Continuous", "Bluetooth", "BT 5.3 Multipoint", "Charge Time", "5 min = 1.5h"),
                "Free 2-Day Express · Ships Today",
                "30-Day Trial · 2-Year Sweat Warranty"
        ), List.of(
                new Review("Kira B.", 4, "Great traffic awareness", "Bass is lighter than in-ears, safety on urban bike paths is unmatched.", "2026-11-02"),
                new Review("Dan O.", 5, "Forget you're wearing them", "Zero ear-canal fatigue even on 3-hour Saturday bike rides.", "2026-11-18")
        ));

        addProduct(new Product(
                "HG-DSK-KEY80", "KeyForge 75 Mechanical", "Desk Tech", 159.00, 189.00, 4.9, 410, 11,
                "Fan Favorite", "HuskyDesk Studio",
                "Gasket-mounted 6063 CNC aluminum 75% mechanical keyboard with programmable rotary knob and hot-swap switches.",
                "QMK/VIA · Tri-mode wireless · PBT keycaps", "keyboard", "/images/hg-dsk-key80.webp",
                List.of("Space Gray / Terracotta", "Anodized Silver / Slate"),
                List.of("Tactile Husky Brown", "Linear Glacier Red", "Silent Mist"),
                List.of(
                        "Solid 1.65kg CNC-machined 6063 aluminum chassis with PORON triple-layer acoustic foam",
                        "Tri-mode connectivity: 2.4GHz 1000Hz dongle, 3-host Bluetooth 5.3, and wired USB-C",
                        "Full QMK / VIA keymap customization + knurled aluminum volume & macro encoder",
                        "Double-shot Cherry-profile PBT keycaps resist shine after years of coding"
                ),
                orderedMap("Layout", "75% (82 Keys + Rotary Knob)", "Chassis", "CNC 6063 Anodized Aluminum",
                        "Mount", "Silicone Gasket + PORON", "Firmware", "QMK / VIA Open-Source", "Battery", "4000 mAh (220h LED off)"),
                "Free 2-Day Express · Ships Today",
                "30-Day Desk Trial · 2-Year Warranty"
        ), List.of(
                new Review("Alex V.", 5, "Thocky right out of the box", "Zero spring ping, tank-like aluminum chassis. Easily rivals $300 custom boards.", "2026-11-18"),
                new Review("Yuki N.", 5, "Seamless Mac/Linux switching", "QMK layers + instant toggle between work MacBook and personal Linux box.", "2026-11-24")
        ));

        addProduct(new Product(
                "HG-DSK-DOCK", "ThunderHub 12-in-1 Dock", "Desk Tech", 219.00, 259.00, 4.7, 195, 7,
                "Pro Setup", "HuskyDesk Studio",
                "Single-cable 96W PD Thunderbolt 4 workstation dock driving dual 4K60 displays, 2.5GbE Ethernet, and SD 4.0.",
                "96W PD · Dual 4K60 · SD 4.0 · 2.5GbE", "dock", "/images/hg-dsk-dock.webp",
                List.of("Space Gray Aluminum"),
                List.of("12-Port TB4 Pro (0.8m Cable Included)"),
                List.of(
                        "Certified 40Gbps Thunderbolt 4 delivers 96W sustained host charging over one cable",
                        "Drives dual 4K@60Hz displays or a single 6K/8K Pro display with zero flicker",
                        "Front-facing UHS-II SD 4.0 slot (312 MB/s) + 20W USB-C phone fast-charge port",
                        "Finless thermal aluminum enclosure stays whisper-quiet under sustained load"
                ),
                orderedMap("Upstream", "Thunderbolt 4 (40 Gbps · 96W PD)", "Display Output", "Dual 4K60 or Single 8K30",
                        "Networking", "2.5 Gbps RJ45 Ethernet", "Card Reader", "SD 4.0 UHS-II (312 MB/s)", "Ports", "3× TB4 · 4× USB-A · Audio"),
                "Free 2-Day Express · Ships Today",
                "30-Day Desk Trial · 3-Year Pro Warranty"
        ), List.of(
                new Review("Rohan D.", 5, "One cable to rule my desk", "Runs cool even under dual 4K Studio Display load and 2.5GbE NAS transfers.", "2026-11-11"),
                new Review("Grace H.", 5, "Rock-solid wake from sleep", "Zero monitor reconnect glitches on macOS and Ubuntu. Worth every dollar.", "2026-11-21")
        ));

        addProduct(new Product(
                "HG-DSK-LAMP", "HaloBar Pro Lightbar", "Desk Tech", 89.00, 109.00, 4.8, 330, 26,
                "Glare-Free", "HuskyDesk Studio",
                "Precision asymmetric optical monitor lightbar with weighted machined-aluminum wireless rotary dimmer puck.",
                "CRI 97+ · 2700K-6500K · Zero screen glare", "lamp", "/images/hg-dsk-lamp.webp",
                List.of("Matte Black Aluminum"),
                List.of("Fits 18\"–38\" Flat & Curved Monitors"),
                List.of(
                        "Asymmetric 45° optical lens illuminates your keyboard with zero monitor reflection",
                        "Studio-grade Ra≥97 CRI full-spectrum LEDs prevent late-night eye strain",
                        "Weighted wireless CNC rotary puck adjusts brightness & 2700K–6500K warmth smoothly",
                        "Counterweighted gravity clamp fits ultra-thin and curved monitors without adhesive"
                ),
                orderedMap("Color Rendering", "Ra ≥ 97 High-CRI", "Color Temp", "2700K – 6500K Stepless",
                        "Controller", "2.4GHz Wireless CNC Rotary Puck", "Illuminance", "950 Lux Center Desk", "Power", "USB-C 5V/1.5A"),
                "Free 2-Day Express · Ships Today",
                "30-Day Trial · 2-Year Warranty"
        ), List.of(
                new Review("Emma Z.", 5, "Saved my eyes at night", "The wireless puck feels like high-end hi-fi gear. Zero glare on my glossy OLED display.", "2026-11-20"),
                new Review("Leo C.", 5, "Clamps cleanly to curved 34\"", "Took 10 seconds to mount and instantly upgraded my entire desk ambiance.", "2026-11-26")
        ));
    }

    private void addProduct(Product product, List<Review> reviews) {
        catalog.put(product.sku(), product);
        reviewsBySku.put(product.sku(), reviews);
    }

    private static Map<String, String> orderedMap(String... kv) {
        Map<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            map.put(kv[i], kv[i + 1]);
        }
        return Map.copyOf(map);
    }

    private static double round2(double value) {
        return Math.round(value * 100.0) / 100.0;
    }
}
