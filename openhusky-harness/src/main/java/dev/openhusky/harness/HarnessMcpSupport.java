package dev.openhusky.harness;

import dev.openhusky.mcp.McpAuthProvider;
import dev.openhusky.mcp.McpClient;
import dev.openhusky.mcp.McpException;
import dev.openhusky.mcp.McpServerConfig;
import dev.openhusky.mcp.McpToolkit;
import dev.openhusky.mcp.oauth.McpOAuthConfig;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Helper for parsing, merging, initializing, and inspecting MCP server configurations
 * and runtime statuses (including 401 {@code WWW-Authenticate} &amp; OAuth status extraction)
 * for {@link HarnessProfiles}.
 */
final class HarnessMcpSupport {

    record MergedMcpConfigs(List<McpServerConfig> activeConfigs, Map<String, String> sourceByName) {}

    private HarnessMcpSupport() {}

    static McpServerConfig toMcpServerConfig(HarnessSettingsStore.McpServerEntry entry) {
        if (entry == null || entry.name() == null) {
            throw new IllegalArgumentException("MCP server name is required");
        }
        Duration timeout = entry.timeoutSeconds() != null && entry.timeoutSeconds() > 0
                ? Duration.ofSeconds(entry.timeoutSeconds())
                : Duration.ofSeconds(30);
        boolean trustReadOnly = Boolean.TRUE.equals(entry.trustReadOnlyHint());
        if ("stdio".equalsIgnoreCase(entry.transport())) {
            if (entry.command() == null || entry.command().isBlank()) {
                throw new IllegalArgumentException("Stdio MCP server '" + entry.name() + "' requires a command");
            }
            List<String> cmd = new ArrayList<>();
            cmd.add(entry.command().trim());
            if (entry.args() != null) {
                cmd.addAll(entry.args());
            }
            Path cwd = (entry.workingDirectory() != null && !entry.workingDirectory().isBlank())
                    ? Path.of(entry.workingDirectory().trim())
                    : null;
            return new McpServerConfig.Stdio(entry.name(), cmd, entry.env(), cwd, timeout, trustReadOnly);
        }
        if (entry.url() == null || entry.url().isBlank()) {
            throw new IllegalArgumentException("Streamable HTTP MCP server '" + entry.name() + "' requires a url");
        }
        HarnessSettingsStore.McpOAuthEntry o = entry.oauth() != null
                ? entry.oauth()
                : HarnessSettingsStore.McpOAuthEntry.empty();
        McpOAuthConfig oauthCfg = new McpOAuthConfig(
                o.clientId(), o.clientSecret(), o.scopes(), o.authorizationServerUrl(), null);
        return new McpServerConfig.StreamableHttp(
                entry.name(), entry.url().trim(), entry.headers(), timeout, trustReadOnly, oauthCfg);
    }

    static List<McpServerConfig> parseMcpConfigFile(Path mcpConfigPath) {
        if (mcpConfigPath == null || !Files.isRegularFile(mcpConfigPath)) {
            return List.of();
        }
        try {
            String json = Files.readString(mcpConfigPath, StandardCharsets.UTF_8);
            return McpServerConfig.parseMcpJson(json);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read MCP config: " + mcpConfigPath, e);
        }
    }

    static MergedMcpConfigs mergeMcpConfigs(
            List<McpServerConfig> fileMcpConfigs,
            List<McpServerConfig> uiMcpConfigs,
            Map<String, HarnessSettingsStore.McpServerEntry> safeUiMeta
    ) {
        // Merge file-based MCP servers with UI-configured servers (UI overrides same name)
        Map<String, McpServerConfig> mergedConfigs = new LinkedHashMap<>();
        Map<String, String> sourceByName = new LinkedHashMap<>();
        for (McpServerConfig cfg : fileMcpConfigs) {
            mergedConfigs.put(cfg.name(), cfg);
            sourceByName.put(cfg.name(), "file");
        }
        if (uiMcpConfigs != null) {
            for (McpServerConfig cfg : uiMcpConfigs) {
                mergedConfigs.put(cfg.name(), cfg);
                sourceByName.put(cfg.name(), "ui");
            }
        }
        for (HarnessSettingsStore.McpServerEntry disabledEntry : safeUiMeta.values()) {
            if (disabledEntry != null && !disabledEntry.enabled() && disabledEntry.name() != null) {
                mergedConfigs.remove(disabledEntry.name());
                sourceByName.put(disabledEntry.name(), "ui");
            }
        }
        return new MergedMcpConfigs(List.copyOf(mergedConfigs.values()), sourceByName);
    }

    static McpToolkit buildMcpToolkit(
            List<McpServerConfig> configs,
            Function<McpServerConfig.StreamableHttp, McpAuthProvider> authProviderFactory
    ) {
        if (configs == null || configs.isEmpty()) {
            return null;
        }
        McpToolkit.Builder builder = McpToolkit.builder()
                .servers(configs)
                .resilientStartup(true);
        if (authProviderFactory != null) {
            builder.authProviderFactory(authProviderFactory);
        }
        return builder.build();
    }

    static Map<String, HarnessProfiles.McpServerRuntimeStatus> buildMcpStatuses(
            List<McpServerConfig> activeConfigs,
            Map<String, HarnessSettingsStore.McpServerEntry> uiMeta,
            Map<String, String> sourceByName,
            McpToolkit toolkit,
            HarnessMcpOAuthManager oauthManager
    ) {
        Map<String, HarnessProfiles.McpServerRuntimeStatus> statuses = new LinkedHashMap<>();
        for (McpServerConfig cfg : activeConfigs) {
            String name = cfg.name();
            String transport = (cfg instanceof McpServerConfig.Stdio) ? "stdio" : "streamable-http";
            String source = sourceByName.getOrDefault(name, "file");
            HarnessSettingsStore.McpServerEntry entry = uiMeta.get(name);
            McpClient client = toolkit != null ? toolkit.client(name).orElse(null) : null;
            Throwable startupError = toolkit != null ? toolkit.startupErrors().get(name) : null;

            boolean is401 = false;
            String wwwAuth = null;
            String errorMsg = null;
            if (startupError != null) {
                errorMsg = startupError.getMessage();
                McpException mcpEx = findMcpException(startupError);
                if (mcpEx != null && Integer.valueOf(401).equals(mcpEx.httpStatus())) {
                    is401 = true;
                    wwwAuth = mcpEx.wwwAuthenticate();
                }
            }

            List<String> toolNames = List.of();
            if (client != null && toolkit != null) {
                String prefix = "mcp__" + sanitizeServerName(name) + "__";
                toolNames = toolkit.tools().stream()
                        .map(t -> t.spec().name())
                        .filter(tName -> tName.startsWith(prefix))
                        .toList();
            }

            String state = client != null
                    ? "CONNECTED"
                    : (is401 ? "AUTH_REQUIRED" : "ERROR");
            HarnessMcpOAuthManager.OAuthStatus oStatus = oauthManager != null
                    ? oauthManager.statusFor(entry, is401)
                    : new HarnessMcpOAuthManager.OAuthStatus(is401 ? "needs_auth" : "none", null, null);

            statuses.put(name, new HarnessProfiles.McpServerRuntimeStatus(
                    name,
                    transport,
                    true,
                    state,
                    toolNames,
                    errorMsg,
                    wwwAuth,
                    oStatus.status(),
                    oStatus.expiresAt(),
                    oStatus.scope(),
                    source
            ));
        }

        for (HarnessSettingsStore.McpServerEntry entry : uiMeta.values()) {
            if (entry != null && entry.name() != null && !entry.enabled() && !statuses.containsKey(entry.name())) {
                HarnessMcpOAuthManager.OAuthStatus oStatus = oauthManager != null
                        ? oauthManager.statusFor(entry, false)
                        : new HarnessMcpOAuthManager.OAuthStatus("none", null, null);
                statuses.put(entry.name(), new HarnessProfiles.McpServerRuntimeStatus(
                        entry.name(),
                        entry.transport(),
                        false,
                        "DISABLED",
                        List.of(),
                        null,
                        null,
                        oStatus.status(),
                        oStatus.expiresAt(),
                        oStatus.scope(),
                        "ui"
                ));
            }
        }
        return statuses;
    }

    private static McpException findMcpException(Throwable t) {
        Throwable cur = t;
        int depth = 0;
        while (cur != null && depth++ < 8) {
            if (cur instanceof McpException mcpEx) {
                return mcpEx;
            }
            cur = cur.getCause();
        }
        return null;
    }

    private static String sanitizeServerName(String name) {
        return name.replaceAll("[^a-zA-Z0-9_-]", "_");
    }
}
