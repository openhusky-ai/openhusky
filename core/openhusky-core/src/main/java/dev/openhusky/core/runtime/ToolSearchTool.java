package dev.openhusky.core.runtime;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.durable.ToolRecoveryPolicy;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolDiscoveryConfig;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolResult;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Internal step-private synthesized {@code search_tools} meta-tool (RFC-032 §2-§3).
 *
 * <p>Uses {@link ToolExecutionMode#SEQUENTIAL}, {@link #readOnly()} {@code == false}, and explicit
 * {@link ToolRecoveryPolicy#AUTO_RETRY} because it writes advisory discovery state patches without
 * external side effects.</p>
 */
final class ToolSearchTool implements AgentTool {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();
    private static final ToolSpec DEFAULT_SPEC = buildSpec(
            ToolDiscoveryConfig.DEFAULT_SEARCH_LIMIT, ToolDiscoveryConfig.MAX_SEARCH_LIMIT);
    private final ToolSpec spec;

    private final ToolDiscoveryConfig config;
    private final List<ToolDiscoveryIndex.Candidate> frozenCandidates;
    private final String scopeFingerprint;
    private final Supplier<AgentSession.PolicyState> policyStateSupplier;

    ToolSearchTool(ToolDiscoveryConfig config,
                   List<ToolDiscoveryIndex.Candidate> frozenCandidates,
                   String scopeFingerprint,
                   Supplier<AgentSession.PolicyState> policyStateSupplier) {
        this.config = config;
        this.spec = config.defaultLimit() == ToolDiscoveryConfig.DEFAULT_SEARCH_LIMIT
                && config.maxLimit() == ToolDiscoveryConfig.MAX_SEARCH_LIMIT
                ? DEFAULT_SPEC : buildSpec(config.defaultLimit(), config.maxLimit());
        this.frozenCandidates = List.copyOf(frozenCandidates);
        this.scopeFingerprint = scopeFingerprint;
        this.policyStateSupplier = policyStateSupplier;
    }

    private static ToolSpec buildSpec(int defaultLimit, int maxLimit) {
        ObjectNode schema = MAPPER.createObjectNode();
        schema.put("type", "object");
        schema.put("additionalProperties", false);
        ObjectNode props = schema.putObject("properties");

        ObjectNode query = props.putObject("query");
        query.put("type", "string");
        query.put("description",
                "Search keywords (1-256 Unicode code points) matching tool names, groups, or descriptions. "
                        + "Provide either query or names, not both.");

        ObjectNode names = props.putObject("names");
        names.put("type", "array");
        names.putObject("items").put("type", "string");
        names.put("description",
                "Exact tool names (1-32 non-blank entries) to load directly. "
                        + "Provide either names or query, not both; do not combine with limit.");

        ObjectNode limit = props.putObject("limit");
        limit.put("type", "integer");
        limit.put("description",
                "Maximum number of matches for query search (default %d, max %d). Not allowed with names."
                        .formatted(defaultLimit, maxLimit));

        return new ToolSpec(
                ToolDiscoveryConfig.SEARCH_TOOL_NAME,
                "Search and load on-demand tool schemas for use in the next step. "
                        + "Does not execute business tools.",
                schema
        );
    }

    @Override
    public ToolSpec spec() {
        return spec;
    }

    @Override
    public ToolExecutionMode executionMode() {
        return ToolExecutionMode.SEQUENTIAL;
    }

    @Override
    public boolean readOnly() {
        return false;
    }

    @Override
    public ToolRecoveryPolicy recoveryPolicy() {
        return ToolRecoveryPolicy.AUTO_RETRY;
    }

    @Override
    public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
        // Re-check search_tools permission against the live effective policy supplier.
        PermissionPolicy currentPolicy = resolveCurrentPolicy();
        if (currentPolicy != null
                && ToolInvocationRunner.evaluatePermission(currentPolicy, this) != PermissionPolicy.Decision.ALLOW) {
            return ToolResult.error("Permission denied for tool: " + ToolDiscoveryConfig.SEARCH_TOOL_NAME);
        }

        // Strict argument validation (RFC-032 §3): reject unknown fields, explicit nulls, wrong types, etc.
        ParsedRequest req;
        try {
            req = parseArguments(arguments, config);
        } catch (IllegalArgumentException ex) {
            return ToolResult.error(ex.getMessage());
        }

        // Re-filter frozen candidates against current effective policy so newly denied tools never leak.
        List<ToolDiscoveryIndex.Candidate> allowedCandidates = new ArrayList<>(frozenCandidates.size());
        Map<String, AgentTool> allowedByName = new LinkedHashMap<>(frozenCandidates.size());
        for (int i = 0, n = frozenCandidates.size(); i < n; i++) {
            ToolDiscoveryIndex.Candidate c = frozenCandidates.get(i);
            if (currentPolicy == null
                    || ToolInvocationRunner.evaluatePermission(currentPolicy, c.tool()) != PermissionPolicy.Decision.DENY) {
                allowedCandidates.add(c);
                allowedByName.put(c.name(), c.tool());
            }
        }

        // Read current active slot from live projected state (supports multiple sequential searches per batch).
        Map<String, Map<String, Object>> liveState = context != null ? context.state() : Map.of();
        List<String> storedNames = ToolDiscoveryState.readActiveNames(liveState, scopeFingerprint);
        List<String> effectiveOldNames = new ArrayList<>(storedNames.size());
        for (int i = 0, n = storedNames.size(); i < n; i++) {
            String name = storedNames.get(i);
            if (allowedByName.containsKey(name)) {
                effectiveOldNames.add(name);
            }
        }

        // Per-call lazy ToolSpec UTF-8 byte cache: NEVER serialize unselected tools.
        Map<String, Integer> specBytesCache = new HashMap<>();
        AdmissionResult oldActive = admitWithinBudget(effectiveOldNames, allowedByName, config, specBytesCache);
        Set<String> oldActiveSet = new LinkedHashSet<>(oldActive.admittedNames());

        // Match via query (BM25) or names (exact match, input order).
        List<String> matchedNames;
        if (req.query != null) {
            matchedNames = ToolDiscoveryIndex.search(allowedCandidates, req.query, req.limit);
        } else {
            matchedNames = new ArrayList<>(req.names.size());
            for (int i = 0, n = req.names.size(); i < n; i++) {
                String requested = req.names.get(i);
                if (allowedByName.containsKey(requested)) {
                    matchedNames.add(requested);
                }
            }
        }

        if (matchedNames.isEmpty()) {
            Map<String, Object> details = buildDetails(0, 0, 0, oldActive.totalBytes());
            return ToolResult.okWithDetails(
                    "No matching tools found. Try different keywords or fewer terms.",
                    details);
        }

        // Phase 1: greedily admit current hits in priority order (skip over-budget and continue).
        List<String> nextNames = new ArrayList<>();
        List<String> admittedHits = new ArrayList<>();
        int usedBytes = 0;
        int skippedHits = 0;
        int oversizedHits = 0;
        int maxTools = config.maxActiveTools();
        int maxBytes = config.maxActiveBytes();

        for (int i = 0, n = matchedNames.size(); i < n; i++) {
            String name = matchedNames.get(i);
            int bytes = measureSpecBytes(name, allowedByName.get(name), specBytesCache);
            if (bytes > maxBytes) {
                oversizedHits++;
                skippedHits++;
                continue;
            }
            if (nextNames.size() >= maxTools || bytes > maxBytes - usedBytes) {
                skippedHits++;
                continue;
            }
            nextNames.add(name);
            admittedHits.add(name);
            usedBytes += bytes;
        }

        if (admittedHits.isEmpty()) {
            Map<String, Object> details = buildDetails(matchedNames.size(), 0, 0, oldActive.totalBytes());
            StringBuilder msg = new StringBuilder();
            msg.append("Found ").append(matchedNames.size())
                    .append(" matching tool(s), but none could fit within the active tool budget (max ")
                    .append(maxTools).append(" tools, ").append(maxBytes).append(" bytes).");
            if (oversizedHits > 0) {
                msg.append(' ').append(oversizedHits)
                        .append(" tool(s) individually exceed maxActiveBytes (").append(maxBytes)
                        .append(") and were NOT activated.");
            }
            msg.append(" Existing active tools remain unchanged.");
            return ToolResult.okWithDetails(msg.toString(), details);
        }

        // Phase 2: retain old active items in priority order (skipping over-budget items and continuing).
        Set<String> admittedSet = new LinkedHashSet<>(nextNames);
        for (int i = 0, n = effectiveOldNames.size(); i < n; i++) {
            String oldName = effectiveOldNames.get(i);
            if (admittedSet.contains(oldName)) {
                continue;
            }
            int bytes = measureSpecBytes(oldName, allowedByName.get(oldName), specBytesCache);
            if (nextNames.size() >= maxTools || bytes > maxBytes - usedBytes) {
                continue;
            }
            nextNames.add(oldName);
            admittedSet.add(oldName);
            usedBytes += bytes;
        }

        int activatedCount = 0;
        for (int i = 0, n = nextNames.size(); i < n; i++) {
            if (!oldActiveSet.contains(nextNames.get(i))) {
                activatedCount++;
            }
        }
        int evictedCount = 0;
        for (String oldName : oldActiveSet) {
            if (!admittedSet.contains(oldName)) {
                evictedCount++;
            }
        }

        Map<String, Object> details = buildDetails(matchedNames.size(), activatedCount, evictedCount, usedBytes);
        Map<String, Object> stateDelta = ToolDiscoveryState.buildSlotPatch(scopeFingerprint, nextNames);

        StringBuilder msg = new StringBuilder();
        msg.append("Activated/refreshed tools for the next step: ").append(String.join(", ", admittedHits)).append('.');
        if (skippedHits > 0) {
            msg.append(' ').append(skippedHits).append(" matched tool(s) could not fit within the active budget");
            if (oversizedHits > 0) {
                msg.append(" (").append(oversizedHits).append(" individually exceeded maxActiveBytes=")
                        .append(maxBytes).append(" and were NOT activated)");
            }
            msg.append('.');
        }
        msg.append(" You can call these tools on the next turn.");

        return new ToolResult(
                List.of(new ContentBlock.TextBlock(msg.toString())),
                false,
                ToolDiscoveryConfig.STATE_NAMESPACE,
                stateDelta,
                details
        );
    }

    private PermissionPolicy resolveCurrentPolicy() {
        if (policyStateSupplier == null) {
            return null;
        }
        AgentSession.PolicyState state = policyStateSupplier.get();
        return state != null ? state.policy() : null;
    }

    static AdmissionResult admitWithinBudget(List<String> orderedNames,
                                             Map<String, AgentTool> availableByName,
                                             ToolDiscoveryConfig config,
                                             Map<String, Integer> specBytesCache) {
        if (orderedNames == null || orderedNames.isEmpty() || availableByName == null || availableByName.isEmpty()) {
            return new AdmissionResult(List.of(), 0);
        }
        int maxTools = config.maxActiveTools();
        int maxBytes = config.maxActiveBytes();
        List<String> admitted = new ArrayList<>();
        int usedBytes = 0;
        for (int i = 0, n = orderedNames.size(); i < n; i++) {
            String name = orderedNames.get(i);
            AgentTool tool = availableByName.get(name);
            if (tool == null) {
                continue;
            }
            int bytes = measureSpecBytes(name, tool, specBytesCache);
            if (admitted.size() >= maxTools || bytes > maxBytes - usedBytes) {
                continue;
            }
            admitted.add(name);
            usedBytes += bytes;
        }
        return new AdmissionResult(admitted, usedBytes);
    }

    static int measureSpecBytes(String name, AgentTool tool, Map<String, Integer> cache) {
        return cache.computeIfAbsent(name, k -> measureCompactJsonUtf8Bytes(tool.spec()));
    }

    static int measureCompactJsonUtf8Bytes(ToolSpec spec) {
        try {
            return MAPPER.writeValueAsBytes(spec).length;
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize ToolSpec '" + spec.name() + "' for budget accounting", e);
        }
    }

    private static Map<String, Object> buildDetails(int matchedCount,
                                                    int activatedCount,
                                                    int evictedCount,
                                                    int activeBytes) {
        Map<String, Object> details = new LinkedHashMap<>(4);
        details.put("matchedCount", matchedCount);
        details.put("activatedCount", activatedCount);
        details.put("evictedCount", evictedCount);
        details.put("activeBytes", activeBytes);
        return Collections.unmodifiableMap(details);
    }

    record AdmissionResult(List<String> admittedNames, int totalBytes) {
    }

    private record ParsedRequest(String query, List<String> names, int limit) {
    }

    private static ParsedRequest parseArguments(Map<String, Object> arguments, ToolDiscoveryConfig config) {
        if (arguments == null) {
            throw new IllegalArgumentException("Arguments must be a JSON object with either 'query' or 'names'.");
        }
        for (Map.Entry<String, Object> entry : arguments.entrySet()) {
            String key = entry.getKey();
            if (!"query".equals(key) && !"names".equals(key) && !"limit".equals(key)) {
                throw new IllegalArgumentException("Unknown argument '" + key + "' for search_tools.");
            }
            if (entry.getValue() == null) {
                throw new IllegalArgumentException("Explicit null is not allowed for argument '" + key + "'.");
            }
        }
        boolean hasQuery = arguments.containsKey("query");
        boolean hasNames = arguments.containsKey("names");
        boolean hasLimit = arguments.containsKey("limit");
        if (hasQuery == hasNames) {
            throw new IllegalArgumentException("Exactly one of 'query' or 'names' must be provided.");
        }
        if (hasQuery) {
            Object rawQuery = arguments.get("query");
            if (!(rawQuery instanceof String query) || query.isBlank()) {
                throw new IllegalArgumentException("'query' must be a non-blank string.");
            }
            int codePoints = query.codePointCount(0, query.length());
            if (codePoints > ToolDiscoveryConfig.MAX_QUERY_CODE_POINTS) {
                throw new IllegalArgumentException(
                        "'query' exceeds maximum length of " + ToolDiscoveryConfig.MAX_QUERY_CODE_POINTS + " code points.");
            }
            int limit = config.defaultLimit();
            if (hasLimit) {
                limit = parseStrictInteger(arguments.get("limit"), config.maxLimit());
            }
            return new ParsedRequest(query, null, limit);
        }
        if (hasLimit) {
            throw new IllegalArgumentException("'limit' is not allowed when searching by 'names'.");
        }
        Object rawNames = arguments.get("names");
        if (!(rawNames instanceof List<?> list) || list.isEmpty()) {
            throw new IllegalArgumentException("'names' must be a non-empty array of tool name strings.");
        }
        if (list.size() > ToolDiscoveryConfig.MAX_NAMES_COUNT) {
            throw new IllegalArgumentException(
                    "'names' exceeds maximum length of " + ToolDiscoveryConfig.MAX_NAMES_COUNT + " items.");
        }
        Set<String> deduped = new LinkedHashSet<>(list.size());
        for (int i = 0, n = list.size(); i < n; i++) {
            Object item = list.get(i);
            if (!(item instanceof String s) || s.isBlank()) {
                throw new IllegalArgumentException("'names' must contain only non-blank strings.");
            }
            deduped.add(s);
        }
        return new ParsedRequest(null, List.copyOf(deduped), 0);
    }

    private static int parseStrictInteger(Object raw, int maxLimit) {
        long value;
        if (raw instanceof Integer i) {
            value = i;
        } else if (raw instanceof Long l) {
            value = l;
        } else if (raw instanceof Short s) {
            value = s;
        } else if (raw instanceof Byte b) {
            value = b;
        } else if (raw instanceof BigInteger bi) {
            try {
                value = bi.longValueExact();
            } catch (ArithmeticException ex) {
                throw new IllegalArgumentException("'limit' must be an integer between 1 and " + maxLimit + ".");
            }
        } else {
            throw new IllegalArgumentException("'limit' must be an exact integer between 1 and " + maxLimit + ".");
        }
        if (value < 1L || value > maxLimit) {
            throw new IllegalArgumentException("'limit' must be an integer between 1 and " + maxLimit + ".");
        }
        return (int) value;
    }
}
