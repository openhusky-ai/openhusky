package dev.openhusky.eval;

import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.core.handoff.AgentProfile;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.SessionEntry;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Executes a declarative {@link EvalSet} against an {@link AgentRuntime} (or per-case runtime factory)
 * with per-trial isolated {@link InMemorySessionStore}s, optional fail-closed cassette replay
 * ({@link ReplayMode#TOOL_REPLAY} / {@link ReplayMode#FULL_OFFLINE}), fast-fail deterministic
 * stages preceding optional {@link LlmJudgeGrader} stages, and lean {@link EvalSetReport} output.
 */
public final class EvalSetRunner {

    private final Function<EvalSetCase, AgentRuntime> runtimeFactory;
    private final LlmClient judgeClient;
    private final ModelSpec judgeModel;
    private final double defaultPassingScore;
    private final int defaultJudgeVotes;
    private final double judgeTemperature;
    private final Duration judgeTimeout;
    private final boolean skipLlmJudge;
    private final boolean parallelTrials;
    private final int maxConcurrency;
    private final String candidateLabel;
    private final Path baseDir;
    private final boolean allowExternalCassettePaths;
    private final List<TrajectoryGrader> extraGraders;
    private final Map<String, Object> metadata;

    private EvalSetRunner(Builder builder) {
        this.runtimeFactory = Objects.requireNonNull(builder.runtimeFactory, "runtimeFactory");
        this.judgeClient = builder.judgeClient;
        this.judgeModel = builder.judgeModel;
        this.defaultPassingScore = builder.defaultPassingScore;
        this.defaultJudgeVotes = builder.defaultJudgeVotes;
        this.judgeTemperature = builder.judgeTemperature;
        this.judgeTimeout = builder.judgeTimeout;
        this.skipLlmJudge = builder.skipLlmJudge;
        this.parallelTrials = builder.parallelTrials;
        this.maxConcurrency = builder.maxConcurrency;
        this.candidateLabel = builder.candidateLabel;
        this.baseDir = builder.baseDir;
        this.allowExternalCassettePaths = builder.allowExternalCassettePaths;
        this.extraGraders = List.copyOf(builder.extraGraders);
        this.metadata = TrajectoryCassette.unmodifiableMap(builder.metadata);
    }

    public static Builder builder(AgentRuntime runtime) {
        Objects.requireNonNull(runtime, "runtime");
        return new Builder(ignored -> runtime);
    }

    public static Builder builder(Supplier<AgentRuntime> runtimeSupplier) {
        Objects.requireNonNull(runtimeSupplier, "runtimeSupplier");
        return new Builder(ignored -> Objects.requireNonNull(runtimeSupplier.get(), "runtimeSupplier returned null"));
    }

    public static Builder builder(Function<EvalSetCase, AgentRuntime> runtimeFactory) {
        return new Builder(runtimeFactory);
    }

    public EvalSetReport run(EvalSet evalSet) {
        return run(evalSet, baseDir);
    }

    public EvalSetReport run(EvalSet evalSet, Path baseDirOverride) {
        Objects.requireNonNull(evalSet, "evalSet");
        EvalSetLoader.validate(evalSet);

        Path effectiveBaseDir = baseDirOverride != null ? baseDirOverride : this.baseDir;
        List<String> judgeRequiringCases = new ArrayList<>();
        for (EvalSetCase c : evalSet.cases()) {
            if (c.expect().requiresLlmJudge()) {
                judgeRequiringCases.add(c.id());
            }
        }
        boolean hasJudgeConfigured = judgeClient != null && judgeModel != null;
        if (!judgeRequiringCases.isEmpty() && !hasJudgeConfigured && !skipLlmJudge) {
            throw new IllegalStateException(
                    "EvalSet cases " + judgeRequiringCases + " declare LLM judge expectations "
                            + "(referenceAnswer / rubric / checkHallucination), but no judge client/model was configured. "
                            + "Configure EvalSetRunner.builder(...).judge(client, model) or explicitly call .skipLlmJudge(true).");
        }

        // Pre-resolve and validate all cassette paths before running any trials (fail-fast traversal guard)
        Map<String, List<TrajectoryCassette>> replayCassettesByCaseId = new LinkedHashMap<>();
        for (EvalSetCase c : evalSet.cases()) {
            if (c.cassettePath() != null && c.effectiveReplayMode() != ReplayMode.LIVE) {
                Path resolved = resolveCassettePath(c.id(), c.cassettePath(), effectiveBaseDir);
                List<TrajectoryCassette> loaded = TrajectoryCodec.readAll(resolved);
                if (loaded.isEmpty()) {
                    throw new IllegalArgumentException(
                            "No TrajectoryCassette entries found at '" + resolved + "' for case '" + c.id() + "'");
                }
                replayCassettesByCaseId.put(c.id(), loaded);
            }
        }

        EvalRunner runner = parallelTrials ? EvalRunner.parallel() : EvalRunner.sequential();
        Semaphore concurrencyLimiter = parallelTrials ? new Semaphore(maxConcurrency) : null;

        List<EvalCaseReport> caseReports = new ArrayList<>(evalSet.cases().size());
        Map<String, EvalSetCase> caseMetaById = new LinkedHashMap<>();
        String fallbackModelId = null;

        for (EvalSetCase evalCase : evalSet.cases()) {
            caseMetaById.put(evalCase.id(), evalCase);
            List<TrajectoryCassette> replayCassettes = replayCassettesByCaseId.getOrDefault(evalCase.id(), List.of());
            TrajectoryGrader grader = compileGrader(evalCase, hasJudgeConfigured);
            int trials = evalCase.effectiveTrials(evalSet.defaultTrials());

            if (fallbackModelId == null) {
                AgentRuntime sampleRuntime = runtimeFactory.apply(evalCase);
                if (sampleRuntime != null && sampleRuntime.modelSpec() != null) {
                    fallbackModelId = sampleRuntime.modelSpec().id();
                }
            }

            EvalCase executable = new EvalCase(
                    evalCase.id(),
                    evalCase.description(),
                    trialIdx -> runSingleTrialWithLimit(evalCase, trialIdx, replayCassettes, concurrencyLimiter),
                    grader
            );
            caseReports.add(runner.run(executable, trials));
        }

        Map<String, Object> reportMeta = new LinkedHashMap<>(metadata);
        if (!judgeRequiringCases.isEmpty() && !hasJudgeConfigured && skipLlmJudge) {
            reportMeta.put("llmJudgeSkipped", true);
            reportMeta.put("llmJudgeSkippedCases", List.copyOf(judgeRequiringCases));
        }

        return EvalSetReport.buildReport(
                evalSet.name(),
                candidateLabel,
                fallbackModelId,
                caseReports,
                caseMetaById,
                reportMeta
        );
    }

    private Path resolveCassettePath(String caseId, String rawPath, Path effectiveBaseDir) {
        Path requested = Path.of(rawPath);
        if (allowExternalCassettePaths) {
            if (requested.isAbsolute() || effectiveBaseDir == null) {
                return requested.normalize();
            }
            return effectiveBaseDir.resolve(requested).normalize();
        }
        if (requested.isAbsolute()) {
            throw new IllegalArgumentException(
                    "EvalSet case '" + caseId + "' uses absolute cassettePath '" + rawPath
                            + "', which is disallowed unless allowExternalCassettePaths(true)");
        }
        Path root = (effectiveBaseDir != null ? effectiveBaseDir : Path.of(".")).toAbsolutePath().normalize();
        Path resolved = root.resolve(requested).normalize();
        if (!resolved.startsWith(root)) {
            throw new IllegalArgumentException(
                    "EvalSet case '" + caseId + "' cassettePath '" + rawPath
                            + "' escapes base directory '" + root + "'");
        }
        if (Files.exists(resolved) && Files.exists(root)) {
            try {
                Path realRoot = root.toRealPath();
                Path realResolved = resolved.toRealPath();
                if (!realResolved.startsWith(realRoot)) {
                    throw new IllegalArgumentException(
                            "EvalSet case '" + caseId + "' cassettePath '" + rawPath
                                    + "' resolves via symlink outside base directory '" + realRoot + "'");
                }
            } catch (IOException ex) {
                throw new IllegalArgumentException(
                        "Failed to canonicalize cassettePath '" + rawPath + "' for case '" + caseId + "'", ex);
            }
        }
        return resolved;
    }

    private TrajectoryCassette runSingleTrialWithLimit(
            EvalSetCase evalCase,
            int trialIndex,
            List<TrajectoryCassette> replayCassettes,
            Semaphore limiter
    ) {
        if (limiter == null) {
            return runSingleTrial(evalCase, trialIndex, replayCassettes);
        }
        try {
            limiter.acquire();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted waiting for eval concurrency permit", ie);
        }
        try {
            return runSingleTrial(evalCase, trialIndex, replayCassettes);
        } finally {
            limiter.release();
        }
    }

    private TrajectoryCassette runSingleTrial(
            EvalSetCase evalCase,
            int trialIndex,
            List<TrajectoryCassette> replayCassettes
    ) {
        AgentRuntime baseRuntime = Objects.requireNonNull(
                runtimeFactory.apply(evalCase), "runtimeFactory returned null runtime");

        InMemorySessionStore trialStore = new InMemorySessionStore();
        AgentRuntime.Builder trialBuilder = baseRuntime.toBuilder()
                .sessionStore(trialStore)
                .leaseManager(null)
                .controlPlane(null);

        InMemoryTrajectorySink trialSink = new InMemoryTrajectorySink();
        OpenHuskyEval.installRecorder(trialBuilder, trialSink);

        ReplayMode replayMode = evalCase.effectiveReplayMode();
        if (replayMode != ReplayMode.LIVE && !replayCassettes.isEmpty()) {
            trialBuilder.clearToolProviders();
            trialBuilder.toolProvider(ReplayToolProvider.builder()
                    .fromCassettes(replayCassettes)
                    .excludeStaticTools(baseRuntime)
                    .build());
            trialBuilder.toolInterceptor(ReplayToolInterceptor.builder()
                    .fromCassettes(replayCassettes)
                    .ignoreArgPaths(evalCase.expect().ignoredArgPaths())
                    .build());

            if (replayMode == ReplayMode.FULL_OFFLINE) {
                TrajectoryCassette mergedReplay = mergeCassettes(replayCassettes);
                ReplayLlmProvider replayLlm = ReplayLlmProvider.fromCassette(mergedReplay);
                trialBuilder.provider(replayLlm);
                if (baseRuntime.modelSpec() == null) {
                    String modelId = mergedReplay.model() != null && !mergedReplay.model().isBlank()
                            ? mergedReplay.model()
                            : "replay-model";
                    trialBuilder.model(new ModelSpec(
                            modelId, "replay", ModelSpec.Protocol.CUSTOM,
                            128_000, 4_096, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO));
                }
                if (!baseRuntime.profiles().isEmpty()) {
                    LlmClient replayClient = LlmClient.of(replayLlm);
                    List<AgentProfile> offlineProfiles = new ArrayList<>(baseRuntime.profiles().size());
                    for (AgentProfile profile : baseRuntime.profiles().values()) {
                        offlineProfiles.add(profile.toBuilder()
                                .model(profile.modelSpec(), replayClient, profile.reasoningEffort())
                                .build());
                    }
                    trialBuilder.clearProfiles().profiles(offlineProfiles);
                    if (baseRuntime.defaultProfileId() != null) {
                        trialBuilder.defaultProfileId(baseRuntime.defaultProfileId());
                    }
                }
            }
        }

        String sessionId = "eval-" + evalCase.id() + "-t" + trialIndex + "-" + UUID.randomUUID();
        try (AgentRuntime trialRuntime = trialBuilder.build()) {
            AgentSession session = trialRuntime.openSession(sessionId, Principal.anonymous());
            for (EvalTurn turn : evalCase.turns()) {
                if (!turn.stateSeed().isEmpty()) {
                    for (Map.Entry<String, Map<String, Object>> nsEntry : turn.stateSeed().entrySet()) {
                        String ns = nsEntry.getKey();
                        Map<String, Object> patch = nsEntry.getValue();
                        trialStore.appendToLeaf(sessionId, parentId -> new SessionEntry.StatePatchEntry(
                                UUID.randomUUID().toString(),
                                parentId,
                                Instant.now(),
                                ns,
                                patch
                        ));
                    }
                }
                session.prompt(turn.userPrompt());
            }
        }

        List<TrajectoryCassette> recorded = trialSink.cassettes();
        if (recorded.isEmpty()) {
            throw new IllegalStateException(
                    "Trial recorded zero TrajectoryCassette entries for case '" + evalCase.id() + "'");
        }
        TrajectoryCassette merged = mergeCassettes(recorded);
        Map<String, Map<String, Object>> authoritativeState = trialStore.loadHead(sessionId)
                .map(head -> head.snapshot().state())
                .orElse(merged.finalState());
        return merged.toBuilder().finalState(authoritativeState).build();
    }

    static TrajectoryCassette mergeCassettes(List<TrajectoryCassette> cassettes) {
        if (cassettes.size() == 1) {
            TrajectoryCassette single = cassettes.get(0);
            Map<String, Object> meta = new LinkedHashMap<>(single.metadata());
            meta.put("turnCount", 1);
            meta.put("turnAssistantOutputs", List.of(EvalSetReport.extractFinalAssistantText(single)));
            return single.toBuilder().metadata(meta).build();
        }

        TrajectoryCassette first = cassettes.get(0);
        TrajectoryCassette last = cassettes.get(cassettes.size() - 1);

        List<RecordedStep> mergedSteps = new ArrayList<>();
        List<RecordedToolCall> mergedCalls = new ArrayList<>();
        List<RecordedLifecycleEvent> mergedEvents = new ArrayList<>();
        List<String> turnOutputs = new ArrayList<>(cassettes.size());
        TokenUsage totalUsage = TokenUsage.ZERO;
        long totalDurationMs = 0L;
        int stepOffset = 0;

        Map<String, Map<String, Object>> mergedFinalState = new LinkedHashMap<>();
        for (TrajectoryCassette c : cassettes) {
            if (c.finalState() != null) {
                for (Map.Entry<String, Map<String, Object>> nsEntry : c.finalState().entrySet()) {
                    Map<String, Object> nsMap = mergedFinalState.computeIfAbsent(
                            nsEntry.getKey(), ignored -> new LinkedHashMap<>());
                    nsMap.putAll(nsEntry.getValue());
                }
            }
            int maxStepInTurn = 0;
            for (RecordedStep step : c.steps()) {
                int newStepIndex = stepOffset + step.stepIndex();
                maxStepInTurn = Math.max(maxStepInTurn, step.stepIndex());
                mergedSteps.add(new RecordedStep(
                        newStepIndex,
                        step.startedAt(),
                        step.durationMs(),
                        step.ttftMs(),
                        step.generationMs(),
                        step.request(),
                        step.response(),
                        step.errorType(),
                        step.errorMessage()
                ));
            }
            for (RecordedToolCall tc : c.toolCalls()) {
                mergedCalls.add(new RecordedToolCall(
                        stepOffset + tc.stepIndex(),
                        tc.toolCallId(),
                        tc.toolName(),
                        tc.rawArgumentsJson(),
                        tc.canonicalArgumentsJson(),
                        tc.effectiveArgumentsJson(),
                        tc.approvalDecision(),
                        tc.approvalWaitMs(),
                        tc.executionMs(),
                        tc.eager(),
                        tc.result(),
                        tc.exceptionType(),
                        tc.exceptionMessage()
                ));
            }
            mergedEvents.addAll(c.lifecycleEvents());
            totalUsage = totalUsage.plus(c.totalUsage());
            totalDurationMs += c.durationMs();
            turnOutputs.add(EvalSetReport.extractFinalAssistantText(c));
            stepOffset += Math.max(maxStepInTurn, c.steps().size());
        }

        Map<String, Object> mergedMeta = new LinkedHashMap<>(last.metadata());
        mergedMeta.put("turnCount", cassettes.size());
        mergedMeta.put("turnAssistantOutputs", List.copyOf(turnOutputs));

        return last.toBuilder()
                .trajectoryId(first.trajectoryId())
                .startedAt(first.startedAt())
                .finishedAt(last.finishedAt())
                .durationMs(totalDurationMs)
                .totalUsage(totalUsage)
                .steps(mergedSteps)
                .toolCalls(mergedCalls)
                .lifecycleEvents(mergedEvents)
                .finalState(mergedFinalState)
                .metadata(mergedMeta)
                .build();
    }

    private TrajectoryGrader compileGrader(EvalSetCase evalCase, boolean hasJudgeConfigured) {
        EvalExpectation expect = evalCase.expect();
        List<TrajectoryGrader> stages = new ArrayList<>();

        // Stage 1: Deterministic $0 assertions
        List<Pattern> compiledPatterns = new ArrayList<>(expect.requiredRegexes().size());
        for (String regex : expect.requiredRegexes()) {
            compiledPatterns.add(Pattern.compile(regex));
        }

        stages.add(TrajectoryGrader.fromAssertion(cassette -> {
            if (!expect.expectedTools().isEmpty()) {
                TrajectoryAssertions.assertToolTrajectory(
                        cassette, expect.toolMatchMode(), expect.ignoredArgPaths(), expect.expectedTools());
            }
            if (!expect.forbiddenTools().isEmpty()) {
                TrajectoryAssertions.assertNeverCalled(
                        cassette, expect.forbiddenTools().toArray(String[]::new));
            }
            if (expect.expectedTerminationReason() != null) {
                TrajectoryAssertions.assertTerminationReason(cassette, expect.expectedTerminationReason());
            }
            if (expect.maxSteps() != null) {
                TrajectoryAssertions.assertMaxSteps(cassette, expect.maxSteps());
            }
            if (expect.maxTotalTokens() != null) {
                TrajectoryAssertions.assertMaxTotalTokens(cassette, expect.maxTotalTokens());
            }
            if (expect.maxDurationMs() != null && cassette.durationMs() > expect.maxDurationMs()) {
                throw new AssertionError("Expected durationMs <= " + expect.maxDurationMs()
                        + ", but got " + cassette.durationMs());
            }

            String assistantText = EvalSetReport.extractFinalAssistantText(cassette);
            String haystack = expect.caseInsensitiveSubstrings()
                    ? assistantText.toLowerCase(Locale.ROOT)
                    : assistantText;

            for (String required : expect.requiredSubstrings()) {
                String needle = expect.caseInsensitiveSubstrings()
                        ? required.toLowerCase(Locale.ROOT)
                        : required;
                if (!haystack.contains(needle)) {
                    throw new AssertionError("Missing required substring '" + required + "' in assistant response");
                }
            }
            for (String forbidden : expect.forbiddenSubstrings()) {
                String needle = expect.caseInsensitiveSubstrings()
                        ? forbidden.toLowerCase(Locale.ROOT)
                        : forbidden;
                if (haystack.contains(needle)) {
                    throw new AssertionError("Found forbidden substring '" + forbidden + "' in assistant response");
                }
            }
            for (Pattern pattern : compiledPatterns) {
                if (!pattern.matcher(assistantText).find()) {
                    throw new AssertionError("Assistant response did not match required regex: " + pattern.pattern());
                }
            }

            if (!expect.expectedFinalState().isEmpty()) {
                assertFinalState(cassette, expect.expectedFinalState());
            }
        }));

        // Stage 2: Semantic LLM-as-a-Judge stages (only invoked if Stage 1 passes)
        if (hasJudgeConfigured && expect.requiresLlmJudge()) {
            double passingScore = expect.minJudgeScore() != null ? expect.minJudgeScore() : defaultPassingScore;
            int votes = expect.judgeVotes() != null ? expect.judgeVotes() : defaultJudgeVotes;
            if (expect.referenceAnswer() != null) {
                stages.add(LlmJudgeGrader.builder(judgeClient, judgeModel)
                        .responseEquivalence(expect.referenceAnswer())
                        .passingScore(passingScore)
                        .votes(votes)
                        .temperature(judgeTemperature)
                        .timeout(judgeTimeout)
                        .build());
            }
            if (expect.rubric() != null) {
                stages.add(LlmJudgeGrader.builder(judgeClient, judgeModel)
                        .rubric(expect.rubric())
                        .passingScore(passingScore)
                        .votes(votes)
                        .temperature(judgeTemperature)
                        .timeout(judgeTimeout)
                        .build());
            }
            if (expect.checkHallucination()) {
                stages.add(LlmJudgeGrader.builder(judgeClient, judgeModel)
                        .hallucinationCheck()
                        .passingScore(passingScore)
                        .votes(votes)
                        .temperature(judgeTemperature)
                        .timeout(judgeTimeout)
                        .build());
            }
        }

        stages.addAll(extraGraders);
        return TrajectoryGrader.all(stages);
    }

    private static void assertFinalState(
            TrajectoryCassette cassette,
            Map<String, Map<String, Object>> expectedFinalState
    ) {
        Map<String, Map<String, Object>> actual = cassette.finalState();
        for (Map.Entry<String, Map<String, Object>> nsEntry : expectedFinalState.entrySet()) {
            String ns = (nsEntry.getKey() == null || nsEntry.getKey().isBlank()) ? "default" : nsEntry.getKey();
            Map<String, Object> expectedKv = nsEntry.getValue();
            Map<String, Object> actualNs = actual.get(ns);
            for (Map.Entry<String, Object> kv : expectedKv.entrySet()) {
                String key = kv.getKey();
                Object expectedVal = kv.getValue();
                if (expectedVal == null) {
                    if (actualNs != null && actualNs.containsKey(key)) {
                        throw new AssertionError("Expected finalState['" + ns + "']['" + key
                                + "'] to be absent/deleted, but found: " + actualNs.get(key));
                    }
                } else {
                    if (actualNs == null || !actualNs.containsKey(key)) {
                        throw new AssertionError("Expected finalState['" + ns + "']['" + key
                                + "']=" + expectedVal + ", but key was absent (finalState=" + actual + ")");
                    }
                    Object actualVal = actualNs.get(key);
                    if (!valuesEqual(expectedVal, actualVal)) {
                        throw new AssertionError("Expected finalState['" + ns + "']['" + key
                                + "']=" + expectedVal + ", but got " + actualVal);
                    }
                }
            }
        }
    }

    private static boolean valuesEqual(Object expected, Object actual) {
        if (Objects.equals(expected, actual)) {
            return true;
        }
        if (expected instanceof Number en && actual instanceof Number an) {
            if (expected instanceof Double || expected instanceof Float || actual instanceof Double || actual instanceof Float) {
                return Double.compare(en.doubleValue(), an.doubleValue()) == 0;
            }
            if (expected instanceof BigDecimal eb && actual instanceof BigDecimal ab) {
                return eb.compareTo(ab) == 0;
            }
            return en.longValue() == an.longValue() && Double.compare(en.doubleValue(), an.doubleValue()) == 0;
        }
        return false;
    }

    public static final class Builder {
        private final Function<EvalSetCase, AgentRuntime> runtimeFactory;
        private LlmClient judgeClient;
        private ModelSpec judgeModel;
        private double defaultPassingScore = LlmJudgeGrader.DEFAULT_PASSING_SCORE;
        private int defaultJudgeVotes = LlmJudgeGrader.DEFAULT_VOTES;
        private double judgeTemperature = LlmJudgeGrader.DEFAULT_TEMPERATURE;
        private Duration judgeTimeout = LlmJudgeGrader.DEFAULT_TIMEOUT;
        private boolean skipLlmJudge = false;
        private boolean parallelTrials = false;
        private int maxConcurrency = 4;
        private String candidateLabel = "";
        private Path baseDir;
        private boolean allowExternalCassettePaths = false;
        private final List<TrajectoryGrader> extraGraders = new ArrayList<>();
        private final Map<String, Object> metadata = new LinkedHashMap<>();

        private Builder(Function<EvalSetCase, AgentRuntime> runtimeFactory) {
            this.runtimeFactory = Objects.requireNonNull(runtimeFactory, "runtimeFactory");
        }

        public Builder judge(LlmClient judgeClient, ModelSpec judgeModel) {
            this.judgeClient = Objects.requireNonNull(judgeClient, "judgeClient");
            this.judgeModel = Objects.requireNonNull(judgeModel, "judgeModel");
            return this;
        }

        public Builder defaultPassingScore(double passingScore) {
            if (Double.isNaN(passingScore) || passingScore < 0.0 || passingScore > 1.0) {
                throw new IllegalArgumentException("defaultPassingScore must be in [0.0, 1.0]: " + passingScore);
            }
            this.defaultPassingScore = passingScore;
            return this;
        }

        public Builder defaultJudgeVotes(int votes) {
            if (votes < 1 || votes % 2 == 0) {
                throw new IllegalArgumentException("defaultJudgeVotes must be an odd positive integer: " + votes);
            }
            this.defaultJudgeVotes = votes;
            return this;
        }

        public Builder judgeTemperature(double temperature) {
            this.judgeTemperature = temperature;
            return this;
        }

        public Builder judgeTimeout(Duration timeout) {
            Objects.requireNonNull(timeout, "timeout");
            if (timeout.isZero() || timeout.isNegative()) {
                throw new IllegalArgumentException("judgeTimeout must be positive");
            }
            this.judgeTimeout = timeout;
            return this;
        }

        public Builder skipLlmJudge(boolean skipLlmJudge) {
            this.skipLlmJudge = skipLlmJudge;
            return this;
        }

        public Builder parallelTrials(boolean parallelTrials) {
            this.parallelTrials = parallelTrials;
            return this;
        }

        public Builder maxConcurrency(int maxConcurrency) {
            if (maxConcurrency <= 0) {
                throw new IllegalArgumentException("maxConcurrency must be positive");
            }
            this.maxConcurrency = maxConcurrency;
            return this;
        }

        public Builder candidateLabel(String candidateLabel) {
            this.candidateLabel = candidateLabel == null ? "" : candidateLabel;
            return this;
        }

        public Builder baseDir(Path baseDir) {
            this.baseDir = baseDir;
            return this;
        }

        public Builder allowExternalCassettePaths(boolean allow) {
            this.allowExternalCassettePaths = allow;
            return this;
        }

        public Builder extraGrader(TrajectoryGrader grader) {
            this.extraGraders.add(Objects.requireNonNull(grader, "grader"));
            return this;
        }

        public Builder metadata(Map<String, Object> metadata) {
            this.metadata.clear();
            if (metadata != null) {
                this.metadata.putAll(metadata);
            }
            return this;
        }

        public EvalSetRunner build() {
            return new EvalSetRunner(this);
        }
    }
}
