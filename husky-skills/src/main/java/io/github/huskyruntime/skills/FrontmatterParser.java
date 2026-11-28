package io.github.huskyruntime.skills;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure JDK 21 YAML frontmatter parser and {@code agentskills.io} validator for {@code SKILL.md}.
 */
public final class FrontmatterParser {

    public static final int MAX_NAME_LENGTH = 64;
    public static final int MAX_DESCRIPTION_LENGTH = 1024;
    public static final int MAX_COMPATIBILITY_LENGTH = 500;

    private static final Pattern NAME_PATTERN = Pattern.compile("^[a-z0-9](?:[a-z0-9-]*[a-z0-9])?$");
    private static final Pattern BLOCK_SCALAR_HEADER = Pattern.compile("^([|>])([-+])?(?:\\s+#.*)?$");

    private FrontmatterParser() {}

    public record ParsedSkill(SkillMetadata metadata, String body) {}

    public static ParsedSkill parse(String rawContent) {
        return parse(rawContent, "unknown");
    }

    public static ParsedSkill parse(String rawContent, String sourceDescription) {
        if (rawContent == null) {
            throw new SkillException("SKILL.md content must not be null");
        }
        String normalized = stripBomAndNormalizeNewlines(rawContent);
        String[] lines = normalized.split("\n", -1);

        if (lines.length == 0 || !"---".equals(lines[0].trim())) {
            throw new SkillException("SKILL.md must begin with a YAML frontmatter '---' delimiter");
        }

        int closingIndex = -1;
        for (int i = 1; i < lines.length; i++) {
            String trimmed = lines[i].trim();
            if ("---".equals(trimmed) || "...".equals(trimmed)) {
                closingIndex = i;
                break;
            }
        }
        if (closingIndex < 0) {
            throw new SkillException("SKILL.md is missing closing YAML frontmatter delimiter ('---' or '...')");
        }

        List<String> frontmatterLines = new ArrayList<>(closingIndex - 1);
        for (int i = 1; i < closingIndex; i++) {
            frontmatterLines.add(lines[i]);
        }

        StringBuilder bodyBuilder = new StringBuilder();
        for (int i = closingIndex + 1; i < lines.length; i++) {
            if (i > closingIndex + 1) {
                bodyBuilder.append('\n');
            }
            bodyBuilder.append(lines[i]);
        }
        String body = bodyBuilder.toString().replaceFirst("^\\n+", "").stripTrailing();

        SkillMetadata metadata = parseFrontmatter(frontmatterLines, sourceDescription);
        return new ParsedSkill(metadata, body);
    }

    static void validateName(String name) {
        if (name == null || name.isBlank()) {
            throw new SkillException("Skill 'name' is required and must not be blank");
        }
        if (name.length() > MAX_NAME_LENGTH) {
            throw new SkillException("Skill 'name' exceeds max length " + MAX_NAME_LENGTH + ": " + name);
        }
        if (name.contains("--") || !NAME_PATTERN.matcher(name).matches()) {
            throw new SkillException("Invalid skill 'name' (must match lowercase alphanumeric/single-hyphen): " + name);
        }
    }

    static void validateDescription(String description) {
        if (description == null || description.isBlank()) {
            throw new SkillException("Skill 'description' is required and must not be blank");
        }
        if (description.length() > MAX_DESCRIPTION_LENGTH) {
            throw new SkillException("Skill 'description' exceeds max length " + MAX_DESCRIPTION_LENGTH);
        }
    }

    static void validateCompatibility(String compatibility) {
        if (compatibility != null && compatibility.length() > MAX_COMPATIBILITY_LENGTH) {
            throw new SkillException("Skill 'compatibility' exceeds max length " + MAX_COMPATIBILITY_LENGTH);
        }
    }

    private static SkillMetadata parseFrontmatter(List<String> lines, String sourceDescription) {
        String name = null;
        String description = null;
        String license = null;
        String compatibility = null;
        List<String> allowedTools = List.of();
        Map<String, String> nestedMetadata = new LinkedHashMap<>();

        int i = 0;
        while (i < lines.size()) {
            String line = lines.get(i);
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                i++;
                continue;
            }
            if (Character.isWhitespace(line.charAt(0))) {
                throw new SkillException("Unexpected indentation at top level of frontmatter: " + line);
            }

            KeyValue kv = splitKeyValue(line);
            String key = unquoteKey(kv.key());
            String rawVal = kv.rawValue();
            i++;

            if ("metadata".equals(key)) {
                if (rawVal.isEmpty() || rawVal.startsWith("#")) {
                    BlockSlice slice = collectIndentedBlock(lines, i, 0);
                    i = slice.nextIndex();
                    nestedMetadata.putAll(parseNestedMap(slice.lines()));
                } else if ("{}".equals(stripUnquotedComment(rawVal))) {
                    // Empty inline map
                } else {
                    throw new SkillException("'metadata' must be a YAML mapping");
                }
                continue;
            }

            if ("allowed-tools".equals(key)) {
                if (rawVal.isEmpty() || rawVal.startsWith("#")) {
                    BlockSlice slice = collectIndentedBlock(lines, i, 0);
                    i = slice.nextIndex();
                    allowedTools = parseBlockList(slice.lines());
                } else {
                    allowedTools = parseInlineAllowedTools(rawVal);
                }
                continue;
            }

            String parsedValue;
            Matcher blockMatcher = BLOCK_SCALAR_HEADER.matcher(rawVal.trim());
            if (blockMatcher.matches()) {
                char style = blockMatcher.group(1).charAt(0);
                String chomp = blockMatcher.group(2);
                BlockSlice slice = collectIndentedBlock(lines, i, 0);
                i = slice.nextIndex();
                parsedValue = parseBlockScalar(slice.lines(), style, chomp);
            } else if (rawVal.isEmpty() || rawVal.startsWith("#")) {
                // Skip optional indented children for unknown keys or treat as empty scalar
                BlockSlice slice = collectIndentedBlock(lines, i, 0);
                i = slice.nextIndex();
                parsedValue = "";
            } else {
                parsedValue = parseScalarValue(rawVal);
            }

            switch (key) {
                case "name" -> name = parsedValue;
                case "description" -> description = parsedValue;
                case "license" -> license = parsedValue.isBlank() ? null : parsedValue;
                case "compatibility" -> compatibility = parsedValue.isBlank() ? null : parsedValue;
                default -> {
                    // Ignore unknown top-level frontmatter keys per forward-compatibility.
                }
            }
        }

        return new SkillMetadata(name, description, license, compatibility, allowedTools, nestedMetadata, sourceDescription);
    }

    private static Map<String, String> parseNestedMap(List<String> blockLines) {
        Map<String, String> result = new LinkedHashMap<>();
        int i = 0;
        while (i < blockLines.size()) {
            String line = blockLines.get(i);
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                i++;
                continue;
            }
            int indent = countLeadingSpaces(line);
            KeyValue kv = splitKeyValue(trimmed);
            String k = unquoteKey(kv.key());
            String rawVal = kv.rawValue();
            i++;

            Matcher blockMatcher = BLOCK_SCALAR_HEADER.matcher(rawVal.trim());
            String v;
            if (blockMatcher.matches()) {
                char style = blockMatcher.group(1).charAt(0);
                String chomp = blockMatcher.group(2);
                BlockSlice slice = collectIndentedBlock(blockLines, i, indent);
                i = slice.nextIndex();
                v = parseBlockScalar(slice.lines(), style, chomp);
            } else {
                v = parseScalarValue(rawVal);
            }
            result.put(k, v);
        }
        return result;
    }

    private static List<String> parseBlockList(List<String> blockLines) {
        List<String> items = new ArrayList<>();
        for (String line : blockLines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            if (!trimmed.startsWith("-")) {
                throw new SkillException("Expected YAML list item starting with '-' under allowed-tools: " + line);
            }
            String rest = trimmed.substring(1).trim();
            String val = parseScalarValue(rest);
            if (!val.isBlank()) {
                items.add(val);
            }
        }
        return List.copyOf(items);
    }

    private static List<String> parseInlineAllowedTools(String rawVal) {
        String cleaned = stripUnquotedComment(rawVal);
        if (cleaned.startsWith("[")) {
            if (!cleaned.endsWith("]")) {
                throw new SkillException("Unclosed flow list in allowed-tools: " + rawVal);
            }
            String inner = cleaned.substring(1, cleaned.length() - 1).trim();
            if (inner.isEmpty()) {
                return List.of();
            }
            return parseFlowListItems(inner);
        }
        String scalar = parseScalarValue(rawVal);
        if (scalar.isBlank()) {
            return List.of();
        }
        String[] parts = scalar.trim().split("\\s+");
        List<String> result = new ArrayList<>(parts.length);
        for (String p : parts) {
            if (!p.isBlank()) {
                result.add(p);
            }
        }
        return List.copyOf(result);
    }

    private static List<String> parseFlowListItems(String inner) {
        List<String> items = new ArrayList<>();
        int len = inner.length();
        int i = 0;
        while (i < len) {
            while (i < len && Character.isWhitespace(inner.charAt(i))) {
                i++;
            }
            if (i >= len) {
                break;
            }
            char c = inner.charAt(i);
            if (c == '\'' || c == '"') {
                QuotedResult qr = readQuoted(inner, i, c);
                if (!qr.value().isBlank()) {
                    items.add(qr.value());
                }
                i = qr.nextIndex();
                while (i < len && Character.isWhitespace(inner.charAt(i))) {
                    i++;
                }
                if (i < len) {
                    if (inner.charAt(i) != ',') {
                        throw new SkillException("Expected ',' in flow list: " + inner);
                    }
                    i++;
                }
            } else {
                int comma = inner.indexOf(',', i);
                String token = (comma < 0 ? inner.substring(i) : inner.substring(i, comma)).trim();
                if (!token.isBlank()) {
                    items.add(token);
                }
                i = comma < 0 ? len : comma + 1;
            }
        }
        return List.copyOf(items);
    }

    private static BlockSlice collectIndentedBlock(List<String> lines, int startIndex, int parentIndent) {
        List<String> collected = new ArrayList<>();
        int i = startIndex;
        while (i < lines.size()) {
            String line = lines.get(i);
            if (line.trim().isEmpty()) {
                collected.add(line);
                i++;
                continue;
            }
            int indent = countLeadingSpaces(line);
            if (indent <= parentIndent) {
                break;
            }
            collected.add(line);
            i++;
        }
        // Trim trailing empty lines only back from next top-level key? No, keep them so |+ can preserve them.
        return new BlockSlice(collected, i);
    }

    private static String parseBlockScalar(List<String> rawLines, char style, String chomp) {
        if (rawLines.isEmpty()) {
            return "";
        }
        int baseIndent = -1;
        int lastNonBlankIdx = -1;
        for (int i = 0; i < rawLines.size(); i++) {
            String line = rawLines.get(i);
            if (!line.trim().isEmpty()) {
                if (baseIndent < 0) {
                    baseIndent = countLeadingSpaces(line);
                }
                lastNonBlankIdx = i;
            }
        }
        if (lastNonBlankIdx < 0) {
            if ("+".equals(chomp)) {
                return "\n".repeat(rawLines.size());
            }
            return "";
        }

        int effectiveCount = "+".equals(chomp) ? rawLines.size() : lastNonBlankIdx + 1;
        List<String> stripped = new ArrayList<>(effectiveCount);
        List<Boolean> moreIndented = new ArrayList<>(effectiveCount);
        for (int i = 0; i < effectiveCount; i++) {
            String line = rawLines.get(i);
            if (line.trim().isEmpty()) {
                stripped.add("");
                moreIndented.add(false);
            } else {
                int indent = countLeadingSpaces(line);
                int cut = Math.min(indent, baseIndent);
                stripped.add(line.substring(cut));
                moreIndented.add(indent > baseIndent);
            }
        }

        StringBuilder out = new StringBuilder();
        if (style == '|') {
            for (int i = 0; i < stripped.size(); i++) {
                if (i > 0) {
                    out.append('\n');
                }
                out.append(stripped.get(i));
            }
        } else {
            // Folded '>'
            for (int i = 0; i < stripped.size(); i++) {
                String cur = stripped.get(i);
                if (i == 0) {
                    out.append(cur);
                    continue;
                }
                String prev = stripped.get(i - 1);
                if (cur.isEmpty()) {
                    out.append('\n');
                } else if (prev.isEmpty()) {
                    if (i >= 2 && !stripped.get(i - 2).isEmpty()) {
                        // A single empty line between paragraphs already produced one '\n',
                        // which separates paragraphs without an extra blank line.
                    }
                    out.append(cur);
                } else if (moreIndented.get(i) || moreIndented.get(i - 1)) {
                    out.append('\n').append(cur);
                } else {
                    out.append(' ').append(cur);
                }
            }
        }

        if ("-".equals(chomp)) {
            return out.toString();
        }
        out.append('\n');
        return out.toString();
    }

    private static String parseScalarValue(String rawVal) {
        if (rawVal == null) {
            return "";
        }
        String trimmedLeading = rawVal.stripLeading();
        if (trimmedLeading.isEmpty() || trimmedLeading.startsWith("#")) {
            return "";
        }
        char first = trimmedLeading.charAt(0);
        if (first == '\'' || first == '"') {
            QuotedResult qr = readQuoted(trimmedLeading, 0, first);
            String trailing = trimmedLeading.substring(qr.nextIndex()).trim();
            if (!trailing.isEmpty() && !trailing.startsWith("#")) {
                throw new SkillException("Unexpected trailing characters after quoted scalar: " + trimmedLeading);
            }
            return qr.value();
        }
        return stripUnquotedComment(trimmedLeading);
    }

    private static QuotedResult readQuoted(String text, int startIdx, char quoteChar) {
        StringBuilder sb = new StringBuilder();
        int i = startIdx + 1;
        int len = text.length();
        while (i < len) {
            char c = text.charAt(i);
            if (quoteChar == '\'') {
                if (c == '\'') {
                    if (i + 1 < len && text.charAt(i + 1) == '\'') {
                        sb.append('\'');
                        i += 2;
                        continue;
                    }
                    return new QuotedResult(sb.toString(), i + 1);
                }
                sb.append(c);
                i++;
            } else {
                if (c == '"') {
                    return new QuotedResult(sb.toString(), i + 1);
                }
                if (c == '\\') {
                    if (i + 1 >= len) {
                        throw new SkillException("Unterminated escape sequence in double-quoted string");
                    }
                    char esc = text.charAt(i + 1);
                    switch (esc) {
                        case '"' -> sb.append('"');
                        case '\\' -> sb.append('\\');
                        case 'n' -> sb.append('\n');
                        case 't' -> sb.append('\t');
                        case 'r' -> sb.append('\r');
                        case '/' -> sb.append('/');
                        default -> throw new SkillException("Unsupported escape sequence \\" + esc + " in double-quoted string");
                    }
                    i += 2;
                } else {
                    sb.append(c);
                    i++;
                }
            }
        }
        throw new SkillException("Unterminated " + (quoteChar == '\'' ? "single" : "double") + "-quoted string");
    }

    private static String stripUnquotedComment(String raw) {
        String s = raw.stripLeading();
        if (s.startsWith("#")) {
            return "";
        }
        for (int i = 1; i < s.length(); i++) {
            if (s.charAt(i) == '#' && Character.isWhitespace(s.charAt(i - 1))) {
                return s.substring(0, i).trim();
            }
        }
        return s.trim();
    }

    private static KeyValue splitKeyValue(String line) {
        int colonIdx = -1;
        char inQuote = 0;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (inQuote != 0) {
                if (c == inQuote) {
                    inQuote = 0;
                }
                continue;
            }
            if (c == '\'' || c == '"') {
                inQuote = c;
                continue;
            }
            if (c == ':') {
                if (i + 1 == line.length() || Character.isWhitespace(line.charAt(i + 1))) {
                    colonIdx = i;
                    break;
                }
            }
        }
        if (colonIdx <= 0) {
            throw new SkillException("Invalid YAML key-value line in frontmatter: " + line);
        }
        String key = line.substring(0, colonIdx).trim();
        String val = line.substring(colonIdx + 1).trim();
        return new KeyValue(key, val);
    }

    private static String unquoteKey(String key) {
        if (key.length() >= 2 && ((key.startsWith("'") && key.endsWith("'"))
                || (key.startsWith("\"") && key.endsWith("\"")))) {
            return parseScalarValue(key);
        }
        return key;
    }

    private static int countLeadingSpaces(String line) {
        int count = 0;
        while (count < line.length() && line.charAt(count) == ' ') {
            count++;
        }
        if (count < line.length() && line.charAt(count) == '\t') {
            throw new SkillException("Tabs are not allowed for YAML indentation: " + line);
        }
        return count;
    }

    private static String stripBomAndNormalizeNewlines(String raw) {
        String s = raw;
        if (!s.isEmpty() && s.charAt(0) == '\uFEFF') {
            s = s.substring(1);
        }
        if (s.indexOf('\r') >= 0) {
            s = s.replace("\r\n", "\n").replace('\r', '\n');
        }
        return s;
    }

    private record KeyValue(String key, String rawValue) {}

    private record BlockSlice(List<String> lines, int nextIndex) {}

    private record QuotedResult(String value, int nextIndex) {}
}
