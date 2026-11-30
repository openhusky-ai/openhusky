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

    public record CustomerProfile(
            String customerId,
            String name,
            String tier,
            String email,
            String company,
            String role,
            String location,
            String avatarColor,
            String ltv,
            String slaTarget,
            String memberSince
    ) {}

    public record OrderRecord(
            String id,
            String tenantId,
            String customerId,
            String item,
            double amount,
            String status,
            String date,
            String notes,
            String imageUrl,
            String referenceCode
    ) {}

    public record TicketPreview(
            String ticketId,
            String customerId,
            String subject,
            String subjectZh,
            String channel,
            String priority,
            String status,
            String elapsed,
            String orderOrInvoiceId,
            String prompt,
            String promptZh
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
            String domain,
            String supportEmail,
            List<CustomerProfile> customers,
            List<String> quickPrompts,
            List<KbArticle> kbArticles,
            List<TicketPreview> tickets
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

    public List<OrderRecord> ordersForTenant(String tenantId) {
        Map<String, OrderRecord> scoped = ordersByTenant.get(tenantId);
        if (scoped == null) {
            return List.of();
        }
        return List.copyOf(scoped.values());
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
                        existing.item(), existing.amount(), "REFUNDED", existing.date(), existing.notes(),
                        existing.imageUrl(), existing.referenceCode()));
            }
        }
        return action;
    }

    public synchronized FinancialAction recordCredit(String tenantId, String invoiceId, double amount, String reason, String actor) {
        String id = "CRED-" + actionSeq.incrementAndGet();
        FinancialAction action = new FinancialAction(id, tenantId, "SLA_CREDIT", invoiceId, amount, reason, actor, Instant.now());
        actionsByTenant.computeIfAbsent(tenantId, k -> new ArrayList<>()).add(action);
        Map<String, OrderRecord> scoped = ordersByTenant.get(tenantId);
        if (scoped != null && invoiceId != null) {
            OrderRecord existing = scoped.get(invoiceId.trim().toUpperCase(Locale.ROOT));
            if (existing != null) {
                scoped.put(existing.id(), new OrderRecord(
                        existing.id(), existing.tenantId(), existing.customerId(),
                        existing.item(), existing.amount(), "CREDITED", existing.date(), existing.notes(),
                        existing.imageUrl(), existing.referenceCode()));
            }
        }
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
                "status.nimbuscloud.io",
                "enterprise-care@nimbuscloud.io",
                List.of(
                        new CustomerProfile(
                                "cust-acme-ops", "Elena Vance · Acme Fintech", "Enterprise", "elena@acmefintech.io",
                                "Acme Fintech Inc.", "VP of Platform Engineering", "San Francisco, CA",
                                "#2563eb", "$48,600 ARR", "15m P1 · 99.95% SLA", "2023-04"
                        ),
                        new CustomerProfile(
                                "cust-vanguard-ai", "Marcus Chen · Vanguard AI", "Growth", "marcus@vanguard.ai",
                                "Vanguard AI Labs", "Head of Infrastructure", "New York, NY",
                                "#7c3aed", "$14,200 ARR", "1h Priority · 99.9% SLA", "2025-01"
                        )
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
                ),
                List.of(
                        new TicketPreview(
                                "TCK-4821", "cust-acme-ops",
                                "EU-West 3h outage SLA credit on INV-9042",
                                "账单 INV-9042 的 EU-West 3 小时故障 SLA 抵扣申请",
                                "Slack Connect", "P2", "OPEN", "4m ago", "INV-9042",
                                "We had a 3-hour outage on INV-9042 ($240) — please apply an SLA credit and note I'm on Enterprise tier",
                                "账单 INV-9042（$240）期间发生了 3 小时故障，请帮我申请 SLA 抵扣，并备注我是企业级（Enterprise）客户"
                        ),
                        new TicketPreview(
                                "TCK-4819", "cust-acme-ops",
                                "EU-West gateway p99 latency spike > 1.8s",
                                "EU-West 网关 p99 延迟飙升超 1.8 秒需工程升级",
                                "PagerDuty Bridge", "P1", "OPEN", "11m ago", "INV-9042",
                                "Please escalate this EU-West latency spike to engineering",
                                "请将这次 EU-West 延迟飙升升级给平台工程团队处理"
                        ),
                        new TicketPreview(
                                "TCK-4795", "cust-vanguard-ai",
                                "Verify Enterprise preferences & billing profile",
                                "核对账户档案等级与偏好设置",
                                "Web Portal", "P3", "WAITING", "28m ago", "INV-9088",
                                "Check my account details and preferences on file",
                                "帮我查一下账户档案里记录的等级和偏好信息"
                        )
                )
        ));
        Map<String, OrderRecord> orders = new LinkedHashMap<>();
        orders.put("INV-9042", new OrderRecord("INV-9042", NIMBUS_CLOUD, "cust-acme-ops",
                "NimbusCloud API Gateway — Enterprise Monthly", 240.00, "PAID", "2026-11-18",
                "Correlated with 3-hour EU-West outage INC-441 on 2026-11-24",
                null, "INC-441 · EU-West Gateway"));
        orders.put("INV-9088", new OrderRecord("INV-9088", NIMBUS_CLOUD, "cust-vanguard-ai",
                "NimbusCloud Vector Index Add-on (50M dims)", 89.00, "PAID", "2026-11-22",
                "Active subscription, 99.99% uptime, zero incidents",
                null, "SUB-8812 · US-East"));
        ordersByTenant.put(NIMBUS_CLOUD, new ConcurrentHashMap<>(orders));
    }

    private void seedTrailPeak() {
        brands.put(TRAIL_PEAK, new TenantBrand(
                TRAIL_PEAK,
                "TrailPeak Outdoor Retail",
                "Technical Alpine & Trail Gear",
                "#059669",
                "help.trailpeak.shop",
                "care@trailpeak.shop",
                List.of(
                        new CustomerProfile(
                                "cust-alex-mercer", "Alex Mercer", "Summit VIP", "alex.mercer@example.com",
                                "Summit VIP Member", "Alpine Trail Runner", "Boulder, CO",
                                "#059669", "$2,840 LTV (14 orders)", "30m VIP · Free Labels", "2022-09"
                        ),
                        new CustomerProfile(
                                "cust-maya-lin", "Maya Lin", "Explorer", "maya.lin@example.com",
                                "Explorer Rewards", "Backcountry Hiker", "Seattle, WA",
                                "#d97706", "$420 LTV (3 orders)", "4h Standard Care", "2025-08"
                        )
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
                ),
                List.of(
                        new TicketPreview(
                                "TCK-9104", "cust-alex-mercer",
                                "Broken main zipper on Alpine StormShell Jacket",
                                "Alpine StormShell 冲锋衣主拉链损坏申请全额退款",
                                "Live Chat", "P2", "OPEN", "2m ago", "ORD-TP-7721",
                                "My $185 Alpine Jacket zipper broke — I want a refund and prefer email updates",
                                "我买的 $185 Alpine 冲锋衣拉链坏了，我要退款，而且偏好通过邮件接收后续通知"
                        ),
                        new TicketPreview(
                                "TCK-9098", "cust-alex-mercer",
                                "Confirm notification preference for follow-up",
                                "确认我的订单进度通知偏好",
                                "Email", "P3", "OPEN", "18m ago", "ORD-TP-7721",
                                "How should you send updates for my order?",
                                "你应该通过什么方式给我发送订单和退款进度通知？"
                        ),
                        new TicketPreview(
                                "TCK-9072", "cust-maya-lin",
                                "Order warranty window check for ORD-TP-7721",
                                "查询订单 ORD-TP-7721 状态与质保期",
                                "Web Chat", "P3", "WAITING", "42m ago", "ORD-TP-7750",
                                "Can you check ORD-TP-7721 status?",
                                "帮我查一下订单 ORD-TP-7721 的状态"
                        )
                )
        ));
        Map<String, OrderRecord> orders = new LinkedHashMap<>();
        orders.put("ORD-TP-7721", new OrderRecord("ORD-TP-7721", TRAIL_PEAK, "cust-alex-mercer",
                "Alpine StormShell Jacket (Emerald Pine, M)", 185.00, "DELIVERED", "2026-11-12",
                "Delivered 14 days ago; eligible for 30-day defect guarantee",
                "/images/tp-stormshell.webp", "UPS 1Z999AA10123456784"));
        orders.put("ORD-TP-7750", new OrderRecord("ORD-TP-7750", TRAIL_PEAK, "cust-maya-lin",
                "Glacier Merino 250 Base Layer (Charcoal, S)", 94.00, "DELIVERED", "2026-11-20",
                "Standard 30-day return window · Unopened",
                null, "USPS 940011189922334455"));
        ordersByTenant.put(TRAIL_PEAK, new ConcurrentHashMap<>(orders));
    }
}
