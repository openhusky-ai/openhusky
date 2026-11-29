package dev.openhusky.examples.support;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Multi-tenant brand fixtures and isolated transactional state for NimbusCloud B2B SaaS
 * and TrailPeak Outdoor Retail.
 */
public final class TenantFixture {

    public static final String NIMBUS_CLOUD = "nimbus-cloud";
    public static final String TRAIL_PEAK = "trail-peak";

    public record CustomerProfile(String customerId, String name, String tier, String email) {}

    public record OrderRecord(
            String id,
            String tenantId,
            String customerId,
            String item,
            double amount,
            String status,
            String date,
            String notes
    ) {}

    public record KbArticle(String id, String title, String summary, String tags) {}

    public record FinancialAction(
            String actionId,
            String tenantId,
            String type,
            String referenceId,
            double amount,
            String reason,
            String approvedBy,
            Instant createdAt
    ) {}

    public record TenantBrand(
            String tenantId,
            String displayName,
            String industry,
            String accentColor,
            List<CustomerProfile> customers,
            List<String> quickPrompts,
            List<KbArticle> kbArticles
    ) {}

    private final Map<String, TenantBrand> brands = new LinkedHashMap<>();
    private final Map<String, Map<String, OrderRecord>> ordersByTenant = new ConcurrentHashMap<>();
    private final Map<String, List<FinancialAction>> actionsByTenant = new ConcurrentHashMap<>();
    private final AtomicInteger actionSeq = new AtomicInteger(3000);

    public TenantFixture() {
        seedNimbusCloud();
        seedTrailPeak();
    }

    public boolean isKnownTenant(String tenantId) {
        return tenantId != null && brands.containsKey(tenantId);
    }

    public List<TenantBrand> listBrands() {
        return List.copyOf(brands.values());
    }

    public Optional<TenantBrand> findBrand(String tenantId) {
        return tenantId == null ? Optional.empty() : Optional.ofNullable(brands.get(tenantId));
    }

    public Optional<OrderRecord> findOrder(String tenantId, String orderOrInvoiceId) {
        if (tenantId == null || orderOrInvoiceId == null || orderOrInvoiceId.isBlank()) {
            return Optional.empty();
        }
        Map<String, OrderRecord> scoped = ordersByTenant.get(tenantId);
        if (scoped == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(scoped.get(orderOrInvoiceId.trim().toUpperCase(Locale.ROOT)));
    }

    public List<KbArticle> searchKb(String tenantId, String query) {
        TenantBrand brand = brands.get(tenantId);
        if (brand == null) {
            return List.of();
        }
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        if (q.isEmpty()) {
            return brand.kbArticles();
        }
        List<KbArticle> matches = brand.kbArticles().stream()
                .filter(a -> a.title().toLowerCase(Locale.ROOT).contains(q)
                        || a.summary().toLowerCase(Locale.ROOT).contains(q)
                        || a.tags().toLowerCase(Locale.ROOT).contains(q))
                .toList();
        return matches.isEmpty() ? brand.kbArticles() : matches;
    }

    public synchronized FinancialAction recordRefund(String tenantId, String orderId, double amount, String reason, String actor) {
        String id = "RFND-" + actionSeq.incrementAndGet();
        FinancialAction action = new FinancialAction(id, tenantId, "REFUND", orderId, amount, reason, actor, Instant.now());
        actionsByTenant.computeIfAbsent(tenantId, k -> new ArrayList<>()).add(action);
        Map<String, OrderRecord> scoped = ordersByTenant.get(tenantId);
        if (scoped != null && orderId != null) {
            OrderRecord existing = scoped.get(orderId.trim().toUpperCase(Locale.ROOT));
            if (existing != null) {
                scoped.put(existing.id(), new OrderRecord(
                        existing.id(), existing.tenantId(), existing.customerId(),
                        existing.item(), existing.amount(), "REFUNDED", existing.date(), existing.notes()));
            }
        }
        return action;
    }

    public synchronized FinancialAction recordCredit(String tenantId, String invoiceId, double amount, String reason, String actor) {
        String id = "CRED-" + actionSeq.incrementAndGet();
        FinancialAction action = new FinancialAction(id, tenantId, "SLA_CREDIT", invoiceId, amount, reason, actor, Instant.now());
        actionsByTenant.computeIfAbsent(tenantId, k -> new ArrayList<>()).add(action);
        return action;
    }

    public synchronized FinancialAction recordEscalation(String tenantId, String summary, String severity, String actor) {
        String id = "ESC-" + actionSeq.incrementAndGet();
        FinancialAction action = new FinancialAction(id, tenantId, "ESCALATION:" + severity, summary, 0.0, summary, actor, Instant.now());
        actionsByTenant.computeIfAbsent(tenantId, k -> new ArrayList<>()).add(action);
        return action;
    }

    public synchronized List<FinancialAction> actionsForTenant(String tenantId) {
        return List.copyOf(actionsByTenant.getOrDefault(tenantId, List.of()));
    }

    private void seedNimbusCloud() {
        brands.put(NIMBUS_CLOUD, new TenantBrand(
                NIMBUS_CLOUD,
                "NimbusCloud B2B SaaS",
                "Cloud Infrastructure & API Platform",
                "#2563eb",
                List.of(
                        new CustomerProfile("cust-acme-ops", "Elena Vance · Acme Fintech", "Enterprise", "elena@acmefintech.io"),
                        new CustomerProfile("cust-vanguard-ai", "Marcus Chen · Vanguard AI", "Growth", "marcus@vanguard.ai")
                ),
                List.of(
                        "We had a 3-hour outage on INV-9042 ($240) — please apply an SLA credit and note I'm on Enterprise tier",
                        "Check my account details and preferences on file",
                        "Please escalate this EU-West latency spike to engineering"
                ),
                List.of(
                        new KbArticle("KB-NC-101", "SLA Outage Credit Policy",
                                "Outages 2-4h qualify for a 25% invoice SLA credit; Enterprise accounts receive priority supervisor sign-off.",
                                "sla outage credit billing inv-9042"),
                        new KbArticle("KB-NC-102", "API Gateway Failover & Escalation",
                                "P1/P2 regional degradation tickets escalate to Platform On-Call via escalate_to_human.",
                                "escalation p1 p2 latency failover")
                )
        ));
        Map<String, OrderRecord> orders = new ConcurrentHashMap<>();
        orders.put("INV-9042", new OrderRecord("INV-9042", NIMBUS_CLOUD, "cust-acme-ops",
                "NimbusCloud API Gateway - Enterprise Monthly", 240.00, "PAID", "2026-11-18",
                "Correlated with 3-hour EU-West outage INC-441 on 2026-11-24"));
        orders.put("INV-9088", new OrderRecord("INV-9088", NIMBUS_CLOUD, "cust-vanguard-ai",
                "NimbusCloud Vector Index Add-on", 89.00, "PAID", "2026-11-22",
                "Active subscription, zero incidents"));
        ordersByTenant.put(NIMBUS_CLOUD, orders);
    }

    private void seedTrailPeak() {
        brands.put(TRAIL_PEAK, new TenantBrand(
                TRAIL_PEAK,
                "TrailPeak Outdoor Retail",
                "Technical Alpine & Trail Gear",
                "#059669",
                List.of(
                        new CustomerProfile("cust-alex-mercer", "Alex Mercer", "Summit VIP", "alex.mercer@example.com"),
                        new CustomerProfile("cust-maya-lin", "Maya Lin", "Explorer", "maya.lin@example.com")
                ),
                List.of(
                        "My $185 Alpine Jacket zipper broke — I want a refund and prefer email updates",
                        "How should you send updates for my order?",
                        "Can you check ORD-TP-7721 status?"
                ),
                List.of(
                        new KbArticle("KB-TP-201", "Defective Gear & Warranty Returns",
                                "Manufacturing defects (zippers, seams, waterproofing) within 30 days receive a 100% full refund.",
                                "refund zipper defect jacket return ord-tp-7721"),
                        new KbArticle("KB-TP-202", "Summit VIP Care Perks",
                                "Summit VIP members receive waived restocking fees and priority prepaid shipping labels.",
                                "vip exchange label perks")
                )
        ));
        Map<String, OrderRecord> orders = new ConcurrentHashMap<>();
        orders.put("ORD-TP-7721", new OrderRecord("ORD-TP-7721", TRAIL_PEAK, "cust-alex-mercer",
                "Alpine StormShell Jacket (Slate, M)", 185.00, "DELIVERED", "2026-11-12",
                "Delivered 14 days ago; eligible for 30-day defect guarantee"));
        orders.put("ORD-TP-7750", new OrderRecord("ORD-TP-7750", TRAIL_PEAK, "cust-maya-lin",
                "Glacier Merino Base Layer", 94.00, "DELIVERED", "2026-11-20",
                "Standard 30-day return window"));
        ordersByTenant.put(TRAIL_PEAK, orders);
    }
}
