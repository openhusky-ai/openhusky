package dev.openhusky.examples.support;

import dev.openhusky.skills.InMemorySkillSource;
import dev.openhusky.skills.SkillDefinition;
import dev.openhusky.skills.SkillMetadata;
import dev.openhusky.skills.SkillRegistry;
import dev.openhusky.skills.SkillResource;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds isolated per-tenant {@link SkillRegistry} instances via {@link InMemorySkillSource}
 * with bundled {@code references/*.md} policy tables for progressive disclosure.
 */
public final class SupportSkillsFactory {

    public record SkillView(
            String name,
            String description,
            String body,
            Map<String, String> resources
    ) {}

    private SupportSkillsFactory() {}

    public static SkillRegistry createForTenant(String tenantId) {
        if (TenantFixture.NIMBUS_CLOUD.equals(tenantId)) {
            return SkillRegistry.builder()
                    .strict(true)
                    .addInMemory(nimbusCloudSkills())
                    .build();
        }
        if (TenantFixture.TRAIL_PEAK.equals(tenantId)) {
            return SkillRegistry.builder()
                    .strict(true)
                    .addInMemory(trailPeakSkills())
                    .build();
        }
        throw new IllegalArgumentException("Unknown tenant for skills: " + tenantId);
    }

    public static List<SkillView> exportViews(SkillRegistry registry) {
        List<SkillView> views = new ArrayList<>();
        for (SkillMetadata meta : registry.listMetadata()) {
            SkillDefinition def = registry.loadDefinition(meta.name()).orElseThrow();
            Map<String, String> resMap = new LinkedHashMap<>();
            for (SkillResource res : def.resources()) {
                resMap.put(res.relativePath(), registry.readResourceText(meta.name(), res.relativePath()));
            }
            views.add(new SkillView(meta.name(), meta.description(), def.body(), resMap));
        }
        return views;
    }

    private static InMemorySkillSource nimbusCloudSkills() {
        String billingSkill = """
                ---
                name: billing-credit-sop
                description: B2B SaaS billing dispute, SLA outage credit tiers, and invoice adjustment SOP.
                allowed-tools: lookup_order read_skill_resource remember_customer_fact grant_account_credit
                ---
                # NimbusCloud Billing & SLA Credit SOP

                1. Always verify the invoice via `lookup_order` before calculating credit.
                2. Call `read_skill_resource(skill_name="billing-credit-sop", path="references/sla-credits.md")` to check the exact outage credit tier.
                3. If the customer states their tier or communication preference, persist it via `remember_customer_fact`.
                4. Cite `[billing-credit-sop §SLA-Tier]` and `[references/sla-credits.md]` in your response.
                5. Call `grant_account_credit` for eligible SLA credits (pauses for supervisor approval).
                """;

        String slaCreditsRef = """
                # NimbusCloud SLA Credit Matrix (§SLA-Tier)

                | Outage Duration | Monthly Uptime | Credit % | Example on $240 Invoice |
                | --- | --- | --- | --- |
                | 45m – 2 hours | 99.7% – 99.9% | 10% | $24.00 |
                | 2 – 4 hours | 99.4% – 99.7% | 25% | $60.00 |
                | > 4 hours | < 99.4% | 50% | $120.00 |

                - **Enterprise Tier**: Priority supervisor review; credits apply immediately to next cycle.
                - **Growth Tier**: Standard 48-hour credit settlement.
                """;

        String escalationSkill = """
                ---
                name: escalation-triage-sop
                description: Incident severity classification and engineering/supervisor escalation workflow.
                allowed-tools: search_kb read_skill_resource escalate_to_human
                ---
                # NimbusCloud Escalation SOP

                1. Review `references/severity-matrix.md` before escalating.
                2. P1/P2 production incidents require immediate `escalate_to_human` submission.
                """;

        String severityRef = """
                # Severity Matrix
                - **P1**: Total regional outage affecting Enterprise traffic.
                - **P2**: Partial degradation or >=2h historical SLA breach requiring credit review.
                - **P3**: Single-feature bug with workaround.
                """;

        return InMemorySkillSource.builder()
                .addSkill(billingSkill, Map.of("references/sla-credits.md", slaCreditsRef))
                .addSkill(escalationSkill, Map.of("references/severity-matrix.md", severityRef))
                .build();
    }

    private static InMemorySkillSource trailPeakSkills() {
        String refundSkill = """
                ---
                name: return-refund-sop
                description: Outdoor gear warranty, defective item return tiers, and refund authorization SOP.
                allowed-tools: lookup_order read_skill_resource remember_customer_fact issue_refund
                ---
                # TrailPeak Warranty & Refund SOP

                1. Verify the order via `lookup_order` to confirm purchase amount and delivery window.
                2. Call `read_skill_resource(skill_name="return-refund-sop", path="references/return-tiers.md")` to check defect coverage.
                3. If the customer specifies update preferences (e.g. email/SMS), save via `remember_customer_fact`.
                4. Cite `[return-refund-sop §Defect-Tier]` and `[references/return-tiers.md]` in your response.
                5. Submit `issue_refund` for supervisor approval.
                """;

        String returnTiersRef = """
                # TrailPeak Return & Warranty Tiers (§Defect-Tier)

                | Reason | Window | Refund % | Return Shipping |
                | --- | --- | --- | --- |
                | Manufacturing Defect (zipper, seam, membrane) | 30 days (1-yr warranty) | 100% Full Refund | Prepaid Label ($0) |
                | Size / Fit Exchange | 30 days | 100% Store Credit or Swap | Free for Summit VIP |
                | Buyer Remorse (used) | 14 days | 85% (15% restocking) | Customer pays ($8) |
                """;

        String vipSkill = """
                ---
                name: vip-care-sop
                description: Summit VIP customer retention and expedited replacement guidelines.
                allowed-tools: search_kb read_skill_resource
                ---
                # TrailPeak Summit VIP Care SOP

                1. Waive all restocking fees for Summit VIP members.
                2. Read `references/vip-perks.md` for expedited shipping codes.
                """;

        String vipPerksRef = """
                # Summit VIP Perks
                - Priority 2-day replacement shipping at no charge.
                - Dedicated email confirmation upon supervisor refund approval.
                """;

        return InMemorySkillSource.builder()
                .addSkill(refundSkill, Map.of("references/return-tiers.md", returnTiersRef))
                .addSkill(vipSkill, Map.of("references/vip-perks.md", vipPerksRef))
                .build();
    }
}
