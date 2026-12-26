package dev.openhusky.core.runtime;

import dev.openhusky.core.durable.DurableJsonCodec;
import dev.openhusky.core.durable.ToolInvocationId;
import dev.openhusky.core.policy.ToolArgumentPolicy;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.StateSnapshotFreezer;

import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Package-private helper for strict canonical argument snapshots and controlled
 * {@code PendingApprovalEntry.metadata} markers (RFC-034 §3.4, §3.5, §4).
 */
final class ArgPolicyMetadata {

    static final String META_VERSION = ToolArgumentPolicy.METADATA_VERSION_KEY;
    static final String META_TENANT_ID = "openhusky.argPolicy.tenantId";
    static final String META_PRINCIPAL_ID = "openhusky.argPolicy.principalId";
    static final String META_HAS_PROFILE = "openhusky.argPolicy.hasProfile";
    static final String META_PROFILE_ID = "openhusky.argPolicy.profileId";
    static final String VERSION_1 = "1";

    private static final int MAX_DEPTH = 64;

    private ArgPolicyMetadata() {}

    record FrozenArgsSnapshot(
            Map<String, Object> frozenArgs,
            String canonicalJson,
            String digest
    ) {}

    static Map<String, Object> toMetadata(Principal principal, String activeProfileId) {
        Principal p = principal != null ? principal : Principal.anonymous();
        String normalizedProfile = normalizeProfileId(activeProfileId);
        Map<String, Object> meta = new LinkedHashMap<>(5);
        meta.put(META_VERSION, VERSION_1);
        meta.put(META_TENANT_ID, p.tenantId());
        meta.put(META_PRINCIPAL_ID, p.id());
        meta.put(META_HAS_PROFILE, normalizedProfile != null);
        meta.put(META_PROFILE_ID, normalizedProfile != null ? normalizedProfile : "");
        return meta;
    }

    static boolean isControlled(Map<String, Object> metadata) {
        return metadata != null && metadata.containsKey(META_VERSION);
    }

    static boolean hasValidMarker(Map<String, Object> metadata) {
        if (metadata == null) {
            return false;
        }
        return VERSION_1.equals(metadata.get(META_VERSION))
                && metadata.get(META_TENANT_ID) instanceof String
                && metadata.get(META_PRINCIPAL_ID) instanceof String
                && metadata.get(META_HAS_PROFILE) instanceof Boolean
                && metadata.get(META_PROFILE_ID) instanceof String;
    }

    static boolean matchesPrincipal(Map<String, Object> metadata, Principal actual) {
        if (!hasValidMarker(metadata)) {
            return false;
        }
        Principal p = actual != null ? actual : Principal.anonymous();
        return Objects.equals(metadata.get(META_TENANT_ID), p.tenantId())
                && Objects.equals(metadata.get(META_PRINCIPAL_ID), p.id());
    }

    static boolean matchesProfile(Map<String, Object> metadata, String activeProfileId) {
        if (!hasValidMarker(metadata)) {
            return false;
        }
        String normalized = normalizeProfileId(activeProfileId);
        boolean expectedHasProfile = Boolean.TRUE.equals(metadata.get(META_HAS_PROFILE));
        String expectedProfileId = (String) metadata.get(META_PROFILE_ID);
        if (expectedHasProfile != (normalized != null)) {
            return false;
        }
        return !expectedHasProfile || Objects.equals(expectedProfileId, normalized);
    }

    static String normalizeProfileId(String profileId) {
        return (profileId == null || profileId.isBlank()) ? null : profileId;
    }

    /**
     * Strictly canonicalizes {@code args} using Durable sorted-key JSON encoding (preserving array
     * order and JSON {@code null}s), rejects non-JSON/non-finite/cyclic values with NO fallback to
     * {@code "{}"}, and re-parses into an isolated deep-frozen snapshot paired with its SHA-256 digest.
     */
    @SuppressWarnings("unchecked")
    static FrozenArgsSnapshot canonicalizeAndSnapshot(Map<String, Object> args) {
        if (args == null) {
            throw new IllegalArgumentException("Arguments must be a JSON object");
        }
        rejectNonFiniteAndCycles(args, 0, new IdentityHashMap<>());
        String canonical = DurableJsonCodec.encodeCanonicalJson(args);
        Map<String, Object> isolated;
        try {
            isolated = ToolInvocationRunner.parseArgsStrict(canonical);
        } catch (Exception ex) {
            throw new IllegalArgumentException("Arguments cannot be parsed back from canonical JSON", ex);
        }
        Map<String, Object> frozen = isolated.isEmpty()
                ? Map.of()
                : (Map<String, Object>) StateSnapshotFreezer.deepFreeze(isolated);
        return new FrozenArgsSnapshot(frozen, canonical, ToolInvocationId.sha256LowerHex(canonical));
    }

    static FrozenArgsSnapshot canonicalizeAndSnapshotFromJson(String json) {
        Map<String, Object> parsed;
        try {
            parsed = ToolInvocationRunner.parseArgsStrict(json);
        } catch (Exception ex) {
            throw new IllegalArgumentException("Arguments must be a valid JSON object", ex);
        }
        return canonicalizeAndSnapshot(parsed);
    }

    private static void rejectNonFiniteAndCycles(Object value, int depth, IdentityHashMap<Object, Boolean> visiting) {
        if (value == null || value instanceof String || value instanceof Boolean) {
            return;
        }
        if (value instanceof Double d) {
            if (!Double.isFinite(d)) {
                throw new IllegalArgumentException("Non-finite floating-point argument rejected");
            }
            return;
        }
        if (value instanceof Float f) {
            if (!Float.isFinite(f)) {
                throw new IllegalArgumentException("Non-finite floating-point argument rejected");
            }
            return;
        }
        if (value instanceof Map<?, ?> map) {
            checkDepthAndCycle(map, depth, visiting);
            visiting.put(map, Boolean.TRUE);
            try {
                for (Map.Entry<?, ?> e : map.entrySet()) {
                    if (!(e.getKey() instanceof String)) {
                        throw new IllegalArgumentException("JSON object keys must be strings");
                    }
                    rejectNonFiniteAndCycles(e.getValue(), depth + 1, visiting);
                }
            } finally {
                visiting.remove(map);
            }
            return;
        }
        if (value instanceof Collection<?> col) {
            checkDepthAndCycle(col, depth, visiting);
            visiting.put(col, Boolean.TRUE);
            try {
                for (Object item : col) {
                    rejectNonFiniteAndCycles(item, depth + 1, visiting);
                }
            } finally {
                visiting.remove(col);
            }
            return;
        }
        if (value.getClass().isArray()) {
            checkDepthAndCycle(value, depth, visiting);
            visiting.put(value, Boolean.TRUE);
            try {
                int len = java.lang.reflect.Array.getLength(value);
                for (int i = 0; i < len; i++) {
                    rejectNonFiniteAndCycles(java.lang.reflect.Array.get(value, i), depth + 1, visiting);
                }
            } finally {
                visiting.remove(value);
            }
        }
    }

    private static void checkDepthAndCycle(Object container, int depth, IdentityHashMap<Object, Boolean> visiting) {
        if (depth > MAX_DEPTH || visiting.containsKey(container)) {
            throw new IllegalArgumentException("Cyclic or excessively nested argument container");
        }
    }
}
