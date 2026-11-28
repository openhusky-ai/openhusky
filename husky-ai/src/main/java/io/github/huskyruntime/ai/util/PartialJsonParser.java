package io.github.huskyruntime.ai.util;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import io.github.huskyruntime.ai.transport.ProviderConfig;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Single-pass {@code O(n)} tolerant parser for incomplete/streaming JSON tool-call arguments,
 * modeled after {@code pi-ai/src/utils/streaming-json.ts}.
 *
 * <p>Handles unterminated strings, dangling escape sequences ({@code \}, incomplete hex escapes),
 * unclosed nested objects/arrays, trailing commas/colons, incomplete key/value pairs,
 * and truncated literals/numbers ({@code tru}, {@code fals}, {@code nul}, {@code 12.}, {@code 12e+}).
 * Never throws; returns {@link Optional#empty()} when no recoverable JSON value exists.</p>
 */
public final class PartialJsonParser {

    private static final Pattern COMPLETE_NUMBER =
            Pattern.compile("^-?(?:0|[1-9]\\d*)(?:\\.\\d+)?(?:[eE][+-]?\\d+)?$");
    private static final Pattern TRAILING_DOT_NUMBER =
            Pattern.compile("^(-?(?:0|[1-9]\\d*))\\.$");
    private static final Pattern TRAILING_EXPONENT_NUMBER =
            Pattern.compile("^(-?(?:0|[1-9]\\d*)(?:\\.\\d+)?)[eE][+-]?$");
    private static final int MAX_PENDING_SCALAR_LENGTH = 64;

    private PartialJsonParser() {}

    /**
     * Parses a complete or partial JSON string into a {@link JsonNode}.
     *
     * @return parsed {@link JsonNode}, or {@link Optional#empty()} if empty or unrecoverable
     */
    public static Optional<JsonNode> parse(String partialJson) {
        if (partialJson == null || partialJson.isBlank()) {
            return Optional.empty();
        }
        String trimmed = partialJson.trim();
        if (looksPotentiallyComplete(trimmed)) {
            try {
                JsonNode direct = ProviderConfig.sharedObjectMapper().readTree(trimmed);
                if (direct != null && !direct.isMissingNode()) {
                    return Optional.of(direct);
                }
            } catch (Exception ignored) {
                // Fall through to O(n) streaming state machine.
            }
        }
        return parsePartialStateMachine(trimmed);
    }

    private static boolean looksPotentiallyComplete(String s) {
        char first = s.charAt(0);
        char last = s.charAt(s.length() - 1);
        return (first == '{' && last == '}')
                || (first == '[' && last == ']')
                || (first == '"' && last == '"' && s.length() >= 2)
                || ("true".equals(s) || "false".equals(s) || "null".equals(s))
                || ((first == '-' || (first >= '0' && first <= '9'))
                        && (last >= '0' && last <= '9'));
    }

    private static Optional<JsonNode> parsePartialStateMachine(String text) {
        ObjectMapper mapper = ProviderConfig.sharedObjectMapper();
        JsonNodeFactory factory = mapper.getNodeFactory();

        List<Frame> stack = new ArrayList<>(8);
        JsonNode root = null;
        boolean done = false;

        boolean inString = false;
        boolean stringIsKey = false;
        StringBuilder stringBuf = null;
        String escape = "";

        StringBuilder scalarBuf = null;
        boolean scalarActive = false;

        int len = text.length();
        for (int i = 0; i < len && !done; i++) {
            char c = text.charAt(i);

            if (inString) {
                if (!escape.isEmpty()) {
                    if ("\\".equals(escape)) {
                        char decoded = decodeSimpleEscape(c);
                        if (decoded != 0) {
                            escape = "";
                            stringBuf.append(decoded);
                            continue;
                        }
                        if (c == 'u') {
                            escape = "\\u";
                            continue;
                        }
                        escape = "";
                        stringBuf.append('\\');
                        // Fall through to process current char normally.
                    } else {
                        if (isHexDigit(c)) {
                            escape += c;
                            if (escape.length() == 6) {
                                int codePoint = Integer.parseInt(escape.substring(2), 16);
                                stringBuf.append((char) codePoint);
                                escape = "";
                            }
                            continue;
                        }
                        stringBuf.append(escape);
                        escape = "";
                        // Fall through to process current char normally.
                    }
                }

                if (c == '"') {
                    inString = false;
                    escape = "";
                    String finished = stringBuf.toString();
                    stringBuf = null;
                    if (stringIsKey) {
                        if (!stack.isEmpty()) {
                            Frame top = stack.get(stack.size() - 1);
                            top.key = finished;
                            top.phase = Phase.COLON;
                        }
                    } else {
                        root = placeValue(stack, root, TextNode.valueOf(finished));
                        done = valueEnded(stack, root);
                    }
                    continue;
                }
                if (c == '\\') {
                    escape = "\\";
                    continue;
                }
                stringBuf.append(c);
                continue;
            }

            if (scalarActive) {
                if (!isDelimiter(c)) {
                    scalarBuf.append(c);
                    continue;
                }
                String token = scalarBuf.toString();
                scalarBuf = null;
                scalarActive = false;
                JsonNode val = scalarValue(token, factory);
                if (val != null) {
                    root = placeValue(stack, root, val);
                } else if (stack.isEmpty() && root == null) {
                    return Optional.empty();
                }
                done = valueEnded(stack, root);
                if (done) {
                    break;
                }
                // Fall through to process delimiter char c.
            }

            switch (c) {
                case ' ', '\t', '\n', '\r' -> {
                    // Ignore whitespace.
                }
                case '"' -> {
                    Frame top = stack.isEmpty() ? null : stack.get(stack.size() - 1);
                    if (top != null && !top.isArray && (top.phase == Phase.KEY || top.phase == Phase.COMMA)) {
                        inString = true;
                        stringIsKey = true;
                        stringBuf = new StringBuilder(16);
                    } else if (canAcceptValue(stack, root)) {
                        inString = true;
                        stringIsKey = false;
                        stringBuf = new StringBuilder(32);
                    }
                }
                case '{', '[' -> {
                    if (canAcceptValue(stack, root)) {
                        boolean isArray = (c == '[');
                        JsonNode container = isArray ? mapper.createArrayNode() : mapper.createObjectNode();
                        root = placeValue(stack, root, container);
                        stack.add(new Frame(container, isArray));
                    }
                }
                case '}', ']' -> {
                    if (stack.isEmpty()) {
                        if (root == null) {
                            return Optional.empty();
                        }
                        continue;
                    }
                    stack.remove(stack.size() - 1);
                    done = valueEnded(stack, root);
                }
                case ':' -> {
                    if (!stack.isEmpty()) {
                        Frame top = stack.get(stack.size() - 1);
                        if (!top.isArray && top.phase == Phase.COLON) {
                            top.phase = Phase.VALUE;
                        }
                    } else if (root == null) {
                        return Optional.empty();
                    }
                }
                case ',' -> {
                    if (!stack.isEmpty()) {
                        Frame top = stack.get(stack.size() - 1);
                        top.phase = top.isArray ? Phase.VALUE : Phase.KEY;
                        if (!top.isArray) {
                            top.key = null;
                        }
                    } else if (root == null) {
                        return Optional.empty();
                    }
                }
                default -> {
                    if (canAcceptValue(stack, root)) {
                        scalarActive = true;
                        scalarBuf = new StringBuilder(16);
                        scalarBuf.append(c);
                    } else if (stack.isEmpty() && root == null) {
                        return Optional.empty();
                    }
                }
            }
        }

        if (inString && !stringIsKey && stringBuf != null) {
            root = placeValue(stack, root, TextNode.valueOf(stringBuf.toString()));
        } else if (scalarActive && scalarBuf != null) {
            String token = scalarBuf.toString();
            if (token.length() <= MAX_PENDING_SCALAR_LENGTH) {
                JsonNode pending = pendingScalarValue(token, factory);
                if (pending != null) {
                    root = placeValue(stack, root, pending);
                }
            }
        }

        return Optional.ofNullable(root);
    }

    private static boolean canAcceptValue(List<Frame> stack, JsonNode root) {
        if (stack.isEmpty()) {
            return root == null;
        }
        Frame top = stack.get(stack.size() - 1);
        if (top.isArray) {
            return true;
        }
        return (top.phase == Phase.VALUE || top.phase == Phase.COLON) && top.key != null;
    }

    private static JsonNode placeValue(List<Frame> stack, JsonNode root, JsonNode value) {
        if (stack.isEmpty()) {
            return root == null ? value : root;
        }
        Frame top = stack.get(stack.size() - 1);
        if (top.isArray) {
            ((ArrayNode) top.container).add(value);
        } else if ((top.phase == Phase.VALUE || top.phase == Phase.COLON) && top.key != null) {
            ((ObjectNode) top.container).set(top.key, value);
        }
        return root == null ? top.container : root;
    }

    private static boolean valueEnded(List<Frame> stack, JsonNode root) {
        if (stack.isEmpty()) {
            return root != null;
        }
        stack.get(stack.size() - 1).phase = Phase.COMMA;
        return false;
    }

    private static char decodeSimpleEscape(char c) {
        return switch (c) {
            case '"' -> '"';
            case '\\' -> '\\';
            case '/' -> '/';
            case 'b' -> '\b';
            case 'f' -> '\f';
            case 'n' -> '\n';
            case 'r' -> '\r';
            case 't' -> '\t';
            default -> 0;
        };
    }

    private static boolean isDelimiter(char c) {
        return c == ' ' || c == '\t' || c == '\n' || c == '\r'
                || c == ',' || c == ':' || c == '{' || c == '}'
                || c == '[' || c == ']' || c == '"';
    }

    private static boolean isHexDigit(char c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
    }

    private static JsonNode scalarValue(String token, JsonNodeFactory factory) {
        if ("true".equals(token)) {
            return BooleanNode.TRUE;
        }
        if ("false".equals(token)) {
            return BooleanNode.FALSE;
        }
        if ("null".equals(token)) {
            return NullNode.instance;
        }
        if (COMPLETE_NUMBER.matcher(token).matches()) {
            return parseNumberNode(token, factory);
        }
        return null;
    }

    private static JsonNode pendingScalarValue(String token, JsonNodeFactory factory) {
        if ("true".startsWith(token)) {
            return BooleanNode.TRUE;
        }
        if ("false".startsWith(token)) {
            return BooleanNode.FALSE;
        }
        if ("null".startsWith(token)) {
            return NullNode.instance;
        }
        if (COMPLETE_NUMBER.matcher(token).matches()) {
            return parseNumberNode(token, factory);
        }
        Matcher dotMatcher = TRAILING_DOT_NUMBER.matcher(token);
        if (dotMatcher.matches()) {
            return parseNumberNode(dotMatcher.group(1), factory);
        }
        Matcher expMatcher = TRAILING_EXPONENT_NUMBER.matcher(token);
        if (expMatcher.matches()) {
            return parseNumberNode(expMatcher.group(1), factory);
        }
        return null;
    }

    private static JsonNode parseNumberNode(String numText, JsonNodeFactory factory) {
        try {
            if (numText.indexOf('.') < 0 && numText.indexOf('e') < 0 && numText.indexOf('E') < 0) {
                try {
                    long l = Long.parseLong(numText);
                    if (l >= Integer.MIN_VALUE && l <= Integer.MAX_VALUE) {
                        return factory.numberNode((int) l);
                    }
                    return factory.numberNode(l);
                } catch (NumberFormatException ignored) {
                    return factory.numberNode(new BigInteger(numText));
                }
            }
            double d = Double.parseDouble(numText);
            if (Double.isFinite(d)) {
                return factory.numberNode(d);
            }
            return factory.numberNode(new BigDecimal(numText));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private enum Phase {
        KEY, COLON, VALUE, COMMA
    }

    private static final class Frame {
        final JsonNode container;
        final boolean isArray;
        String key;
        Phase phase;

        Frame(JsonNode container, boolean isArray) {
            this.container = container;
            this.isArray = isArray;
            this.phase = isArray ? Phase.VALUE : Phase.KEY;
        }
    }
}
