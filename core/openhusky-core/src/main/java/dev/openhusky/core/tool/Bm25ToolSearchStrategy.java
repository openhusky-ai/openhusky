package dev.openhusky.core.tool;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Stateless pure-Java BM25 {@link ToolSearchStrategy} (RFC-032 §3–§3.2).
 *
 * <p>Built strictly per invocation over {@link ToolSearchRequest#candidates()} without caching
 * across steps, sessions, or tenants. Uses {@code k1 = 1.2}, {@code b = 0.75}, weighting
 * tool name {@code 2×} and group, group description, and description {@code 1×} each.</p>
 */
public final class Bm25ToolSearchStrategy implements ToolSearchStrategy {

    private static final double K1 = 1.2;
    private static final double B = 0.75;

    private record IndexedDoc(String name, Map<String, Integer> termFreq, int docLength) {}

    private record ScoredDoc(String name, boolean exactName, double score) {}

    private static final Comparator<ScoredDoc> SCORE_ORDER = (a, b) -> {
        if (a.exactName != b.exactName) {
            return a.exactName ? -1 : 1;
        }
        int cmp = Double.compare(b.score, a.score);
        if (cmp != 0) {
            return cmp;
        }
        return a.name.compareTo(b.name);
    };

    public Bm25ToolSearchStrategy() {
    }

    @Override
    public List<String> search(ToolSearchRequest request) {
        if (request == null) {
            return List.of();
        }
        return rank(request.candidates(), request.query(), request.limit());
    }

    private static List<String> rank(List<ToolSearchCandidate> candidates, String query, int limit) {
        if (candidates == null || candidates.isEmpty() || query == null || query.isBlank() || limit <= 0) {
            return List.of();
        }
        String trimmedQuery = query.trim();
        Set<String> queryTerms = tokenizeForQuery(query);

        int n = candidates.size();
        List<IndexedDoc> docs = new ArrayList<>(n);
        Map<String, Integer> docFreq = new HashMap<>();
        long totalDocLength = 0L;

        for (int i = 0; i < n; i++) {
            ToolSearchCandidate candidate = candidates.get(i);
            Map<String, Integer> tf = new HashMap<>();
            int dl = 0;
            dl += addFieldTokens(tf, candidate.name(), 2);
            if (candidate.group() != null) {
                dl += addFieldTokens(tf, candidate.group(), 1);
            }
            if (candidate.groupDescription() != null) {
                dl += addFieldTokens(tf, candidate.groupDescription(), 1);
            }
            dl += addFieldTokens(tf, candidate.description(), 1);
            totalDocLength += dl;
            for (String term : tf.keySet()) {
                docFreq.merge(term, 1, Integer::sum);
            }
            docs.add(new IndexedDoc(candidate.name(), tf, dl));
        }

        double avgdl = totalDocLength == 0L ? 0.0 : (double) totalDocLength / n;
        Map<String, Double> idfByTerm = new HashMap<>(queryTerms.size());
        for (String term : queryTerms) {
            int df = docFreq.getOrDefault(term, 0);
            if (df > 0) {
                double idf = Math.log(1.0 + (n - df + 0.5) / (df + 0.5));
                idfByTerm.put(term, idf);
            }
        }

        List<ScoredDoc> matches = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            IndexedDoc doc = docs.get(i);
            String name = doc.name;
            boolean exactName = name.equals(query) || name.equals(trimmedQuery);
            double score = 0.0;
            if (avgdl > 0.0 && !idfByTerm.isEmpty()) {
                double lengthNorm = K1 * (1.0 - B + B * (doc.docLength / avgdl));
                for (Map.Entry<String, Double> entry : idfByTerm.entrySet()) {
                    Integer freq = doc.termFreq.get(entry.getKey());
                    if (freq != null && freq > 0) {
                        double tfVal = freq;
                        score += entry.getValue() * (tfVal * (K1 + 1.0)) / (tfVal + lengthNorm);
                    }
                }
            }
            if (exactName || score > 0.0) {
                matches.add(new ScoredDoc(name, exactName, score));
            }
        }

        if (matches.isEmpty()) {
            return List.of();
        }
        matches.sort(SCORE_ORDER);
        int resultSize = Math.min(limit, matches.size());
        List<String> result = new ArrayList<>(resultSize);
        for (int i = 0; i < resultSize; i++) {
            result.add(matches.get(i).name);
        }
        return result;
    }

    private static int addFieldTokens(Map<String, Integer> tf, String text, int weight) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        List<String> tokens = tokenizeForIndex(text);
        for (int i = 0, n = tokens.size(); i < n; i++) {
            tf.merge(tokens.get(i), weight, Integer::sum);
        }
        return tokens.size() * weight;
    }

    private static List<String> tokenizeForIndex(String text) {
        List<String> tokens = new ArrayList<>();
        tokenize(text, true, tokens);
        return tokens;
    }

    private static Set<String> tokenizeForQuery(String text) {
        List<String> raw = new ArrayList<>();
        tokenize(text, false, raw);
        return new LinkedHashSet<>(raw);
    }

    private static void tokenize(String text, boolean indexMode, List<String> out) {
        if (text == null || text.isEmpty()) {
            return;
        }
        int len = text.length();
        int i = 0;
        while (i < len) {
            int cp = text.codePointAt(i);
            if (isHan(cp)) {
                int segStart = i;
                while (i < len) {
                    int nextCp = text.codePointAt(i);
                    if (!isHan(nextCp)) {
                        break;
                    }
                    i += Character.charCount(nextCp);
                }
                emitHanSegment(text, segStart, i, indexMode, out);
            } else if (Character.isLetterOrDigit(cp)) {
                int segStart = i;
                while (i < len) {
                    int nextCp = text.codePointAt(i);
                    if (isHan(nextCp) || !Character.isLetterOrDigit(nextCp)) {
                        break;
                    }
                    i += Character.charCount(nextCp);
                }
                emitLatinSegment(text, segStart, i, out);
            } else {
                i += Character.charCount(cp);
            }
        }
    }

    private static boolean isHan(int cp) {
        return Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN;
    }

    private static void emitHanSegment(String text, int start, int end, boolean indexMode, List<String> out) {
        List<String> chars = new ArrayList<>();
        int i = start;
        while (i < end) {
            int cp = text.codePointAt(i);
            int cc = Character.charCount(cp);
            chars.add(text.substring(i, i + cc));
            i += cc;
        }
        int count = chars.size();
        if (indexMode) {
            for (int j = 0; j < count; j++) {
                out.add(chars.get(j));
            }
            for (int j = 0; j + 1 < count; j++) {
                out.add(chars.get(j) + chars.get(j + 1));
            }
        } else {
            if (count == 1) {
                out.add(chars.get(0));
            } else {
                for (int j = 0; j + 1 < count; j++) {
                    out.add(chars.get(j) + chars.get(j + 1));
                }
            }
        }
    }

    private static void emitLatinSegment(String text, int start, int end, List<String> out) {
        int tokenStart = start;
        int prevCp = -1;
        int i = start;
        while (i < end) {
            int cp = text.codePointAt(i);
            int cc = Character.charCount(cp);
            if (prevCp != -1) {
                boolean prevLowerOrDigit = Character.isLowerCase(prevCp) || Character.isDigit(prevCp);
                boolean currUpper = Character.isUpperCase(cp);
                boolean nextLower = (i + cc < end) && Character.isLowerCase(text.codePointAt(i + cc));
                if ((prevLowerOrDigit && currUpper) || (Character.isUpperCase(prevCp) && currUpper && nextLower)) {
                    addNormalizedToken(text, tokenStart, i, out);
                    tokenStart = i;
                }
            }
            prevCp = cp;
            i += cc;
        }
        addNormalizedToken(text, tokenStart, end, out);
    }

    private static void addNormalizedToken(String text, int start, int end, List<String> out) {
        if (start < end) {
            out.add(text.substring(start, end).toLowerCase(Locale.ROOT));
        }
    }
}
