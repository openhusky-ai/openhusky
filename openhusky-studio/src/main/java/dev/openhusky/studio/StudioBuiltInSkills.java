package dev.openhusky.studio;

import dev.openhusky.skills.SkillRegistry;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * Embedded built-in skills and initial workspace seeding for {@link StudioProfiles}.
 */
final class StudioBuiltInSkills {

    private static final String QUOTE_CALCULATOR_SKILL = """
            ---
            name: quote-calculator
            description: Computes tiered software/cloud licensing quotes and discounts using a bundled shell script. Use when asked to calculate a quote or pricing estimate.
            license: Apache-2.0
            metadata:
              domain: ops
              version: "1.0"
            ---

            # Quote Calculator SOP

            1. Inspect the bundled script at `.skills/quote-calculator/scripts/calc_quote.sh`.
            2. Run it with `shell_exec`: `sh .skills/quote-calculator/scripts/calc_quote.sh <seats> <months>`.
            3. Present the itemized breakdown clearly.
            """;

    private static final String QUOTE_CALCULATOR_SCRIPT = """
            #!/bin/sh
            SEATS="${1:-10}"
            MONTHS="${2:-12}"
            UNIT=25
            GROSS=$((SEATS * MONTHS * UNIT))
            if [ "$SEATS" -ge 50 ]; then
              DISCOUNT=$((GROSS * 15 / 100))
            else
              DISCOUNT=0
            fi
            NET=$((GROSS - DISCOUNT))
            echo "seats=$SEATS months=$MONTHS unit_usd=$UNIT gross_usd=$GROSS discount_usd=$DISCOUNT net_usd=$NET"
            """;

    private static final String CODE_REVIEW_SKILL = """
            ---
            name: code-review
            description: Structured code review checklist covering correctness, concurrency, security, and test coverage. Use when reviewing code changes or diffs.
            license: Apache-2.0
            metadata:
              domain: engineering
              version: "1.0"
            ---

            # Code Review Checklist

            1. **Correctness & Edge Cases**: Check nullability, boundary inputs, and error propagation.
            2. **Concurrency**: Ensure virtual-thread safety (no `synchronized` across I/O; prefer `ReentrantLock`).
            3. **Security**: Validate relative paths and avoid leaking secrets in logs or responses.
            4. **Tests**: Verify offline deterministic coverage for both happy paths and failure paths.
            """;

    private static final String RETURN_POLICY_SKILL = """
            ---
            name: return-policy
            description: Handles e-commerce return and refund eligibility rules. Use when customers ask about returns, exchanges, or refunds.
            license: Apache-2.0
            metadata:
              domain: ecommerce
              version: "1.0"
            ---

            # Return & Refund SOP

            1. Check order age and item category in `references/refund-matrix.md` using `read_skill_resource`.
            2. Look up the customer order via `lookup_order` to confirm order status and purchase amount.
            3. Obtain user confirmation (`issue_refund`) before issuing any monetary refund.
            """;

    private static final String REFUND_MATRIX_MD = """
            | Category | Window | Restocking Fee | Notes |
            | --- | --- | --- | --- |
            | Footwear | 30 days | 0% | Unworn or gently tried indoors |
            | Apparel | 30 days | 0% | Original tags attached |
            | Electronics | 14 days | 10% | Original packaging required |
            """;

    private StudioBuiltInSkills() {}

    static SkillRegistry buildCodingSkills(StudioConfig config) {
        SkillRegistry.Builder builder = SkillRegistry.builder()
                .addSkill(QUOTE_CALCULATOR_SKILL, Map.of("scripts/calc_quote.sh", QUOTE_CALCULATOR_SCRIPT))
                .addSkill(CODE_REVIEW_SKILL);
        for (Path dir : config.skillsDirs()) {
            if (Files.isDirectory(dir)) {
                builder.addDirectory(dir);
            }
        }
        return builder.build();
    }

    static SkillRegistry buildBusinessSkills() {
        return SkillRegistry.builder()
                .addSkill(RETURN_POLICY_SKILL, Map.of("references/refund-matrix.md", REFUND_MATRIX_MD))
                .build();
    }

    static void seedWorkspaceIfEmpty(Path workspaceDir) {
        try (var stream = Files.list(workspaceDir)) {
            boolean hasUserFiles = stream.anyMatch(p -> {
                String name = p.getFileName().toString();
                return !StudioConfig.DATA_DIR_NAME.equals(name) && !("." + "husky").equals(name);
            });
            if (!hasUserFiles) {
                Files.writeString(
                        workspaceDir.resolve("README.md"),
                        "# OpenHusky Studio Workspace\n\nThis sandboxed workspace is managed by OpenHusky Studio (`coding-ops`).\n",
                        StandardCharsets.UTF_8
                );
            }
        } catch (IOException ignored) {
            // Best-effort workspace seeding
        }
    }
}
