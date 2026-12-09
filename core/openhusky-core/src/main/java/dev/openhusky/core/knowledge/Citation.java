package dev.openhusky.core.knowledge;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Canonical citation payload serialized under {@code ToolResult.details["citations"]}. */
public record Citation(
        String id, String title, String sourceUri, String snippet, Double score, Map<String, Object> metadata
) {
    /** Canonical ToolResult.details key (aligned with {@code Message.AssistantMessage.META_CITATIONS}). */
    public static final String DETAILS_KEY = "citations";

    public Citation {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("id must not be blank");
        id = id.trim();
        metadata = (metadata == null || metadata.isEmpty())
                ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
    }

    public static Citation fromChunk(KnowledgeChunk chunk, int maxSnippetChars) {
        Objects.requireNonNull(chunk, "chunk");
        String snippet = truncateSafe(chunk.content().trim(), Math.max(1, maxSnippetChars));
        return new Citation(chunk.id(), chunk.title(), chunk.sourceUri(), snippet, chunk.score(), chunk.metadata());
    }

    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", id);
        if (title != null) map.put("title", title);
        if (sourceUri != null) map.put("sourceUri", sourceUri);
        if (snippet != null) map.put("snippet", snippet);
        if (score != null) map.put("score", score);
        if (!metadata.isEmpty()) map.put("metadata", metadata);
        return Collections.unmodifiableMap(map);
    }

    public static List<Citation> extractFromDetails(Map<String, Object> details) {
        if (details == null || !(details.get(DETAILS_KEY) instanceof List<?> items) || items.isEmpty()) {
            return List.of();
        }
        List<Citation> out = new ArrayList<>(items.size());
        for (Object item : items) {
            if (item instanceof Citation c) {
                out.add(c);
            } else if (item instanceof Map<?, ?> m && m.get("id") != null && !String.valueOf(m.get("id")).isBlank()) {
                Double score = m.get("score") instanceof Number n ? n.doubleValue() : null;
                Map<String, Object> meta = new LinkedHashMap<>();
                if (m.get("metadata") instanceof Map<?, ?> rm) {
                    rm.forEach((k, v) -> { if (k != null) meta.put(String.valueOf(k), v); });
                }
                out.add(new Citation(String.valueOf(m.get("id")), asStr(m.get("title")),
                        asStr(m.get("sourceUri")), asStr(m.get("snippet")), score, meta));
            }
        }
        return List.copyOf(out);
    }

    static String truncateSafe(String text, int maxChars) {
        if (text.length() <= maxChars) return text;
        if (maxChars <= 3) return text.substring(0, maxChars);
        int cut = maxChars - 3;
        if (cut > 0 && Character.isHighSurrogate(text.charAt(cut - 1))) cut--;
        return text.substring(0, cut) + "...";
    }

    private static String asStr(Object raw) {
        return raw == null ? null : String.valueOf(raw);
    }
}
