package dev.openhusky.eval;

import dev.openhusky.ai.util.HuskyExecutors;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Lightweight zero-dependency evaluation runner executing each {@link EvalCase} for {@code k} trials
 * and computing {@code pass@k} (at least 1 trial passed), {@code pass^k} (all {@code k} trials passed),
 * pass rate, average score, and per-trial diagnostics.
 */
public final class EvalRunner {

    private final boolean parallelTrials;

    public EvalRunner() {
        this(false);
    }

    private EvalRunner(boolean parallelTrials) {
        this.parallelTrials = parallelTrials;
    }

    public static EvalRunner sequential() {
        return new EvalRunner(false);
    }

    public static EvalRunner parallel() {
        return new EvalRunner(true);
    }

    public EvalCaseReport run(EvalCase evalCase, int k) {
        Objects.requireNonNull(evalCase, "evalCase");
        if (k <= 0) {
            throw new IllegalArgumentException("k must be positive");
        }
        List<TrialResult> results = parallelTrials && k > 1
                ? runTrialsParallel(evalCase, k)
                : runTrialsSequential(evalCase, k);

        int passed = 0;
        double scoreSum = 0.0;
        for (TrialResult tr : results) {
            if (tr.passed()) {
                passed++;
            }
            scoreSum += tr.grade().score();
        }
        boolean passAtK = passed >= 1;
        boolean passPowerK = passed == k;
        double passRate = (double) passed / k;
        double avgScore = scoreSum / k;

        return new EvalCaseReport(
                evalCase.id(),
                k,
                passed,
                passAtK,
                passPowerK,
                passRate,
                avgScore,
                results
        );
    }

    public EvalSuiteReport runSuite(List<EvalCase> cases, int k) {
        Objects.requireNonNull(cases, "cases");
        List<EvalCaseReport> reports = new ArrayList<>(cases.size());
        for (EvalCase evalCase : cases) {
            reports.add(run(evalCase, k));
        }
        return new EvalSuiteReport(reports);
    }

    private List<TrialResult> runTrialsSequential(EvalCase evalCase, int k) {
        List<TrialResult> results = new ArrayList<>(k);
        for (int i = 1; i <= k; i++) {
            results.add(executeTrial(evalCase, i));
        }
        return results;
    }

    private List<TrialResult> runTrialsParallel(EvalCase evalCase, int k) {
        ExecutorService executor = HuskyExecutors.newVirtualOrCachedExecutor();
        try {
            List<Callable<TrialResult>> tasks = new ArrayList<>(k);
            for (int i = 1; i <= k; i++) {
                final int trialIdx = i;
                tasks.add(() -> executeTrial(evalCase, trialIdx));
            }
            List<Future<TrialResult>> futures = executor.invokeAll(tasks);
            List<TrialResult> results = new ArrayList<>(k);
            for (int i = 0; i < futures.size(); i++) {
                try {
                    results.add(futures.get(i).get());
                } catch (Exception e) {
                    results.add(new TrialResult(i + 1, null, GradeResult.fail(e.getMessage()), 0L, e.toString()));
                }
            }
            return results;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while running parallel eval trials", ie);
        } finally {
            HuskyExecutors.close(executor);
        }
    }

    private static TrialResult executeTrial(EvalCase evalCase, int trialIndex) {
        long startNanos = System.nanoTime();
        try {
            TrajectoryCassette cassette = evalCase.trialRunner().apply(trialIndex);
            if (cassette == null) {
                long durationMs = elapsedMillis(startNanos);
                return new TrialResult(trialIndex, null, GradeResult.fail("Trial runner returned null cassette"),
                        durationMs, "Null cassette");
            }
            GradeResult grade = evalCase.grader().grade(cassette);
            long durationMs = elapsedMillis(startNanos);
            return new TrialResult(trialIndex, cassette, grade, durationMs, null);
        } catch (Throwable t) {
            long durationMs = elapsedMillis(startNanos);
            String err = t.getClass().getSimpleName() + ": " + (t.getMessage() != null ? t.getMessage() : "");
            return new TrialResult(trialIndex, null, GradeResult.fail(err), durationMs, err);
        }
    }

    private static long elapsedMillis(long startNanos) {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
    }
}
