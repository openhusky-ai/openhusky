package dev.openhusky.examples.support;

import dev.openhusky.core.tool.Tool;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolParam;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.examples.common.HttpJsonSupport;
import dev.openhusky.examples.support.TenantFixture.FinancialAction;
import dev.openhusky.examples.support.TenantFixture.KbArticle;
import dev.openhusky.examples.support.TenantFixture.OrderRecord;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Tenant-scoped {@code @Tool} bean for Demo 2 (Enterprise Support Desk).
 * Enforces caller tenant boundaries on every lookup and mutation.
 */
public final class SupportTools {

    private final String tenantId;
    private final TenantFixture fixture;

    public SupportTools(String tenantId, TenantFixture fixture) {
        this.tenantId = tenantId;
        this.fixture = fixture;
    }

    @Tool(
            name = "lookup_order",
            description = "Look up an order or invoice by ID within the authenticated tenant's records.",
            mode = ToolExecutionMode.PARALLEL_SAFE,
            readOnly = true
    )
    public ToolResult lookupOrder(
            ToolContext ctx,
            @ToolParam(name = "orderOrInvoiceId", description = "Order or invoice ID, e.g. ORD-TP-7721 or INV-9042") String orderOrInvoiceId
    ) {
        requireTenant(ctx);
        ctx.emitProgress("Looking up " + orderOrInvoiceId + " for tenant " + tenantId + "...");
        Optional<OrderRecord> record = fixture.findOrder(tenantId, orderOrInvoiceId);
        if (record.isEmpty()) {
            return ToolResult.error("No order or invoice found for ID '" + orderOrInvoiceId + "' in tenant '" + tenantId + "'");
        }
        return toJson(record.get());
    }

    @Tool(
            name = "search_kb",
            description = "Search the active brand's internal knowledge base articles.",
            mode = ToolExecutionMode.PARALLEL_SAFE,
            readOnly = true
    )
    public ToolResult searchKb(
            ToolContext ctx,
            @ToolParam(name = "query", description = "Search keywords") String query
    ) {
        requireTenant(ctx);
        ctx.emitProgress("Searching " + tenantId + " knowledge base...");
        List<KbArticle> articles = fixture.searchKb(tenantId, query);
        return toJson(Map.of("tenantId", tenantId, "count", articles.size(), "articles", articles));
    }

    @Tool(
            name = "issue_refund",
            description = "Issue a monetary refund for an order (high-risk; requires supervisor HITL approval).",
            mode = ToolExecutionMode.SEQUENTIAL,
            readOnly = false
    )
    public ToolResult issueRefund(
            ToolContext ctx,
            @ToolParam(name = "orderId", description = "Order ID to refund") String orderId,
            @ToolParam(name = "amount", description = "Refund amount in USD") double amount,
            @ToolParam(name = "reason", description = "Policy-grounded refund rationale") String reason
    ) {
        requireTenant(ctx);
        Optional<OrderRecord> record = fixture.findOrder(tenantId, orderId);
        if (record.isEmpty()) {
            return ToolResult.error("Cannot refund unknown order '" + orderId + "'");
        }
        FinancialAction action = fixture.recordRefund(tenantId, orderId, amount, reason, ctx.principal().id());
        return toJson(action);
    }

    @Tool(
            name = "grant_account_credit",
            description = "Apply an SLA or goodwill credit to a B2B invoice (high-risk; requires supervisor HITL approval).",
            mode = ToolExecutionMode.SEQUENTIAL,
            readOnly = false
    )
    public ToolResult grantAccountCredit(
            ToolContext ctx,
            @ToolParam(name = "invoiceId", description = "Invoice ID to credit") String invoiceId,
            @ToolParam(name = "amount", description = "Credit amount in USD") double amount,
            @ToolParam(name = "reason", description = "SLA or policy justification") String reason
    ) {
        requireTenant(ctx);
        Optional<OrderRecord> record = fixture.findOrder(tenantId, invoiceId);
        if (record.isEmpty()) {
            return ToolResult.error("Cannot credit unknown invoice '" + invoiceId + "'");
        }
        FinancialAction action = fixture.recordCredit(tenantId, invoiceId, amount, reason, ctx.principal().id());
        return toJson(action);
    }

    @Tool(
            name = "escalate_to_human",
            description = "Escalate a high-severity or ambiguous ticket to a human specialist (requires supervisor approval).",
            mode = ToolExecutionMode.SEQUENTIAL,
            readOnly = false
    )
    public ToolResult escalateToHuman(
            ToolContext ctx,
            @ToolParam(name = "ticketSummary", description = "Concise summary for the specialist") String ticketSummary,
            @ToolParam(name = "severity", description = "Severity P1-P4") String severity
    ) {
        requireTenant(ctx);
        FinancialAction action = fixture.recordEscalation(tenantId, ticketSummary, severity, ctx.principal().id());
        return toJson(action);
    }

    private void requireTenant(ToolContext ctx) {
        if (!tenantId.equals(ctx.principal().tenantId())) {
            throw new SecurityException("Tenant mismatch: expected " + tenantId + ", got " + ctx.principal().tenantId());
        }
    }

    private static ToolResult toJson(Object payload) {
        try {
            return ToolResult.ok(HttpJsonSupport.mapper().writeValueAsString(payload));
        } catch (Exception ex) {
            return ToolResult.error("Serialization error: " + ex.getMessage());
        }
    }
}
