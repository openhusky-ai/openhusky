package dev.openhusky.harness;

import com.fasterxml.jackson.databind.JsonNode;
import dev.openhusky.core.tool.ToolContext;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Stateless request validation, JSON response parsing, rank-interleaved merge,
 * and surrogate-safe Markdown/DTO formatting for {@link DeepSeekWebTools}.
 */
final class DeepSeekSearchCodec {

    private static final String SUMMARY_ELLIPSIS = "\u2026";

    record SearchSource(
            String url,
            String title,
            String snippet,
            String summary,
            String publishedAt,
            String siteName
    ) {}

    record SingleSearchResult(
            String content,
            List<SearchSource> sources,
            boolean truncated
    ) {}

    private DeepSeekSearchCodec() {}

    static List<String> parseSearchQueries(Map<String, Object> arguments) {
        if (arguments == null) {
            throw new IllegalArgumentException("queries must contain at least one query");
        }
        Object rawQueries = arguments.get("queries");
        List<String> rawList = new ArrayList<>();
        if (rawQueries instanceof List<?> list) {
            for (Object item : list) {
                if (!(item instanceof String s)) {
                    throw new IllegalArgumentException("each query must be a non-empty string");
                }
                rawList.add(s);
            }
        } else if (rawQueries instanceof String single) {
            rawList.add(single);
        } else {
            Object fallbackQuery = arguments.get("query");
            if (fallbackQuery instanceof String s) {
                rawList.add(s);
            } else {
                throw new IllegalArgumentException("queries must contain at least one query");
            }
        }

        if (rawList.isEmpty()) {
            throw new IllegalArgumentException("queries must contain at least one query");
        }
        if (rawList.size() > DeepSeekWebTools.MAX_SEARCH_QUERIES) {
            throw new IllegalArgumentException(
                    "queries must contain at most " + DeepSeekWebTools.MAX_SEARCH_QUERIES + " queries");
        }
        for (String q : rawList) {
            if (q == null || q.trim().isEmpty()) {
                throw new IllegalArgumentException("each query must be a non-empty string");
            }
        }
        return List.copyOf(new LinkedHashSet<>(rawList));
    }

    static String validateFetchUrl(Map<String, Object> arguments) {
        if (arguments == null || !(arguments.get("url") instanceof String raw)) {
            throw new IllegalArgumentException("url must be a non-empty string");
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("url must be a non-empty string");
        }
        if (trimmed.length() > DeepSeekWebTools.MAX_FETCH_URL_CHARS) {
            throw new IllegalArgumentException(
                    "url exceeds maximum length of " + DeepSeekWebTools.MAX_FETCH_URL_CHARS + " characters");
        }
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid URL: " + trimmed);
        }
        String scheme = uri.getScheme();
        if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
            throw new IllegalArgumentException("url must use http:// or https:// scheme");
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException("url must include a valid host");
        }
        if (uri.getRawUserInfo() != null && !uri.getRawUserInfo().isEmpty()) {
            throw new IllegalArgumentException("url must not contain embedded userinfo credentials");
        }
        return trimmed;
    }

    static String resolveOriginalQuestion(ToolContext context, Map<String, Object> arguments) {
        String candidate = null;
        if (arguments != null && arguments.get("ori_question") instanceof String s) {
            candidate = s;
        }
        if ((candidate == null || candidate.isBlank()) && context != null && context.attributes() != null) {
            Object attr = context.attributes().get("originalQuestion");
            if (!(attr instanceof String s) || s.isBlank()) {
                attr = context.attributes().get("userPrompt");
            }
            if (attr instanceof String s) {
                candidate = s;
            }
        }
        if (candidate == null) {
            return null;
        }
        String collapsed = candidate.replaceAll("\\s+", " ").trim();
        if (collapsed.isEmpty()) {
            return null;
        }
        return truncateCodePoints(collapsed, DeepSeekWebTools.ORIGINAL_QUESTION_MAX_CHARS);
    }

    static SingleSearchResult parseSearchResponse(JsonNode payload) {
        if (payload == null || !payload.isObject() || !payload.has("results") || !payload.get("results").isArray()) {
            throw new IllegalStateException("DeepSeek returned an invalid response body");
        }
        List<SearchSource> sources = new ArrayList<>();
        for (JsonNode item : payload.get("results")) {
            if (!item.isObject()) {
                throw new IllegalStateException("DeepSeek returned an invalid response body");
            }
            JsonNode urlNode = item.get("url");
            JsonNode titleNode = item.get("title");
            JsonNode snippetNode = item.get("snippet");
            JsonNode summaryNode = item.get("summary");
            JsonNode dateNode = item.get("date");

            if (urlNode == null || !urlNode.isTextual() || urlNode.asText().isEmpty()) {
                throw new IllegalStateException("DeepSeek returned an invalid response body");
            }
            if (!isNullOrTextual(titleNode) || !isNullOrTextual(snippetNode)
                    || !isNullOrTextual(summaryNode) || !isNullOrTextual(dateNode)) {
                throw new IllegalStateException("DeepSeek returned an invalid response body");
            }

            String url = urlNode.asText();
            String title = nonEmptyTextOrNull(titleNode);
            String snippet = nonEmptyTextOrNull(snippetNode);
            String summary = nonEmptyTextOrNull(summaryNode);
            String publishedAt = nonEmptyTextOrNull(dateNode);
            String siteName = firstNonBlankText(item, "site_name", "siteName");
            if (siteName == null) {
                siteName = extractHostname(url);
            }
            sources.add(new SearchSource(url, title, snippet, summary, publishedAt, siteName));
        }
        String content = firstNonBlankText(payload, "content");
        return new SingleSearchResult(content, sources, false);
    }

    static SingleSearchResult mergeSearchResults(
            List<String> queries,
            List<SingleSearchResult> results,
            int maxResults
    ) {
        Set<String> seenUrls = new LinkedHashSet<>();
        List<SearchSource> mergedSources = new ArrayList<>();
        int maxRanks = 0;
        for (SingleSearchResult r : results) {
            if (r != null) {
                maxRanks = Math.max(maxRanks, r.sources().size());
            }
        }
        boolean droppedSource = false;
        mergeLoop:
        for (int rank = 0; rank < maxRanks; rank++) {
            for (SingleSearchResult r : results) {
                if (r == null || rank >= r.sources().size()) {
                    continue;
                }
                SearchSource source = r.sources().get(rank);
                if (seenUrls.add(source.url())) {
                    if (mergedSources.size() == maxResults) {
                        droppedSource = true;
                        break mergeLoop;
                    }
                    mergedSources.add(source);
                }
            }
        }

        List<String> contents = new ArrayList<>();
        for (int i = 0; i < results.size(); i++) {
            SingleSearchResult r = results.get(i);
            if (r != null && r.content() != null && !r.content().isEmpty()) {
                contents.add("### " + queries.get(i) + "\n\n" + r.content());
            }
        }
        boolean anyTruncated = droppedSource || results.stream().anyMatch(r -> r != null && r.truncated());
        String combinedContent = contents.isEmpty() ? null : String.join("\n\n", contents);
        return new SingleSearchResult(combinedContent, mergedSources, anyTruncated);
    }

    static SearchSource boundSourceSummary(SearchSource source) {
        String boundedSummary = boundExcerpt(source.summary());
        String boundedSnippet = boundExcerpt(source.snippet());
        return new SearchSource(
                source.url(),
                source.title(),
                boundedSnippet,
                boundedSummary,
                source.publishedAt(),
                source.siteName()
        );
    }

    static String boundExcerpt(String text) {
        if (text == null) {
            return null;
        }
        String collapsed = text.replaceAll("\\s+", " ").trim();
        if (collapsed.isEmpty()) {
            return null;
        }
        if (collapsed.length() <= DeepSeekWebTools.SUMMARY_MAX_CHARS) {
            return collapsed;
        }
        return truncateWithoutSplittingSurrogatePair(
                collapsed, DeepSeekWebTools.SUMMARY_MAX_CHARS - SUMMARY_ELLIPSIS.length())
                + SUMMARY_ELLIPSIS;
    }

    static String formatSearchOutput(SingleSearchResult result) {
        List<String> parts = new ArrayList<>();
        parts.add(DeepSeekWebTools.EXTERNAL_WEB_CONTENT_NOTICE);

        if (result.content() != null && !result.content().isEmpty()) {
            parts.add(result.content());
        }

        if (!result.sources().isEmpty()) {
            List<String> lines = new ArrayList<>(result.sources().size());
            for (SearchSource source : result.sources()) {
                String label = sourceLabel(source.url(), source.title());
                List<String> meta = new ArrayList<>(2);
                String excerpt = (source.summary() != null && !source.summary().isEmpty())
                        ? source.summary()
                        : source.snippet();
                if (excerpt != null && !excerpt.isEmpty()) {
                    meta.add(excerpt);
                }
                if (source.publishedAt() != null && !source.publishedAt().isEmpty()) {
                    meta.add("(" + source.publishedAt() + ")");
                }
                String suffix = meta.isEmpty() ? "" : " \u2014 " + String.join(" ", meta);
                lines.add("- [" + label + "](" + source.url() + ")" + suffix);
            }
            parts.add("Sources:\n" + String.join("\n", lines));
        } else if (result.content() == null || result.content().isEmpty()) {
            parts.add("No results found.");
        }

        if (result.truncated()) {
            parts.add("(Showing the first " + result.sources().size() + " sources. Refine the query for more.)");
        }
        parts.add(DeepSeekWebTools.CITE_SOURCES_NOTICE);
        return String.join("\n\n", parts);
    }

    static List<Map<String, Object>> toSourceDtos(List<SearchSource> sources) {
        List<Map<String, Object>> sourceDtos = new ArrayList<>(sources.size());
        for (SearchSource src : sources) {
            Map<String, Object> dto = new LinkedHashMap<>();
            dto.put("title", src.title() != null && !src.title().isEmpty() ? src.title() : sourceLabel(src.url(), null));
            dto.put("url", src.url());
            if (src.snippet() != null && !src.snippet().isEmpty()) {
                dto.put("snippet", src.snippet());
            } else if (src.summary() != null && !src.summary().isEmpty()) {
                dto.put("snippet", src.summary());
            }
            if (src.publishedAt() != null && !src.publishedAt().isEmpty()) {
                dto.put("publishedAt", src.publishedAt());
            }
            if (src.siteName() != null && !src.siteName().isEmpty()) {
                dto.put("siteName", src.siteName());
            }
            sourceDtos.add(dto);
        }
        return sourceDtos;
    }

    static String sourceLabel(String url, String title) {
        if (title != null && !title.isEmpty()) {
            return title;
        }
        String host = extractHostname(url);
        return host != null ? host : url;
    }

    static String extractHostname(String url) {
        try {
            URI uri = URI.create(url);
            String host = uri.getHost();
            return (host != null && !host.isBlank()) ? host : null;
        } catch (Exception e) {
            return null;
        }
    }

    static String firstNonBlankText(JsonNode node, String... fields) {
        for (String f : fields) {
            JsonNode child = node.get(f);
            if (child != null && child.isTextual() && !child.asText().isBlank()) {
                return child.asText();
            }
        }
        return null;
    }

    static String truncateWithoutSplittingSurrogatePair(String s, int maxChars) {
        if (s.length() <= maxChars) {
            return s;
        }
        if (maxChars <= 0) {
            return "";
        }
        int end = maxChars;
        if (Character.isHighSurrogate(s.charAt(end - 1))) {
            end--;
        }
        return s.substring(0, end);
    }

    static String truncateCodePoints(String s, int maxCodePoints) {
        int cpCount = s.codePointCount(0, s.length());
        if (cpCount <= maxCodePoints) {
            return s;
        }
        int endIdx = s.offsetByCodePoints(0, maxCodePoints);
        return s.substring(0, endIdx);
    }

    private static boolean isNullOrTextual(JsonNode node) {
        return node == null || node.isNull() || node.isTextual();
    }

    private static String nonEmptyTextOrNull(JsonNode node) {
        return (node != null && node.isTextual() && !node.asText().isEmpty()) ? node.asText() : null;
    }
}
