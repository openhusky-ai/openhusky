package dev.openhusky.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.mcp.oauth.McpOAuthClient;
import dev.openhusky.mcp.oauth.McpOAuthConfig;
import dev.openhusky.mcp.oauth.McpOAuthToken;
import dev.openhusky.mcp.oauth.OAuthMcpAuthProvider;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class McpOAuthIntegrationTest {

    private static final ObjectMapper MAPPER = McpProtocol.mapper();

    @Test
    void fullOAuthDiscoveryDcrPkceTokenExchangeToolCallAndAutoRefreshOn401() throws Exception {
        AtomicReference<String> baseUrlRef = new AtomicReference<>();
        AtomicReference<String> registeredClientId = new AtomicReference<>();
        AtomicReference<String> expectedChallenge = new AtomicReference<>();
        AtomicReference<String> expectedState = new AtomicReference<>();
        AtomicBoolean forceExpireInitialToken = new AtomicBoolean(false);
        AtomicReference<String> activeAccessToken = new AtomicReference<>("tok-initial-1");
        AtomicReference<String> activeRefreshToken = new AtomicReference<>("ref-1");

        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        ExecutorService serverExecutor = HuskyExecutors.newVirtualOrCachedExecutor();
        server.setExecutor(serverExecutor);

        server.createContext("/.well-known/oauth-protected-resource/mcp", exchange -> {
            String base = baseUrlRef.get();
            ObjectNode meta = MAPPER.createObjectNode();
            meta.put("resource", base + "/mcp");
            meta.putArray("authorization_servers").add(base + "/auth");
            meta.putArray("scopes_supported").add("mcp:tools");
            meta.putArray("bearer_methods_supported").add("header");
            sendJson(exchange, 200, meta);
        });

        server.createContext("/.well-known/oauth-authorization-server/auth", exchange -> {
            String base = baseUrlRef.get();
            ObjectNode meta = MAPPER.createObjectNode();
            meta.put("issuer", base + "/auth");
            meta.put("authorization_endpoint", base + "/auth/authorize");
            meta.put("token_endpoint", base + "/auth/token");
            meta.put("registration_endpoint", base + "/auth/register");
            meta.putArray("code_challenge_methods_supported").add("S256");
            meta.putArray("scopes_supported").add("mcp:tools");
            sendJson(exchange, 200, meta);
        });

        server.createContext("/auth/register", exchange -> {
            assertEquals("POST", exchange.getRequestMethod());
            JsonNode req = MAPPER.readTree(exchange.getRequestBody().readAllBytes());
            assertTrue(req.get("redirect_uris").isArray());
            assertEquals("none", req.path("token_endpoint_auth_method").asText());
            String clientId = "dcr-client-42";
            registeredClientId.set(clientId);
            ObjectNode resp = MAPPER.createObjectNode();
            resp.put("client_id", clientId);
            resp.put("token_endpoint_auth_method", "none");
            sendJson(exchange, 201, resp);
        });

        server.createContext("/auth/token", exchange -> {
            assertEquals("POST", exchange.getRequestMethod());
            String rawForm = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> form = parseQueryOrForm(rawForm);
            String grantType = form.get("grant_type");
            if ("authorization_code".equals(grantType)) {
                assertEquals(registeredClientId.get(), form.get("client_id"));
                assertEquals("code-xyz", form.get("code"));
                assertEquals(baseUrlRef.get() + "/mcp", form.get("resource"));
                String verifier = form.get("code_verifier");
                assertNotNull(verifier);
                String computedChallenge = sha256Base64Url(verifier);
                assertEquals(expectedChallenge.get(), computedChallenge);

                ObjectNode tok = MAPPER.createObjectNode();
                tok.put("access_token", activeAccessToken.get());
                tok.put("token_type", "Bearer");
                tok.put("refresh_token", activeRefreshToken.get());
                tok.put("expires_in", 3600);
                tok.put("scope", "mcp:tools");
                sendJson(exchange, 200, tok);
                return;
            }
            if ("refresh_token".equals(grantType)) {
                assertEquals(activeRefreshToken.get(), form.get("refresh_token"));
                assertEquals(registeredClientId.get(), form.get("client_id"));
                activeAccessToken.set("tok-refreshed-2");
                activeRefreshToken.set("ref-2");
                forceExpireInitialToken.set(false);
                ObjectNode tok = MAPPER.createObjectNode();
                tok.put("access_token", activeAccessToken.get());
                tok.put("token_type", "Bearer");
                tok.put("refresh_token", activeRefreshToken.get());
                tok.put("expires_in", 3600);
                tok.put("scope", "mcp:tools");
                sendJson(exchange, 200, tok);
                return;
            }
            sendJson(exchange, 400, MAPPER.createObjectNode().put("error", "unsupported_grant_type"));
        });

        server.createContext("/mcp", exchange -> {
            String base = baseUrlRef.get();
            if ("DELETE".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
                return;
            }
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            String expectedAuth = "Bearer " + activeAccessToken.get();
            if (auth == null || !auth.equals(expectedAuth)
                    || (forceExpireInitialToken.get() && "Bearer tok-initial-1".equals(auth))) {
                exchange.getResponseHeaders().set(
                        "WWW-Authenticate",
                        "Bearer resource_metadata=\"" + base + "/.well-known/oauth-protected-resource/mcp\", scope=\"mcp:tools\"");
                sendJson(exchange, 401, MAPPER.createObjectNode().put("error", "unauthorized"));
                return;
            }

            JsonNode req = MAPPER.readTree(exchange.getRequestBody().readAllBytes());
            String method = req.path("method").asText("");
            JsonNode idNode = req.get("id");
            if ("notifications/initialized".equals(method)) {
                exchange.sendResponseHeaders(202, -1);
                exchange.close();
                return;
            }
            if ("initialize".equals(method)) {
                exchange.getResponseHeaders().set("Mcp-Session-Id", "oauth-sess-1");
                ObjectNode res = MAPPER.createObjectNode();
                res.put("protocolVersion", McpProtocol.LATEST_PROTOCOL_VERSION);
                res.putObject("serverInfo").put("name", "oauth-mcp").put("version", "1.0.0");
                res.putObject("capabilities").putObject("tools");
                sendJson(exchange, 200, McpProtocol.responseResult(idNode, res));
                return;
            }
            if ("tools/list".equals(method)) {
                ObjectNode res = MAPPER.createObjectNode();
                ObjectNode tool = res.putArray("tools").addObject();
                tool.put("name", "ping_oauth");
                tool.put("description", "OAuth protected ping tool");
                tool.putObject("inputSchema").put("type", "object");
                sendJson(exchange, 200, McpProtocol.responseResult(idNode, res));
                return;
            }
            if ("tools/call".equals(method)) {
                ObjectNode res = MAPPER.createObjectNode();
                res.putArray("content").addObject()
                        .put("type", "text")
                        .put("text", "pong-token=" + activeAccessToken.get());
                res.put("isError", false);
                sendJson(exchange, 200, McpProtocol.responseResult(idNode, res));
                return;
            }
            sendJson(exchange, 200, McpProtocol.responseResult(idNode, MAPPER.createObjectNode()));
        });

        server.start();
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        baseUrlRef.set(baseUrl);
        String mcpUrl = baseUrl + "/mcp";

        try {
            // 1. Unauthenticated startup captures 401 + WWW-Authenticate
            McpServerConfig.StreamableHttp serverCfg = new McpServerConfig.StreamableHttp(
                    "oauth-demo", mcpUrl, Map.of(), Duration.ofSeconds(5), true, McpOAuthConfig.empty());
            try (McpToolkit unauthToolkit = McpToolkit.builder()
                    .server(serverCfg)
                    .resilientStartup(true)
                    .build()) {
                assertTrue(unauthToolkit.tools().isEmpty());
                Throwable err = unauthToolkit.startupErrors().get("oauth-demo");
                assertInstanceOf(McpException.class, err);
                McpException mcpEx = (McpException) err;
                assertEquals(401, mcpEx.httpStatus());
                assertNotNull(mcpEx.wwwAuthenticate());
                assertTrue(mcpEx.wwwAuthenticate().contains("resource_metadata="));

                // 2. OAuth discovery + DCR + PKCE S256
                McpOAuthClient oauthClient = new McpOAuthClient();
                String callbackUrl = "http://127.0.0.1:3080/api/mcp/oauth/callback";
                McpOAuthClient.PendingAuthorization pending = oauthClient.startAuthorization(
                        URI.create(mcpUrl),
                        mcpEx.wwwAuthenticate(),
                        McpOAuthConfig.empty(),
                        callbackUrl,
                        "Husky Studio Test"
                );
                Map<String, String> authQuery = parseQueryOrForm(URI.create(pending.authorizationUrl()).getRawQuery());
                assertEquals("code", authQuery.get("response_type"));
                assertEquals("S256", authQuery.get("code_challenge_method"));
                assertEquals("dcr-client-42", authQuery.get("client_id"));
                assertEquals(mcpUrl, authQuery.get("resource"));
                assertEquals("mcp:tools", authQuery.get("scope"));
                expectedChallenge.set(authQuery.get("code_challenge"));
                expectedState.set(authQuery.get("state"));
                assertEquals(pending.state(), expectedState.get());

                // 3. Exchange authorization code for token
                McpOAuthToken token = oauthClient.exchangeCode(pending, "code-xyz");
                assertEquals("tok-initial-1", token.accessToken());
                assertEquals("ref-1", token.refreshToken());
                assertEquals("Bearer tok-initial-1", token.authorizationHeaderValue());

                // 4. Connect McpToolkit with OAuthMcpAuthProvider
                List<McpOAuthToken> persistedTokens = new CopyOnWriteArrayList<>();
                OAuthMcpAuthProvider authProvider = new OAuthMcpAuthProvider(
                        token, oauthClient, persistedTokens::add);

                try (McpToolkit authedToolkit = McpToolkit.builder()
                        .server(serverCfg)
                        .resilientStartup(false)
                        .authProviderFactory(cfg -> authProvider)
                        .build()) {
                    assertEquals(1, authedToolkit.tools().size());
                    AgentTool pingTool = authedToolkit.tools().get(0);
                    assertEquals("mcp__oauth-demo__ping_oauth", pingTool.spec().name());

                    ToolContext ctx = new ToolContext(
                            "s1", "r1", "tc1", Principal.anonymous(), AbortSignal.none(), null, Map.of());
                    ToolResult firstCall = pingTool.execute(ctx, Map.of());
                    assertFalse(firstCall.isError());
                    assertTrue(firstCall.plainText().contains("pong-token=tok-initial-1"));

                    // 5. Force 401 expiry -> automatic refresh_token + transparent single retry
                    forceExpireInitialToken.set(true);
                    ToolResult secondCall = pingTool.execute(ctx, Map.of());
                    assertFalse(secondCall.isError());
                    assertTrue(secondCall.plainText().contains("pong-token=tok-refreshed-2"));
                    assertEquals(1, persistedTokens.size());
                    assertEquals("tok-refreshed-2", persistedTokens.get(0).accessToken());
                    assertEquals("ref-2", persistedTokens.get(0).refreshToken());
                }
            }
        } finally {
            server.stop(0);
            HuskyExecutors.close(serverExecutor);
        }
    }

    @Test
    void parsesOAuthConfigFromMcpJson() {
        String json = """
                {
                  "mcpServers": {
                    "github": {
                      "url": "https://api.githubcopilot.com/mcp/",
                      "oauth": {
                        "clientId": "cid-1",
                        "clientSecret": "csec-1",
                        "scopes": ["repo", "read:user"],
                        "authorizationServerUrl": "https://github.com/login/oauth"
                      }
                    }
                  }
                }
                """;
        List<McpServerConfig> configs = McpServerConfig.parseMcpJson(json);
        assertEquals(1, configs.size());
        McpServerConfig.StreamableHttp http = assertInstanceOf(McpServerConfig.StreamableHttp.class, configs.get(0));
        assertEquals("cid-1", http.oauth().clientId());
        assertEquals("csec-1", http.oauth().clientSecret());
        assertEquals(List.of("repo", "read:user"), http.oauth().scopes());
        assertEquals("https://github.com/login/oauth", http.oauth().authorizationServerUrl());
    }

    private static void sendJson(HttpExchange exchange, int status, JsonNode body) throws IOException {
        byte[] bytes = MAPPER.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
        exchange.close();
    }

    private static Map<String, String> parseQueryOrForm(String raw) {
        Map<String, String> map = new LinkedHashMap<>();
        if (raw == null || raw.isBlank()) {
            return map;
        }
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            if (eq >= 0) {
                map.put(
                        URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                        URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8)
                );
            }
        }
        return map;
    }

    private static String sha256Base64Url(String verifier) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(verifier.getBytes(StandardCharsets.US_ASCII));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
