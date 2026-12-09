package dev.openhusky.ai.catalog;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.openhusky.ai.model.CostBreakdown;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.transport.ProviderConfig;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Thread-safe, offline registry of known {@link ModelSpec} metadata (context limits, capabilities,
 * pricing, and aliases) backed by {@value #DEFAULT_RESOURCE_PATH} with layered JSON overrides and
 * three-tier gateway/snapshot resolution.
 */
public final class ModelCatalog {

    public static final String DEFAULT_RESOURCE_PATH = "META-INF/openhusky/models.json";

    private static final int MAX_PREFIX_STRIP_ITERATIONS = 4;

    private static final List<String> KNOWN_SLASH_PREFIXES = List.of(
            "publishers/google/models/",
            "openrouter/",
            "litellm/",
            "openai/",
            "anthropic/",
            "google/",
            "gemini/",
            "vertex_ai/",
            "vertex/",
            "azure_ai/",
            "azure/",
            "bedrock/",
            "deepseek/",
            "qwen/",
            "dashscope/",
            "zhipu/",
            "zai/",
            "volcengine/",
            "ark/",
            "mistral/",
            "ollama/",
            "vllm/",
            "models/"
    );

    private static final List<String> KNOWN_DOT_PREFIXES = List.of(
            "us-gov.",
            "global.",
            "us.",
            "eu.",
            "ap.",
            "anthropic.",
            "openai.",
            "google.",
            "deepseek.",
            "mistral."
    );

    private static final List<String> KNOWN_ROUTE_SUFFIXES = List.of(
            ":free",
            ":beta",
            ":extended",
            ":thinking",
            ":nitro",
            ":floor",
            ":online"
    );

    private static final Pattern BEDROCK_VERSION_SUFFIX =
            Pattern.compile("-v\\d+:\\d+$", Pattern.CASE_INSENSITIVE);
    private static final Pattern ISO_DATE_SUFFIX =
            Pattern.compile("-\\d{4}-\\d{2}-\\d{2}$");
    private static final Pattern COMPACT_8_DATE_SUFFIX =
            Pattern.compile("-\\d{8}$");
    private static final Pattern COMPACT_6_DATE_SUFFIX =
            Pattern.compile("-\\d{6}$");
    private static final Pattern PREVIEW_EXP_DATE_SUFFIX =
            Pattern.compile("-(?:preview|exp)-\\d{2}-\\d{2}$", Pattern.CASE_INSENSITIVE);
    private static final Pattern LATEST_SUFFIX =
            Pattern.compile("-latest$", Pattern.CASE_INSENSITIVE);

    private static final class DefaultsHolder {
        static final CatalogSnapshot SNAPSHOT = loadBundledDefaults();

        private static CatalogSnapshot loadBundledDefaults() {
            ClassLoader cl = ModelCatalog.class.getClassLoader();
            try (InputStream in = cl != null
                    ? cl.getResourceAsStream(DEFAULT_RESOURCE_PATH)
                    : ClassLoader.getSystemResourceAsStream(DEFAULT_RESOURCE_PATH)) {
                if (in == null) {
                    throw new IllegalStateException(
                            "Built-in model catalog resource not found on classpath: " + DEFAULT_RESOURCE_PATH);
                }
                String json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                List<ParsedEntry> entries = parseAndValidateEntries(json);
                return CatalogSnapshot.EMPTY.merge(entries);
            } catch (IOException e) {
                throw new IllegalStateException(
                        "Failed to load built-in model catalog resource: " + DEFAULT_RESOURCE_PATH, e);
            }
        }
    }

    private record ParsedEntry(ModelSpec spec, List<String> aliases) {}

    private static final class CatalogSnapshot {
        static final CatalogSnapshot EMPTY = new CatalogSnapshot(
                Map.of(), Map.of(), Map.of(), Map.of(), Map.of());

        final Map<String, ModelSpec> models;
        final Map<String, String> aliasToTargetId;
        final Map<String, ModelSpec> lowercaseIdIndex;
        final Map<String, ModelSpec> aliasIndex;
        final Map<String, ModelSpec> undatedBaseIndex;

        private CatalogSnapshot(
                Map<String, ModelSpec> models,
                Map<String, String> aliasToTargetId,
                Map<String, ModelSpec> lowercaseIdIndex,
                Map<String, ModelSpec> aliasIndex,
                Map<String, ModelSpec> undatedBaseIndex
        ) {
            this.models = models;
            this.aliasToTargetId = aliasToTargetId;
            this.lowercaseIdIndex = lowercaseIdIndex;
            this.aliasIndex = aliasIndex;
            this.undatedBaseIndex = undatedBaseIndex;
        }

        CatalogSnapshot register(ModelSpec spec) {
            Map<String, ModelSpec> nextModels = new LinkedHashMap<>(models);
            nextModels.put(spec.id(), spec);
            return rebuild(nextModels, aliasToTargetId);
        }

        CatalogSnapshot merge(List<ParsedEntry> entries) {
            if (entries.isEmpty()) {
                return this;
            }
            Map<String, ModelSpec> nextModels = new LinkedHashMap<>(models);
            Map<String, String> nextAliases = new LinkedHashMap<>(aliasToTargetId);
            for (ParsedEntry entry : entries) {
                ModelSpec spec = entry.spec();
                nextModels.put(spec.id(), spec);
                for (String alias : entry.aliases()) {
                    nextAliases.put(alias.toLowerCase(Locale.ROOT), spec.id());
                }
            }
            return rebuild(nextModels, nextAliases);
        }

        private static CatalogSnapshot rebuild(
                Map<String, ModelSpec> orderedModels,
                Map<String, String> aliasTargets
        ) {
            Map<String, ModelSpec> immutableModels =
                    Collections.unmodifiableMap(new LinkedHashMap<>(orderedModels));
            Map<String, String> immutableAliasTargets =
                    Collections.unmodifiableMap(new LinkedHashMap<>(aliasTargets));

            Map<String, ModelSpec> lowerIdx = new HashMap<>(immutableModels.size() * 2);
            Map<String, ModelSpec> undatedIdx = new HashMap<>();

            for (ModelSpec spec : immutableModels.values()) {
                lowerIdx.put(spec.id().toLowerCase(Locale.ROOT), spec);
                String strippedBase = stripSnapshotSuffix(spec.id());
                if (!strippedBase.equals(spec.id()) && !strippedBase.isEmpty()) {
                    String baseKey = strippedBase.toLowerCase(Locale.ROOT);
                    ModelSpec existing = undatedIdx.get(baseKey);
                    if (existing == null || existing.id().compareTo(spec.id()) <= 0) {
                        undatedIdx.put(baseKey, spec);
                    }
                }
            }

            Map<String, ModelSpec> resolvedAliases = new HashMap<>(immutableAliasTargets.size() * 2);
            for (Map.Entry<String, String> entry : immutableAliasTargets.entrySet()) {
                ModelSpec target = immutableModels.get(entry.getValue());
                if (target != null) {
                    resolvedAliases.put(entry.getKey(), target);
                }
            }

            return new CatalogSnapshot(
                    immutableModels,
                    immutableAliasTargets,
                    Collections.unmodifiableMap(lowerIdx),
                    Collections.unmodifiableMap(resolvedAliases),
                    Collections.unmodifiableMap(undatedIdx)
            );
        }
    }

    private final ReentrantLock writeLock = new ReentrantLock();
    private volatile CatalogSnapshot snapshot;

    private ModelCatalog(CatalogSnapshot initialSnapshot) {
        this.snapshot = initialSnapshot;
    }

    /**
     * Returns a thread-safe catalog pre-populated from {@value #DEFAULT_RESOURCE_PATH}.
     * Per-instance mutations via {@link #register(ModelSpec)} or {@link #mergeFromJson} never
     * affect subsequent calls to {@link #defaults()}.
     */
    public static ModelCatalog defaults() {
        return new ModelCatalog(DefaultsHolder.SNAPSHOT);
    }

    /**
     * Returns an empty thread-safe catalog.
     */
    public static ModelCatalog empty() {
        return new ModelCatalog(CatalogSnapshot.EMPTY);
    }

    public static ModelCatalog fromJson(String json) {
        Objects.requireNonNull(json, "json");
        List<ParsedEntry> entries = parseAndValidateEntries(json);
        return new ModelCatalog(CatalogSnapshot.EMPTY.merge(entries));
    }

    public static ModelCatalog fromJson(InputStream in) throws IOException {
        Objects.requireNonNull(in, "in");
        String json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        return fromJson(json);
    }

    public static ModelCatalog fromJson(Path path) throws IOException {
        Objects.requireNonNull(path, "path");
        String json = Files.readString(path, StandardCharsets.UTF_8);
        return fromJson(json);
    }

    /**
     * Atomically validates and upserts all models and aliases from JSON into this catalog.
     * Malformed JSON or invalid model fields throw {@link IllegalArgumentException} without
     * mutating existing catalog entries.
     */
    public ModelCatalog mergeFromJson(String json) {
        Objects.requireNonNull(json, "json");
        List<ParsedEntry> entries = parseAndValidateEntries(json);
        writeLock.lock();
        try {
            this.snapshot = this.snapshot.merge(entries);
        } finally {
            writeLock.unlock();
        }
        return this;
    }

    public ModelCatalog mergeFromJson(InputStream in) throws IOException {
        Objects.requireNonNull(in, "in");
        String json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        return mergeFromJson(json);
    }

    public ModelCatalog mergeFromJson(Path path) throws IOException {
        Objects.requireNonNull(path, "path");
        String json = Files.readString(path, StandardCharsets.UTF_8);
        return mergeFromJson(json);
    }

    /**
     * Resolves a model ID using three-tier smart lookup:
     * <ol>
     *   <li>Exact registered ID, case-insensitive ID, or registered alias (highest priority).</li>
     *   <li>Strip known gateway / cloud / regional prefixes and route/version suffixes, then retry Tier 1.</li>
     *   <li>Strip snapshot date / preview / {@code -latest} suffixes, then retry Tier 1 or undated base index.</li>
     * </ol>
     */
    public Optional<ModelSpec> find(String modelId) {
        if (modelId == null || modelId.isBlank()) {
            return Optional.empty();
        }
        String trimmed = modelId.trim();
        CatalogSnapshot snap = this.snapshot;

        // Tier 1: Exact, case-insensitive ID, or explicit alias
        ModelSpec hit = findExactOrAlias(snap, trimmed);
        if (hit != null) {
            return Optional.of(hit);
        }

        // Tier 2: Strip known gateway/cloud/regional prefixes & route suffixes
        String stripped = stripRoutingPrefixesAndSuffixes(trimmed);
        if (!stripped.equals(trimmed) && !stripped.isEmpty()) {
            hit = findExactOrAlias(snap, stripped);
            if (hit != null) {
                return Optional.of(hit);
            }
        }

        // Tier 3: Strip snapshot date / preview / -latest suffix & undated base fallback
        String candidate = stripped.isEmpty() ? trimmed : stripped;
        String base = stripSnapshotSuffix(candidate);
        if (!base.equals(candidate) && !base.isEmpty()) {
            hit = findExactOrAlias(snap, base);
            if (hit != null) {
                return Optional.of(hit);
            }
        }
        if (!base.isEmpty()) {
            hit = snap.undatedBaseIndex.get(base.toLowerCase(Locale.ROOT));
            if (hit != null) {
                return Optional.of(hit);
            }
        }
        return Optional.empty();
    }

    public ModelSpec require(String modelId) {
        return find(modelId).orElseThrow(() -> new IllegalArgumentException("Unknown model in catalog: " + modelId));
    }

    public void register(ModelSpec spec) {
        Objects.requireNonNull(spec, "spec");
        writeLock.lock();
        try {
            this.snapshot = this.snapshot.register(spec);
        } finally {
            writeLock.unlock();
        }
    }

    public Collection<ModelSpec> all() {
        return List.copyOf(snapshot.models.values());
    }

    public CostBreakdown calculateCost(ModelSpec spec, TokenUsage usage) {
        return spec == null ? CostBreakdown.ZERO : CostBreakdown.calculate(spec.pricing(), usage);
    }

    public CostBreakdown calculateCost(String modelId, TokenUsage usage) {
        return find(modelId).map(spec -> calculateCost(spec, usage)).orElse(CostBreakdown.ZERO);
    }

    private static ModelSpec findExactOrAlias(CatalogSnapshot snap, String candidate) {
        ModelSpec exact = snap.models.get(candidate);
        if (exact != null) {
            return exact;
        }
        String lower = candidate.toLowerCase(Locale.ROOT);
        ModelSpec ci = snap.lowercaseIdIndex.get(lower);
        if (ci != null) {
            return ci;
        }
        return snap.aliasIndex.get(lower);
    }

    private static String stripRoutingPrefixesAndSuffixes(String raw) {
        String current = raw;
        for (int iter = 0; iter < MAX_PREFIX_STRIP_ITERATIONS; iter++) {
            String next = stripOnce(current);
            if (next.equals(current)) {
                break;
            }
            current = next;
        }
        return current;
    }

    private static String stripOnce(String value) {
        if (value.isEmpty()) {
            return value;
        }
        String lower = value.toLowerCase(Locale.ROOT);

        // Strip known route suffixes (:free, :thinking, etc.)
        for (String suffix : KNOWN_ROUTE_SUFFIXES) {
            if (lower.endsWith(suffix) && value.length() > suffix.length()) {
                return value.substring(0, value.length() - suffix.length());
            }
        }
        // Strip Bedrock version suffix (-v1:0, -v2:0, ...)
        Matcher bedrockMatcher = BEDROCK_VERSION_SUFFIX.matcher(value);
        if (bedrockMatcher.find() && bedrockMatcher.start() > 0) {
            return value.substring(0, bedrockMatcher.start());
        }
        // Strip known slash prefixes
        for (String prefix : KNOWN_SLASH_PREFIXES) {
            if (lower.startsWith(prefix) && value.length() > prefix.length()) {
                return value.substring(prefix.length());
            }
        }
        // Strip known regional/provider dot prefixes
        for (String prefix : KNOWN_DOT_PREFIXES) {
            if (lower.startsWith(prefix) && value.length() > prefix.length()) {
                return value.substring(prefix.length());
            }
        }
        return value;
    }

    private static String stripSnapshotSuffix(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        String current = value;
        current = stripPattern(current, PREVIEW_EXP_DATE_SUFFIX);
        current = stripPattern(current, ISO_DATE_SUFFIX);
        current = stripPattern(current, COMPACT_8_DATE_SUFFIX);
        current = stripPattern(current, COMPACT_6_DATE_SUFFIX);
        current = stripPattern(current, LATEST_SUFFIX);
        return current;
    }

    private static String stripPattern(String value, Pattern pattern) {
        Matcher m = pattern.matcher(value);
        if (m.find() && m.start() > 0) {
            return value.substring(0, m.start());
        }
        return value;
    }

    private static List<ParsedEntry> parseAndValidateEntries(String json) {
        if (json.isBlank()) {
            throw new IllegalArgumentException("Model catalog JSON must not be blank");
        }
        ObjectMapper mapper = ProviderConfig.sharedObjectMapper();
        JsonNode root;
        try {
            root = mapper.readTree(json);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Invalid model catalog JSON: " + e.getOriginalMessage(), e);
        }
        if (root == null || root.isNull()) {
            throw new IllegalArgumentException("Model catalog JSON must not be null");
        }

        JsonNode modelsArray;
        if (root.isArray()) {
            modelsArray = root;
        } else if (root.isObject()) {
            if (root.has("schemaVersion")) {
                JsonNode ver = root.get("schemaVersion");
                if (!ver.isIntegralNumber() || ver.asInt() < 1) {
                    throw new IllegalArgumentException("Model catalog schemaVersion must be a positive integer");
                }
            }
            modelsArray = root.get("models");
            if (modelsArray == null || !modelsArray.isArray()) {
                throw new IllegalArgumentException("Model catalog JSON object must contain a 'models' array");
            }
        } else {
            throw new IllegalArgumentException(
                    "Model catalog JSON must be an object with 'models' array or a JSON array");
        }

        List<ParsedEntry> entries = new ArrayList<>(modelsArray.size());
        for (int i = 0; i < modelsArray.size(); i++) {
            JsonNode item = modelsArray.get(i);
            entries.add(parseEntry(item, i));
        }
        return entries;
    }

    private static ParsedEntry parseEntry(JsonNode item, int index) {
        if (item == null || !item.isObject()) {
            throw new IllegalArgumentException("Model entry at index " + index + " must be a JSON object");
        }
        String id = requireNonBlankString(item, "id", index);
        String provider = optionalString(item, "provider", "custom");
        ModelSpec.Protocol protocol = parseProtocol(item.get("protocol"), index);
        int contextWindow = requirePositiveInt(item, "contextWindow", index);
        int maxOutputTokens = requirePositiveInt(item, "maxOutputTokens", index);
        ModelSpec.Capabilities capabilities = parseCapabilities(item.get("capabilities"), index);
        ModelSpec.Pricing pricing = parsePricing(item.get("pricing"), index);

        List<String> aliases = parseAliases(item.get("aliases"), index);
        ModelSpec spec = new ModelSpec(
                id, provider, protocol, contextWindow, maxOutputTokens, capabilities, pricing);
        return new ParsedEntry(spec, aliases);
    }

    private static String requireNonBlankString(JsonNode obj, String field, int index) {
        JsonNode node = obj.get(field);
        if (node == null || !node.isTextual() || node.asText().isBlank()) {
            throw new IllegalArgumentException(
                    "Model entry at index " + index + " requires non-blank string field '" + field + "'");
        }
        return node.asText().trim();
    }

    private static String optionalString(JsonNode obj, String field, String fallback) {
        JsonNode node = obj.get(field);
        if (node == null || node.isNull()) {
            return fallback;
        }
        if (!node.isTextual()) {
            throw new IllegalArgumentException(
                    "Model entry field '" + field + "' must be a string");
        }
        String trimmed = node.asText().trim();
        return trimmed.isEmpty() ? fallback : trimmed;
    }

    private static ModelSpec.Protocol parseProtocol(JsonNode node, int index) {
        if (node == null || node.isNull()) {
            return ModelSpec.Protocol.CUSTOM;
        }
        if (!node.isTextual() || node.asText().isBlank()) {
            throw new IllegalArgumentException(
                    "Model entry at index " + index + " has invalid 'protocol' field");
        }
        String raw = node.asText().trim().toUpperCase(Locale.ROOT);
        try {
            return ModelSpec.Protocol.valueOf(raw);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "Model entry at index " + index + " has unknown protocol: " + node.asText(), e);
        }
    }

    private static int requirePositiveInt(JsonNode obj, String field, int index) {
        JsonNode node = obj.get(field);
        if (node == null || !node.isIntegralNumber() || node.asInt() <= 0) {
            throw new IllegalArgumentException(
                    "Model entry at index " + index + " requires positive integer field '" + field + "'");
        }
        return node.asInt();
    }

    private static ModelSpec.Capabilities parseCapabilities(JsonNode node, int index) {
        if (node == null || node.isNull()) {
            return ModelSpec.Capabilities.standard();
        }
        if (!node.isObject()) {
            throw new IllegalArgumentException(
                    "Model entry at index " + index + " field 'capabilities' must be a JSON object");
        }
        boolean toolCalling = booleanField(node, "toolCalling", true, index);
        boolean thinking = booleanField(node, "thinking", false, index);
        boolean vision = booleanField(node, "vision", true, index);
        boolean promptCaching = booleanField(node, "promptCaching", false, index);
        return new ModelSpec.Capabilities(toolCalling, thinking, vision, promptCaching);
    }

    private static boolean booleanField(JsonNode obj, String field, boolean defaultVal, int index) {
        JsonNode node = obj.get(field);
        if (node == null || node.isNull()) {
            return defaultVal;
        }
        if (!node.isBoolean()) {
            throw new IllegalArgumentException(
                    "Model entry at index " + index + " capabilities." + field + " must be a boolean");
        }
        return node.asBoolean();
    }

    private static ModelSpec.Pricing parsePricing(JsonNode node, int index) {
        if (node == null || node.isNull()) {
            return ModelSpec.Pricing.ZERO;
        }
        if (!node.isObject()) {
            throw new IllegalArgumentException(
                    "Model entry at index " + index + " field 'pricing' must be a JSON object");
        }
        double input = nonNegativeDouble(node, "inputPerMillionUsd", index);
        double output = nonNegativeDouble(node, "outputPerMillionUsd", index);
        double cacheRead = nonNegativeDouble(node, "cacheReadPerMillionUsd", index);
        double cacheWrite = nonNegativeDouble(node, "cacheWritePerMillionUsd", index);
        return new ModelSpec.Pricing(input, output, cacheRead, cacheWrite);
    }

    private static double nonNegativeDouble(JsonNode obj, String field, int index) {
        JsonNode node = obj.get(field);
        if (node == null || node.isNull()) {
            return 0.0;
        }
        if (!node.isNumber()) {
            throw new IllegalArgumentException(
                    "Model entry at index " + index + " pricing." + field + " must be a number");
        }
        double val = node.asDouble();
        if (Double.isNaN(val) || Double.isInfinite(val) || val < 0.0) {
            throw new IllegalArgumentException(
                    "Model entry at index " + index + " pricing." + field + " must be finite and >= 0");
        }
        return val;
    }

    private static List<String> parseAliases(JsonNode node, int index) {
        if (node == null || node.isNull()) {
            return List.of();
        }
        if (!node.isArray()) {
            throw new IllegalArgumentException(
                    "Model entry at index " + index + " field 'aliases' must be a JSON array");
        }
        List<String> aliases = new ArrayList<>(node.size());
        for (JsonNode elem : node) {
            if (!elem.isTextual() || elem.asText().isBlank()) {
                throw new IllegalArgumentException(
                        "Model entry at index " + index + " contains invalid alias value");
            }
            aliases.add(elem.asText().trim());
        }
        return List.copyOf(aliases);
    }
}
