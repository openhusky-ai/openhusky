package dev.openhusky.eval;

import dev.openhusky.core.runtime.RunTerminationReason;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Declarative deterministic and semantic expectations for an {@link EvalSetCase}.
 * Null values inside {@link #expectedFinalState()} assert explicit key absence.
 */
public record EvalExpectation(
        ToolMatchMode toolMatchMode,
        List<ExpectedToolCall> expectedTools,
        Set<String> ignoredArgPaths,
        List<String> forbiddenTools,
        List<String> requiredSubstrings,
        List<String> forbiddenSubstrings,
        boolean caseInsensitiveSubstrings,
        List<String> requiredRegexes,
        RunTerminationReason expectedTerminationReason,
        Integer maxSteps,
        Integer maxTotalTokens,
        Long maxDurationMs,
        Map<String, Map<String, Object>> expectedFinalState,
        String referenceAnswer,
        String rubric,
        boolean checkHallucination,
        Double minJudgeScore,
        Integer judgeVotes
) {
    public EvalExpectation {
        toolMatchMode = toolMatchMode != null ? toolMatchMode : ToolMatchMode.IN_ORDER;
        expectedTools = expectedTools == null ? List.of() : List.copyOf(expectedTools);
        ignoredArgPaths = ignoredArgPaths == null ? Set.of() : Set.copyOf(ignoredArgPaths);
        forbiddenTools = forbiddenTools == null ? List.of() : List.copyOf(forbiddenTools);
        requiredSubstrings = requiredSubstrings == null ? List.of() : List.copyOf(requiredSubstrings);
        forbiddenSubstrings = forbiddenSubstrings == null ? List.of() : List.copyOf(forbiddenSubstrings);
        requiredRegexes = requiredRegexes == null ? List.of() : List.copyOf(requiredRegexes);
        expectedFinalState = TrajectoryCassette.unmodifiableNestedMap(expectedFinalState);
        if (referenceAnswer != null && referenceAnswer.isBlank()) {
            referenceAnswer = null;
        }
        if (rubric != null && rubric.isBlank()) {
            rubric = null;
        }
    }

    public static EvalExpectation empty() {
        return new EvalExpectation(
                ToolMatchMode.IN_ORDER,
                List.of(),
                Set.of(),
                List.of(),
                List.of(),
                List.of(),
                false,
                List.of(),
                null,
                null,
                null,
                null,
                Map.of(),
                null,
                null,
                false,
                null,
                null
        );
    }

    public boolean requiresLlmJudge() {
        return referenceAnswer != null || rubric != null || checkHallucination;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private ToolMatchMode toolMatchMode = ToolMatchMode.IN_ORDER;
        private List<ExpectedToolCall> expectedTools = new ArrayList<>();
        private Set<String> ignoredArgPaths = new LinkedHashSet<>();
        private List<String> forbiddenTools = new ArrayList<>();
        private List<String> requiredSubstrings = new ArrayList<>();
        private List<String> forbiddenSubstrings = new ArrayList<>();
        private boolean caseInsensitiveSubstrings;
        private List<String> requiredRegexes = new ArrayList<>();
        private RunTerminationReason expectedTerminationReason;
        private Integer maxSteps;
        private Integer maxTotalTokens;
        private Long maxDurationMs;
        private Map<String, Map<String, Object>> expectedFinalState = Map.of();
        private String referenceAnswer;
        private String rubric;
        private boolean checkHallucination;
        private Double minJudgeScore;
        private Integer judgeVotes;

        private Builder() {}

        public Builder toolMatchMode(ToolMatchMode mode) { this.toolMatchMode = mode; return this; }
        public Builder expectedTools(List<ExpectedToolCall> tools) {
            this.expectedTools = tools == null ? new ArrayList<>() : new ArrayList<>(tools);
            return this;
        }
        public Builder ignoredArgPaths(Set<String> paths) {
            this.ignoredArgPaths = paths == null ? new LinkedHashSet<>() : new LinkedHashSet<>(paths);
            return this;
        }
        public Builder forbiddenTools(List<String> tools) {
            this.forbiddenTools = tools == null ? new ArrayList<>() : new ArrayList<>(tools);
            return this;
        }
        public Builder requiredSubstrings(List<String> substrings) {
            this.requiredSubstrings = substrings == null ? new ArrayList<>() : new ArrayList<>(substrings);
            return this;
        }
        public Builder forbiddenSubstrings(List<String> substrings) {
            this.forbiddenSubstrings = substrings == null ? new ArrayList<>() : new ArrayList<>(substrings);
            return this;
        }
        public Builder caseInsensitiveSubstrings(boolean caseInsensitive) {
            this.caseInsensitiveSubstrings = caseInsensitive;
            return this;
        }
        public Builder requiredRegexes(List<String> regexes) {
            this.requiredRegexes = regexes == null ? new ArrayList<>() : new ArrayList<>(regexes);
            return this;
        }
        public Builder expectedTerminationReason(RunTerminationReason reason) {
            this.expectedTerminationReason = reason;
            return this;
        }
        public Builder maxSteps(Integer maxSteps) { this.maxSteps = maxSteps; return this; }
        public Builder maxTotalTokens(Integer maxTotalTokens) { this.maxTotalTokens = maxTotalTokens; return this; }
        public Builder maxDurationMs(Long maxDurationMs) { this.maxDurationMs = maxDurationMs; return this; }
        public Builder expectedFinalState(Map<String, Map<String, Object>> state) {
            this.expectedFinalState = state == null ? Map.of() : state;
            return this;
        }
        public Builder referenceAnswer(String referenceAnswer) { this.referenceAnswer = referenceAnswer; return this; }
        public Builder rubric(String rubric) { this.rubric = rubric; return this; }
        public Builder checkHallucination(boolean checkHallucination) {
            this.checkHallucination = checkHallucination;
            return this;
        }
        public Builder minJudgeScore(Double minJudgeScore) { this.minJudgeScore = minJudgeScore; return this; }
        public Builder judgeVotes(Integer judgeVotes) { this.judgeVotes = judgeVotes; return this; }

        public EvalExpectation build() {
            return new EvalExpectation(
                    toolMatchMode,
                    expectedTools,
                    ignoredArgPaths,
                    forbiddenTools,
                    requiredSubstrings,
                    forbiddenSubstrings,
                    caseInsensitiveSubstrings,
                    requiredRegexes,
                    expectedTerminationReason,
                    maxSteps,
                    maxTotalTokens,
                    maxDurationMs,
                    expectedFinalState,
                    referenceAnswer,
                    rubric,
                    checkHallucination,
                    minJudgeScore,
                    judgeVotes
            );
        }
    }
}
