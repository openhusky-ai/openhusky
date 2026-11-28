package io.github.huskyruntime.mcp;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Naming strategies that map {@code (serverName, toolName)} pairs into LLM-safe tool identifiers
 * compatible with OpenAI, Anthropic, and Gemini ({@code [a-zA-Z0-9_-]}, max 64 characters).
 */
public enum McpToolNaming {

    MCP_PREFIXED {
        @Override
        String formatRaw(String sanitizedServer, String sanitizedTool) {
            return "mcp__" + sanitizedServer + "__" + sanitizedTool;
        }
    },
    SERVER_PREFIXED {
        @Override
        String formatRaw(String sanitizedServer, String sanitizedTool) {
            return sanitizedServer + "__" + sanitizedTool;
        }
    },
    RAW {
        @Override
        String formatRaw(String sanitizedServer, String sanitizedTool) {
            return sanitizedTool;
        }
    };

    private static final int MAX_LENGTH = 64;
    private static final int TRUNCATED_PREFIX_LENGTH = 55;
    private static final Pattern DISALLOWED_CHARS = Pattern.compile("[^a-zA-Z0-9_-]");

    abstract String formatRaw(String sanitizedServer, String sanitizedTool);

    public String format(String serverName, String toolName) {
        String rawServer = Objects.requireNonNull(serverName, "serverName");
        String rawTool = Objects.requireNonNull(toolName, "toolName");

        String sanitizedServer = sanitize(rawServer);
        String sanitizedTool = sanitize(rawTool);
        String candidate = formatRaw(sanitizedServer, sanitizedTool);
        if (candidate.isEmpty()) {
            candidate = "mcp_tool";
        }
        if (candidate.length() <= MAX_LENGTH) {
            return candidate;
        }
        String hash8 = shortSha256(rawServer + "/" + rawTool);
        return candidate.substring(0, TRUNCATED_PREFIX_LENGTH) + "_" + hash8;
    }

    private static String sanitize(String input) {
        String cleaned = DISALLOWED_CHARS.matcher(input).replaceAll("_");
        return cleaned.isEmpty() ? "_" : cleaned;
    }

    private static String shortSha256(String input) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 4);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
