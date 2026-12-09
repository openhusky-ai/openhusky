package dev.openhusky.mcp.server;

import dev.openhusky.mcp.McpModels;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * RFC 6570 Level-1 URI template resource registered on an {@link McpServer}, with
 * pre-compiled matching and path-traversal rejection.
 */
public final class McpServerResourceTemplate {

    private static final Pattern TEMPLATE_VAR_PATTERN = Pattern.compile("\\{([a-zA-Z0-9_.-]+)\\}");

    private final McpModels.ResourceTemplate template;
    private final Pattern compiledUriPattern;
    private final List<String> variableNames;
    private final BiFunction<Map<String, String>, McpServerContext, McpModels.ResourceContent> reader;

    private McpServerResourceTemplate(
            McpModels.ResourceTemplate template,
            Pattern compiledUriPattern,
            List<String> variableNames,
            BiFunction<Map<String, String>, McpServerContext, McpModels.ResourceContent> reader
    ) {
        this.template = template;
        this.compiledUriPattern = compiledUriPattern;
        this.variableNames = variableNames;
        this.reader = reader;
    }

    public McpModels.ResourceTemplate template() {
        return template;
    }

    public Optional<Map<String, String>> match(String uri) {
        if (uri == null || uri.isBlank()) {
            return Optional.empty();
        }
        Matcher matcher = compiledUriPattern.matcher(uri);
        if (!matcher.matches()) {
            return Optional.empty();
        }
        Map<String, String> variables = new LinkedHashMap<>(variableNames.size());
        for (int i = 0; i < variableNames.size(); i++) {
            String value = matcher.group(i + 1);
            if (!isSafeSegment(value)) {
                return Optional.empty();
            }
            variables.put(variableNames.get(i), value);
        }
        return Optional.of(Collections.unmodifiableMap(variables));
    }

    public List<McpModels.ResourceContent> read(String uri,
                                                Map<String, String> variables,
                                                McpServerContext context) {
        McpModels.ResourceContent content = reader.apply(variables, context);
        if (content == null) {
            return List.of();
        }
        if (content.uri() == null || content.uri().isBlank()) {
            return List.of(new McpModels.ResourceContent(
                    uri, content.mimeType(), content.text(), content.blob()));
        }
        return List.of(content);
    }

    /**
     * Compiles an RFC 6570 Level-1 URI template (e.g. {@code "docs://{category}/{slug}"}) into a
     * pre-compiled {@link Pattern} matching non-empty single-segment values (rejecting {@code ".."}
     * path traversal segments by default).
     */
    public static McpServerResourceTemplate of(
            String uriTemplate,
            String name,
            String description,
            String mimeType,
            BiFunction<Map<String, String>, McpServerContext, McpModels.ResourceContent> reader
    ) {
        if (uriTemplate == null || uriTemplate.isBlank()) {
            throw new IllegalArgumentException("uriTemplate must not be blank");
        }
        Objects.requireNonNull(reader, "reader");
        Matcher tokenMatcher = TEMPLATE_VAR_PATTERN.matcher(uriTemplate);
        StringBuilder regex = new StringBuilder("^");
        List<String> names = new ArrayList<>();
        int lastEnd = 0;
        while (tokenMatcher.find()) {
            if (tokenMatcher.start() > lastEnd) {
                regex.append(Pattern.quote(uriTemplate.substring(lastEnd, tokenMatcher.start())));
            }
            names.add(tokenMatcher.group(1));
            regex.append("([^/?#]+)");
            lastEnd = tokenMatcher.end();
        }
        if (lastEnd < uriTemplate.length()) {
            regex.append(Pattern.quote(uriTemplate.substring(lastEnd)));
        }
        regex.append("$");

        String effectiveName = (name == null || name.isBlank()) ? uriTemplate : name;
        McpModels.ResourceTemplate model = new McpModels.ResourceTemplate(
                uriTemplate, effectiveName, description, mimeType);
        return new McpServerResourceTemplate(
                model,
                Pattern.compile(regex.toString()),
                List.copyOf(names),
                reader
        );
    }

    private static boolean isSafeSegment(String value) {
        if (value == null || value.isEmpty() || ".".equals(value) || "..".equals(value)) {
            return false;
        }
        if (value.contains("..") || value.indexOf('\\') >= 0) {
            return false;
        }
        String lower = value.toLowerCase(Locale.ROOT);
        if (lower.contains("%2e%2e") || lower.contains("%2f") || lower.contains("%5c")) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            if (Character.isISOControl(value.charAt(i))) {
                return false;
            }
        }
        return true;
    }
}
