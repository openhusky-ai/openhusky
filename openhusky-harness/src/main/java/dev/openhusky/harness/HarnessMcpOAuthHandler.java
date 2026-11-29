package dev.openhusky.harness;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import dev.openhusky.mcp.McpServerConfig;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.IntSupplier;

/**
 * Handles {@code /api/mcp/oauth/{callback,&#42;/start,&#42;/disconnect}} endpoints and OAuth callback HTML.
 */
final class HarnessMcpOAuthHandler {

    private final HarnessConfig config;
    private final HarnessSettingsStore settingsStore;
    private final HarnessMcpOAuthManager oauthManager;
    private final HarnessProfiles profiles;
    private final IntSupplier portSupplier;
    private final Consumer<HarnessSettingsStore.HarnessSettings> reloadAllFromSettings;

    HarnessMcpOAuthHandler(
            HarnessConfig config,
            HarnessSettingsStore settingsStore,
            HarnessMcpOAuthManager oauthManager,
            HarnessProfiles profiles,
            IntSupplier portSupplier,
            Consumer<HarnessSettingsStore.HarnessSettings> reloadAllFromSettings
    ) {
        this.config = config;
        this.settingsStore = settingsStore;
        this.oauthManager = oauthManager;
        this.profiles = profiles;
        this.portSupplier = portSupplier;
        this.reloadAllFromSettings = reloadAllFromSettings;
    }

    void handleMcpOAuthSubroute(
            HttpExchange exchange,
            String method,
            String tail,
            Map<String, String> query
    ) throws IOException {
        if ("callback".equals(tail)) {
            if (!"GET".equals(method)) {
                HarnessHttp.sendMethodNotAllowed(exchange, "GET, OPTIONS");
                return;
            }
            if (config.configMode() == HarnessConfigMode.READONLY) {
                HarnessHttp.sendHtml(exchange, 403, buildOAuthCallbackHtml(null, false, HarnessHttp.READONLY_ERROR));
                return;
            }
            HarnessMcpOAuthManager.CallbackResult result = oauthManager.completeCallback(
                    query.get("state"),
                    query.get("code"),
                    query.get("error"),
                    query.get("error_description")
            );
            if (result.ok()) {
                reloadAllFromSettings.accept(settingsStore.load());
            }
            HarnessHttp.sendHtml(exchange, 200, buildOAuthCallbackHtml(result.serverName(), result.ok(), result.error()));
            return;
        }

        if (config.configMode() == HarnessConfigMode.READONLY) {
            HarnessHttp.sendJson(exchange, 403, Map.of("error", HarnessHttp.READONLY_ERROR));
            return;
        }

        if (!"POST".equals(method)) {
            HarnessHttp.sendMethodNotAllowed(exchange, "POST, OPTIONS");
            return;
        }

        if (tail.endsWith("/start")) {
            String name = HarnessHttp.urlDecode(tail.substring(0, tail.length() - "/start".length()));
            JsonNode body = HarnessHttp.readOptionalJsonBody(exchange);
            if (body == null) {
                return;
            }
            HarnessSettingsStore.McpServerEntry entry = findMcpEntryForOAuth(name);
            String callbackUrl = deriveOAuthCallbackUrl(exchange, body);
            String wwwHint = profiles.mcpServerStatus(name)
                    .map(HarnessProfiles.McpServerRuntimeStatus::wwwAuthenticate)
                    .orElse(null);
            HarnessMcpOAuthManager.StartResult start = oauthManager.startAuthorization(entry, callbackUrl, wwwHint);
            HarnessHttp.sendJson(exchange, 200, start);
            return;
        }

        if (tail.endsWith("/disconnect")) {
            String name = HarnessHttp.urlDecode(tail.substring(0, tail.length() - "/disconnect".length()));
            oauthManager.disconnect(name);
            reloadAllFromSettings.accept(settingsStore.load());
            HarnessHttp.sendJson(exchange, 200, Map.of("disconnected", true, "name", name));
            return;
        }

        HarnessHttp.sendJson(exchange, 404, Map.of("error", "Not Found: /api/mcp/oauth/" + tail));
    }

    private HarnessSettingsStore.McpServerEntry findMcpEntryForOAuth(String name) {
        for (HarnessSettingsStore.McpServerEntry entry : settingsStore.load().mcpServers()) {
            if (name.equals(entry.name())) {
                return entry;
            }
        }
        for (McpServerConfig cfg : profiles.fileMcpConfigs()) {
            if (name.equals(cfg.name()) && cfg instanceof McpServerConfig.StreamableHttp http) {
                return new HarnessSettingsStore.McpServerEntry(
                        http.name(),
                        "streamable-http",
                        true,
                        http.timeout() != null ? (int) Math.max(1L, http.timeout().toSeconds()) : 30,
                        http.trustReadOnlyHint(),
                        http.url(),
                        http.headers(),
                        true,
                        new HarnessSettingsStore.McpOAuthEntry(
                                http.oauth().clientId(),
                                http.oauth().clientSecret(),
                                http.oauth().scopes(),
                                http.oauth().authorizationServerUrl()
                        ),
                        null,
                        List.of(),
                        Map.of(),
                        null
                );
            }
        }
        throw new IllegalArgumentException("MCP server not found: " + name);
    }

    private String deriveOAuthCallbackUrl(HttpExchange exchange, JsonNode body) {
        String bodyOrigin = HarnessHttp.nonBlank(HarnessHttp.textOrNull(body, "origin"));
        if (bodyOrigin != null && (bodyOrigin.startsWith("http://") || bodyOrigin.startsWith("https://"))) {
            return HarnessHttp.trimTrailingSlashes(bodyOrigin) + "/api/mcp/oauth/callback";
        }
        String proto = HarnessHttp.nonBlank(exchange.getRequestHeaders().getFirst("X-Forwarded-Proto"));
        if (proto == null || (!"http".equalsIgnoreCase(proto) && !"https".equalsIgnoreCase(proto))) {
            proto = "http";
        } else {
            proto = proto.toLowerCase(Locale.ROOT);
        }
        String host = HarnessHttp.nonBlank(exchange.getRequestHeaders().getFirst("X-Forwarded-Host"));
        if (host == null) {
            host = HarnessHttp.nonBlank(exchange.getRequestHeaders().getFirst("Host"));
        }
        if (host == null) {
            host = config.host() + ":" + portSupplier.getAsInt();
        }
        return proto + "://" + host + "/api/mcp/oauth/callback";
    }

    private static String buildOAuthCallbackHtml(String serverName, boolean ok, String error) {
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("type", "openhusky-mcp-oauth-complete");
        msg.put("serverName", serverName);
        msg.put("ok", ok);
        msg.put("error", error);
        String jsonPayload;
        try {
            jsonPayload = HarnessHttp.MAPPER.writeValueAsString(msg).replace("<", "\\u003c");
        } catch (IOException e) {
            jsonPayload = "{\"type\":\"openhusky-mcp-oauth-complete\",\"ok\":false}";
        }
        String title = ok ? "Authorization Complete" : "Authorization Failed";
        String bodyText = ok
                ? "MCP server" + (serverName != null ? " \"" + HarnessHttp.escapeHtml(serverName) + "\"" : "")
                        + " is now authorized. You can close this window."
                : "Authorization could not be completed"
                        + (error != null ? ": " + HarnessHttp.escapeHtml(error) : ".");
        return """
                <!doctype html>
                <html lang="en">
                <head>
                  <meta charset="utf-8" />
                  <meta name="viewport" content="width=device-width, initial-scale=1" />
                  <title>%s - OpenHusky Harness</title>
                  <style>
                    body { font-family: system-ui, -apple-system, sans-serif; background: #0f1115; color: #f1f5f9;
                           display: flex; align-items: center; justify-content: center; min-height: 100vh; margin: 0; padding: 24px; }
                    .card { max-width: 420px; width: 100%%; background: #181b22; border: 1px solid #2b313f;
                            border-radius: 16px; padding: 24px; box-sizing: border-box; text-align: center; }
                    h1 { font-size: 18px; margin: 0 0 8px; }
                    p { font-size: 13px; color: #94a3b8; line-height: 1.5; margin: 0 0 20px; word-break: break-word; }
                    .badge { display: inline-block; padding: 4px 10px; border-radius: 999px; font-size: 12px; font-weight: 600; margin-bottom: 12px;
                             background: %s; color: %s; }
                    button { background: #3b82f6; color: #fff; border: 0; border-radius: 10px; padding: 9px 18px;
                             font-size: 13px; font-weight: 600; cursor: pointer; }
                    button:hover { background: #2563eb; }
                  </style>
                </head>
                <body>
                  <div class="card">
                    <div class="badge">%s</div>
                    <h1>%s</h1>
                    <p>%s</p>
                    <button type="button" onclick="window.close()">Close Window</button>
                  </div>
                  <script>
                    (function () {
                      var payload = %s;
                      try {
                        if (window.opener && !window.opener.closed) {
                          window.opener.postMessage(payload, window.location.origin);
                        }
                      } catch (e) {}
                      if (payload.ok) {
                        setTimeout(function () { try { window.close(); } catch (e) {} }, 900);
                      }
                    })();
                  </script>
                </body>
                </html>
                """.formatted(
                title,
                ok ? "rgba(16,185,129,0.16)" : "rgba(244,63,94,0.16)",
                ok ? "#34d399" : "#fb7185",
                ok ? "Connected" : "Failed",
                title,
                bodyText,
                jsonPayload
        );
    }
}
