package io.github.huskyruntime.agui;

import java.util.Objects;

/**
 * Minimal RFC 6902 JSON Patch operation with RFC 6901 JSON Pointer segment escaping.
 */
public record JsonPatchOp(String op, String path, Object value) {

    public JsonPatchOp {
        op = Objects.requireNonNull(op, "op");
        path = Objects.requireNonNull(path, "path");
    }

    public static JsonPatchOp add(String path, Object value) {
        return new JsonPatchOp("add", path, value);
    }

    public static JsonPatchOp replace(String path, Object value) {
        return new JsonPatchOp("replace", path, value);
    }

    public static JsonPatchOp remove(String path) {
        return new JsonPatchOp("remove", path, null);
    }

    /**
     * RFC 6901 JSON Pointer segment escaping ({@code ~} -&gt; {@code ~0}, {@code /} -&gt; {@code ~1}).
     */
    public static String escapeSegment(String segment) {
        if (segment == null || segment.isEmpty()) {
            return "";
        }
        return segment.replace("~", "~0").replace("/", "~1");
    }

    /**
     * Builds an RFC 6901 JSON Pointer from unescaped path segments.
     */
    public static String pointer(String... segments) {
        if (segments == null || segments.length == 0) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (String segment : segments) {
            sb.append('/').append(escapeSegment(segment));
        }
        return sb.toString();
    }
}
