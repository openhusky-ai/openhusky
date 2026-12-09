package dev.openhusky.eval;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import dev.openhusky.ai.transport.ProviderConfig;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Loads, validates, and serializes declarative {@link EvalSet} suites using a dedicated copy of
 * {@link ProviderConfig#sharedObjectMapper()} preserving explicit {@code null} state assertions.
 */
public final class EvalSetLoader {

    private static final ObjectMapper MAPPER = buildMapper();

    private EvalSetLoader() {}

    private static ObjectMapper buildMapper() {
        ObjectMapper mapper = ProviderConfig.sharedObjectMapper().copy();
        mapper.setSerializationInclusion(JsonInclude.Include.ALWAYS);
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        mapper.disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        return mapper;
    }

    static ObjectMapper mapper() {
        return MAPPER;
    }

    public static EvalSet fromJson(String json) {
        if (json == null || json.isBlank()) {
            throw new IllegalArgumentException("EvalSet JSON must not be blank");
        }
        try {
            JsonNode root = MAPPER.readTree(json);
            if (root == null || !root.isObject()) {
                throw new IllegalArgumentException("EvalSet JSON must be an object");
            }
            if (root.has("defaultTrials") && !root.get("defaultTrials").isNull()) {
                int rawDefaultTrials = root.get("defaultTrials").asInt(-1);
                if (rawDefaultTrials < 1) {
                    throw new IllegalArgumentException("EvalSet defaultTrials must be >= 1, got: " + rawDefaultTrials);
                }
            }
            EvalSet parsed = MAPPER.treeToValue(root, EvalSet.class);
            if (parsed == null) {
                throw new IllegalArgumentException("Decoded null EvalSet");
            }
            validate(parsed);
            return parsed;
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Failed to parse EvalSet JSON: " + e.getMessage(), e);
        }
    }

    public static EvalSet fromPath(Path path) {
        Objects.requireNonNull(path, "path");
        try {
            String json = Files.readString(path, StandardCharsets.UTF_8);
            return fromJson(json);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read EvalSet from " + path, e);
        }
    }

    public static EvalSet fromResource(String resourcePath) {
        ClassLoader cl = Thread.currentThread().getContextClassLoader();
        if (cl == null) {
            cl = EvalSetLoader.class.getClassLoader();
        }
        return fromResource(cl, resourcePath);
    }

    public static EvalSet fromResource(ClassLoader classLoader, String resourcePath) {
        Objects.requireNonNull(classLoader, "classLoader");
        if (resourcePath == null || resourcePath.isBlank()) {
            throw new IllegalArgumentException("resourcePath must not be blank");
        }
        String normalized = resourcePath.startsWith("/") ? resourcePath.substring(1) : resourcePath;
        try (InputStream is = classLoader.getResourceAsStream(normalized)) {
            if (is == null) {
                throw new IllegalArgumentException("EvalSet resource not found: " + resourcePath);
            }
            String json = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            return fromJson(json);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read EvalSet resource " + resourcePath, e);
        }
    }

    public static String toJson(EvalSet evalSet) {
        Objects.requireNonNull(evalSet, "evalSet");
        validate(evalSet);
        try {
            return MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(evalSet);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize EvalSet '" + evalSet.name() + "'", e);
        }
    }

    public static void writeToPath(Path path, EvalSet evalSet) {
        Objects.requireNonNull(path, "path");
        Objects.requireNonNull(evalSet, "evalSet");
        String json = toJson(evalSet);
        try {
            Path parent = path.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(path, json, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write EvalSet to " + path, e);
        }
    }

    public static void validate(EvalSet evalSet) {
        Objects.requireNonNull(evalSet, "evalSet");
        if (!EvalSet.CURRENT_SCHEMA_VERSION.equals(evalSet.schemaVersion())) {
            throw new IllegalArgumentException(
                    "Unsupported EvalSet schemaVersion '" + evalSet.schemaVersion()
                            + "', expected '" + EvalSet.CURRENT_SCHEMA_VERSION + "'");
        }
        if (evalSet.name() == null || evalSet.name().isBlank()) {
            throw new IllegalArgumentException("EvalSet name must not be blank");
        }
        if (evalSet.defaultTrials() < 1) {
            throw new IllegalArgumentException("EvalSet defaultTrials must be >= 1");
        }
        Set<String> seenIds = new HashSet<>();
        List<EvalSetCase> cases = evalSet.cases();
        for (int i = 0; i < cases.size(); i++) {
            EvalSetCase c = cases.get(i);
            if (c == null) {
                throw new IllegalArgumentException("EvalSet case at index " + i + " must not be null");
            }
            if (c.id() == null || c.id().isBlank()) {
                throw new IllegalArgumentException("EvalSet case at index " + i + " must have a non-blank id");
            }
            if (!seenIds.add(c.id())) {
                throw new IllegalArgumentException("Duplicate EvalSet case id: '" + c.id() + "'");
            }
            if (c.turns().isEmpty()) {
                throw new IllegalArgumentException("EvalSet case '" + c.id() + "' must have at least one turn");
            }
            for (int t = 0; t < c.turns().size(); t++) {
                EvalTurn turn = c.turns().get(t);
                if (turn == null || turn.userPrompt() == null || turn.userPrompt().isBlank()) {
                    throw new IllegalArgumentException(
                            "EvalSet case '" + c.id() + "' turn[" + t + "] must have a non-blank userPrompt");
                }
            }
            if (c.trials() != null && c.trials() < 1) {
                throw new IllegalArgumentException(
                        "EvalSet case '" + c.id() + "' trials must be >= 1, got: " + c.trials());
            }
            ReplayMode mode = c.effectiveReplayMode();
            if (mode != ReplayMode.LIVE && c.cassettePath() == null) {
                throw new IllegalArgumentException(
                        "EvalSet case '" + c.id() + "' uses replayMode=" + mode + " without a cassettePath");
            }

            EvalExpectation expect = c.expect();
            if (expect != null) {
                validateExpectation(c.id(), expect);
            }
        }
    }

    private static void validateExpectation(String caseId, EvalExpectation expect) {
        List<String> regexes = expect.requiredRegexes();
        for (int i = 0; i < regexes.size(); i++) {
            String pattern = regexes.get(i);
            if (pattern == null || pattern.isBlank()) {
                throw new IllegalArgumentException(
                        "EvalSet case '" + caseId + "' requiredRegexes[" + i + "] must not be blank");
            }
            try {
                Pattern.compile(pattern);
            } catch (PatternSyntaxException ex) {
                throw new IllegalArgumentException(
                        "EvalSet case '" + caseId + "' has invalid regex at requiredRegexes[" + i + "]: "
                                + pattern + " (" + ex.getDescription() + ")", ex);
            }
        }
        if (expect.minJudgeScore() != null) {
            double s = expect.minJudgeScore();
            if (Double.isNaN(s) || s < 0.0 || s > 1.0) {
                throw new IllegalArgumentException(
                        "EvalSet case '" + caseId + "' minJudgeScore must be in [0.0, 1.0]: " + s);
            }
        }
        if (expect.judgeVotes() != null) {
            int v = expect.judgeVotes();
            if (v < 1 || v % 2 == 0) {
                throw new IllegalArgumentException(
                        "EvalSet case '" + caseId + "' judgeVotes must be an odd positive integer: " + v);
            }
        }
        if (expect.maxSteps() != null && expect.maxSteps() < 0) {
            throw new IllegalArgumentException("EvalSet case '" + caseId + "' maxSteps must be >= 0");
        }
        if (expect.maxTotalTokens() != null && expect.maxTotalTokens() < 0) {
            throw new IllegalArgumentException("EvalSet case '" + caseId + "' maxTotalTokens must be >= 0");
        }
        if (expect.maxDurationMs() != null && expect.maxDurationMs() < 0L) {
            throw new IllegalArgumentException("EvalSet case '" + caseId + "' maxDurationMs must be >= 0");
        }
    }
}
