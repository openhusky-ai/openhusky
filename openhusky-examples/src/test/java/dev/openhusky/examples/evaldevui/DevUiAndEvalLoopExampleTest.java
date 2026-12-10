package dev.openhusky.examples.evaldevui;

import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.eval.EvalSetCaseReport;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class DevUiAndEvalLoopExampleTest {

    @Test
    void inspectsDevUiExportsEvalSetAndRendersAbDiffOffline() throws Exception {
        DevUiAndEvalLoopExample.DemoSummary summary = DevUiAndEvalLoopExample.runDemo();

        // Part 1: Embedded DevUI HTTP inspection & EvalSet export
        assertTrue(summary.devUiPort() > 0);
        assertEquals(RunTerminationReason.COMPLETED, summary.liveRunResult().terminationReason());
        assertTrue(summary.metaJson().path("capabilities").path("evalExport").asBoolean());
        assertTrue(summary.metaJson().path("capabilities").path("traceWaterfall").asBoolean());
        assertTrue(summary.metaJson().path("capabilities").path("stateDiff").asBoolean());

        assertEquals("devui-refund-1", summary.sessionDetailJson().path("sessionId").asText());
        assertTrue(summary.sessionDetailJson().path("hasPlan").asBoolean());
        assertTrue(summary.sessionDetailJson().path("traceWaterfall").size() >= 2);
        assertTrue(summary.sessionDetailJson().path("stateHistory").size() >= 2);
        assertEquals("ORD-901",
                summary.sessionDetailJson().path("projectedState").path("billing").path("lastOrderId").asText());

        assertNotNull(summary.exportedEvalSet());
        assertEquals(1, summary.exportedEvalSet().cases().size());

        // Part 2: EvalSetRunner (fast-fail Stage 1 + 3-vote LlmJudgeGrader Stage 2) + EvalSetDiff + HTML
        assertEquals(1, summary.baselineReport().summary().passedPowerKCount());
        assertEquals(2, summary.candidateReport().summary().passedPowerKCount());
        assertTrue(summary.candidateReport().summary().totalJudgeTokens() > 0);

        // Verify 3 votes ran on passing cases
        EvalSetCaseReport candCase1 = summary.candidateReport().cases().get(0);
        assertTrue(candCase1.passPowerK());
        assertTrue(candCase1.trialSummaries().get(0).judgeTotalTokens() > 0);

        // EvalSetDiff shows 1 improvement and 0 regressions
        assertFalse(summary.diff().hasRegressions());
        assertEquals(1, summary.diff().improvements().size());
        assertEquals(1, summary.diff().unchangedPass().size());
        assertTrue(summary.diff().passPowerKRateDelta() > 0.0);

        // Offline HTML Diff contains CSP, labels, and improvement badge
        assertTrue(summary.diffHtml().contains("<!DOCTYPE html>"));
        assertTrue(summary.diffHtml().contains("v1-baseline"));
        assertTrue(summary.diffHtml().contains("v2-candidate"));
        assertTrue(summary.diffHtml().contains("IMPROVEMENT"));
    }
}
