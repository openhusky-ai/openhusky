package io.github.huskyruntime.session;

import java.time.Instant;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Shared package-private helpers for tree traversal, summary projection, and {@link SessionQuery} filtering
 * across {@link InMemorySessionStore} and {@link JsonlSessionStore}.
 */
final class SessionQuerySupport {

    static final Comparator<SessionSummary> SUMMARY_ORDER = Comparator
            .comparing(SessionSummary::updatedAt, Comparator.reverseOrder())
            .thenComparing(SessionSummary::createdAt, Comparator.reverseOrder())
            .thenComparing(SessionSummary::id);

    private SessionQuerySupport() {}

    static SessionHeader buildForkHeader(SessionHeader sourceHeader,
                                         String sourceSessionId,
                                         String effectiveFromEntryId,
                                         String targetSessionId) {
        String newId = (targetSessionId != null && !targetSessionId.isBlank())
                ? SessionHeader.requireSafeSessionId(targetSessionId)
                : java.util.UUID.randomUUID().toString();
        return new SessionHeader(
                SessionHeader.CURRENT_FORMAT_VERSION,
                newId,
                Instant.now(),
                sourceHeader.tenantId(),
                sourceHeader.principalId(),
                sourceHeader.agentId(),
                sourceHeader.sessionKey(),
                sourceSessionId,
                effectiveFromEntryId,
                sourceHeader.metadata()
        );
    }

    static SessionHeader normalizeForkHeader(SessionHeader targetHeader,
                                             String sourceSessionId,
                                             String effectiveFromEntryId) {
        Objects.requireNonNull(targetHeader, "targetHeader");
        String parentSessionId = targetHeader.parentSessionId() != null
                ? targetHeader.parentSessionId()
                : sourceSessionId;
        String parentEntryId = targetHeader.parentEntryId() != null
                ? targetHeader.parentEntryId()
                : effectiveFromEntryId;
        return new SessionHeader(
                targetHeader.version(),
                targetHeader.id(),
                targetHeader.createdAt(),
                targetHeader.tenantId(),
                targetHeader.principalId(),
                targetHeader.agentId(),
                targetHeader.sessionKey(),
                parentSessionId,
                parentEntryId,
                targetHeader.metadata()
        );
    }

    static boolean matchesMetadata(SessionHeader header, SessionQuery query) {
        if (!query.includeForkedChildren() && header.parentSessionId() != null) {
            return false;
        }
        if (query.tenantId() != null && !query.tenantId().equals(header.tenantId())) {
            return false;
        }
        if (query.principalId() != null && !query.principalId().equals(header.principalId())) {
            return false;
        }
        if (query.agentId() != null && !query.agentId().equals(header.agentId())) {
            return false;
        }
        if (query.sessionKey() != null && !query.sessionKey().equals(header.sessionKey())) {
            return false;
        }
        return true;
    }

    static boolean matchesText(String title, Collection<SessionEntry> entries, String textQuery) {
        if (textQuery == null || textQuery.isBlank()) {
            return true;
        }
        String needle = textQuery.toLowerCase(Locale.ROOT);
        if (title != null && title.toLowerCase(Locale.ROOT).contains(needle)) {
            return true;
        }
        for (SessionEntry entry : entries) {
            String text = SessionProjector.searchableText(entry);
            if (!text.isEmpty() && text.toLowerCase(Locale.ROOT).contains(needle)) {
                return true;
            }
        }
        return false;
    }

    static String resolveTitle(List<SessionEntry> activeBranch, Collection<SessionEntry> allEntries) {
        String title = SessionProjector.project(activeBranch).title();
        if (title != null) {
            return title;
        }
        for (SessionEntry entry : allEntries) {
            if (entry instanceof SessionEntry.SessionInfoEntry si && si.title() != null) {
                title = si.title();
            }
        }
        return title;
    }

    static List<SessionSummary> sortAndPaginate(List<SessionSummary> matched, SessionQuery query) {
        if (matched.isEmpty() || query.offset() >= matched.size()) {
            return List.of();
        }
        matched.sort(SUMMARY_ORDER);
        int from = query.offset();
        int to = Math.min(matched.size(), from + query.limit());
        return List.copyOf(matched.subList(from, to));
    }
}
