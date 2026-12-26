package dev.openhusky.core.runtime;

import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolDiscoveryConfig;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Scope fingerprinting and fail-soft state reading/building for {@code openhusky.toolDiscovery.slot} (RFC-032 §4).
 */
final class ToolDiscoveryState {

    static final String FIELD_VERSION = "version";
    static final String FIELD_SCOPE_FINGERPRINT = "scopeFingerprint";
    static final String FIELD_NAMES = "names";
    static final String FIELD_ORIGINS = "origins";

    /**
     * Validated slot snapshot. {@code hasMatchingScope} is {@code true} only when a well-formed v1
     * slot exists whose {@code scopeFingerprint} matches the current scope (even when {@code names} is empty).
     */
    record SlotState(boolean hasMatchingScope, List<String> names, Map<String, String> origins) {
        static final SlotState EMPTY = new SlotState(false, List.of(), Map.of());
    }

    private ToolDiscoveryState() {
    }

    /**
     * Computes SHA-256 over UTF-8 length-prefixed fields in order:
     * {@code tenantId}, {@code principal.id}, {@code hasNoProfile ("1" | "0")}, {@code profileId ("" if none)}.
     * Explicitly distinguishes no-Profile from a named profile literally called {@code "root"}.
     */
    static String computeScopeFingerprint(Principal principal, String activeProfileId) {
        Principal effective = principal != null ? principal : Principal.anonymous();
        String tenantId = effective.tenantId();
        String principalId = effective.id();
        String noProfileFlag = activeProfileId == null ? "1" : "0";
        String profileId = activeProfileId == null ? "" : activeProfileId;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            updateLengthPrefixed(md, tenantId);
            updateLengthPrefixed(md, principalId);
            updateLengthPrefixed(md, noProfileFlag);
            updateLengthPrefixed(md, profileId);
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static void updateLengthPrefixed(MessageDigest md, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        md.update((bytes.length + ":").getBytes(StandardCharsets.UTF_8));
        md.update(bytes);
        md.update((byte) '\n');
    }

    /**
     * Reads and validates {@code openhusky.toolDiscovery.slot} from projected session state.
     * {@code origins} is fault-tolerant independently: corrupt entries are dropped while valid {@code names}
     * remain intact (RFC-032 §3.3).
     */
    static SlotState readSlotState(Map<String, Map<String, Object>> state, String expectedScopeFingerprint) {
        if (state == null || state.isEmpty() || expectedScopeFingerprint == null) {
            return SlotState.EMPTY;
        }
        Map<String, Object> ns = state.get(ToolDiscoveryConfig.STATE_NAMESPACE);
        if (ns == null || ns.isEmpty()) {
            return SlotState.EMPTY;
        }
        Object rawSlot = ns.get(ToolDiscoveryConfig.STATE_KEY_SLOT);
        if (!(rawSlot instanceof Map<?, ?> slot)) {
            return SlotState.EMPTY;
        }
        if (!isSupportedVersion(slot.get(FIELD_VERSION))) {
            return SlotState.EMPTY;
        }
        Object rawFp = slot.get(FIELD_SCOPE_FINGERPRINT);
        if (!(rawFp instanceof String fp) || !expectedScopeFingerprint.equals(fp)) {
            return SlotState.EMPTY;
        }
        Object rawNames = slot.get(FIELD_NAMES);
        if (!(rawNames instanceof List<?> list)) {
            return SlotState.EMPTY;
        }
        if (list.isEmpty()) {
            return new SlotState(true, List.of(), Map.of());
        }
        Set<String> deduped = new LinkedHashSet<>(list.size());
        for (Object item : list) {
            if (!(item instanceof String name) || name.isBlank()) {
                return SlotState.EMPTY;
            }
            deduped.add(name);
        }
        List<String> validNames = List.copyOf(deduped);
        Map<String, String> validOrigins = readOriginsFaultTolerant(slot.get(FIELD_ORIGINS), deduped);
        return new SlotState(true, validNames, validOrigins);
    }

    private static Map<String, String> readOriginsFaultTolerant(Object rawOrigins, Set<String> validNames) {
        if (!(rawOrigins instanceof Map<?, ?> map) || map.isEmpty() || validNames.isEmpty()) {
            return Map.of();
        }
        Map<String, String> filtered = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            Object k = entry.getKey();
            Object v = entry.getValue();
            if (k instanceof String name && !name.isBlank()
                    && validNames.contains(name)
                    && v instanceof String callId && !callId.isBlank()) {
                filtered.put(name, callId);
            }
        }
        return filtered.isEmpty() ? Map.of() : Collections.unmodifiableMap(filtered);
    }

    private static boolean isSupportedVersion(Object rawVersion) {
        if (rawVersion instanceof Integer i) {
            return i == ToolDiscoveryConfig.STATE_VERSION;
        }
        if (rawVersion instanceof Long l) {
            return l == ToolDiscoveryConfig.STATE_VERSION;
        }
        if (rawVersion instanceof Short s) {
            return s == ToolDiscoveryConfig.STATE_VERSION;
        }
        if (rawVersion instanceof Byte b) {
            return b == ToolDiscoveryConfig.STATE_VERSION;
        }
        if (rawVersion instanceof BigInteger bi) {
            return bi.equals(BigInteger.valueOf(ToolDiscoveryConfig.STATE_VERSION));
        }
        return false;
    }

    /**
     * Builds the immutable replacement state patch map for {@code openhusky.toolDiscovery.slot}.
     * Contains no {@code null} values and omits {@code origins} when empty.
     */
    static Map<String, Object> buildSlotPatch(String scopeFingerprint,
                                              List<String> names,
                                              Map<String, String> origins) {
        List<String> safeNames = names == null ? List.of() : List.copyOf(names);
        Map<String, Object> slotValue = new LinkedHashMap<>(4);
        slotValue.put(FIELD_VERSION, ToolDiscoveryConfig.STATE_VERSION);
        slotValue.put(FIELD_SCOPE_FINGERPRINT, scopeFingerprint);
        slotValue.put(FIELD_NAMES, safeNames);
        if (origins != null && !origins.isEmpty() && !safeNames.isEmpty()) {
            Set<String> allowedKeys = new LinkedHashSet<>(safeNames);
            Map<String, String> filteredOrigins = new LinkedHashMap<>();
            for (Map.Entry<String, String> entry : origins.entrySet()) {
                String k = entry.getKey();
                String v = entry.getValue();
                if (k != null && !k.isBlank() && allowedKeys.contains(k) && v != null && !v.isBlank()) {
                    filteredOrigins.put(k, v);
                }
            }
            if (!filteredOrigins.isEmpty()) {
                slotValue.put(FIELD_ORIGINS, Collections.unmodifiableMap(filteredOrigins));
            }
        }
        Map<String, Object> patch = new LinkedHashMap<>(1);
        patch.put(ToolDiscoveryConfig.STATE_KEY_SLOT, Collections.unmodifiableMap(slotValue));
        return Collections.unmodifiableMap(patch);
    }
}
