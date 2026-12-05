package dev.openhusky.eval;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.transport.ProviderConfig;

import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Deterministic JSON canonicalizer sorting object keys recursively and stripping
 * configurable volatile field paths (e.g. {@code "timestamp"}, {@code "meta.request_id"}).
 */
public final class CanonicalJson {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();

    private CanonicalJson() {}

    public static String canonicalize(String json) {
        return canonicalize(json, Set.of());
    }

    public static String canonicalize(String json, Set<String> ignoredPaths) {
        if (json == null || json.isBlank()) {
            return "{}";
        }
        try {
            JsonNode tree = MAPPER.readTree(json);
            if (tree == null || tree.isNull()) {
                return "{}";
            }
            return canonicalize(tree, ignoredPaths);
        } catch (Exception e) {
            return json.trim();
        }
    }

    public static String canonicalize(Map<String, Object> map) {
        return canonicalize(map, Set.of());
    }

    public static String canonicalize(Map<String, Object> map, Set<String> ignoredPaths) {
        if (map == null || map.isEmpty()) {
            return "{}";
        }
        JsonNode node = MAPPER.valueToTree(map);
        return canonicalize(node, ignoredPaths);
    }

    public static String canonicalize(JsonNode node, Set<String> ignoredPaths) {
        if (node == null || node.isNull()) {
            return "null";
        }
        Set<String> ignored = ignoredPaths == null ? Set.of() : ignoredPaths;
        JsonNode normalized = normalize(node, "", ignored);
        return normalized.toString();
    }

    private static JsonNode normalize(JsonNode node, String currentPath, Set<String> ignored) {
        if (node.isObject()) {
            TreeMap<String, JsonNode> sorted = new TreeMap<>();
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                String key = entry.getKey();
                String childPath = currentPath.isEmpty() ? key : currentPath + "." + key;
                if (isIgnored(key, childPath, ignored)) {
                    continue;
                }
                sorted.put(key, normalize(entry.getValue(), childPath, ignored));
            }
            ObjectNode out = MAPPER.createObjectNode();
            for (Map.Entry<String, JsonNode> entry : sorted.entrySet()) {
                out.set(entry.getKey(), entry.getValue());
            }
            return out;
        }
        if (node.isArray()) {
            ArrayNode out = MAPPER.createArrayNode();
            for (JsonNode item : node) {
                out.add(normalize(item, currentPath, ignored));
            }
            return out;
        }
        return node;
    }

    private static boolean isIgnored(String key, String fullPath, Set<String> ignored) {
        if (ignored.isEmpty()) {
            return false;
        }
        if (ignored.contains(fullPath)) {
            return true;
        }
        // Unqualified keys (without '.') ignore matching fields at any depth (e.g. "timestamp", "idempotencyKey").
        return ignored.contains(key);
    }
}
