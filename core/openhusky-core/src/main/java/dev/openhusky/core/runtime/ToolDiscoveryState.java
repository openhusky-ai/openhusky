package dev.openhusky.core.runtime;

import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolDiscoveryConfig;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Collections;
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
     * Reads and validates the active tool name list from projected session state.
     * Returns an empty list on missing slot, mismatched scope fingerprint, unknown version,
     * or malformed structure (state is strictly an advisory selection hint).
     */
    static List<String> readActiveNames(Map<String, Map<String, Object>> state, String expectedScopeFingerprint) {
        if (state == null || state.isEmpty() || expectedScopeFingerprint == null) {
            return List.of();
        }
        Map<String, Object> ns = state.get(ToolDiscoveryConfig.STATE_NAMESPACE);
        if (ns == null || ns.isEmpty()) {
            return List.of();
        }
        Object rawSlot = ns.get(ToolDiscoveryConfig.STATE_KEY_SLOT);
        if (!(rawSlot instanceof Map<?, ?> slot)) {
            return List.of();
        }
        if (!isSupportedVersion(slot.get(FIELD_VERSION))) {
            return List.of();
        }
        Object rawFp = slot.get(FIELD_SCOPE_FINGERPRINT);
        if (!(rawFp instanceof String fp) || !expectedScopeFingerprint.equals(fp)) {
            return List.of();
        }
        Object rawNames = slot.get(FIELD_NAMES);
        if (!(rawNames instanceof List<?> list) || list.isEmpty()) {
            return List.of();
        }
        Set<String> deduped = new LinkedHashSet<>(list.size());
        for (Object item : list) {
            if (!(item instanceof String name) || name.isBlank()) {
                return List.of();
            }
            deduped.add(name);
        }
        return List.copyOf(deduped);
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
     * Contains no {@code null} values.
     */
    static Map<String, Object> buildSlotPatch(String scopeFingerprint, List<String> names) {
        Map<String, Object> slotValue = new LinkedHashMap<>(3);
        slotValue.put(FIELD_VERSION, ToolDiscoveryConfig.STATE_VERSION);
        slotValue.put(FIELD_SCOPE_FINGERPRINT, scopeFingerprint);
        slotValue.put(FIELD_NAMES, List.copyOf(names));
        Map<String, Object> patch = new LinkedHashMap<>(1);
        patch.put(ToolDiscoveryConfig.STATE_KEY_SLOT, Collections.unmodifiableMap(slotValue));
        return Collections.unmodifiableMap(patch);
    }
}
