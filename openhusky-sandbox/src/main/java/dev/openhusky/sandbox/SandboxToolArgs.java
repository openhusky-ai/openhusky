package dev.openhusky.sandbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.openhusky.ai.transport.ProviderConfig;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Shared argument parsing and UTF-8 text/binary helpers for {@link SandboxToolkit} tools.
 */
final class SandboxToolArgs {

    static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();

    private SandboxToolArgs() {}

    static String optionalNonBlankString(Map<String, Object> args, String key) {
        if (args == null) {
            return null;
        }
        Object raw = args.get(key);
        if (raw instanceof String s && !s.isBlank()) {
            return s.trim();
        }
        return null;
    }

    static String optionalRawString(Map<String, Object> args, String key) {
        if (args == null) {
            return null;
        }
        Object raw = args.get(key);
        return raw instanceof String s ? s : null;
    }

    static String optionalRawStringAny(Map<String, Object> args, String... keys) {
        if (args == null) {
            return null;
        }
        for (String key : keys) {
            Object raw = args.get(key);
            if (raw instanceof String s) {
                return s;
            }
        }
        return null;
    }

    static Integer optionalIntBoxed(Map<String, Object> args, String key) {
        if (args == null) {
            return null;
        }
        Object raw = args.get(key);
        if (raw instanceof Number n) {
            return n.intValue();
        }
        if (raw instanceof String s && !s.isBlank()) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    static boolean optionalBoolean(Map<String, Object> args, String key, boolean defaultValue) {
        if (args == null) {
            return defaultValue;
        }
        Object raw = args.get(key);
        if (raw instanceof Boolean b) {
            return b;
        }
        if (raw instanceof String s && !s.isBlank()) {
            return Boolean.parseBoolean(s.trim());
        }
        return defaultValue;
    }

    static boolean optionalBooleanAny(Map<String, Object> args, boolean defaultValue, String... keys) {
        if (args == null) {
            return defaultValue;
        }
        for (String key : keys) {
            if (args.containsKey(key) && args.get(key) != null) {
                return optionalBoolean(args, key, defaultValue);
            }
        }
        return defaultValue;
    }

    static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    static boolean hasNullByte(byte[] bytes) {
        for (byte b : bytes) {
            if (b == 0) {
                return true;
            }
        }
        return false;
    }

    static String decodeStrictUtf8(byte[] bytes) throws CharacterCodingException {
        return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString();
    }

    static List<String> splitLines(String text) {
        if (text.isEmpty()) {
            return List.of();
        }
        List<String> lines = new ArrayList<>();
        int start = 0;
        int len = text.length();
        while (start < len) {
            int nl = text.indexOf('\n', start);
            if (nl < 0) {
                int end = text.charAt(len - 1) == '\r' ? len - 1 : len;
                lines.add(text.substring(start, end));
                break;
            }
            int end = (nl > start && text.charAt(nl - 1) == '\r') ? nl - 1 : nl;
            lines.add(text.substring(start, end));
            start = nl + 1;
        }
        return lines;
    }
}
