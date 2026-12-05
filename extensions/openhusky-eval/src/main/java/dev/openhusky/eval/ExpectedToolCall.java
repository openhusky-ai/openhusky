package dev.openhusky.eval;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;

/**
 * Expected tool call specification for {@link TrajectoryAssertions#assertToolTrajectory}.
 * When {@code expectedArgsJson} is {@code null}, any arguments match for {@code toolName}.
 */
public record ExpectedToolCall(
        String toolName,
        String expectedArgsJson,
        Set<String> ignoredArgPaths
) {
    public ExpectedToolCall {
        toolName = Objects.requireNonNull(toolName, "toolName");
        ignoredArgPaths = ignoredArgPaths == null ? Set.of() : Set.copyOf(ignoredArgPaths);
    }

    public static ExpectedToolCall of(String toolName) {
        return new ExpectedToolCall(toolName, null, Set.of());
    }

    public static ExpectedToolCall of(String toolName, String expectedArgsJson) {
        return new ExpectedToolCall(toolName, expectedArgsJson, Set.of());
    }

    public static ExpectedToolCall of(String toolName, String expectedArgsJson, String... ignoredArgPaths) {
        Set<String> ignored = new LinkedHashSet<>();
        if (ignoredArgPaths != null) {
            ignored.addAll(Arrays.asList(ignoredArgPaths));
        }
        return new ExpectedToolCall(toolName, expectedArgsJson, ignored);
    }

    boolean matches(RecordedToolCall actual, Set<String> globalIgnoredPaths) {
        if (!toolName.equals(actual.toolName())) {
            return false;
        }
        if (expectedArgsJson == null) {
            return true;
        }
        Set<String> combinedIgnored = new LinkedHashSet<>();
        if (globalIgnoredPaths != null) {
            combinedIgnored.addAll(globalIgnoredPaths);
        }
        combinedIgnored.addAll(ignoredArgPaths);
        String actualSource = actual.effectiveArgumentsJson() != null
                ? actual.effectiveArgumentsJson()
                : actual.rawArgumentsJson();
        String expectedCanonical = CanonicalJson.canonicalize(expectedArgsJson, combinedIgnored);
        String actualCanonical = CanonicalJson.canonicalize(actualSource, combinedIgnored);
        return expectedCanonical.equals(actualCanonical);
    }
}
