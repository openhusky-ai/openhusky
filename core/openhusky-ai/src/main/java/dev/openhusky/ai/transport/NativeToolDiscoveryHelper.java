package dev.openhusky.ai.transport;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.NativeToolDiscovery;
import dev.openhusky.ai.model.ToolSpec;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Shared pairing and origin-resolution logic for native client-executed tool discovery across
 * OpenAI Responses and Anthropic Messages encoders (RFC-032 §4.1–§4.2).
 */
final class NativeToolDiscoveryHelper {

    private static final ObjectReader ARGUMENTS = TransportSupport.mapper().reader()
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private NativeToolDiscoveryHelper() {}

    record ResolvedPairs(
            Map<String, ToolSpec> deferredByName,
            Set<String> activeSet,
            Map<ContentBlock.ToolCallBlock, ObjectNode> searchCallArgs,
            Map<ContentBlock.ToolResultBlock, List<ToolSpec>> loadedToolsByResult,
            Set<String> referencedActiveNames
    ) {
        boolean isSearchCall(ContentBlock.ToolCallBlock tc) {
            return searchCallArgs.containsKey(tc);
        }

        boolean isSearchResult(ContentBlock.ToolResultBlock tr) {
            return loadedToolsByResult.containsKey(tr);
        }

        List<ToolSpec> loadedTools(ContentBlock.ToolResultBlock tr) {
            List<ToolSpec> list = loadedToolsByResult.get(tr);
            return list != null ? list : List.of();
        }

        boolean isReferencedActive(String name) {
            return referencedActiveNames.contains(name);
        }
    }

    private record PendingCall(ContentBlock.ToolCallBlock block, ObjectNode argsObject) {}

    static ResolvedPairs resolvePairs(
            List<Message> transformed,
            Map<String, String> toolCallIdMap,
            NativeToolDiscovery nativeMeta
    ) {
        String searchToolName = nativeMeta.searchTool().name();
        Map<String, ToolSpec> deferredByName = new LinkedHashMap<>();
        for (ToolSpec spec : nativeMeta.deferredTools()) {
            deferredByName.put(spec.name(), spec);
        }
        Set<String> activeSet = new LinkedHashSet<>(nativeMeta.activeToolNames());

        Map<String, PendingCall> pendingById = new HashMap<>();
        Map<ContentBlock.ToolCallBlock, ObjectNode> searchCallArgs = new IdentityHashMap<>();
        Map<ContentBlock.ToolResultBlock, List<ToolSpec>> loadedToolsByResult = new IdentityHashMap<>();
        Map<String, ContentBlock.ToolResultBlock> lastValidResultByCallId = new HashMap<>();

        for (Message msg : transformed) {
            if (msg instanceof Message.AssistantMessage am) {
                for (ContentBlock block : am.content()) {
                    if (block instanceof ContentBlock.ToolCallBlock tc && searchToolName.equals(tc.name())) {
                        ObjectNode argsObj = parseStrictJsonObject(tc.argumentsJson());
                        pendingById.put(tc.id(), new PendingCall(tc, argsObj));
                    }
                }
            } else if (msg instanceof Message.ToolMessage tm) {
                for (ContentBlock.ToolResultBlock tr : tm.toolResults()) {
                    PendingCall call = pendingById.remove(tr.toolCallId());
                    if (call == null || !searchToolName.equals(tr.toolName())) {
                        continue;
                    }
                    ObjectNode replayArgs = call.argsObject != null
                            ? call.argsObject
                            : TransportSupport.mapper().createObjectNode();
                    searchCallArgs.put(call.block, replayArgs);
                    loadedToolsByResult.put(tr, List.of());

                    if (!tr.isError() && (replayArgs.has("names") || replayArgs.has("query"))) {
                        lastValidResultByCallId.put(tr.toolCallId(), tr);
                    }
                }
            }
        }

        // Duplicate normalized call IDs associate origins strictly with the MOST RECENT valid loading pair.
        Map<String, List<ToolSpec>> toolsByWinnerCallId = new HashMap<>();
        Set<String> referencedActiveNames = new LinkedHashSet<>();
        Map<String, String> activeOrigins = nativeMeta.activeOrigins();
        if (!activeOrigins.isEmpty() && !lastValidResultByCallId.isEmpty()) {
            for (String activeName : activeSet) {
                ToolSpec spec = deferredByName.get(activeName);
                if (spec == null) {
                    continue;
                }
                String rawOrigin = activeOrigins.get(activeName);
                if (rawOrigin == null || rawOrigin.isBlank()) {
                    continue;
                }
                String normalizedOrigin = toolCallIdMap.getOrDefault(rawOrigin, rawOrigin);
                if (!lastValidResultByCallId.containsKey(normalizedOrigin)) {
                    continue;
                }
                toolsByWinnerCallId.computeIfAbsent(normalizedOrigin, k -> new ArrayList<>()).add(spec);
                referencedActiveNames.add(activeName);
            }
        }

        toolsByWinnerCallId.forEach((id, tools) ->
                loadedToolsByResult.put(lastValidResultByCallId.get(id), List.copyOf(tools)));

        return new ResolvedPairs(
                deferredByName,
                activeSet,
                searchCallArgs,
                loadedToolsByResult,
                referencedActiveNames
        );
    }

    static ObjectNode parseStrictJsonObject(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            JsonNode node = ARGUMENTS.readTree(json);
            return (node != null && node.isObject()) ? (ObjectNode) node : null;
        } catch (IOException ignored) {
            return null;
        }
    }
}
