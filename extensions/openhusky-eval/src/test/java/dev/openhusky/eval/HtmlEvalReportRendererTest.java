package dev.openhusky.eval;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class HtmlEvalReportRendererTest {

    @Test
    void rendersOfflineSingleReportAndDiffWithStrictCspZeroCdnAndXssNeutralization(@TempDir Path tempDir) throws Exception {
        String xssPayload = "<script>alert(1)</script></script><img src=x onerror=alert(2)>";

        EvalSetReport baseline = new EvalSetReport(
                EvalSetReport.CURRENT_SCHEMA_VERSION,
                "support-eval " + xssPayload,
                "gpt-4.1",
                "gpt-4.1",
                Instant.parse("2026-12-09T12:00:00Z"),
                new EvalSetSummary(2, 1, 1, 0.5, 0.5, 0.65, 110L, 220L, 330L, 100, 80, 180, 40),
                List.of(
                        new EvalSetCaseReport(
                                "case-regress",
                                "Desc " + xssPayload,
                                List.of("p0"),
                                1, 1, true, true, 1.0, 0.95, 110L, 90, 20,
                                List.of(new EvalSetTrialSummary(
                                        1, true, 0.95, "Looks good " + xssPayload,
                                        Map.of("stages", List.of(Map.of(
                                                "index", 1,
                                                "passed", true,
                                                "score", 0.95,
                                                "reason", "Reasoning " + xssPayload,
                                                "details", Map.of("evidence", List.of("quote " + xssPayload))
                                        ))),
                                        110L, 2, 90, 20, "COMPLETED",
                                        "Assistant text " + xssPayload,
                                        List.of("lookup_order({\"id\":\"1\"})"),
                                        List.of(new RecordedToolCallSummary(
                                                "tc-1", "lookup_order", "{\"id\":\"1\"}",
                                                "Output " + xssPayload, false, 15L)),
                                        null
                                ))
                        ),
                        new EvalSetCaseReport(
                                "case-improve",
                                "Broken on baseline",
                                List.of("p1"),
                                1, 0, false, false, 0.0, 0.35, 220L, 90, 20,
                                List.of(new EvalSetTrialSummary(
                                        1, false, 0.35, "Wrong answer", Map.of(),
                                        220L, 1, 90, 20, "COMPLETED", "Wrong",
                                        List.of(), List.of(), null
                                ))
                        )
                ),
                Map.of("llmJudgeSkipped", true)
        );

        EvalSetReport candidate = new EvalSetReport(
                EvalSetReport.CURRENT_SCHEMA_VERSION,
                "support-eval " + xssPayload,
                "claude-sonnet-4",
                "claude-sonnet-4",
                Instant.parse("2026-12-09T12:05:00Z"),
                new EvalSetSummary(2, 1, 1, 0.5, 0.5, 0.65, 95L, 190L, 285L, 85, 75, 160, 40),
                List.of(
                        new EvalSetCaseReport(
                                "case-regress",
                                "Desc",
                                List.of("p0"),
                                1, 0, false, false, 0.0, 0.30, 190L, 100, 20,
                                List.of(new EvalSetTrialSummary(
                                        1, false, 0.30, "Regressed", Map.of(),
                                        190L, 2, 100, 20, "COMPLETED", "Bad reply",
                                        List.of("other_tool({})"), List.of(), null
                                ))
                        ),
                        new EvalSetCaseReport(
                                "case-improve",
                                "Fixed on candidate",
                                List.of("p1"),
                                1, 1, true, true, 1.0, 0.98, 95L, 60, 20,
                                List.of(new EvalSetTrialSummary(
                                        1, true, 0.98, "Fixed!", Map.of(),
                                        95L, 1, 60, 20, "COMPLETED", "Right answer",
                                        List.of("lookup_order({})"), List.of(), null
                                ))
                        )
                ),
                Map.of()
        );

        String singleHtml = HtmlEvalReportRenderer.render(baseline);
        assertOfflineAndXssSafe(singleHtml, xssPayload);
        assertTrue(singleHtml.contains("LLM Judge Skipped"));
        assertTrue(singleHtml.contains("case-regress"));

        String diffHtml = HtmlEvalReportRenderer.renderDiff(baseline, candidate);
        assertOfflineAndXssSafe(diffHtml, xssPayload);
        assertTrue(diffHtml.contains("REGRESSIONS DETECTED"));
        assertTrue(diffHtml.contains("Regressions (1)"));
        assertTrue(diffHtml.contains("Improvements (1)"));

        Path singleFile = tempDir.resolve("reports/single.html");
        Path diffFile = tempDir.resolve("reports/diff.html");
        HtmlEvalReportRenderer.writeReport(singleFile, baseline);
        HtmlEvalReportRenderer.writeDiff(diffFile, baseline, candidate);
        assertTrue(Files.exists(singleFile));
        assertTrue(Files.exists(diffFile));

        // JSON script escape helper check
        String escapedJson = HtmlEvalReportRenderer.escapeJsonForScript("{\"x\":\"</script><!--\u2028\"}");
        assertFalse(escapedJson.contains("</script>"));
        assertFalse(escapedJson.contains("<!--"));
    }

    private static void assertOfflineAndXssSafe(String html, String xssPayload) {
        assertTrue(html.contains("http-equiv=\"Content-Security-Policy\""));
        assertTrue(html.contains("default-src 'none'"));
        assertFalse(html.contains("http://"));
        assertFalse(html.contains("https://"));
        assertFalse(html.contains("<script src="));
        assertFalse(html.contains("<link rel=\"stylesheet\" href="));
        assertFalse(html.contains(xssPayload));
        assertFalse(html.contains("<script>alert(1)</script>"));
        assertTrue(html.contains("&lt;script&gt;alert(1)&lt;/script&gt;"));
    }
}
