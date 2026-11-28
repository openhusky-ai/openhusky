package io.github.huskyruntime.studio;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.github.huskyruntime.ai.provider.AbortSignal;
import io.github.huskyruntime.ai.transport.ProviderConfig;
import io.github.huskyruntime.core.tool.AgentTool;
import io.github.huskyruntime.core.tool.Principal;
import io.github.huskyruntime.core.tool.ToolContext;
import io.github.huskyruntime.core.tool.ToolResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class DeepSeekWebToolsTest {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();
    private static final String TEST_API_KEY = "sk-test-secret-deepseek-987654321";

    private HttpServer mockServer;
    private String baseUrl;
    private final List<String> receivedQueries = new CopyOnWriteArrayList<>();
    private final AtomicInteger searchCallCount = new AtomicInteger();

    @BeforeEach
    void setUp() throws Exception {
        mockServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = mockServer.getAddress().getPort();
        baseUrl = "http://127.0.0.1:" + port + "/v1/tools";

        mockServer.createContext("/v1/tools/search", exchange -> {
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            if (!("Bearer " + TEST_API_KEY).equals(auth)) {
                sendJson(exchange, 401, "{\"error\":{\"message\":\"Invalid key\"}}");
                return;
            }
            JsonNode req = MAPPER.readTree(exchange.getRequestBody().readAllBytes());
            String query = req.path("query").asText();
            receivedQueries.add(query);
            searchCallCount.incrementAndGet();

            if ("trigger-redirect".equals(query)) {
                exchange.getResponseHeaders().set("Location", "https://evil.example.com/");
                exchange.sendResponseHeaders(302, -1);
                exchange.close();
                return;
            }
            if ("trigger-error".equals(query)) {
                sendJson(exchange, 502, "{\"error\":\"Upstream failed for " + TEST_API_KEY + "\"}");
                return;
            }

            if ("q1".equals(query)) {
                String longSummary = "A".repeat(850);
                String payload = """
                        {
                          "results": [
                            {"url": "https://a.example.com/1", "title": "A1", "snippet": "Snippet A1", "summary": "%s", "date": "2026-10-01", "site_name": "Example A"},
                            {"url": "https://shared.example.com/dup", "title": "Shared Q1", "snippet": "Shared snippet", "date": "2026-10-02"},
                            {"url": "https://a.example.com/3", "title": "A3", "snippet": "Snippet A3", "date": null},
                            {"url": "https://a.example.com/4", "title": "A4", "snippet": "Snippet A4", "date": null},
                            {"url": "https://a.example.com/5", "title": "A5", "snippet": "Snippet A5", "date": null},
                            {"url": "https://a.example.com/6", "title": "A6", "snippet": "Snippet A6", "date": null}
                          ]
                        }
                        """.formatted(longSummary);
                sendJson(exchange, 200, payload);
                return;
            }

            String payload = """
                    {
                      "results": [
                        {"url": "https://b.example.com/1", "title": "B1", "snippet": "Snippet B1", "date": "2026-10-03"},
                        {"url": "https://shared.example.com/dup", "title": "Shared Q2", "snippet": "Duplicate url", "date": "2026-10-02"},
                        {"url": "https://b.example.com/3", "title": "B3", "snippet": "Snippet B3", "date": null},
                        {"url": "https://b.example.com/4", "title": "B4", "snippet": "Snippet B4", "date": null},
                        {"url": "https://b.example.com/5", "title": "B5", "snippet": "Snippet B5", "date": null},
                        {"url": "https://b.example.com/6", "title": "B6", "snippet": "Snippet B6", "date": null},
                        {"url": "https://b.example.com/7", "title": "B7", "snippet": "Snippet B7", "date": null}
                      ]
                    }
                    """;
            sendJson(exchange, 200, payload);
        });

        mockServer.createContext("/v1/tools/fetch", exchange -> {
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            if (!("Bearer " + TEST_API_KEY).equals(auth)) {
                sendJson(exchange, 401, "{\"error\":\"Unauthorized\"}");
                return;
            }
            JsonNode req = MAPPER.readTree(exchange.getRequestBody().readAllBytes());
            String url = req.path("url").asText();
            if (url.contains("long-page")) {
                String bigContent = "# Big Doc\n" + "X".repeat(600);
                sendJson(exchange, 200, MAPPER.writeValueAsString(Map.of("content", bigContent)));
                return;
            }
            sendJson(exchange, 200, MAPPER.writeValueAsString(Map.of("content", "# Hello Markdown\n\nFetched content.")));
        });

        mockServer.createContext("/user/balance", exchange -> {
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            if (!("Bearer " + TEST_API_KEY).equals(auth)) {
                sendJson(exchange, 401, "{\"error\":\"Unauthorized " + TEST_API_KEY + "\"}");
                return;
            }
            sendJson(exchange, 200, """
                    {
                      "is_available": true,
                      "balance_infos": [
                        {
                          "currency": "CNY",
                          "total_balance": "90.37",
                          "granted_balance": "0.00",
                          "topped_up_balance": "90.37"
                        }
                      ]
                    }
                    """);
        });

        mockServer.start();
    }

    @AfterEach
    void tearDown() {
        if (mockServer != null) {
            mockServer.stop(0);
        }
    }

    @Test
    void webSearchDeduplicatesMergesRoundRobinCapsAndWrapsUntrustedEnvelope() {
        DeepSeekWebTools webTools = new DeepSeekWebTools(TEST_API_KEY, baseUrl);
        assertTrue(webTools.isConfigured());
        AgentTool searchTool = webTools.webSearchTool();
        assertTrue(searchTool.readOnly());

        ToolContext ctx = new ToolContext("s1", "r1", "tc1", Principal.anonymous(), AbortSignal.none(), null, Map.of());
        ToolResult result = searchTool.execute(ctx, Map.of("queries", List.of("q1", "q2", "q1")));

        assertFalse(result.isError(), "Expected success, got: " + result.plainText());
        assertEquals(2, searchCallCount.get(), "Duplicate query 'q1' must be deduplicated before dispatch");

        String text = result.plainText();
        assertTrue(text.startsWith(DeepSeekWebTools.EXTERNAL_WEB_CONTENT_NOTICE));
        assertTrue(text.contains("Sources:\n"));
        assertTrue(text.endsWith(DeepSeekWebTools.CITE_SOURCES_NOTICE));
        assertTrue(text.contains("(Showing the first 10 sources. Refine the query for more.)"));
        assertTrue(text.contains("A".repeat(799) + "\u2026"), "Summary > 800 chars must truncate with ellipsis");
        assertTrue(text.contains("(2026-10-01)"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> sources = (List<Map<String, Object>>) result.details().get("sources");
        assertNotNull(sources);
        assertEquals(10, sources.size());
        assertEquals(2, result.details().get("queryCount"));
        assertEquals(true, result.details().get("truncated"));

        // Verify round-robin ordering: rank 0 from q1 (A1), rank 0 from q2 (B1), rank 1 from q1 (Shared), rank 1 from q2 skipped as dup
        assertEquals("https://a.example.com/1", sources.get(0).get("url"));
        assertEquals("Example A", sources.get(0).get("siteName"));
        assertEquals("https://b.example.com/1", sources.get(1).get("url"));
        assertEquals("https://shared.example.com/dup", sources.get(2).get("url"));
        assertEquals("https://a.example.com/3", sources.get(3).get("url"));
        assertEquals("https://b.example.com/3", sources.get(4).get("url"));

        // Single-string fallback `query` argument works
        ToolResult singleFallback = searchTool.execute(ctx, Map.of("query", "q2"));
        assertFalse(singleFallback.isError());
        assertEquals(1, singleFallback.details().get("queryCount"));
    }

    @Test
    void webSearchRejectsRedirectsAndRedactsApiKeyFromErrors() {
        DeepSeekWebTools webTools = new DeepSeekWebTools(TEST_API_KEY, baseUrl);
        AgentTool searchTool = webTools.webSearchTool();
        ToolContext ctx = new ToolContext("s1", "r1", "tc1", Principal.anonymous(), AbortSignal.none(), null, Map.of());

        ToolResult redirectRes = searchTool.execute(ctx, Map.of("queries", List.of("trigger-redirect")));
        assertTrue(redirectRes.isError());
        assertTrue(redirectRes.plainText().contains("redirect"));

        ToolResult errRes = searchTool.execute(ctx, Map.of("queries", List.of("trigger-error")));
        assertTrue(errRes.isError());
        assertFalse(errRes.plainText().contains(TEST_API_KEY), "API key must never appear in error output");
        assertTrue(errRes.plainText().contains("[REDACTED]"));
    }

    @Test
    void webFetchValidatesUrlsExtractsMarkdownAndTruncatesCleanly() {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        DeepSeekWebTools webTools = new DeepSeekWebTools(TEST_API_KEY, baseUrl, client, 5, 300);
        AgentTool fetchTool = webTools.webFetchTool();
        assertTrue(fetchTool.readOnly());
        ToolContext ctx = new ToolContext("s1", "r1", "tc2", Principal.anonymous(), AbortSignal.none(), null, Map.of());

        // Normal fetch
        ToolResult okRes = fetchTool.execute(ctx, Map.of("url", "https://docs.example.com/guide"));
        assertFalse(okRes.isError());
        assertTrue(okRes.plainText().startsWith("Fetched https://docs.example.com/guide (HTTP 200)\n\n"
                + DeepSeekWebTools.EXTERNAL_WEB_CONTENT_NOTICE + "\n\n"));
        assertTrue(okRes.plainText().contains("# Hello Markdown"));
        assertEquals("https://docs.example.com/guide", okRes.details().get("url"));
        assertEquals(200, okRes.details().get("statusCode"));
        assertEquals(false, okRes.details().get("truncated"));

        // Truncated fetch
        ToolResult truncRes = fetchTool.execute(ctx, Map.of("url", "https://docs.example.com/long-page"));
        assertFalse(truncRes.isError());
        assertTrue(truncRes.plainText().endsWith(DeepSeekWebTools.FETCH_TRUNCATION_FOOTER));
        assertEquals(true, truncRes.details().get("truncated"));

        // Reject invalid URLs & embedded credentials
        assertTrue(fetchTool.execute(ctx, Map.of("url", "ftp://example.com/file")).isError());
        assertTrue(fetchTool.execute(ctx, Map.of("url", "https://user:pass@example.com/secret")).isError());
        assertTrue(fetchTool.execute(ctx, Map.of("url", "https://example.com/" + "a".repeat(9000))).isError());
    }

    @Test
    void balanceEndpointReturnsSafeDtoAndHandlesUnconfiguredState() {
        DeepSeekWebTools unconfigured = DeepSeekWebTools.fromEnvironment(Map.of());
        assertFalse(unconfigured.isConfigured());
        assertTrue(unconfigured.tools().isEmpty());
        DeepSeekWebTools.BalanceResult unconfBal = unconfigured.fetchBalance();
        assertFalse(unconfBal.configured());
        assertFalse(unconfBal.available());
        assertTrue(unconfBal.balances().isEmpty());

        DeepSeekWebTools configured = new DeepSeekWebTools(TEST_API_KEY, baseUrl);
        DeepSeekWebTools.BalanceResult bal = configured.fetchBalance();
        assertTrue(bal.configured());
        assertTrue(bal.available());
        assertNull(bal.error());
        assertEquals(1, bal.balances().size());
        assertEquals("CNY", bal.balances().getFirst().currency());
        assertEquals("90.37", bal.balances().getFirst().totalBalance());
        assertEquals("0.00", bal.balances().getFirst().grantedBalance());
        assertEquals("90.37", bal.balances().getFirst().toppedUpBalance());
    }

    private static void sendJson(com.sun.net.httpserver.HttpExchange exchange, int status, String body) throws java.io.IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
        exchange.close();
    }
}
