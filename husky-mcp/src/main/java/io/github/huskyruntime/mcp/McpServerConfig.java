package io.github.huskyruntime.mcp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import io.github.huskyruntime.mcp.oauth.McpOAuthConfig;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Declarative configuration for MCP servers parsed from standard {@code mcpServers} JSON files.
 */
public sealed interface McpServerConfig permits McpServerConfig.Stdio, McpServerConfig.StreamableHttp {

    Pattern ENV_VAR_PATTERN = Pattern.compile("\\$\\{([^}:]+)(?::-(.*?))?\\}");

    String name();

    Duration timeout();

    boolean trustReadOnlyHint();

    record Stdio(
            String name,
            List<String> command,
            Map<String, String> env,
            Path workingDirectory,
            Duration timeout,
            boolean trustReadOnlyHint
    ) implements McpServerConfig {
        public Stdio {
            name = Objects.requireNonNull(name, "name");
            Objects.requireNonNull(command, "command");
            if (command.isEmpty()) {
                throw new IllegalArgumentException("command must not be empty");
            }
            command = List.copyOf(command);
            env = env == null ? Map.of() : Map.copyOf(env);
        }

        public Stdio(
                String name,
                List<String> command,
                Map<String, String> env,
                Path workingDirectory,
                Duration timeout
        ) {
            this(name, command, env, workingDirectory, timeout, false);
        }
    }

    record StreamableHttp(
            String name,
            String url,
            Map<String, String> headers,
            Duration timeout,
            boolean trustReadOnlyHint,
            McpOAuthConfig oauth
    ) implements McpServerConfig {
        public StreamableHttp {
            name = Objects.requireNonNull(name, "name");
            url = Objects.requireNonNull(url, "url");
            headers = headers == null ? Map.of() : Map.copyOf(headers);
            oauth = oauth == null ? McpOAuthConfig.empty() : oauth;
        }

        public StreamableHttp(
                String name,
                String url,
                Map<String, String> headers,
                Duration timeout
        ) {
            this(name, url, headers, timeout, false, McpOAuthConfig.empty());
        }

        public StreamableHttp(
                String name,
                String url,
                Map<String, String> headers,
                Duration timeout,
                boolean trustReadOnlyHint
        ) {
            this(name, url, headers, timeout, trustReadOnlyHint, McpOAuthConfig.empty());
        }
    }

    static List<McpServerConfig> parseMcpJson(String json) {
        return parseMcpJson(json, System::getenv);
    }

    static List<McpServerConfig> parseMcpJson(String json, Function<String, String> envResolver) {
        Objects.requireNonNull(json, "json");
        Function<String, String> resolver = envResolver == null ? System::getenv : envResolver;

        final JsonNode root;
        try {
            root = McpProtocol.mapper().readTree(json);
        } catch (JsonProcessingException e) {
            throw new McpException("Invalid MCP JSON configuration: " + e.getMessage(), e);
        }

        JsonNode serversNode = root == null ? null : root.get("mcpServers");
        if (serversNode == null || !serversNode.isObject()) {
            return List.of();
        }

        List<McpServerConfig> configs = new ArrayList<>();
        Iterator<Map.Entry<String, JsonNode>> fields = serversNode.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            String serverName = entry.getKey();
            JsonNode cfg = entry.getValue();
            if (cfg == null || !cfg.isObject()) {
                continue;
            }
            if (cfg.path("disabled").asBoolean(false)) {
                continue;
            }

            Duration timeout = parseTimeout(cfg);
            if (cfg.hasNonNull("command")) {
                configs.add(parseStdio(serverName, cfg, timeout, resolver));
            } else if (cfg.hasNonNull("url")) {
                configs.add(parseHttp(serverName, cfg, timeout, resolver));
            } else {
                throw new McpException("MCP server '" + serverName + "' must define either 'command' or 'url'");
            }
        }
        return List.copyOf(configs);
    }

    private static Stdio parseStdio(String serverName,
                                    JsonNode cfg,
                                    Duration timeout,
                                    Function<String, String> resolver) {
        List<String> command = new ArrayList<>();
        command.add(expandPlaceholders(cfg.get("command").asText(), resolver));
        JsonNode argsNode = cfg.get("args");
        if (argsNode != null && argsNode.isArray()) {
            for (JsonNode arg : argsNode) {
                command.add(expandPlaceholders(arg.asText(), resolver));
            }
        }
        Map<String, String> env = readExpandedMap(cfg.get("env"), resolver);
        String cwdRaw = cfg.hasNonNull("cwd")
                ? cfg.get("cwd").asText()
                : (cfg.hasNonNull("workingDirectory") ? cfg.get("workingDirectory").asText() : null);
        Path workingDir = cwdRaw != null && !cwdRaw.isBlank()
                ? Path.of(expandPlaceholders(cwdRaw, resolver))
                : null;
        boolean trustReadOnlyHint = cfg.path("trustReadOnlyHint").asBoolean(false);
        return new Stdio(serverName, command, env, workingDir, timeout, trustReadOnlyHint);
    }

    private static StreamableHttp parseHttp(String serverName,
                                            JsonNode cfg,
                                            Duration timeout,
                                            Function<String, String> resolver) {
        String url = expandPlaceholders(cfg.get("url").asText(), resolver);
        Map<String, String> headers = readExpandedMap(cfg.get("headers"), resolver);
        boolean trustReadOnlyHint = cfg.path("trustReadOnlyHint").asBoolean(false);
        McpOAuthConfig oauth = parseOAuth(cfg.get("oauth"), resolver);
        return new StreamableHttp(serverName, url, headers, timeout, trustReadOnlyHint, oauth);
    }

    private static McpOAuthConfig parseOAuth(JsonNode node, Function<String, String> resolver) {
        if (node == null || !node.isObject()) {
            return McpOAuthConfig.empty();
        }
        String clientId = expandOptionalText(node.get("clientId"), resolver);
        String clientSecret = expandOptionalText(node.get("clientSecret"), resolver);
        String authServerUrl = expandOptionalText(node.get("authorizationServerUrl"), resolver);
        String redirectUri = expandOptionalText(node.get("redirectUri"), resolver);
        List<String> scopes = new ArrayList<>();
        JsonNode scopesNode = node.get("scopes");
        if (scopesNode != null && scopesNode.isArray()) {
            for (JsonNode s : scopesNode) {
                if (s != null && s.isTextual() && !s.asText().isBlank()) {
                    scopes.add(expandPlaceholders(s.asText(), resolver));
                }
            }
        } else if (scopesNode != null && scopesNode.isTextual() && !scopesNode.asText().isBlank()) {
            for (String part : expandPlaceholders(scopesNode.asText(), resolver).split("\\s+")) {
                if (!part.isBlank()) {
                    scopes.add(part.trim());
                }
            }
        }
        return new McpOAuthConfig(clientId, clientSecret, scopes, authServerUrl, redirectUri);
    }

    private static String expandOptionalText(JsonNode node, Function<String, String> resolver) {
        if (node == null || !node.isTextual() || node.asText().isBlank()) {
            return null;
        }
        return expandPlaceholders(node.asText(), resolver);
    }

    private static Duration parseTimeout(JsonNode cfg) {
        if (cfg.hasNonNull("timeoutMs") && cfg.get("timeoutMs").canConvertToLong()) {
            return Duration.ofMillis(cfg.get("timeoutMs").asLong());
        }
        if (cfg.hasNonNull("timeoutSeconds") && cfg.get("timeoutSeconds").canConvertToLong()) {
            return Duration.ofSeconds(cfg.get("timeoutSeconds").asLong());
        }
        return null;
    }

    private static Map<String, String> readExpandedMap(JsonNode node, Function<String, String> resolver) {
        if (node == null || !node.isObject()) {
            return Map.of();
        }
        Map<String, String> map = new LinkedHashMap<>();
        Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            if (entry.getValue() != null && !entry.getValue().isNull()) {
                map.put(entry.getKey(), expandPlaceholders(entry.getValue().asText(), resolver));
            }
        }
        return map;
    }

    static String expandPlaceholders(String raw, Function<String, String> resolver) {
        if (raw == null || !raw.contains("${")) {
            return raw;
        }
        Matcher matcher = ENV_VAR_PATTERN.matcher(raw);
        StringBuilder sb = new StringBuilder(raw.length());
        while (matcher.find()) {
            String varName = matcher.group(1);
            String defaultValue = matcher.group(2);
            String resolved = resolver.apply(varName);
            String replacement;
            if (resolved != null && !(defaultValue != null && resolved.isEmpty())) {
                replacement = resolved;
            } else {
                replacement = defaultValue != null ? defaultValue : "";
            }
            matcher.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }
}
