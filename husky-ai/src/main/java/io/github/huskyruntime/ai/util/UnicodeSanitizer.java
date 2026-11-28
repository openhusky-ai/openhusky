package io.github.huskyruntime.ai.util;

/**
 * Removes unpaired UTF-16 surrogate characters from outbound text.
 *
 * <p>Unpaired high surrogates ({@code 0xD800-0xDBFF} not followed by a low surrogate) and
 * unpaired low surrogates ({@code 0xDC00-0xDFFF} not preceded by a high surrogate) cause
 * JSON serialization/validation errors (HTTP 400) across LLM providers when strings such as
 * emojis or supplementary CJK characters are truncated mid-pair.</p>
 *
 * <p>Uses a zero-allocation {@code O(n)} fast path that returns the input reference unchanged
 * when no unpaired surrogates are present.</p>
 */
public final class UnicodeSanitizer {

    private UnicodeSanitizer() {}

    /**
     * Returns {@code text} with any unpaired UTF-16 surrogate characters removed,
     * preserving valid surrogate pairs (such as full emojis).
     *
     * <p>Returns the exact same {@link String} instance without allocation when {@code text}
     * is {@code null}, empty, or contains no unpaired surrogates.</p>
     */
    public static String sanitizeSurrogates(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        int len = text.length();
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            if (!Character.isSurrogate(c)) {
                continue;
            }
            if (Character.isHighSurrogate(c) && i + 1 < len && Character.isLowSurrogate(text.charAt(i + 1))) {
                i++;
                continue;
            }
            return sanitizeSlow(text, i, len);
        }
        return text;
    }

    private static String sanitizeSlow(String text, int firstBadIndex, int len) {
        StringBuilder sb = new StringBuilder(len - 1);
        sb.append(text, 0, firstBadIndex);
        for (int i = firstBadIndex + 1; i < len; i++) {
            char c = text.charAt(i);
            if (!Character.isSurrogate(c)) {
                sb.append(c);
            } else if (Character.isHighSurrogate(c) && i + 1 < len && Character.isLowSurrogate(text.charAt(i + 1))) {
                sb.append(c);
                sb.append(text.charAt(i + 1));
                i++;
            }
        }
        return sb.toString();
    }
}
