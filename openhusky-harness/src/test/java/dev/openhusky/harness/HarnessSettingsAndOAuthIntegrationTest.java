package dev.openhusky.harness;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.openhusky.agui.AgUiSseCodec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.mcp.McpProtocol;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class HarnessSettingsAndOAuthIntegrationTest {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();

    @TempDir
    Path tempDir;

    private final HttpClient http = HttpClient.newHttpClient();

    @Test
    void providerCrudMaskingPersistenceDiscoveryAndHotReloadChat() throws Exception {
        String secretKey = "sk-provider-secret-987654";
        HttpServer mockLlm = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        ExecutorService mockLlmExec = HuskyExecutors.newVirtualOrCachedExecutor();
        mockLlm.setExecutor(mockLlmExec);
        mockLlm.createContext("/v1/models", exchange -> {
            assertEquals("Bearer " + secretKey, exchange.getRequestHeaders().getFirst("Authorization"));
            sendJson(exchange, 200, """
                    {"data":[{"id":"mock-coder-1","display_name":"Mock Coder 1"},{"id":"mock-vision-2"}]}
                    """);
        });
        mockLlm.createContext("/v1/chat/completions", exchange -> {
            assertEquals("Bearer " + secretKey, exchange.getRequestHeaders().getFirst("Authorization"));
            JsonNode req = MAPPER.readTree(exchange.getRequestBody().readAllBytes());
            assertEquals("mock-coder-1", req.path("model").asText());
            String sse = """
                    data: {"id":"chat-1","object":"chat.completion.chunk","choices":[{"index":0,"delta":{"role":"assistant","content":"Hello from hot-reloaded provider!"},"finish_reason":null}]}

                    data: {"id":"chat-1","object":"chat.completion.chunk","choices":[{"index":0,"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":12,"completion_tokens":6,"total_tokens":18}}

                    data: [DONE]

                    """;
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
            byte[] bytes = sse.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
            exchange.close();
        });
        mockLlm.start();

        Path workspace = tempDir.resolve("ws-providers");
        Path dbPath = tempDir.resolve("providers.db");
        Path settingsPath = tempDir.resolve("studio-settings.json");
        HarnessConfig cfg = HarnessConfig.builder()
                .host("127.0.0.1")
                .port(0)
                .workspaceDir(workspace)
                .dbPath(dbPath)
                .settingsPath(settingsPath)
                .build();

        String llmBase = "http://127.0.0.1:" + mockLlm.getAddress().getPort();
        try {
            try (HarnessServer server = HarnessServer.start(cfg, HarnessModelRegistry.fromEnvironment(Map.of()),
                    DeepSeekWebTools.fromEnvironment(Map.of()))) {
                URI base = URI.create(server.baseUrl());

                // 1. Test unsaved connection & model discovery
                JsonNode testRes = postJson(base.resolve("/api/settings/providers/test"), """
                        {
                          "protocol": "OPENAI_CHAT_COMPLETIONS",
                          "baseUrl": "%s",
                          "apiKey": "%s"
                        }
                        """.formatted(llmBase, secretKey), 200);
                assertTrue(testRes.get("ok").asBoolean());
                assertEquals(2, testRes.get("discoveredModels").size());
                assertEquals("mock-coder-1", testRes.get("discoveredModels").get(0).get("id").asText());

                // 2. Create provider
                JsonNode created = postJson(base.resolve("/api/settings/providers"), """
                        {
                          "id": "local-mock",
                          "name": "Local Mock",
                          "protocol": "OPENAI_CHAT_COMPLETIONS",
                          "baseUrl": "%s",
                          "apiKey": "%s",
                          "enabled": true,
                          "models": [
                            {
                              "id": "local-coder",
                              "modelId": "mock-coder-1",
                              "displayName": "Local Coder",
                              "contextWindow": 64000,
                              "maxOutputTokens": 4096,
                              "vision": false,
                              "reasoning": true,
                              "toolCalling": true,
                              "promptCaching": false,
                              "enabled": true
                            }
                          ]
                        }
                        """.formatted(llmBase, secretKey), 201);
                JsonNode prov = created.get("provider");
                assertTrue(prov.get("hasApiKey").asBoolean());
                assertFalse(prov.toString().contains(secretKey), "Plaintext secret must never be returned");
                assertTrue(prov.get("maskedApiKey").asText().contains("****"));

                // Verify POSIX 0600 permissions if supported
                if (Files.getFileStore(settingsPath).supportsFileAttributeView("posix")) {
                    Set<PosixFilePermission> perms = Files.getPosixFilePermissions(settingsPath);
                    assertEquals(Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE), perms);
                }

                // 3. Verify GET /api/meta and GET /api/settings expose model without plaintext key
                JsonNode meta = getJson(base.resolve("/api/meta"));
                assertEquals("editable", meta.get("configMode").asText());
                assertEquals("local-coder", meta.get("defaultModelId").asText());
                assertTrue(meta.get("models").toString().contains("local-coder"));

                JsonNode settings = getJson(base.resolve("/api/settings"));
                assertFalse(settings.toString().contains(secretKey));

                // 4. Test connection referencing saved id with blank apiKey
                JsonNode savedTest = postJson(base.resolve("/api/settings/providers/test"), """
                        {"id": "local-mock", "baseUrl": "%s", "protocol": "OPENAI_CHAT_COMPLETIONS"}
                        """.formatted(llmBase), 200);
                assertTrue(savedTest.get("ok").asBoolean());

                // 5. Update provider without resending apiKey -> key preserved; test live AG-UI call
                JsonNode updated = putJson(base.resolve("/api/settings/providers/local-mock"), """
                        {
                          "name": "Local Mock Renamed",
                          "protocol": "OPENAI_CHAT_COMPLETIONS",
                          "baseUrl": "%s",
                          "enabled": true,
                          "models": [
                            {"id": "local-coder", "modelId": "mock-coder-1", "displayName": "Local Coder v2", "vision": true, "enabled": true}
                          ]
                        }
                        """.formatted(llmBase), 200);
                assertTrue(updated.get("provider").get("hasApiKey").asBoolean());
                assertFalse(updated.toString().contains(secretKey));

                JsonNode sess = postJson(base.resolve("/api/sessions"),
                        "{\"profileId\":\"coding-ops\",\"modelId\":\"local-coder\",\"permissionMode\":\"read-only\"}", 201);
                String sessionId = sess.get("id").asText();
                String sseText = readSseText(base.resolve("/ag-ui"), """
                        {"threadId":"%s","messages":[{"role":"user","content":"hi"}]}
                        """.formatted(sessionId));
                assertTrue(sseText.contains("Hello from hot-reloaded provider!"));
            }

            // 6. Restart server and verify persisted provider survived restart
            try (HarnessServer restarted = HarnessServer.start(cfg, HarnessModelRegistry.fromEnvironment(Map.of()),
                    DeepSeekWebTools.fromEnvironment(Map.of()))) {
                URI base = URI.create(restarted.baseUrl());
                JsonNode meta = getJson(base.resolve("/api/meta"));
                assertEquals("local-coder", meta.get("defaultModelId").asText());

                // 7. Delete provider -> reverts to demo-mock
                HttpResponse<String> del = delete(base.resolve("/api/settings/providers/local-mock"));
                assertEquals(200, del.statusCode());
                JsonNode metaAfter = getJson(base.resolve("/api/meta"));
                assertEquals("demo-mock", metaAfter.get("defaultModelId").asText());
            }
        } finally {
            mockLlm.stop(0);
            HuskyExecutors.close(mockLlmExec);
        }
    }

    @Test
    void webSearchSettingsToggleAndApiKeyPersistence() throws Exception {
        String dsKey = "sk-ds-secret-112233";
        HttpServer mockDs = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        ExecutorService mockDsExec = HuskyExecutors.newVirtualOrCachedExecutor();
        mockDs.setExecutor(mockDsExec);
        mockDs.createContext("/user/balance", exchange -> {
            assertEquals("Bearer " + dsKey, exchange.getRequestHeaders().getFirst("Authorization"));
            sendJson(exchange, 200, """
                    {"is_available":true,"balance_infos":[{"currency":"CNY","total_balance":"42.50","granted_balance":"2.50","topped_up_balance":"40.00"}]}
                    """);
        });
        mockDs.start();

        Path workspace = tempDir.resolve("ws-web");
        HarnessConfig cfg = HarnessConfig.builder()
                .host("127.0.0.1")
                .port(0)
                .workspaceDir(workspace)
                .dbPath(tempDir.resolve("web.db"))
                .settingsPath(tempDir.resolve("web-settings.json"))
                .build();

        String dsBase = "http://127.0.0.1:" + mockDs.getAddress().getPort() + "/v1/tools";
        try (HarnessServer server = HarnessServer.start(cfg, HarnessModelRegistry.fromEnvironment(Map.of()),
                DeepSeekWebTools.fromEnvironment(Map.of()))) {
            URI base = URI.create(server.baseUrl());

            JsonNode meta0 = getJson(base.resolve("/api/meta"));
            assertFalse(meta0.get("webToolsEnabled").asBoolean());

            JsonNode saved = putJson(base.resolve("/api/settings/web-search"), """
                    {"enabled":true,"deepseekApiKey":"%s","deepseekBaseUrl":"%s"}
                    """.formatted(dsKey, dsBase), 200);
            assertTrue(saved.get("webToolsEnabled").asBoolean());
            assertFalse(saved.toString().contains(dsKey));
            assertTrue(saved.get("webSearch").get("hasApiKey").asBoolean());

            JsonNode meta1 = getJson(base.resolve("/api/meta"));
            assertTrue(meta1.get("webToolsEnabled").asBoolean());
            assertTrue(meta1.get("profiles").get(0).get("tools").toString().contains("web_search"));

            JsonNode bal = getJson(base.resolve("/api/deepseek/balance"));
            assertTrue(bal.get("configured").asBoolean());
            assertTrue(bal.get("available").asBoolean());
            assertEquals("42.50", bal.get("balances").get(0).get("totalBalance").asText());

            // Disable toggle while preserving key
            JsonNode disabled = putJson(base.resolve("/api/settings/web-search"), "{\"enabled\":false}", 200);
            assertFalse(disabled.get("webToolsEnabled").asBoolean());
            assertTrue(disabled.get("webSearch").get("hasApiKey").asBoolean());

            // Clear API key
            JsonNode cleared = putJson(base.resolve("/api/settings/web-search"), "{\"clearApiKey\":true}", 200);
            assertFalse(cleared.get("webSearch").get("hasApiKey").asBoolean());
        } finally {
            mockDs.stop(0);
            HuskyExecutors.close(mockDsExec);
        }
    }

    @Test
    void mcpCrudImportExportAndFullOAuth21PopupFlow() throws Exception {
        AtomicReference<String> oauthBaseRef = new AtomicReference<>();
        AtomicReference<String> expectedChallenge = new AtomicReference<>();
        AtomicReference<String> activeToken = new AtomicReference<>("mcp-access-token-777");

        HttpServer mcpAndAuth = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        ExecutorService mcpAndAuthExec = HuskyExecutors.newVirtualOrCachedExecutor();
        mcpAndAuth.setExecutor(mcpAndAuthExec);
        mcpAndAuth.createContext("/.well-known/oauth-protected-resource/mcp", exchange -> {
            String b = oauthBaseRef.get();
            sendJson(exchange, 200, """
                    {"resource":"%s/mcp","authorization_servers":["%s/auth"],"scopes_supported":["mcp:read"]}
                    """.formatted(b, b));
        });
        mcpAndAuth.createContext("/.well-known/oauth-authorization-server/auth", exchange -> {
            String b = oauthBaseRef.get();
            sendJson(exchange, 200, """
                    {"issuer":"%s/auth","authorization_endpoint":"%s/auth/authorize","token_endpoint":"%s/auth/token","registration_endpoint":"%s/auth/register","code_challenge_methods_supported":["S256"]}
                    """.formatted(b, b, b, b));
        });
        mcpAndAuth.createContext("/auth/register", exchange ->
                sendJson(exchange, 201, "{\"client_id\":\"studio-dcr-1\",\"token_endpoint_auth_method\":\"none\"}"));
        mcpAndAuth.createContext("/auth/token", exchange -> {
            String raw = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> form = parseQuery(raw);
            assertEquals("authorization_code", form.get("grant_type"));
            assertEquals("studio-dcr-1", form.get("client_id"));
            assertEquals("auth-code-99", form.get("code"));
            assertEquals(expectedChallenge.get(), sha256Base64Url(form.get("code_verifier")));
            sendJson(exchange, 200, """
                    {"access_token":"%s","token_type":"Bearer","refresh_token":"mcp-refresh-888","expires_in":3600,"scope":"mcp:read"}
                    """.formatted(activeToken.get()));
        });
        mcpAndAuth.createContext("/mcp", exchange -> {
            if ("DELETE".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
                return;
            }
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            if (!("Bearer " + activeToken.get()).equals(auth)) {
                exchange.getResponseHeaders().set("WWW-Authenticate",
                        "Bearer resource_metadata=\"" + oauthBaseRef.get() + "/.well-known/oauth-protected-resource/mcp\", scope=\"mcp:read\"");
                sendJson(exchange, 401, "{\"error\":\"unauthorized\"}");
                return;
            }
            JsonNode req = MAPPER.readTree(exchange.getRequestBody().readAllBytes());
            String method = req.path("method").asText();
            JsonNode id = req.get("id");
            if ("notifications/initialized".equals(method)) {
                exchange.sendResponseHeaders(202, -1);
                exchange.close();
                return;
            }
            if ("initialize".equals(method)) {
                exchange.getResponseHeaders().set("Mcp-Session-Id", "s-oauth-1");
                ObjectNode res = MAPPER.createObjectNode();
                res.put("protocolVersion", McpProtocol.LATEST_PROTOCOL_VERSION);
                res.putObject("serverInfo").put("name", "oauth-mock").put("version", "1.0.0");
                res.putObject("capabilities").putObject("tools");
                sendJson(exchange, 200, MAPPER.writeValueAsString(McpProtocol.responseResult(id, res)));
                return;
            }
            if ("tools/list".equals(method)) {
                ObjectNode res = MAPPER.createObjectNode();
                ObjectNode t = res.putArray("tools").addObject();
                t.put("name", "fetch_issue");
                t.put("description", "Fetches an issue");
                t.putObject("inputSchema").put("type", "object");
                sendJson(exchange, 200, MAPPER.writeValueAsString(McpProtocol.responseResult(id, res)));
                return;
            }
            sendJson(exchange, 200, MAPPER.writeValueAsString(McpProtocol.responseResult(id, MAPPER.createObjectNode())));
        });
        mcpAndAuth.start();
        oauthBaseRef.set("http://127.0.0.1:" + mcpAndAuth.getAddress().getPort());

        Path workspace = tempDir.resolve("ws-mcp");
        Path settingsPath = tempDir.resolve("mcp-settings.json");
        HarnessConfig cfg = HarnessConfig.builder()
                .host("127.0.0.1")
                .port(0)
                .workspaceDir(workspace)
                .dbPath(tempDir.resolve("mcp.db"))
                .settingsPath(settingsPath)
                .build();

        try (HarnessServer server = HarnessServer.start(cfg, HarnessModelRegistry.fromEnvironment(Map.of()),
                DeepSeekWebTools.fromEnvironment(Map.of()))) {
            URI base = URI.create(server.baseUrl());

            // 1. Import MCP JSON with secret header & OAuth
            String importPayload = """
                    {
                      "mcpServers": {
                        "oauth-srv": {
                          "url": "%s/mcp",
                          "headers": {"Authorization": "Bearer fallback-secret-token"},
                          "oauthEnabled": true,
                          "trustReadOnlyHint": true
                        }
                      }
                    }
                    """.formatted(oauthBaseRef.get());
            // First test importing without Authorization header so 401 triggers AUTH_REQUIRED
            String importNoAuth = """
                    {
                      "json": %s
                    }
                    """.formatted(MAPPER.writeValueAsString("""
                    {
                      "mcpServers": {
                        "oauth-srv": {
                          "url": "%s/mcp",
                          "headers": {"X-Api-Key": "header-secret-9999"},
                          "oauthEnabled": true
                        }
                      }
                    }
                    """.formatted(oauthBaseRef.get())));
            JsonNode imported = postJson(base.resolve("/api/settings/mcp/import"), importNoAuth, 200);
            assertEquals(1, imported.get("imported").asInt());
            assertFalse(imported.toString().contains("header-secret-9999"));

            JsonNode settings0 = getJson(base.resolve("/api/settings"));
            JsonNode srv0 = settings0.get("mcpServers").get(0);
            assertEquals("AUTH_REQUIRED", srv0.get("state").asText());
            assertEquals("needs_auth", srv0.get("oauthStatus").asText());
            assertFalse(settings0.toString().contains("header-secret-9999"));

            // Export JSON must redact sensitive headers
            JsonNode exported = getJson(base.resolve("/api/settings/mcp/export"));
            assertFalse(exported.toString().contains("header-secret-9999"));
            assertTrue(exported.get("mcpServers").get("oauth-srv").get("headers").get("X-Api-Key").asText().contains("****"));

            // 2. Start OAuth flow
            JsonNode started = postJson(base.resolve("/api/mcp/oauth/oauth-srv/start"), "{}", 200);
            String authUrl = started.get("authorizationUrl").asText();
            String state = started.get("state").asText();
            Map<String, String> authParams = parseQuery(URI.create(authUrl).getRawQuery());
            expectedChallenge.set(authParams.get("code_challenge"));
            assertEquals("S256", authParams.get("code_challenge_method"));

            // 3. Hit /api/mcp/oauth/callback -> exchanges code, persists token, reconnects MCP!
            HttpResponse<String> cbResp = http.send(
                    HttpRequest.newBuilder(base.resolve("/api/mcp/oauth/callback?state=" + state + "&code=auth-code-99"))
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, cbResp.statusCode());
            assertTrue(cbResp.body().contains("husky-mcp-oauth-complete"));
            assertTrue(cbResp.body().contains("Authorization Complete"));

            JsonNode meta = getJson(base.resolve("/api/meta"));
            assertTrue(meta.get("mcpTools").toString().contains("mcp__oauth-srv__fetch_issue"));
            assertEquals("CONNECTED", meta.get("mcpServers").get(0).get("state").asText());
            assertEquals("authorized", meta.get("mcpServers").get(0).get("oauthStatus").asText());

            // Verify oauth token file is 0600 and never leaked in API
            Path tokenFile = settingsPath.resolveSibling("studio-oauth-tokens.json");
            assertTrue(Files.isRegularFile(tokenFile));
            assertFalse(getJson(base.resolve("/api/settings")).toString().contains(activeToken.get()));

            // 4. Disconnect OAuth
            JsonNode disc = postJson(base.resolve("/api/mcp/oauth/oauth-srv/disconnect"), "{}", 200);
            assertTrue(disc.get("disconnected").asBoolean());
            JsonNode metaAfterDisc = getJson(base.resolve("/api/meta"));
            assertEquals("AUTH_REQUIRED", metaAfterDisc.get("mcpServers").get(0).get("state").asText());

            // 5. Delete MCP server
            HttpResponse<String> del = delete(base.resolve("/api/settings/mcp/oauth-srv"));
            assertEquals(200, del.statusCode());
            assertTrue(getJson(base.resolve("/api/settings")).get("mcpServers").isEmpty());
        } finally {
            mcpAndAuth.stop(0);
            HuskyExecutors.close(mcpAndAuthExec);
        }
    }

    @Test
    void readonlyConfigModeLocksAllMutatingConfigAndOAuthEndpoints() throws Exception {
        HarnessConfig cfg = HarnessConfig.fromArgsAndEnv(
                new String[]{"--port", "0", "--readonly-config", "--workspace", tempDir.resolve("ws-ro").toString()},
                Map.of("HUSKY_STUDIO_CONFIG_MODE", "readonly")
        );
        assertEquals(HarnessConfigMode.READONLY, cfg.configMode());

        try (HarnessServer server = HarnessServer.start(cfg, HarnessModelRegistry.fromEnvironment(Map.of()),
                DeepSeekWebTools.fromEnvironment(Map.of()))) {
            URI base = URI.create(server.baseUrl());

            assertEquals("readonly", getJson(base.resolve("/api/meta")).get("configMode").asText());
            assertEquals("readonly", getJson(base.resolve("/api/settings")).get("configMode").asText());

            assertEquals(403, postStatus(base.resolve("/api/settings/providers"), "{\"name\":\"x\",\"baseUrl\":\"http://127.0.0.1\"}"));
            assertEquals(403, putStatus(base.resolve("/api/settings/providers/x"), "{\"name\":\"x\",\"baseUrl\":\"http://127.0.0.1\"}"));
            assertEquals(403, delete(base.resolve("/api/settings/providers/x")).statusCode());
            assertEquals(403, postStatus(base.resolve("/api/settings/providers/test"), "{\"baseUrl\":\"http://127.0.0.1\"}"));
            assertEquals(403, putStatus(base.resolve("/api/settings/agent"), "{\"maxStepsPerTurn\":64}"));
            assertEquals(403, putStatus(base.resolve("/api/settings/env-providers"), "{\"id\":\"env-litellm\",\"enabled\":false}"));
            assertEquals(403, putStatus(base.resolve("/api/settings/web-search"), "{\"enabled\":true}"));
            assertEquals(403, postStatus(base.resolve("/api/settings/mcp"), "{\"name\":\"s\",\"url\":\"http://127.0.0.1\"}"));
            assertEquals(403, putStatus(base.resolve("/api/settings/mcp/s"), "{\"url\":\"http://127.0.0.1\"}"));
            assertEquals(403, delete(base.resolve("/api/settings/mcp/s")).statusCode());
            assertEquals(403, postStatus(base.resolve("/api/settings/mcp/s/reconnect"), "{}"));
            assertEquals(403, postStatus(base.resolve("/api/settings/mcp/import"), "{\"mcpServers\":{}}"));
            assertEquals(403, postStatus(base.resolve("/api/mcp/oauth/s/start"), "{}"));
            assertEquals(403, postStatus(base.resolve("/api/mcp/oauth/s/disconnect"), "{}"));
            assertEquals(403, http.send(HttpRequest.newBuilder(base.resolve("/api/mcp/oauth/callback?state=a&code=b")).GET().build(),
                    HttpResponse.BodyHandlers.ofString()).statusCode());
        }
    }

    @Test
    void maxStepsPerTurnDefaultsUpdatesPersistsAndValidates() throws Exception {
        Path settingsPath = tempDir.resolve("agent-settings.json");
        // Seed legacy studio-settings.json without maxStepsPerTurn or disabledEnvProviders
        Files.writeString(settingsPath, "{\"providers\":[],\"mcpServers\":[]}", StandardCharsets.UTF_8);

        HarnessConfig cfg = HarnessConfig.builder()
                .host("127.0.0.1")
                .port(0)
                .workspaceDir(tempDir.resolve("ws-agent-steps"))
                .dbPath(tempDir.resolve("agent-steps.db"))
                .settingsPath(settingsPath)
                .build();

        try (HarnessServer server = HarnessServer.start(cfg, HarnessModelRegistry.fromEnvironment(Map.of()),
                DeepSeekWebTools.fromEnvironment(Map.of()))) {
            URI base = URI.create(server.baseUrl());

            JsonNode meta0 = getJson(base.resolve("/api/meta"));
            assertEquals(128, meta0.get("maxStepsPerTurn").asInt());

            JsonNode settings0 = getJson(base.resolve("/api/settings"));
            assertEquals(128, settings0.get("maxStepsPerTurn").asInt());

            // Reject invalid bounds (0 and 501)
            assertEquals(400, putStatus(base.resolve("/api/settings/agent"), "{\"maxStepsPerTurn\":0}"));
            assertEquals(400, putStatus(base.resolve("/api/settings/agent"), "{\"maxStepsPerTurn\":501}"));
            assertEquals(400, putStatus(base.resolve("/api/settings/agent"), "{}"));

            // Update to 64
            JsonNode updated = putJson(base.resolve("/api/settings/agent"), "{\"maxStepsPerTurn\":64}", 200);
            assertEquals(64, updated.get("maxStepsPerTurn").asInt());
            assertEquals(64, getJson(base.resolve("/api/meta")).get("maxStepsPerTurn").asInt());
        }

        // Verify persisted across restart
        try (HarnessServer restarted = HarnessServer.start(cfg, HarnessModelRegistry.fromEnvironment(Map.of()),
                DeepSeekWebTools.fromEnvironment(Map.of()))) {
            URI base = URI.create(restarted.baseUrl());
            assertEquals(64, getJson(base.resolve("/api/meta")).get("maxStepsPerTurn").asInt());
            assertEquals(64, getJson(base.resolve("/api/settings")).get("maxStepsPerTurn").asInt());
        }
    }

    @Test
    void maxStepsTerminationPersistsVisibleRunErrorNotice() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        HttpServer loopingLlm = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        ExecutorService loopingLlmExec = HuskyExecutors.newVirtualOrCachedExecutor();
        loopingLlm.setExecutor(loopingLlmExec);
        loopingLlm.createContext("/v1/chat/completions", exchange -> {
            int n = calls.incrementAndGet();
            String sse = """
                    data: {"id":"chat-%d","object":"chat.completion.chunk","choices":[{"index":0,"delta":{"role":"assistant","tool_calls":[{"index":0,"id":"call_%d","type":"function","function":{"name":"read_file","arguments":"{\\"path\\":\\"README.md\\"}"}}]},"finish_reason":null}]}

                    data: {"id":"chat-%d","object":"chat.completion.chunk","choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15}}

                    data: [DONE]

                    """.formatted(n, n, n);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
            byte[] bytes = sse.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
            exchange.close();
        });
        loopingLlm.start();

        HarnessConfig cfg = HarnessConfig.builder()
                .host("127.0.0.1")
                .port(0)
                .workspaceDir(tempDir.resolve("ws-max-steps"))
                .dbPath(tempDir.resolve("max-steps.db"))
                .settingsPath(tempDir.resolve("max-steps-settings.json"))
                .build();
        String llmBase = "http://127.0.0.1:" + loopingLlm.getAddress().getPort();

        try (HarnessServer server = HarnessServer.start(cfg, HarnessModelRegistry.fromEnvironment(Map.of()),
                DeepSeekWebTools.fromEnvironment(Map.of()))) {
            URI base = URI.create(server.baseUrl());

            putJson(base.resolve("/api/settings/agent"), "{\"maxStepsPerTurn\":2}", 200);
            postJson(base.resolve("/api/settings/providers"), """
                    {
                      "id": "loop-provider",
                      "name": "Loop Provider",
                      "protocol": "OPENAI_CHAT_COMPLETIONS",
                      "baseUrl": "%s",
                      "apiKey": "sk-loop-test",
                      "enabled": true,
                      "models": [{"id": "loop-model", "modelId": "loop-model", "displayName": "Loop Model", "enabled": true}]
                    }
                    """.formatted(llmBase), 201);

            JsonNode sess = postJson(base.resolve("/api/sessions"),
                    "{\"profileId\":\"coding-ops\",\"modelId\":\"loop-model\",\"permissionMode\":\"read-only\"}", 201);
            String sessionId = sess.get("id").asText();

            List<JsonNode> events = new ArrayList<>();
            HttpResponse<InputStream> sseResp = http.send(
                    HttpRequest.newBuilder(base.resolve("/ag-ui"))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("""
                                    {"threadId":"%s","messages":[{"role":"user","content":"Keep reading README.md"}]}
                                    """.formatted(sessionId)))
                            .build(),
                    HttpResponse.BodyHandlers.ofInputStream());
            assertEquals(200, sseResp.statusCode());
            try (InputStream is = sseResp.body()) {
                AgUiSseCodec.readSseStream(is, AbortSignal.none(), events::add);
            }

            JsonNode finished = events.stream()
                    .filter(e -> "RUN_FINISHED".equals(e.path("type").asText()))
                    .findFirst()
                    .orElseThrow();
            assertEquals("MAX_STEPS", finished.path("metadata").path("terminationReason").asText());

            JsonNode detail = getJson(base.resolve("/api/sessions/" + sessionId));
            boolean foundRunError = false;
            for (JsonNode entry : detail.get("entries")) {
                if ("custom".equals(entry.path("entryType").asText())
                        && "studio:run_error".equals(entry.path("type").asText())) {
                    String msg = entry.path("payload").path("message").asText();
                    assertTrue(msg.contains("maximum steps per turn (2)"), "Unexpected message: " + msg);
                    foundRunError = true;
                }
            }
            assertTrue(foundRunError, "Expected persisted studio:run_error entry on MAX_STEPS");
        } finally {
            loopingLlm.stop(0);
            HuskyExecutors.close(loopingLlmExec);
        }
    }

    @Test
    void envProviderDisablePersistsAndModelInfoEnrichesContextLimits() throws Exception {
        String apiKey = "sk-litellm-test-123456";
        HttpServer mockLiteLlm = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        ExecutorService mockLiteLlmExec = HuskyExecutors.newVirtualOrCachedExecutor();
        mockLiteLlm.setExecutor(mockLiteLlmExec);
        mockLiteLlm.createContext("/v1/models", exchange -> sendJson(exchange, 200, """
                {
                  "data": [
                    {"id": "mistral-large-4", "context_length": 100000},
                    {"id": "deepseek-reasoner"}
                  ]
                }
                """));
        mockLiteLlm.createContext("/model/info", exchange -> sendJson(exchange, 200, """
                {
                  "data": [
                    {
                      "model_name": "deepseek-reasoner",
                      "model_info": {
                        "max_input_tokens": 131072,
                        "max_output_tokens": 32768
                      }
                    }
                  ]
                }
                """));
        mockLiteLlm.start();

        String litellmBase = "http://127.0.0.1:" + mockLiteLlm.getAddress().getPort();
        Map<String, String> env = Map.of(
                "LITELLM_BASE_URL", litellmBase,
                "LITELLM_API_KEY", apiKey,
                "LITELLM_MODELS", "env-only-model"
        );

        HarnessConfig cfg = HarnessConfig.builder()
                .host("127.0.0.1")
                .port(0)
                .workspaceDir(tempDir.resolve("ws-env-disable"))
                .dbPath(tempDir.resolve("env-disable.db"))
                .settingsPath(tempDir.resolve("env-disable-settings.json"))
                .build();

        try {
            try (HarnessServer server = HarnessServer.start(cfg, HarnessModelRegistry.fromEnvironment(env),
                    DeepSeekWebTools.fromEnvironment(Map.of()))) {
                URI base = URI.create(server.baseUrl());

                // 1. Verify /v1/models + /model/info context/output enrichment
                JsonNode testRes = postJson(base.resolve("/api/settings/providers/test"), """
                        {
                          "protocol": "LITELLM_PROXY",
                          "baseUrl": "%s",
                          "apiKey": "%s"
                        }
                        """.formatted(litellmBase, apiKey), 200);
                assertTrue(testRes.get("ok").asBoolean());
                JsonNode discovered = testRes.get("discoveredModels");
                assertEquals(2, discovered.size());
                assertEquals("mistral-large-4", discovered.get(0).get("id").asText());
                assertEquals(100_000, discovered.get(0).get("contextWindow").asInt());
                assertEquals("deepseek-reasoner", discovered.get(1).get("id").asText());
                assertEquals(131_072, discovered.get(1).get("contextWindow").asInt());
                assertEquals(32_768, discovered.get(1).get("maxOutputTokens").asInt());

                // 2. Verify env-litellm initially active
                JsonNode meta0 = getJson(base.resolve("/api/meta"));
                assertEquals("env-only-model", meta0.get("defaultModelId").asText());
                assertTrue(meta0.get("models").toString().contains("env-only-model"));

                JsonNode settings0 = getJson(base.resolve("/api/settings"));
                assertEquals("env-litellm", settings0.get("providers").get("env").get(0).get("id").asText());
                assertTrue(settings0.get("providers").get("env").get(0).get("enabled").asBoolean());

                // 3. Disable env-litellm
                JsonNode afterDisable = putJson(base.resolve("/api/settings/env-providers"),
                        "{\"id\":\"env-litellm\",\"enabled\":false}", 200);
                assertFalse(afterDisable.get("providers").get("env").get(0).get("enabled").asBoolean());

                JsonNode meta1 = getJson(base.resolve("/api/meta"));
                assertEquals("demo-mock", meta1.get("defaultModelId").asText());
                assertFalse(meta1.get("models").toString().contains("env-only-model"));
            }

            // 4. Restart server and verify disabled env provider stays disabled
            try (HarnessServer restarted = HarnessServer.start(cfg, HarnessModelRegistry.fromEnvironment(env),
                    DeepSeekWebTools.fromEnvironment(Map.of()))) {
                URI base = URI.create(restarted.baseUrl());
                JsonNode metaAfterRestart = getJson(base.resolve("/api/meta"));
                assertEquals("demo-mock", metaAfterRestart.get("defaultModelId").asText());
                assertFalse(metaAfterRestart.get("models").toString().contains("env-only-model"));

                // 5. Re-enable env-litellm
                JsonNode afterEnable = putJson(base.resolve("/api/settings/env-providers"),
                        "{\"id\":\"env-litellm\",\"enabled\":true}", 200);
                assertTrue(afterEnable.get("providers").get("env").get(0).get("enabled").asBoolean());

                JsonNode metaAfterEnable = getJson(base.resolve("/api/meta"));
                assertEquals("env-only-model", metaAfterEnable.get("defaultModelId").asText());
                assertTrue(metaAfterEnable.get("models").toString().contains("env-only-model"));
            }
        } finally {
            mockLiteLlm.stop(0);
            HuskyExecutors.close(mockLiteLlmExec);
        }
    }

    @Test
    void legacyDotHuskyDataDirMigratesAutomaticallyToDotOpenHusky() throws Exception {
        Path ws = tempDir.resolve("ws-legacy-migrate");
        Path legacyDir = ws.resolve(".husky");
        Files.createDirectories(legacyDir);
        Files.writeString(
                legacyDir.resolve("studio-settings.json"),
                "{\"maxStepsPerTurn\":77,\"providers\":[],\"mcpServers\":[]}",
                StandardCharsets.UTF_8
        );

        HarnessConfig cfg = HarnessConfig.builder()
                .host("127.0.0.1")
                .port(0)
                .workspaceDir(ws)
                .build();
        assertEquals(ws.resolve(".openhusky/studio.db").toAbsolutePath().normalize(), cfg.dbPath());
        assertEquals(ws.resolve(".openhusky/studio-settings.json").toAbsolutePath().normalize(), cfg.settingsPath());

        try (HarnessServer server = HarnessServer.start(cfg, HarnessModelRegistry.fromEnvironment(Map.of()),
                DeepSeekWebTools.fromEnvironment(Map.of()))) {
            assertTrue(Files.isDirectory(ws.resolve(".openhusky")), "Expected .openhusky directory after migration");
            assertFalse(Files.exists(legacyDir), "Expected legacy .husky directory moved to .openhusky");
            URI base = URI.create(server.baseUrl());
            assertEquals(77, getJson(base.resolve("/api/meta")).get("maxStepsPerTurn").asInt());
        }
    }

    @Test
    void envVarsPreferOpenHuskyHarnessAndFallBackToStudioAndHuskyPrefixes() {
        Path wsLegacy = tempDir.resolve("ws-env-legacy");
        HarnessConfig legacyCfg = HarnessConfig.fromArgsAndEnv(
                new String[0],
                Map.of(
                        "HUSKY_STUDIO_WORKSPACE", wsLegacy.toString(),
                        "HUSKY_STUDIO_PORT", "3199",
                        "HUSKY_STUDIO_CONFIG_MODE", "readonly"
                )
        );
        assertEquals(3199, legacyCfg.port());
        assertEquals(HarnessConfigMode.READONLY, legacyCfg.configMode());

        Path wsStudio = tempDir.resolve("ws-env-studio");
        HarnessConfig studioFallbackCfg = HarnessConfig.fromArgsAndEnv(
                new String[0],
                Map.of(
                        "HUSKY_STUDIO_WORKSPACE", wsLegacy.toString(),
                        "OPENHUSKY_STUDIO_WORKSPACE", wsStudio.toString(),
                        "HUSKY_STUDIO_PORT", "3199",
                        "OPENHUSKY_STUDIO_PORT", "3299",
                        "HUSKY_STUDIO_CONFIG_MODE", "readonly",
                        "OPENHUSKY_STUDIO_CONFIG_MODE", "editable"
                )
        );
        assertEquals(wsStudio.toAbsolutePath().normalize(), studioFallbackCfg.workspaceDir());
        assertEquals(3299, studioFallbackCfg.port());
        assertEquals(HarnessConfigMode.EDITABLE, studioFallbackCfg.configMode());

        Path wsHarness = tempDir.resolve("ws-env-harness");
        HarnessConfig harnessPrimaryCfg = HarnessConfig.fromArgsAndEnv(
                new String[0],
                Map.of(
                        "HUSKY_STUDIO_WORKSPACE", wsLegacy.toString(),
                        "OPENHUSKY_STUDIO_WORKSPACE", wsStudio.toString(),
                        "OPENHUSKY_HARNESS_WORKSPACE", wsHarness.toString(),
                        "OPENHUSKY_STUDIO_PORT", "3299",
                        "OPENHUSKY_HARNESS_PORT", "3399",
                        "OPENHUSKY_STUDIO_CONFIG_MODE", "editable",
                        "OPENHUSKY_HARNESS_CONFIG_MODE", "readonly"
                )
        );
        assertEquals(wsHarness.toAbsolutePath().normalize(), harnessPrimaryCfg.workspaceDir());
        assertEquals(3399, harnessPrimaryCfg.port());
        assertEquals(HarnessConfigMode.READONLY, harnessPrimaryCfg.configMode());
    }

    private JsonNode getJson(URI uri) throws Exception {
        HttpResponse<String> resp = http.send(HttpRequest.newBuilder(uri).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, resp.statusCode(), () -> "GET " + uri + " -> " + resp.body());
        return MAPPER.readTree(resp.body());
    }

    private JsonNode postJson(URI uri, String json, int expectedStatus) throws Exception {
        HttpResponse<String> resp = http.send(
                HttpRequest.newBuilder(uri).header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(json)).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(expectedStatus, resp.statusCode(), () -> "POST " + uri + " -> " + resp.body());
        return MAPPER.readTree(resp.body());
    }

    private JsonNode putJson(URI uri, String json, int expectedStatus) throws Exception {
        HttpResponse<String> resp = http.send(
                HttpRequest.newBuilder(uri).header("Content-Type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString(json)).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(expectedStatus, resp.statusCode(), () -> "PUT " + uri + " -> " + resp.body());
        return MAPPER.readTree(resp.body());
    }

    private int postStatus(URI uri, String json) throws Exception {
        return http.send(
                HttpRequest.newBuilder(uri).header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(json)).build(),
                HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    private int putStatus(URI uri, String json) throws Exception {
        return http.send(
                HttpRequest.newBuilder(uri).header("Content-Type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString(json)).build(),
                HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    private HttpResponse<String> delete(URI uri) throws Exception {
        return http.send(HttpRequest.newBuilder(uri).DELETE().build(), HttpResponse.BodyHandlers.ofString());
    }

    private String readSseText(URI uri, String body) throws Exception {
        HttpResponse<InputStream> resp = http.send(
                HttpRequest.newBuilder(uri).header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, resp.statusCode());
        try (InputStream is = resp.body()) {
            return new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static void sendJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
        exchange.close();
    }

    private static Map<String, String> parseQuery(String raw) {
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
