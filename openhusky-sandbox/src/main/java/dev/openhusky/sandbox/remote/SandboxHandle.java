package dev.openhusky.sandbox.remote;

import com.fasterxml.jackson.core.type.TypeReference;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.sandbox.SandboxException;
import dev.openhusky.sandbox.SandboxPaths;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Serializable, credential-free descriptor of a remote L4 sandbox instance.
 *
 * <p><strong>Security invariant:</strong> {@code SandboxHandle} MUST NEVER store API keys,
 * bearer tokens, SSH private keys, or other credentials. It is designed to be persisted inside
 * {@code SessionEntry.StatePatchEntry} / {@code SessionStore} so any stateless Brain Pod can
 * reattach to the same remote sandbox via {@link RemoteSandboxProvider#attach(SandboxHandle)}.</p>
 */
public record SandboxHandle(
        String provider,
        String sandboxId,
        String workspaceRoot,
        String endpointUrl,
        Instant expiresAt,
        Map<String, String> metadata
) {

    public static final String DEFAULT_STATE_KEY = "sandboxHandle";

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    public SandboxHandle {
        if (provider == null || provider.isBlank()) {
            throw new IllegalArgumentException("provider must not be blank");
        }
        provider = provider.trim();

        if (sandboxId == null || sandboxId.isBlank()) {
            throw new IllegalArgumentException("sandboxId must not be blank");
        }
        sandboxId = sandboxId.trim();

        if (workspaceRoot == null || workspaceRoot.isBlank()) {
            throw new IllegalArgumentException("workspaceRoot must not be blank");
        }
        workspaceRoot = SandboxPaths.normalizePosixRoot(workspaceRoot.trim());

        endpointUrl = (endpointUrl == null || endpointUrl.isBlank()) ? null : endpointUrl.trim();

        if (metadata == null || metadata.isEmpty()) {
            metadata = Map.of();
        } else {
            Map<String, String> copy = new LinkedHashMap<>(metadata.size());
            for (Map.Entry<String, String> entry : metadata.entrySet()) {
                String k = Objects.requireNonNull(entry.getKey(), "metadata key must not be null");
                String v = Objects.requireNonNull(entry.getValue(), "metadata value must not be null");
                copy.put(k, v);
            }
            metadata = Collections.unmodifiableMap(copy);
        }
    }

    /**
     * Converts this handle into a JSON-friendly map suitable for {@code SessionEntry.StatePatchEntry}.
     */
    public Map<String, Object> toStateMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("provider", provider);
        map.put("sandboxId", sandboxId);
        map.put("workspaceRoot", workspaceRoot);
        if (endpointUrl != null) {
            map.put("endpointUrl", endpointUrl);
        }
        if (expiresAt != null) {
            map.put("expiresAt", expiresAt.toString());
        }
        if (!metadata.isEmpty()) {
            map.put("metadata", new LinkedHashMap<>(metadata));
        }
        return Collections.unmodifiableMap(map);
    }

    /**
     * Restores a {@link SandboxHandle} from a map previously produced by {@link #toStateMap()}
     * (e.g. projected out of {@code SessionStore} / {@code StatePatchEntry}).
     */
    public static SandboxHandle fromStateMap(Map<String, Object> map) {
        if (map == null || map.isEmpty()) {
            throw new IllegalArgumentException("state map must not be null or empty");
        }
        String provider = asString(map.get("provider"));
        String sandboxId = asString(map.get("sandboxId"));
        String workspaceRoot = asString(map.get("workspaceRoot"));
        String endpointUrl = asString(map.get("endpointUrl"));
        Instant expiresAt = parseInstant(map.get("expiresAt"));
        Map<String, String> metadata = parseStringMap(map.get("metadata"));
        return new SandboxHandle(provider, sandboxId, workspaceRoot, endpointUrl, expiresAt, metadata);
    }

    /**
     * Serializes this handle to compact JSON using the shared {@link com.fasterxml.jackson.databind.ObjectMapper}.
     */
    public String toJson() {
        try {
            return ProviderConfig.sharedObjectMapper().writeValueAsString(toStateMap());
        } catch (Exception e) {
            throw new SandboxException("Failed to serialize SandboxHandle: " + e.getMessage(), e);
        }
    }

    /**
     * Deserializes a {@link SandboxHandle} from JSON produced by {@link #toJson()}.
     */
    public static SandboxHandle fromJson(String json) {
        if (json == null || json.isBlank()) {
            throw new IllegalArgumentException("json must not be blank");
        }
        try {
            Map<String, Object> map = ProviderConfig.sharedObjectMapper().readValue(json, MAP_TYPE);
            return fromStateMap(map);
        } catch (IllegalArgumentException | SandboxException e) {
            throw e;
        } catch (Exception e) {
            throw new SandboxException("Failed to deserialize SandboxHandle: " + e.getMessage(), e);
        }
    }

    private static String asString(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static Instant parseInstant(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Instant instant) {
            return instant;
        }
        String str = String.valueOf(value).trim();
        if (str.isEmpty()) {
            return null;
        }
        try {
            return Instant.parse(str);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("Invalid expiresAt timestamp: " + str, e);
        }
    }

    private static Map<String, String> parseStringMap(Object value) {
        if (value == null) {
            return Map.of();
        }
        if (!(value instanceof Map<?, ?> rawMap)) {
            throw new IllegalArgumentException("metadata must be a map");
        }
        if (rawMap.isEmpty()) {
            return Map.of();
        }
        Map<String, String> result = new LinkedHashMap<>(rawMap.size());
        for (Map.Entry<?, ?> entry : rawMap.entrySet()) {
            if (entry.getKey() != null && entry.getValue() != null) {
                result.put(String.valueOf(entry.getKey()), String.valueOf(entry.getValue()));
            }
        }
        return result;
    }
}
