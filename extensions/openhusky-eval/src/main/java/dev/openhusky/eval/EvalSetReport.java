package dev.openhusky.eval;

import com.fasterxml.jackson.core.JsonProcessingException;
import dev.openhusky.ai.model.Message;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Lean, JSON-serializable report produced by {@link EvalSetRunner} or converted from {@link EvalSuiteReport}.
 */
public record EvalSetReport(
        String schemaVersion,
        String evalSetName,
        String candidateLabel,
        String modelId,
        Instant generatedAt,
        EvalSetSummary summary,
        List<EvalSetCaseReport> cases,
        Map<String, Object> metadata
) {
    public static final String CURRENT_SCHEMA_VERSION = "openhusky-eval-report-v1";

    public EvalSetReport {
        schemaVersion = (schemaVersion == null || schemaVersion.isBlank())
                ? CURRENT_SCHEMA_VERSION
                : schemaVersion;
        evalSetName = (evalSetName == null || evalSetName.isBlank()) ? "eval-suite" : evalSetName;
        candidateLabel = candidateLabel == null ? "" : candidateLabel;
        modelId = modelId == null ? "" : modelId;
        generatedAt = generatedAt == null ? Instant.now() : generatedAt;
        summary = Objects.requireNonNull(summary, "summary");
        cases = cases == null ? List.of() : List.copyOf(cases);
        metadata = TrajectoryCassette.unmodifiableMap(metadata);
    }

    public String toJson() {
        try {
            return EvalSetLoader.mapper().writerWithDefaultPrettyPrinter().writeValueAsString(this);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize EvalSetReport '" + evalSetName + "'", e);
        }
    }

    public void writeToPath(Path path) {
        Objects.requireNonNull(path, "path");
        String json = toJson();
        try {
            Path parent = path.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(path, json, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write EvalSetReport to " + path, e);
        }
    }

    public static EvalSetReport fromJson(String json) {
        if (json == null || json.isBlank()) {
            throw new IllegalArgumentException("EvalSetReport JSON must not be blank");
        }
        try {
            EvalSetReport report = EvalSetLoader.mapper().readValue(json, EvalSetReport.class);
            if (report == null) {
                throw new IllegalArgumentException("Decoded null EvalSetReport");
            }
            return report;
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Failed to parse EvalSetReport JSON: " + e.getMessage(), e);
        }
    }

    public static EvalSetReport readFromPath(Path path) {
        Objects.requireNonNull(path, "path");
        try {
            return fromJson(Files.readString(path, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read EvalSetReport from " + path, e);
        }
    }

    public static EvalSetReport fromSuiteReport(String evalSetName, String candidateLabel, EvalSuiteReport suiteReport) {
        Objects.requireNonNull(suiteReport, "suiteReport");
        return buildReport(evalSetName, candidateLabel, null, suiteReport.cases(), Map.of(), Map.of());
    }

    static EvalSetReport buildReport(
            String evalSetName,
            String candidateLabel,
            String fallbackModelId,
            List<EvalCaseReport> rawCases,
            Map<String, EvalSetCase> caseMetaById,
            Map<String, Object> metadata
    ) {
        List<EvalSetCaseReport> caseReports = new ArrayList<>(rawCases.size());
        List<Long> allDurations = new ArrayList<>();
        int passedAtKCount = 0;
        int passedPowerKCount = 0;
        double scoreSum = 0.0;
        long totalDurationMs = 0L;
        int totalAgentInputTokens = 0;
        int totalAgentOutputTokens = 0;
        int totalAgentTokens = 0;
        int totalJudgeTokens = 0;
        String detectedModelId = fallbackModelId != null ? fallbackModelId : "";

        for (EvalCaseReport cr : rawCases) {
            EvalSetCase spec = caseMetaById != null ? caseMetaById.get(cr.caseId()) : null;
            String description = spec != null ? spec.description() : "";
            List<String> tags = spec != null ? spec.tags() : List.of();

            List<TrialResult> trials = cr.trialResults();
            List<EvalSetTrialSummary> trialSummaries = new ArrayList<>(trials.size());
            long[] caseDurations = new long[trials.size()];
            int caseAgentTokens = 0;
            int caseJudgeTokens = 0;

            for (int i = 0; i < trials.size(); i++) {
                TrialResult tr = trials.get(i);
                TrajectoryCassette cassette = tr.cassette();
                long durMs = tr.durationMs();
                if (durMs == 0L && cassette != null && cassette.durationMs() > 0L) {
                    durMs = cassette.durationMs();
                }
                caseDurations[i] = durMs;
                allDurations.add(durMs);
                totalDurationMs += durMs;

                int stepsCount = cassette != null ? cassette.steps().size() : 0;
                int agentIn = (cassette != null && cassette.totalUsage() != null)
                        ? cassette.totalUsage().inputTokens() : 0;
                int agentOut = (cassette != null && cassette.totalUsage() != null)
                        ? cassette.totalUsage().outputTokens() : 0;
                int agentTot = (cassette != null && cassette.totalUsage() != null)
                        ? cassette.totalUsage().totalTokens() : 0;
                int judgeTot = extractJudgeTotalTokens(tr.grade());

                if (detectedModelId.isBlank() && cassette != null && cassette.model() != null) {
                    detectedModelId = cassette.model();
                }

                totalAgentInputTokens += agentIn;
                totalAgentOutputTokens += agentOut;
                totalAgentTokens += agentTot;
                totalJudgeTokens += judgeTot;
                caseAgentTokens += agentTot;
                caseJudgeTokens += judgeTot;

                String termReason = (cassette != null && cassette.terminationReason() != null)
                        ? cassette.terminationReason().name()
                        : (tr.error() != null ? "ERROR" : "");
                String finalAssistantText = extractFinalAssistantText(cassette);

                List<String> signatures = new ArrayList<>();
                List<RecordedToolCallSummary> toolSummaries = new ArrayList<>();
                if (cassette != null) {
                    for (RecordedToolCall tc : cassette.toolCalls()) {
                        String args = tc.effectiveArgumentsJson() != null
                                ? tc.effectiveArgumentsJson()
                                : tc.canonicalArgumentsJson();
                        signatures.add(tc.toolName() + "(" + args + ")");
                        toolSummaries.add(RecordedToolCallSummary.fromRecorded(tc));
                    }
                }

                trialSummaries.add(new EvalSetTrialSummary(
                        tr.trialIndex(),
                        tr.passed(),
                        tr.grade().score(),
                        tr.grade().reason(),
                        tr.grade().details(),
                        durMs,
                        stepsCount,
                        agentTot,
                        judgeTot,
                        termReason,
                        finalAssistantText,
                        signatures,
                        toolSummaries,
                        tr.error()
                ));
            }

            long medianCaseDuration = median(caseDurations);
            if (cr.passAtK()) passedAtKCount++;
            if (cr.passPowerK()) passedPowerKCount++;
            scoreSum += cr.averageScore();

            caseReports.add(new EvalSetCaseReport(
                    cr.caseId(),
                    description,
                    tags,
                    cr.trials(),
                    cr.passedTrials(),
                    cr.passAtK(),
                    cr.passPowerK(),
                    cr.passRate(),
                    cr.averageScore(),
                    medianCaseDuration,
                    caseAgentTokens,
                    caseJudgeTokens,
                    trialSummaries
            ));
        }

        int totalCases = caseReports.size();
        double passAtKRate = totalCases == 0 ? 0.0 : (double) passedAtKCount / totalCases;
        double passPowerKRate = totalCases == 0 ? 0.0 : (double) passedPowerKCount / totalCases;
        double avgScore = totalCases == 0 ? 0.0 : scoreSum / totalCases;

        long[] sortedDurations = new long[allDurations.size()];
        for (int i = 0; i < allDurations.size(); i++) {
            sortedDurations[i] = allDurations.get(i);
        }
        Arrays.sort(sortedDurations);
        long p50 = percentile(sortedDurations, 0.50);
        long p95 = percentile(sortedDurations, 0.95);

        EvalSetSummary summary = new EvalSetSummary(
                totalCases,
                passedAtKCount,
                passedPowerKCount,
                passAtKRate,
                passPowerKRate,
                avgScore,
                p50,
                p95,
                totalDurationMs,
                totalAgentInputTokens,
                totalAgentOutputTokens,
                totalAgentTokens,
                totalJudgeTokens
        );

        return new EvalSetReport(
                CURRENT_SCHEMA_VERSION,
                evalSetName,
                candidateLabel,
                detectedModelId,
                Instant.now(),
                summary,
                caseReports,
                metadata
        );
    }

    static int extractJudgeTotalTokens(GradeResult grade) {
        if (grade == null || grade.details().isEmpty()) {
            return 0;
        }
        Map<String, Object> details = grade.details();
        Object top = details.get("judgeTotalTokens");
        if (top instanceof Number n) {
            return Math.max(0, n.intValue());
        }
        Object stages = details.get("stages");
        if (stages instanceof List<?> list) {
            int sum = 0;
            for (Object item : list) {
                if (item instanceof Map<?, ?> stageMap && stageMap.get("details") instanceof Map<?, ?> stageDetails) {
                    Object tok = stageDetails.get("judgeTotalTokens");
                    if (tok instanceof Number num) {
                        sum += Math.max(0, num.intValue());
                    }
                }
            }
            return sum;
        }
        return 0;
    }

    static String extractFinalAssistantText(TrajectoryCassette cassette) {
        if (cassette == null) {
            return "";
        }
        Object rawTurnOutputs = cassette.metadata().get("turnAssistantOutputs");
        if (rawTurnOutputs instanceof List<?> turnOutputs && !turnOutputs.isEmpty()) {
            Object last = turnOutputs.get(turnOutputs.size() - 1);
            return last != null ? String.valueOf(last) : "";
        }
        List<RecordedStep> steps = cassette.steps();
        if (steps == null || steps.isEmpty()) {
            return "";
        }
        RecordedStep lastStep = steps.get(steps.size() - 1);
        int lastTurnUserCount = (lastStep != null && lastStep.request() != null && lastStep.request().messages() != null)
                ? countNonCompactionUserMessages(lastStep.request().messages())
                : -1;
        for (int i = steps.size() - 1; i >= 0; i--) {
            RecordedStep step = steps.get(i);
            if (step == null) {
                continue;
            }
            if (lastTurnUserCount >= 0 && step.request() != null && step.request().messages() != null) {
                int stepUserCount = countNonCompactionUserMessages(step.request().messages());
                if (stepUserCount < lastTurnUserCount) {
                    break;
                }
            }
            if (step.response() != null && step.response().message() != null) {
                String text = step.response().message().plainText();
                if (text != null && !text.isEmpty()) {
                    return text;
                }
            }
        }
        return "";
    }

    static boolean isCompactionUserMessage(Message.UserMessage um) {
        if (um.metadata() != null && um.metadata().containsKey("compactionEntryId")) {
            return true;
        }
        String text = um.plainText();
        return text != null && text.trim().startsWith("<compacted_history>");
    }

    private static int countNonCompactionUserMessages(List<Message> messages) {
        int count = 0;
        for (Message msg : messages) {
            if (msg instanceof Message.UserMessage um && !isCompactionUserMessage(um)) {
                count++;
            }
        }
        return count;
    }

    private static long median(long[] durations) {
        if (durations.length == 0) {
            return 0L;
        }
        long[] copy = durations.clone();
        Arrays.sort(copy);
        return copy[copy.length / 2];
    }

    private static long percentile(long[] sorted, double p) {
        if (sorted.length == 0) {
            return 0L;
        }
        int idx = (int) Math.ceil(p * sorted.length) - 1;
        idx = Math.max(0, Math.min(sorted.length - 1, idx));
        return sorted[idx];
    }
}
