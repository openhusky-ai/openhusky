package dev.openhusky.core.memory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Shared deterministic lexical, CJK-safe, tag-AND, and recency scorer used by both
 * {@link InMemoryMemoryStore} and {@code JdbcMemoryStore}.
 */
public final class MemoryQueryScorer {

    private static final Pattern TOKEN_SPLIT = Pattern.compile("[\\s\\p{IsPunctuation}&&[^_-]]+");

    private static final Comparator<ScoredRecord> SCORE_ORDER =
            Comparator.comparingInt(ScoredRecord::score).reversed()
                    .thenComparing(sr -> sr.record().updatedAt(), Comparator.reverseOrder())
                    .thenComparing(sr -> sr.record().id());

    private MemoryQueryScorer() {}

    /**
     * Tokenizes {@code query} into distinct lowercase terms (keeping length {@code >= 1} for CJK support).
     */
    public static List<String> tokenize(String query) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        String trimmedLower = query.trim().toLowerCase(Locale.ROOT);
        String[] parts = TOKEN_SPLIT.split(trimmedLower);
        Set<String> tokens = new LinkedHashSet<>();
        for (String part : parts) {
            if (!part.isEmpty()) {
                tokens.add(part);
            }
        }
        if (tokens.isEmpty() && !trimmedLower.isEmpty()) {
            tokens.add(trimmedLower);
        }
        return List.copyOf(tokens);
    }

    /**
     * Filters and ranks {@code candidates} deterministically against {@code query}.
     */
    public static List<MemoryRecord> rank(List<MemoryRecord> candidates, MemoryQuery query) {
        return rank(candidates, query, query != null && query.now() != null ? query.now() : Instant.now());
    }

    /**
     * Filters and ranks {@code candidates} deterministically against {@code query} using {@code effectiveNow}
     * when {@code query.now()} is {@code null}.
     */
    public static List<MemoryRecord> rank(List<MemoryRecord> candidates, MemoryQuery query, Instant effectiveNow) {
        Objects.requireNonNull(query, "query");
        if (candidates == null || candidates.isEmpty()) {
            return List.of();
        }
        Instant now = query.now() != null ? query.now() : (effectiveNow != null ? effectiveNow : Instant.now());
        List<String> requiredTags = query.tags();
        String trimmedLowerQuery = query.query() == null ? null : query.query().trim().toLowerCase(Locale.ROOT);
        List<String> tokens = tokenize(trimmedLowerQuery);

        List<ScoredRecord> scored = new ArrayList<>();
        for (MemoryRecord record : candidates) {
            if (record == null || record.isExpired(now)) {
                continue;
            }
            if (!requiredTags.isEmpty() && !record.tags().containsAll(requiredTags)) {
                continue;
            }
            int score = scoreRecord(record, trimmedLowerQuery, tokens);
            if (score > 0) {
                scored.add(new ScoredRecord(record, score));
            }
        }

        scored.sort(SCORE_ORDER);
        int limit = Math.min(query.limit(), scored.size());
        List<MemoryRecord> results = new ArrayList<>(limit);
        for (int i = 0; i < limit; i++) {
            results.add(scored.get(i).record());
        }
        return List.copyOf(results);
    }

    private static int scoreRecord(MemoryRecord record, String trimmedLowerQuery, List<String> tokens) {
        if (trimmedLowerQuery == null || trimmedLowerQuery.isEmpty()) {
            return 1;
        }
        int score = 0;
        String keyLower = record.key().toLowerCase(Locale.ROOT);
        String contentLower = record.content().toLowerCase(Locale.ROOT);
        List<String> recordTags = record.tags();

        if (keyLower.equals(trimmedLowerQuery)) {
            score += 20;
        }
        boolean anyKeyTokenMatched = false;
        for (String token : tokens) {
            if (keyLower.contains(token)) {
                score += 6;
                anyKeyTokenMatched = true;
            }
            if (recordTags.contains(token)) {
                score += 5;
            }
            if (contentLower.contains(token)) {
                score += 2;
            }
        }
        if (!anyKeyTokenMatched && keyLower.contains(trimmedLowerQuery)) {
            score += 6;
        }
        if (contentLower.contains(trimmedLowerQuery)) {
            score += 4;
        }
        return score;
    }

    private record ScoredRecord(MemoryRecord record, int score) {}
}
