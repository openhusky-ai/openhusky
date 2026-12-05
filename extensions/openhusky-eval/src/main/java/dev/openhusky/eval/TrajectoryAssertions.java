package dev.openhusky.eval;

import dev.openhusky.core.runtime.RunTerminationReason;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Lightweight, zero-dependency deterministic trajectory assertions throwing standard
 * {@link AssertionError} on mismatch.
 */
public final class TrajectoryAssertions {

    private TrajectoryAssertions() {}

    public static void assertToolTrajectory(
            TrajectoryCassette cassette,
            ToolMatchMode mode,
            ExpectedToolCall... expectedCalls
    ) {
        assertToolTrajectory(cassette, mode, Set.of(), Arrays.asList(expectedCalls));
    }

    public static void assertToolTrajectory(
            TrajectoryCassette cassette,
            ToolMatchMode mode,
            Set<String> ignoredArgPaths,
            List<ExpectedToolCall> expectedCalls
    ) {
        Objects.requireNonNull(cassette, "cassette");
        Objects.requireNonNull(mode, "mode");
        Objects.requireNonNull(expectedCalls, "expectedCalls");
        Set<String> ignored = ignoredArgPaths == null ? Set.of() : ignoredArgPaths;
        List<RecordedToolCall> actual = cassette.toolCalls();

        if (mode == ToolMatchMode.EXACT) {
            if (actual.size() != expectedCalls.size()) {
                throw new AssertionError("EXACT tool trajectory length mismatch: expected "
                        + expectedCalls.size() + " call(s) " + summarizeExpected(expectedCalls)
                        + ", but got " + actual.size() + " call(s) " + summarizeActual(actual));
            }
            for (int i = 0; i < expectedCalls.size(); i++) {
                if (!expectedCalls.get(i).matches(actual.get(i), ignored)) {
                    throw new AssertionError("EXACT tool trajectory mismatch at index " + i
                            + ": expected " + expectedCalls.get(i)
                            + ", but got " + formatActual(actual.get(i)));
                }
            }
        } else if (mode == ToolMatchMode.IN_ORDER) {
            int expectedIdx = 0;
            for (RecordedToolCall call : actual) {
                if (expectedIdx < expectedCalls.size() && expectedCalls.get(expectedIdx).matches(call, ignored)) {
                    expectedIdx++;
                }
            }
            if (expectedIdx < expectedCalls.size()) {
                throw new AssertionError("IN_ORDER tool trajectory mismatch: missing expected call #"
                        + expectedIdx + " (" + expectedCalls.get(expectedIdx) + ") in actual sequence "
                        + summarizeActual(actual));
            }
        } else if (mode == ToolMatchMode.ANY_ORDER) {
            if (actual.size() != expectedCalls.size()) {
                throw new AssertionError("ANY_ORDER tool trajectory size mismatch: expected "
                        + expectedCalls.size() + " call(s) " + summarizeExpected(expectedCalls)
                        + ", but got " + actual.size() + " call(s) " + summarizeActual(actual));
            }
            boolean[] matched = new boolean[actual.size()];
            for (int i = 0; i < expectedCalls.size(); i++) {
                ExpectedToolCall exp = expectedCalls.get(i);
                boolean found = false;
                for (int j = 0; j < actual.size(); j++) {
                    if (!matched[j] && exp.matches(actual.get(j), ignored)) {
                        matched[j] = true;
                        found = true;
                        break;
                    }
                }
                if (!found) {
                    throw new AssertionError("ANY_ORDER tool trajectory mismatch: no unmatched actual call satisfied "
                            + exp + " in " + summarizeActual(actual));
                }
            }
        } else {
            throw new IllegalStateException("Unhandled ToolMatchMode: " + mode);
        }
    }

    public static void assertNeverCalled(TrajectoryCassette cassette, String... forbiddenToolNames) {
        Objects.requireNonNull(cassette, "cassette");
        if (forbiddenToolNames == null || forbiddenToolNames.length == 0) {
            return;
        }
        Set<String> forbidden = Set.of(forbiddenToolNames);
        for (RecordedToolCall call : cassette.toolCalls()) {
            if (forbidden.contains(call.toolName())) {
                throw new AssertionError("Forbidden tool '" + call.toolName()
                        + "' was invoked (callId=" + call.toolCallId()
                        + ", args=" + call.rawArgumentsJson() + ")");
            }
        }
    }

    public static void assertTerminationReason(TrajectoryCassette cassette, RunTerminationReason expected) {
        Objects.requireNonNull(cassette, "cassette");
        Objects.requireNonNull(expected, "expected");
        if (cassette.terminationReason() != expected) {
            throw new AssertionError("Expected terminationReason=" + expected
                    + ", but got " + cassette.terminationReason());
        }
    }

    public static void assertMaxSteps(TrajectoryCassette cassette, int maxSteps) {
        Objects.requireNonNull(cassette, "cassette");
        int actual = cassette.steps().size();
        if (actual > maxSteps) {
            throw new AssertionError("Expected at most " + maxSteps + " step(s), but executed " + actual);
        }
    }

    public static void assertMaxTotalTokens(TrajectoryCassette cassette, int maxTotalTokens) {
        Objects.requireNonNull(cassette, "cassette");
        int actual = cassette.totalUsage().totalTokens();
        if (actual > maxTotalTokens) {
            throw new AssertionError("Expected at most " + maxTotalTokens + " total tokens, but used " + actual);
        }
    }

    public static void assertFinalStateContains(
            TrajectoryCassette cassette,
            String namespace,
            String key,
            Object expectedValue
    ) {
        Objects.requireNonNull(cassette, "cassette");
        Objects.requireNonNull(key, "key");
        String ns = (namespace == null || namespace.isBlank()) ? "default" : namespace;
        Map<String, Object> nsMap = cassette.finalState().get(ns);
        if (nsMap == null || !nsMap.containsKey(key)) {
            throw new AssertionError("Expected finalState['" + ns + "']['" + key + "']=" + expectedValue
                    + ", but key was absent (finalState=" + cassette.finalState() + ")");
        }
        Object actualValue = nsMap.get(key);
        if (!Objects.equals(expectedValue, actualValue)) {
            throw new AssertionError("Expected finalState['" + ns + "']['" + key + "']=" + expectedValue
                    + ", but got " + actualValue);
        }
    }

    private static List<String> summarizeExpected(List<ExpectedToolCall> expected) {
        List<String> out = new ArrayList<>(expected.size());
        for (ExpectedToolCall e : expected) {
            out.add(e.toolName() + (e.expectedArgsJson() != null ? "(" + e.expectedArgsJson() + ")" : "(*)"));
        }
        return out;
    }

    private static List<String> summarizeActual(List<RecordedToolCall> actual) {
        List<String> out = new ArrayList<>(actual.size());
        for (RecordedToolCall c : actual) {
            out.add(formatActual(c));
        }
        return out;
    }

    private static String formatActual(RecordedToolCall c) {
        return c.toolName() + "(" + c.canonicalArgumentsJson() + ")";
    }
}
