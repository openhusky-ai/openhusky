package dev.openhusky.eval;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Renders 100% offline, zero-CDN, XSS-safe single-file HTML evaluation dashboards
 * and Baseline vs Candidate A/B Diff reports.
 */
public final class HtmlEvalReportRenderer {

    private static final String CSP_META =
            "<meta http-equiv=\"Content-Security-Policy\" "
                    + "content=\"default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline';\">";

    private HtmlEvalReportRenderer() {}

    /** Renders a self-contained single-file offline HTML dashboard for one {@link EvalSetReport}. */
    public static String render(EvalSetReport report) {
        Objects.requireNonNull(report, "report");
        StringBuilder html = new StringBuilder(16_384);
        String title = report.evalSetName();
        EvalSetSummary s = report.summary();

        appendDocumentHead(html, title + " — OpenHusky Eval Report");
        html.append("<body>\n<div class=\"container\">\n");

        html.append("<header class=\"header\">\n<div>\n")
            .append("<h1>").append(escapeHtml(title)).append("</h1>\n")
            .append("<div class=\"meta-row\">");
        if (!report.candidateLabel().isBlank()) {
            html.append("<span class=\"chip\">Candidate: ").append(escapeHtml(report.candidateLabel())).append("</span>");
        }
        if (!report.modelId().isBlank()) {
            html.append("<span class=\"chip\">Model: ").append(escapeHtml(report.modelId())).append("</span>");
        }
        html.append("<span class=\"chip\">Generated: ").append(escapeHtml(String.valueOf(report.generatedAt()))).append("</span>")
            .append("<span class=\"chip\">Schema: ").append(escapeHtml(report.schemaVersion())).append("</span>")
            .append("</div>\n</div>\n</header>\n");

        if (Boolean.TRUE.equals(report.metadata().get("llmJudgeSkipped"))) {
            html.append("<div class=\"banner warn\">")
                .append("<strong>LLM Judge Skipped:</strong> Some cases declare semantic judge expectations, ")
                .append("but <code>skipLlmJudge(true)</code> was enabled. Only deterministic checks ran.")
                .append("</div>\n");
        }

        html.append("<section class=\"kpi-grid\">\n");
        appendKpiCard(html, "Pass@k", formatPercent(s.overallPassAtKRate()),
                s.passedAtKCount() + " / " + s.totalCases() + " cases",
                s.overallPassAtKRate() >= 1.0 ? "good" : "neutral");
        appendKpiCard(html, "Pass^k", formatPercent(s.overallPassPowerKRate()),
                s.passedPowerKCount() + " / " + s.totalCases() + " reliable",
                s.overallPassPowerKRate() >= 1.0 ? "good" : (s.overallPassPowerKRate() == 0.0 ? "bad" : "warn"));
        appendKpiCard(html, "Avg Score", String.format(Locale.ROOT, "%.3f", s.averageScore()),
                "Across " + s.totalCases() + " cases", "neutral");
        appendKpiCard(html, "Latency p50 / p95", s.latencyP50Ms() + " ms / " + s.latencyP95Ms() + " ms",
                "Total: " + s.totalDurationMs() + " ms", "neutral");
        appendKpiCard(html, "Agent Tokens", formatInt(s.totalAgentTokens()),
                "In " + formatInt(s.totalAgentInputTokens()) + " / Out " + formatInt(s.totalAgentOutputTokens()), "neutral");
        appendKpiCard(html, "Judge Tokens", formatInt(s.totalJudgeTokens()),
                "LLM-as-a-Judge spend", "neutral");
        html.append("</section>\n");

        html.append("<div class=\"toolbar\">\n")
            .append("<div class=\"filter-pills\" role=\"group\" aria-label=\"Status filter\">\n")
            .append("<button type=\"button\" class=\"pill active\" data-filter=\"all\">All (").append(s.totalCases()).append(")</button>\n")
            .append("<button type=\"button\" class=\"pill\" data-filter=\"failed\">Failed (").append(s.totalCases() - s.passedPowerKCount()).append(")</button>\n")
            .append("<button type=\"button\" class=\"pill\" data-filter=\"passed\">Passed (").append(s.passedPowerKCount()).append(")</button>\n")
            .append("</div>\n")
            .append("<input id=\"caseSearch\" class=\"search-input\" type=\"search\" placeholder=\"Search case ID or tag...\" aria-label=\"Search cases\">\n")
            .append("</div>\n");

        html.append("<section id=\"casesList\" class=\"cases-list\">\n");
        for (EvalSetCaseReport c : report.cases()) {
            renderSingleCase(html, c);
        }
        html.append("</section>\n");

        appendFilterScript(html);
        html.append("</div>\n</body>\n</html>\n");
        return html.toString();
    }

    /** Convenience overload rendering an existing RFC-017 {@link EvalSuiteReport} directly. */
    public static String render(String title, EvalSuiteReport report) {
        Objects.requireNonNull(report, "report");
        String effectiveTitle = (title == null || title.isBlank()) ? "OpenHusky Eval Suite" : title;
        return render(EvalSetReport.fromSuiteReport(effectiveTitle, "", report));
    }

    /** Renders a Baseline vs Candidate A/B Diff single-file offline HTML report. */
    public static String renderDiff(EvalSetReport baseline, EvalSetReport candidate) {
        Objects.requireNonNull(baseline, "baseline");
        Objects.requireNonNull(candidate, "candidate");
        EvalSetDiff diff = EvalSetDiff.compute(baseline, candidate);

        StringBuilder html = new StringBuilder(24_576);
        String title = baseline.evalSetName() + " — A/B Diff (" + diff.baselineLabel() + " vs " + diff.candidateLabel() + ")";
        appendDocumentHead(html, title);
        html.append("<body>\n<div class=\"container\">\n");

        html.append("<header class=\"header\">\n<div>\n")
            .append("<h1>").append(escapeHtml(baseline.evalSetName())).append(" — A/B Diff</h1>\n")
            .append("<div class=\"meta-row\">")
            .append("<span class=\"chip\">Baseline: ").append(escapeHtml(diff.baselineLabel())).append("</span>")
            .append("<span class=\"chip\">Candidate: ").append(escapeHtml(diff.candidateLabel())).append("</span>");
        if (!baseline.modelId().isBlank() || !candidate.modelId().isBlank()) {
            html.append("<span class=\"chip\">Models: ")
                .append(escapeHtml(baseline.modelId().isBlank() ? "?" : baseline.modelId()))
                .append(" &rarr; ")
                .append(escapeHtml(candidate.modelId().isBlank() ? "?" : candidate.modelId()))
                .append("</span>");
        }
        html.append("</div>\n</div>\n</header>\n");

        if (diff.hasRegressions()) {
            html.append("<div class=\"banner bad\">")
                .append("<strong>REGRESSIONS DETECTED:</strong> ")
                .append(diff.regressions().size())
                .append(" case(s) regressed from PASS to FAIL.")
                .append("</div>\n");
        } else {
            html.append("<div class=\"banner good\">")
                .append("<strong>NO REGRESSIONS:</strong> 0 cases regressed; ")
                .append(diff.improvements().size()).append(" improvement(s).")
                .append("</div>\n");
        }

        html.append("<section class=\"kpi-grid\">\n");
        appendKpiCard(html, "Pass@k Delta", formatDeltaPercent(diff.passAtKRateDelta()),
                formatPercent(baseline.summary().overallPassAtKRate()) + " &rarr; " + formatPercent(candidate.summary().overallPassAtKRate()),
                deltaTone(diff.passAtKRateDelta(), true));
        appendKpiCard(html, "Pass^k Delta", formatDeltaPercent(diff.passPowerKRateDelta()),
                formatPercent(baseline.summary().overallPassPowerKRate()) + " &rarr; " + formatPercent(candidate.summary().overallPassPowerKRate()),
                deltaTone(diff.passPowerKRateDelta(), true));
        appendKpiCard(html, "Avg Score Delta", formatSignedDouble(diff.averageScoreDelta()),
                String.format(Locale.ROOT, "%.3f &rarr; %.3f", baseline.summary().averageScore(), candidate.summary().averageScore()),
                deltaTone(diff.averageScoreDelta(), true));
        appendKpiCard(html, "Latency p50 Delta", formatSignedLong(diff.latencyP50DeltaMs(), " ms"),
                baseline.summary().latencyP50Ms() + " &rarr; " + candidate.summary().latencyP50Ms() + " ms",
                deltaTone(-diff.latencyP50DeltaMs(), true));
        appendKpiCard(html, "Latency p95 Delta", formatSignedLong(diff.latencyP95DeltaMs(), " ms"),
                baseline.summary().latencyP95Ms() + " &rarr; " + candidate.summary().latencyP95Ms() + " ms",
                deltaTone(-diff.latencyP95DeltaMs(), true));
        appendKpiCard(html, "Tokens Delta", formatSignedLong(diff.totalAgentTokensDelta(), ""),
                "Agent " + formatInt(baseline.summary().totalAgentTokens()) + " &rarr; " + formatInt(candidate.summary().totalAgentTokens())
                        + " | Judge " + formatSignedLong(diff.totalJudgeTokensDelta(), ""),
                "neutral");
        html.append("</section>\n");

        renderDiffSection(html, "Regressions", "bad", diff.regressions(), true);
        renderDiffSection(html, "Improvements", "good", diff.improvements(), true);
        renderDiffSection(html, "Unchanged Fail", "warn", diff.unchangedFail(), false);
        renderDiffSection(html, "Added", "neutral", diff.added(), false);
        renderDiffSection(html, "Removed", "neutral", diff.removed(), false);
        renderDiffSection(html, "Unchanged Pass", "good", diff.unchangedPass(), false);

        html.append("</div>\n</body>\n</html>\n");
        return html.toString();
    }

    /** Convenience file-writing helper (UTF-8, auto-creates parent directories). */
    public static void writeReport(Path outputHtml, EvalSetReport report) {
        Objects.requireNonNull(outputHtml, "outputHtml");
        writeUtf8(outputHtml, render(report));
    }

    /** Convenience file-writing helper (UTF-8, auto-creates parent directories). */
    public static void writeDiff(Path outputHtml, EvalSetReport baseline, EvalSetReport candidate) {
        Objects.requireNonNull(outputHtml, "outputHtml");
        writeUtf8(outputHtml, renderDiff(baseline, candidate));
    }

    private static void writeUtf8(Path outputHtml, String content) {
        try {
            Path parent = outputHtml.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(outputHtml, content, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write HTML eval report to " + outputHtml, e);
        }
    }

    private static void renderSingleCase(StringBuilder html, EvalSetCaseReport c) {
        String statusClass = c.passPowerK() ? "passed" : "failed";
        String badgeText = c.passPowerK() ? "PASS" : (c.passAtK() ? "FLAKY" : "FAIL");
        String badgeTone = c.passPowerK() ? "good" : (c.passAtK() ? "warn" : "bad");
        String tagsJoined = String.join(" ", c.tags());

        html.append("<details class=\"case-card\" data-status=\"").append(statusClass)
            .append("\" data-search=\"").append(escapeHtml((c.caseId() + " " + tagsJoined).toLowerCase(Locale.ROOT)))
            .append("\"").append(c.passPowerK() ? "" : " open").append(">\n");

        html.append("<summary class=\"case-summary\">\n")
            .append("<div class=\"case-title-group\">\n")
            .append("<span class=\"badge ").append(badgeTone).append("\">").append(badgeText).append("</span>\n")
            .append("<span class=\"case-id\">").append(escapeHtml(c.caseId())).append("</span>\n");
        for (String tag : c.tags()) {
            html.append("<span class=\"tag\">").append(escapeHtml(tag)).append("</span>\n");
        }
        html.append("</div>\n")
            .append("<div class=\"case-metrics\">")
            .append("<span>Trials: ").append(c.passedTrials()).append("/").append(c.trials()).append("</span>")
            .append("<span>Score: ").append(String.format(Locale.ROOT, "%.3f", c.averageScore())).append("</span>")
            .append("<span>Median: ").append(c.medianDurationMs()).append(" ms</span>")
            .append("<span>Tokens: ").append(formatInt(c.totalAgentTokens())).append("</span>")
            .append("</div>\n</summary>\n");

        html.append("<div class=\"case-body\">\n");
        if (!c.description().isBlank()) {
            html.append("<p class=\"case-desc\">").append(escapeHtml(c.description())).append("</p>\n");
        }

        for (EvalSetTrialSummary t : c.trialSummaries()) {
            html.append("<div class=\"trial-box\">\n")
                .append("<div class=\"trial-head\">")
                .append("<span class=\"badge ").append(t.passed() ? "good" : "bad").append("\">")
                .append("Trial #").append(t.trialIndex()).append(t.passed() ? " PASS" : " FAIL")
                .append("</span>")
                .append("<span>Score: ").append(String.format(Locale.ROOT, "%.3f", t.score())).append("</span>")
                .append("<span>Duration: ").append(t.durationMs()).append(" ms</span>")
                .append("<span>Steps: ").append(t.stepsCount()).append("</span>")
                .append("<span>Agent Tokens: ").append(formatInt(t.agentTotalTokens())).append("</span>");
            if (t.judgeTotalTokens() > 0) {
                html.append("<span>Judge Tokens: ").append(formatInt(t.judgeTotalTokens())).append("</span>");
            }
            if (t.terminationReason() != null && !t.terminationReason().isBlank()) {
                html.append("<span>Termination: ").append(escapeHtml(t.terminationReason())).append("</span>");
            }
            html.append("</div>\n");

            if (!t.reason().isBlank()) {
                html.append("<div class=\"kv\"><strong>Verdict Reason:</strong> ")
                    .append(escapeHtml(t.reason())).append("</div>\n");
            }
            if (t.error() != null && !t.error().isBlank()) {
                html.append("<div class=\"kv error-text\"><strong>Error:</strong> ")
                    .append(escapeHtml(t.error())).append("</div>\n");
            }
            renderGradeStagesTable(html, t.gradeDetails());

            if (!t.toolCalls().isEmpty()) {
                html.append("<div class=\"subhead\">Tool Calls (").append(t.toolCalls().size()).append(")</div>\n")
                    .append("<table class=\"data-table\"><thead><tr><th>Tool</th><th>Arguments</th><th>Output Preview</th><th>Status</th></tr></thead><tbody>\n");
                for (RecordedToolCallSummary tc : t.toolCalls()) {
                    html.append("<tr>")
                        .append("<td><code>").append(escapeHtml(tc.toolName())).append("</code></td>")
                        .append("<td><pre class=\"inline-pre\">").append(escapeHtml(tc.argumentsJson())).append("</pre></td>")
                        .append("<td><pre class=\"inline-pre\">").append(escapeHtml(tc.outputPreview())).append("</pre></td>")
                        .append("<td><span class=\"badge ").append(tc.isError() ? "bad" : "good").append("\">")
                        .append(tc.isError() ? "ERR" : "OK").append("</span></td>")
                        .append("</tr>\n");
                }
                html.append("</tbody></table>\n");
            }

            if (!t.finalAssistantText().isBlank()) {
                html.append("<div class=\"subhead\">Final Assistant Response</div>\n")
                    .append("<pre class=\"response-pre\">").append(escapeHtml(t.finalAssistantText())).append("</pre>\n");
            }
            html.append("</div>\n");
        }
        html.append("</div>\n</details>\n");
    }

    @SuppressWarnings("unchecked")
    private static void renderGradeStagesTable(StringBuilder html, Map<String, Object> gradeDetails) {
        if (gradeDetails == null || gradeDetails.isEmpty()) {
            return;
        }
        Object stagesObj = gradeDetails.get("stages");
        if (stagesObj instanceof List<?> stages && !stages.isEmpty()) {
            html.append("<div class=\"subhead\">Grader Stages</div>\n")
                .append("<table class=\"data-table\"><thead><tr><th>#</th><th>Status</th><th>Score</th><th>Reason / Evidence</th></tr></thead><tbody>\n");
            for (Object item : stages) {
                if (item instanceof Map<?, ?> m) {
                    boolean passed = Boolean.TRUE.equals(m.get("passed"));
                    double score = m.get("score") instanceof Number n ? n.doubleValue() : 0.0;
                    String reason = m.get("reason") != null ? String.valueOf(m.get("reason")) : "";
                    String idx = m.get("index") != null ? String.valueOf(m.get("index")) : "";
                    html.append("<tr>")
                        .append("<td>").append(escapeHtml(idx)).append("</td>")
                        .append("<td><span class=\"badge ").append(passed ? "good" : "bad").append("\">")
                        .append(passed ? "PASS" : "FAIL").append("</span></td>")
                        .append("<td>").append(String.format(Locale.ROOT, "%.3f", score)).append("</td>")
                        .append("<td>").append(escapeHtml(reason));
                    if (m.get("details") instanceof Map<?, ?> sd && sd.get("evidence") instanceof List<?> ev && !ev.isEmpty()) {
                        html.append("<ul class=\"evidence-list\">");
                        for (Object e : ev) {
                            html.append("<li>").append(escapeHtml(String.valueOf(e))).append("</li>");
                        }
                        html.append("</ul>");
                    }
                    html.append("</td></tr>\n");
                }
            }
            html.append("</tbody></table>\n");
        } else if (gradeDetails.get("voteResults") instanceof List<?> votes && !votes.isEmpty()) {
            html.append("<div class=\"subhead\">Judge Votes</div>\n")
                .append("<table class=\"data-table\"><thead><tr><th>Vote</th><th>Status</th><th>Score</th><th>Reasoning</th></tr></thead><tbody>\n");
            for (Object item : votes) {
                if (item instanceof Map<?, ?> v) {
                    boolean passed = Boolean.TRUE.equals(v.get("passed"));
                    double score = v.get("score") instanceof Number n ? n.doubleValue() : 0.0;
                    String reasoning = v.get("reasoning") != null ? String.valueOf(v.get("reasoning")) : "";
                    html.append("<tr>")
                        .append("<td>#").append(escapeHtml(String.valueOf(v.get("voteIndex")))).append("</td>")
                        .append("<td><span class=\"badge ").append(passed ? "good" : "bad").append("\">")
                        .append(passed ? "PASS" : "FAIL").append("</span></td>")
                        .append("<td>").append(String.format(Locale.ROOT, "%.3f", score)).append("</td>")
                        .append("<td>").append(escapeHtml(reasoning)).append("</td>")
                        .append("</tr>\n");
                }
            }
            html.append("</tbody></table>\n");
        }
    }

    private static void renderDiffSection(
            StringBuilder html,
            String sectionTitle,
            String tone,
            List<EvalSetDiff.CaseDiff> items,
            boolean openByDefault
    ) {
        if (items.isEmpty()) {
            return;
        }
        html.append("<section class=\"diff-section\">\n")
            .append("<h2 class=\"section-title ").append(tone).append("\">")
            .append(escapeHtml(sectionTitle)).append(" (").append(items.size()).append(")</h2>\n");

        for (EvalSetDiff.CaseDiff item : items) {
            html.append("<details class=\"case-card\"").append(openByDefault ? " open" : "").append(">\n")
                .append("<summary class=\"case-summary\">\n")
                .append("<div class=\"case-title-group\">\n")
                .append("<span class=\"badge ").append(tone).append("\">").append(escapeHtml(item.status().name())).append("</span>\n")
                .append("<span class=\"case-id\">").append(escapeHtml(item.caseId())).append("</span>\n")
                .append("</div>\n")
                .append("<div class=\"case-metrics\">")
                .append("<span>Score &Delta;: ").append(formatSignedDouble(item.scoreDelta())).append("</span>")
                .append("<span>Latency &Delta;: ").append(formatSignedLong(item.latencyDeltaMs(), " ms")).append("</span>")
                .append("<span>Tokens &Delta;: ").append(formatSignedLong(item.tokensDelta(), "")).append("</span>")
                .append("</div>\n</summary>\n")
                .append("<div class=\"case-body diff-cols\">\n");

            renderDiffColumn(html, "Baseline", item.baseline(), item.candidate());
            renderDiffColumn(html, "Candidate", item.candidate(), item.baseline());

            html.append("</div>\n</details>\n");
        }
        html.append("</section>\n");
    }

    private static void renderDiffColumn(
            StringBuilder html,
            String label,
            EvalSetCaseReport current,
            EvalSetCaseReport counterpart
    ) {
        html.append("<div class=\"diff-col\">\n")
            .append("<h3>").append(escapeHtml(label)).append("</h3>\n");
        if (current == null) {
            html.append("<p class=\"muted\">Case not present in ").append(escapeHtml(label)).append(".</p>\n</div>\n");
            return;
        }
        html.append("<div class=\"meta-row\">")
            .append("<span class=\"badge ").append(current.passPowerK() ? "good" : "bad").append("\">")
            .append(current.passPowerK() ? "PASS" : "FAIL").append("</span>")
            .append("<span>Trials: ").append(current.passedTrials()).append("/").append(current.trials()).append("</span>")
            .append("<span>Score: ").append(String.format(Locale.ROOT, "%.3f", current.averageScore())).append("</span>")
            .append("<span>Latency: ").append(current.medianDurationMs()).append(" ms</span>")
            .append("<span>Tokens: ").append(formatInt(current.totalAgentTokens())).append("</span>")
            .append("</div>\n");

        EvalSetTrialSummary trial = current.trialSummaries().isEmpty() ? null : current.trialSummaries().get(0);
        EvalSetTrialSummary otherTrial = (counterpart != null && !counterpart.trialSummaries().isEmpty())
                ? counterpart.trialSummaries().get(0) : null;

        if (trial != null) {
            if (!trial.reason().isBlank()) {
                html.append("<div class=\"kv\"><strong>Reason:</strong> ").append(escapeHtml(trial.reason())).append("</div>\n");
            }
            Set<String> otherSigs = otherTrial != null ? new LinkedHashSet<>(otherTrial.toolCallSignatures()) : Set.of();
            if (!trial.toolCallSignatures().isEmpty()) {
                html.append("<div class=\"subhead\">Tool Calls</div>\n<ul class=\"tool-diff-list\">\n");
                for (String sig : trial.toolCallSignatures()) {
                    boolean uniqueToSide = otherTrial != null && !otherSigs.contains(sig);
                    html.append("<li class=\"").append(uniqueToSide ? "changed-call" : "").append("\"><code>")
                        .append(escapeHtml(sig)).append("</code></li>\n");
                }
                html.append("</ul>\n");
            }
            if (!trial.finalAssistantText().isBlank()) {
                html.append("<div class=\"subhead\">Output</div>\n")
                    .append("<pre class=\"response-pre\">").append(escapeHtml(trial.finalAssistantText())).append("</pre>\n");
            }
        }
        html.append("</div>\n");
    }

    private static void appendDocumentHead(StringBuilder html, String pageTitle) {
        html.append("<!DOCTYPE html>\n<html lang=\"en\">\n<head>\n")
            .append("<meta charset=\"UTF-8\">\n")
            .append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1.0\">\n")
            .append(CSP_META).append("\n")
            .append("<title>").append(escapeHtml(pageTitle)).append("</title>\n")
            .append("<style>\n")
            .append(BASE_CSS)
            .append("\n</style>\n</head>\n");
    }

    private static void appendKpiCard(StringBuilder html, String label, String value, String sub, String tone) {
        html.append("<div class=\"kpi-card ").append(tone).append("\">\n")
            .append("<div class=\"kpi-label\">").append(escapeHtml(label)).append("</div>\n")
            .append("<div class=\"kpi-value\">").append(value).append("</div>\n")
            .append("<div class=\"kpi-sub\">").append(sub).append("</div>\n")
            .append("</div>\n");
    }

    private static void appendFilterScript(StringBuilder html) {
        html.append("<script>\n")
            .append("(function() {\n")
            .append("  var activeFilter = 'all';\n")
            .append("  var searchEl = document.getElementById('caseSearch');\n")
            .append("  var pills = document.querySelectorAll('.pill');\n")
            .append("  var cards = document.querySelectorAll('#casesList .case-card');\n")
            .append("  function applyFilter() {\n")
            .append("    var q = (searchEl && searchEl.value ? searchEl.value : '').trim().toLowerCase();\n")
            .append("    for (var i = 0; i < cards.length; i++) {\n")
            .append("      var card = cards[i];\n")
            .append("      var st = card.getAttribute('data-status');\n")
            .append("      var hay = card.getAttribute('data-search') || '';\n")
            .append("      var matchFilter = (activeFilter === 'all') || (st === activeFilter);\n")
            .append("      var matchText = !q || hay.indexOf(q) !== -1;\n")
            .append("      card.style.display = (matchFilter && matchText) ? '' : 'none';\n")
            .append("    }\n")
            .append("  }\n")
            .append("  for (var i = 0; i < pills.length; i++) {\n")
            .append("    pills[i].addEventListener('click', function(ev) {\n")
            .append("      for (var j = 0; j < pills.length; j++) pills[j].classList.remove('active');\n")
            .append("      ev.currentTarget.classList.add('active');\n")
            .append("      activeFilter = ev.currentTarget.getAttribute('data-filter') || 'all';\n")
            .append("      applyFilter();\n")
            .append("    });\n")
            .append("  }\n")
            .append("  if (searchEl) searchEl.addEventListener('input', applyFilter);\n")
            .append("})();\n")
            .append("</script>\n");
    }

    static String escapeHtml(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder(raw.length() + 16);
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            switch (ch) {
                case '&' -> out.append("&amp;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '"' -> out.append("&quot;");
                case '\'' -> out.append("&#39;");
                default -> out.append(ch);
            }
        }
        return out.toString();
    }

    static String escapeJsonForScript(String json) {
        if (json == null || json.isEmpty()) {
            return "";
        }
        return json.replace("</", "<\\/")
                   .replace("<!--", "<\\!--")
                   .replace("\u2028", "\\u2028")
                   .replace("\u2029", "\\u2029");
    }

    private static String formatPercent(double ratio) {
        return String.format(Locale.ROOT, "%.1f%%", ratio * 100.0);
    }

    private static String formatDeltaPercent(double deltaRatio) {
        double pct = deltaRatio * 100.0;
        String sign = pct > 0.0001 ? "+" : "";
        return sign + String.format(Locale.ROOT, "%.1f%%", pct);
    }

    private static String formatSignedDouble(double val) {
        String sign = val > 0.0001 ? "+" : "";
        return sign + String.format(Locale.ROOT, "%.3f", val);
    }

    private static String formatSignedLong(long val, String suffix) {
        String sign = val > 0L ? "+" : "";
        return sign + val + suffix;
    }

    private static String formatInt(int val) {
        return String.format(Locale.ROOT, "%,d", val);
    }

    private static String deltaTone(double delta, boolean higherIsBetter) {
        if (Math.abs(delta) < 1e-6) {
            return "neutral";
        }
        boolean good = higherIsBetter ? delta > 0 : delta < 0;
        return good ? "good" : "bad";
    }

    private static final String BASE_CSS = """
            :root {
              --bg: #f8fafc;
              --surface: #ffffff;
              --surface-2: #f1f5f9;
              --border: #e2e8f0;
              --text: #0f172a;
              --muted: #64748b;
              --good-bg: #dcfce7;
              --good-fg: #166534;
              --bad-bg: #fee2e2;
              --bad-fg: #991b1b;
              --warn-bg: #fef3c7;
              --warn-fg: #92400e;
              --accent: #2563eb;
            }
            @media (prefers-color-scheme: dark) {
              :root {
                --bg: #0b1120;
                --surface: #111827;
                --surface-2: #1e293b;
                --border: #334155;
                --text: #f1f5f9;
                --muted: #94a3b8;
                --good-bg: #052e16;
                --good-fg: #86efac;
                --bad-bg: #450a0a;
                --bad-fg: #fca5a5;
                --warn-bg: #451a03;
                --warn-fg: #fcd34d;
                --accent: #60a5fa;
              }
            }
            * { box-sizing: border-box; }
            body { margin: 0; font-family: ui-sans-serif, system-ui, -apple-system, sans-serif; background: var(--bg); color: var(--text); line-height: 1.5; }
            .container { max-width: 1200px; margin: 0 auto; padding: 24px 16px 48px; }
            .header { margin-bottom: 20px; }
            .header h1 { margin: 0 0 8px; font-size: 1.5rem; }
            .meta-row { display: flex; flex-wrap: wrap; gap: 8px; align-items: center; font-size: 0.85rem; color: var(--muted); }
            .chip { background: var(--surface-2); border: 1px solid var(--border); border-radius: 999px; padding: 2px 10px; }
            .banner { padding: 12px 16px; border-radius: 8px; margin-bottom: 16px; border: 1px solid var(--border); }
            .banner.good { background: var(--good-bg); color: var(--good-fg); }
            .banner.bad { background: var(--bad-bg); color: var(--bad-fg); }
            .banner.warn { background: var(--warn-bg); color: var(--warn-fg); }
            .kpi-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(170px, 1fr)); gap: 12px; margin-bottom: 20px; }
            .kpi-card { background: var(--surface); border: 1px solid var(--border); border-radius: 10px; padding: 14px; }
            .kpi-card.good { border-left: 4px solid var(--good-fg); }
            .kpi-card.bad { border-left: 4px solid var(--bad-fg); }
            .kpi-card.warn { border-left: 4px solid var(--warn-fg); }
            .kpi-label { font-size: 0.78rem; color: var(--muted); text-transform: uppercase; letter-spacing: 0.04em; }
            .kpi-value { font-size: 1.35rem; font-weight: 700; margin: 4px 0; }
            .kpi-sub { font-size: 0.8rem; color: var(--muted); }
            .toolbar { display: flex; flex-wrap: wrap; gap: 12px; justify-content: space-between; align-items: center; margin-bottom: 16px; }
            .filter-pills { display: flex; gap: 8px; }
            .pill { border: 1px solid var(--border); background: var(--surface); color: var(--text); padding: 6px 12px; border-radius: 999px; cursor: pointer; font-size: 0.85rem; }
            .pill.active { background: var(--accent); color: #fff; border-color: var(--accent); }
            .search-input { background: var(--surface); color: var(--text); border: 1px solid var(--border); border-radius: 8px; padding: 7px 12px; min-width: 240px; }
            .case-card { background: var(--surface); border: 1px solid var(--border); border-radius: 10px; margin-bottom: 12px; overflow: hidden; }
            .case-summary { list-style: none; cursor: pointer; padding: 12px 16px; display: flex; flex-wrap: wrap; justify-content: space-between; gap: 10px; align-items: center; background: var(--surface-2); }
            .case-title-group { display: flex; flex-wrap: wrap; gap: 8px; align-items: center; }
            .case-id { font-weight: 600; font-family: ui-monospace, monospace; }
            .case-metrics { display: flex; flex-wrap: wrap; gap: 14px; font-size: 0.85rem; color: var(--muted); }
            .case-body { padding: 14px 16px; }
            .case-desc { margin-top: 0; color: var(--muted); }
            .badge { display: inline-block; padding: 2px 8px; border-radius: 6px; font-size: 0.75rem; font-weight: 700; }
            .badge.good { background: var(--good-bg); color: var(--good-fg); }
            .badge.bad { background: var(--bad-bg); color: var(--bad-fg); }
            .badge.warn { background: var(--warn-bg); color: var(--warn-fg); }
            .badge.neutral { background: var(--surface-2); color: var(--text); }
            .tag { background: var(--surface); border: 1px solid var(--border); border-radius: 6px; padding: 1px 6px; font-size: 0.75rem; color: var(--muted); }
            .trial-box { border: 1px solid var(--border); border-radius: 8px; padding: 12px; margin-bottom: 12px; }
            .trial-head { display: flex; flex-wrap: wrap; gap: 12px; align-items: center; font-size: 0.85rem; margin-bottom: 8px; }
            .kv { margin: 6px 0; font-size: 0.9rem; }
            .error-text { color: var(--bad-fg); }
            .subhead { font-size: 0.82rem; font-weight: 600; text-transform: uppercase; letter-spacing: 0.03em; color: var(--muted); margin: 12px 0 6px; }
            .data-table { width: 100%; border-collapse: collapse; font-size: 0.84rem; }
            .data-table th, .data-table td { border: 1px solid var(--border); padding: 6px 8px; text-align: left; vertical-align: top; }
            .data-table th { background: var(--surface-2); }
            .inline-pre, .response-pre { margin: 0; white-space: pre-wrap; word-break: break-word; font-family: ui-monospace, monospace; font-size: 0.82rem; }
            .response-pre { background: var(--surface-2); padding: 10px; border-radius: 6px; border: 1px solid var(--border); }
            .evidence-list { margin: 4px 0 0 18px; padding: 0; }
            .section-title { margin: 22px 0 10px; font-size: 1.1rem; }
            .section-title.bad { color: var(--bad-fg); }
            .section-title.good { color: var(--good-fg); }
            .section-title.warn { color: var(--warn-fg); }
            .diff-cols { display: grid; grid-template-columns: repeat(auto-fit, minmax(320px, 1fr)); gap: 16px; }
            .diff-col { border: 1px solid var(--border); border-radius: 8px; padding: 12px; }
            .diff-col h3 { margin: 0 0 8px; font-size: 0.95rem; }
            .tool-diff-list { margin: 0; padding-left: 18px; font-size: 0.82rem; }
            .changed-call { background: var(--warn-bg); padding: 2px 4px; border-radius: 4px; }
            .muted { color: var(--muted); }
            """;
}
