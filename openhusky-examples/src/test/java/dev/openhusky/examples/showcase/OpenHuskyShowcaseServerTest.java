package dev.openhusky.examples.showcase;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import dev.openhusky.agui.AgUiSseCodec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.examples.common.HttpJsonSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class OpenHuskyShowcaseServerTest {

    private final HttpClient http = HttpClient.newHttpClient();
    private OpenHuskyShowcaseApp app;

    @AfterEach
    void tearDown() {
        if (app != null) {
            app.close();
        }
    }

    @Test
    void servesUnifiedShowcaseHtmlAndStatusEndpoint() throws Exception {
        app = OpenHuskyShowcaseApp.start(0, true, Duration.ZERO);
        URI base = app.baseUri();

        HttpResponse<String> htmlResp = get(base.resolve("/"), null);
        assertEquals(200, htmlResp.statusCode());
        assertTrue(htmlResp.body().contains("E-Commerce Copilot"));
        assertTrue(htmlResp.body().contains("Enterprise Support Desk"));
        assertTrue(htmlResp.body().contains("HuskyGear"));
        assertTrue(htmlResp.body().contains("Test Cross-Tenant Access (403)"));

        HttpResponse<String> statusResp = get(base.resolve("/api/status"), null);
        assertEquals(200, statusResp.statusCode());
        JsonNode status = HttpJsonSupport.mapper().readTree(statusResp.body());
        assertEquals("mock", status.get("mode").asText());
        assertFalse(status.get("live").asBoolean());
        assertEquals(0L, status.get("simulatedToolDelayMs").asLong());
    }

    @Test
    void servesStudioWebpImagesProductDetailsCartQtyAndSupportTenantFixtures() throws Exception {
        app = OpenHuskyShowcaseApp.start(0, true, Duration.ZERO);
        URI base = app.baseUri();

        // 1. Studio WebP product photographs served with image/webp
        HttpResponse<byte[]> paceImg = http.send(
                HttpRequest.newBuilder(base.resolve("/images/hg-run-pace.webp")).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray()
        );
        assertEquals(200, paceImg.statusCode());
        assertEquals("image/webp", paceImg.headers().firstValue("Content-Type").orElse(""));
        assertTrue(paceImg.body().length > 1000);

        HttpResponse<byte[]> stormImg = http.send(
                HttpRequest.newBuilder(base.resolve("/images/tp-stormshell.webp")).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray()
        );
        assertEquals(200, stormImg.statusCode());
        assertEquals("image/webp", stormImg.headers().firstValue("Content-Type").orElse(""));
        assertTrue(stormImg.body().length > 1000);

        // 2. Product Detail endpoint returns product.imageUrl, reviews, relatedProducts
        HttpResponse<String> pdpResp = get(base.resolve("/shop/api/products/HG-RUN-PACE"), null);
        assertEquals(200, pdpResp.statusCode());
        JsonNode pdp = HttpJsonSupport.mapper().readTree(pdpResp.body());
        assertEquals("/images/hg-run-pace.webp", pdp.path("product").path("imageUrl").asText());
        assertTrue(pdp.path("reviews").isArray() && pdp.path("reviews").size() > 0);
        assertTrue(pdp.path("relatedProducts").isArray() && pdp.path("relatedProducts").size() > 0);

        // 3. POST /shop/api/cart/qty updates quantity and removes item on 0
        HttpResponse<String> addQtyResp = post(
                base.resolve("/shop/api/cart/qty"),
                "{\"sku\":\"HG-RUN-PACE\",\"quantity\":3}",
                null
        );
        assertEquals(200, addQtyResp.statusCode());
        JsonNode cart3 = HttpJsonSupport.mapper().readTree(addQtyResp.body()).path("cart");
        assertEquals(3, cart3.path("itemCount").asInt());
        assertEquals(1, cart3.path("items").size());

        HttpResponse<String> zeroQtyResp = post(
                base.resolve("/shop/api/cart/qty"),
                "{\"sku\":\"HG-RUN-PACE\",\"quantity\":0}",
                null
        );
        assertEquals(200, zeroQtyResp.statusCode());
        JsonNode cart0 = HttpJsonSupport.mapper().readTree(zeroQtyResp.body()).path("cart");
        assertEquals(0, cart0.path("itemCount").asInt());
        assertEquals(0, cart0.path("items").size());

        // 4. GET /support/api/tenants returns tickets and orders (with /images/tp-stormshell.webp on ORD-TP-7721)
        HttpResponse<String> tenantsResp = get(base.resolve("/support/api/tenants"), null);
        assertEquals(200, tenantsResp.statusCode());
        JsonNode tenants = HttpJsonSupport.mapper().readTree(tenantsResp.body()).path("tenants");
        assertTrue(tenants.isArray() && tenants.size() >= 2);
        JsonNode trailPeak = null;
        for (JsonNode t : tenants) {
            assertTrue(t.path("tickets").isArray() && t.path("tickets").size() > 0);
            assertTrue(t.path("orders").isArray() && t.path("orders").size() > 0);
            if ("trail-peak".equals(t.path("tenantId").asText())) {
                trailPeak = t;
            }
        }
        assertNotNull(trailPeak);
        boolean foundStormShell = false;
        for (JsonNode o : trailPeak.path("orders")) {
            if ("ORD-TP-7721".equals(o.path("id").asText())) {
                assertEquals("/images/tp-stormshell.webp", o.path("imageUrl").asText());
                foundStormShell = true;
            }
        }
        assertTrue(foundStormShell, "Expected ORD-TP-7721 in TrailPeak orders");
    }

    @Test
    void demo1RunsParallelToolsStateDeltaHitlCheckoutAndStructuredComparison() throws Exception {
        app = OpenHuskyShowcaseApp.start(0, true, Duration.ZERO);
        URI base = app.baseUri();

        List<JsonNode> events = new CopyOnWriteArrayList<>();
        CountDownLatch approvalSeen = new CountDownLatch(1);
        StringBuilder approvalId = new StringBuilder();

        Thread sseClient = HuskyExecutors.startThread(() -> {
            try {
                HttpRequest req = HttpRequest.newBuilder(base.resolve("/shop/agui/run"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("""
                                {
                                  "threadId": "shop-test-checkout",
                                  "messages": [{"role": "user", "content": "Add the best value pick to cart & place order"}]
                                }
                                """))
                        .build();
                HttpResponse<InputStream> resp = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
                assertEquals(200, resp.statusCode());
                try (InputStream is = resp.body()) {
                    AgUiSseCodec.readSseStream(is, AbortSignal.none(), node -> {
                        events.add(node);
                        if ("CUSTOM".equals(node.path("type").asText())
                                && "openhusky:approval_requested".equals(node.path("name").asText())) {
                            approvalId.append(node.path("value").path("approvalId").asText());
                            approvalSeen.countDown();
                        }
                    });
                }
            } catch (Exception e) {
                fail(e);
            }
        });

        assertTrue(approvalSeen.await(5, TimeUnit.SECONDS), "Expected HITL approval_requested for place_order");

        HttpResponse<String> approveResp = post(
                base.resolve("/shop/agui/approve"),
                "{\"approvalId\":\"" + approvalId + "\",\"decision\":\"APPROVE_ONCE\"}",
                null
        );
        assertEquals(200, approveResp.statusCode());
        assertTrue(approveResp.body().contains("\"resolved\":true"));

        sseClient.join(5000);
        assertFalse(sseClient.isAlive());

        assertTrue(events.stream().anyMatch(e -> "TOOL_CALL_START".equals(e.path("type").asText())
                && "search_catalog".equals(e.path("toolCallName").asText())));
        assertTrue(events.stream().anyMatch(e -> "TOOL_CALL_START".equals(e.path("type").asText())
                && "get_product_reviews".equals(e.path("toolCallName").asText())));
        assertTrue(events.stream().anyMatch(e -> "TOOL_CALL_START".equals(e.path("type").asText())
                && "check_inventory".equals(e.path("toolCallName").asText())));
        assertTrue(events.stream().anyMatch(e -> "STATE_DELTA".equals(e.path("type").asText())
                && e.path("delta").toString().contains("/storefront/cart")));
        assertTrue(events.stream().anyMatch(e -> "STATE_DELTA".equals(e.path("type").asText())
                && e.path("delta").toString().contains("/storefront/orders")));
        assertEquals("RUN_FINISHED", events.get(events.size() - 1).path("type").asText());

        HttpResponse<String> snapResp = get(base.resolve("/shop/api/state"), null);
        JsonNode snap = HttpJsonSupport.mapper().readTree(snapResp.body());
        assertEquals(1, snap.path("orders").size());
        assertEquals(0, snap.path("cart").path("itemCount").asInt());

        HttpResponse<String> cmpResp = post(
                base.resolve("/shop/api/compare"),
                "{\"skus\":[\"HG-AUD-PULSE\",\"HG-AUD-STUDIO\"]}",
                null
        );
        assertEquals(200, cmpResp.statusCode());
        JsonNode cmp = HttpJsonSupport.mapper().readTree(cmpResp.body()).path("comparison");
        assertEquals(2, cmp.path("rows").size());
        assertEquals("HG-AUD-PULSE", cmp.path("winnerSku").asText());
    }

    @Test
    void demo1MidRunSteerPivotsRecommendationUnder200() throws Exception {
        app = OpenHuskyShowcaseApp.start(0, true, Duration.ofMillis(250));
        URI base = app.baseUri();

        List<JsonNode> events = new CopyOnWriteArrayList<>();
        CountDownLatch parallelToolsStarted = new CountDownLatch(1);

        Thread sseClient = HuskyExecutors.startThread(() -> {
            try {
                HttpRequest req = HttpRequest.newBuilder(base.resolve("/shop/agui/run"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("""
                                {
                                  "threadId": "shop-test-steer",
                                  "messages": [{"role": "user", "content": "Best running shoes under $250"}]
                                }
                                """))
                        .build();
                HttpResponse<InputStream> resp = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
                assertEquals(200, resp.statusCode());
                try (InputStream is = resp.body()) {
                    AgUiSseCodec.readSseStream(is, AbortSignal.none(), node -> {
                        events.add(node);
                        if ("TOOL_CALL_START".equals(node.path("type").asText())
                                && "search_catalog".equals(node.path("toolCallName").asText())) {
                            parallelToolsStarted.countDown();
                        }
                    });
                }
            } catch (Exception e) {
                fail(e);
            }
        });

        assertTrue(parallelToolsStarted.await(5, TimeUnit.SECONDS));
        HttpResponse<String> steerResp = post(
                base.resolve("/shop/agui/steer"),
                "{\"threadId\":\"shop-test-steer\",\"instruction\":\"Actually under $200\"}",
                null
        );
        assertEquals(200, steerResp.statusCode());
        assertTrue(steerResp.body().contains("\"accepted\":true"));

        sseClient.join(5000);
        assertFalse(sseClient.isAlive());

        assertTrue(events.stream().anyMatch(e -> "CUSTOM".equals(e.path("type").asText())
                && "openhusky:steering_applied".equals(e.path("name").asText())
                && e.path("value").path("steeringText").asText().contains("under $200")));
        String combinedText = events.stream()
                .filter(e -> "TEXT_MESSAGE_CONTENT".equals(e.path("type").asText()))
                .map(e -> e.path("delta").asText())
                .reduce("", String::concat);
        assertTrue(combinedText.contains("Strider Pace Pro"));
        assertTrue(combinedText.contains("$189.00"));
    }

    @Test
    void demo2EnforcesAuth401And403RunsSkillsHitlTriageCrossSessionMemoryAndSingleChatSpanOtel() throws Exception {
        app = OpenHuskyShowcaseApp.start(0, true, Duration.ZERO);
        URI base = app.baseUri();

        String trailPeakAuth = "Bearer trail-peak:cust-alex-mercer";
        String nimbusAuth = "Bearer nimbus-cloud:cust-acme-ops";

        // 1. Missing auth -> HTTP 401; unknown tenant -> HTTP 403
        HttpResponse<String> noAuthRun = post(
                base.resolve("/support/agui/run"),
                "{\"threadId\":\"sup-tp-1\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                null
        );
        assertEquals(401, noAuthRun.statusCode());

        HttpResponse<String> noAuthTraces = get(base.resolve("/support/api/traces"), null);
        assertEquals(401, noAuthTraces.statusCode());

        HttpResponse<String> unknownTenant = get(base.resolve("/support/api/approvals"), "Bearer evil-corp:hacker");
        assertEquals(403, unknownTenant.statusCode());

        // 2. TrailPeak refund flow: load_skill + lookup_order + remember_customer_fact + HITL issue_refund
        List<JsonNode> tpEvents = new CopyOnWriteArrayList<>();
        CountDownLatch tpApprovalSeen = new CountDownLatch(1);
        StringBuilder tpApprovalId = new StringBuilder();

        Thread tpClient = HuskyExecutors.startThread(() -> {
            try {
                HttpRequest req = HttpRequest.newBuilder(base.resolve("/support/agui/run"))
                        .header("Content-Type", "application/json")
                        .header("Authorization", trailPeakAuth)
                        .POST(HttpRequest.BodyPublishers.ofString("""
                                {
                                  "threadId": "sup-tp-1",
                                  "messages": [{"role": "user", "content": "My $185 Alpine Jacket zipper broke — I want a refund and prefer email updates"}]
                                }
                                """))
                        .build();
                HttpResponse<InputStream> resp = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
                assertEquals(200, resp.statusCode());
                try (InputStream is = resp.body()) {
                    AgUiSseCodec.readSseStream(is, AbortSignal.none(), node -> {
                        tpEvents.add(node);
                        if ("CUSTOM".equals(node.path("type").asText())
                                && "openhusky:approval_requested".equals(node.path("name").asText())) {
                            tpApprovalId.append(node.path("value").path("approvalId").asText());
                            tpApprovalSeen.countDown();
                        }
                    });
                }
            } catch (Exception e) {
                fail(e);
            }
        });

        assertTrue(tpApprovalSeen.await(5, TimeUnit.SECONDS), "Expected HITL approval for issue_refund");

        // 3. Cross-tenant /run and /approve on TrailPeak's threadId MUST return HTTP 403!
        HttpResponse<String> crossRun = post(
                base.resolve("/support/agui/run"),
                "{\"threadId\":\"sup-tp-1\",\"messages\":[{\"role\":\"user\",\"content\":\"hijack\"}]}",
                nimbusAuth
        );
        assertEquals(403, crossRun.statusCode());

        HttpResponse<String> crossApprove = post(
                base.resolve("/support/agui/approve"),
                "{\"approvalId\":\"" + tpApprovalId + "\",\"decision\":\"APPROVE_ONCE\"}",
                nimbusAuth
        );
        assertEquals(403, crossApprove.statusCode());

        // NimbusCloud approvals queue must NOT expose TrailPeak's pending approval
        HttpResponse<String> nimbusApprovals = get(base.resolve("/support/api/approvals"), nimbusAuth);
        assertEquals(200, nimbusApprovals.statusCode());
        assertEquals(0, HttpJsonSupport.mapper().readTree(nimbusApprovals.body()).path("approvals").size());

        // Same-tenant supervisor approves refund
        HttpResponse<String> tpApprove = post(
                base.resolve("/support/agui/approve"),
                "{\"approvalId\":\"" + tpApprovalId + "\",\"decision\":\"APPROVE_ONCE\"}",
                trailPeakAuth
        );
        assertEquals(200, tpApprove.statusCode());
        assertTrue(tpApprove.body().contains("\"resolved\":true"));

        tpClient.join(5000);
        assertFalse(tpClient.isAlive());

        assertTrue(tpEvents.stream().anyMatch(e -> "TOOL_CALL_START".equals(e.path("type").asText())
                && "load_skill".equals(e.path("toolCallName").asText())));
        assertTrue(tpEvents.stream().anyMatch(e -> "TOOL_CALL_START".equals(e.path("type").asText())
                && "read_skill_resource".equals(e.path("toolCallName").asText())));
        assertTrue(tpEvents.stream().anyMatch(e -> "TOOL_CALL_START".equals(e.path("type").asText())
                && "remember_customer_fact".equals(e.path("toolCallName").asText())));
        assertEquals("RUN_FINISHED", tpEvents.get(tpEvents.size() - 1).path("type").asText());

        // 4. Structured TicketTriage via /support/api/triage
        HttpResponse<String> triageResp = post(
                base.resolve("/support/api/triage"),
                "{\"threadId\":\"sup-tp-1\"}",
                trailPeakAuth
        );
        assertEquals(200, triageResp.statusCode());
        JsonNode triage = HttpJsonSupport.mapper().readTree(triageResp.body()).path("triage");
        assertEquals("DEFECTIVE_RETURN", triage.path("category").asText());
        assertEquals("P2", triage.path("severity").asText());
        assertTrue(triage.path("requiresSupervisor").asBoolean());

        // Cross-tenant triage on TrailPeak's threadId also returns 403
        HttpResponse<String> crossTriage = post(
                base.resolve("/support/api/triage"),
                "{\"threadId\":\"sup-tp-1\"}",
                nimbusAuth
        );
        assertEquals(403, crossTriage.statusCode());

        // 5. Second brand-new session recalls saved customer memory!
        List<JsonNode> session2Events = postSse(
                base.resolve("/support/agui/run"),
                "{\"threadId\":\"sup-tp-session-2\",\"messages\":[{\"role\":\"user\",\"content\":\"How should you send updates for my order?\"}]}",
                trailPeakAuth
        );
        String session2Text = session2Events.stream()
                .filter(e -> "TEXT_MESSAGE_CONTENT".equals(e.path("type").asText()))
                .map(e -> e.path("delta").asText())
                .reduce("", String::concat);
        assertTrue(session2Text.toLowerCase().contains("email"), "Expected new session to recall email preference, got: " + session2Text);

        // 6. OTel traces filtered by openhusky.tenant.id == trail-peak, with ZERO duplicate chat spans
        HttpResponse<String> tracesResp = get(base.resolve("/support/api/traces"), trailPeakAuth);
        assertEquals(200, tracesResp.statusCode());
        JsonNode spansNode = HttpJsonSupport.mapper().readTree(tracesResp.body()).path("spans");
        assertTrue(spansNode.size() >= 6);

        List<JsonNode> spans = new java.util.ArrayList<>();
        spansNode.forEach(spans::add);

        assertTrue(spans.stream().anyMatch(s -> "invoke_agent".equals(s.path("operation").asText())
                && "trail-peak".equals(s.path("tenantId").asText())));
        assertTrue(spans.stream().anyMatch(s -> "execute_tool".equals(s.path("operation").asText())
                && "execute_tool load_skill".equals(s.path("name").asText())));
        assertTrue(spans.stream().noneMatch(s -> "nimbus-cloud".equals(s.path("tenantId").asText())));

        // Verify NO duplicate chat spans: every chat span has a valid parentSpanId pointing to invoke_agent
        // (OtelLlmInterceptor attached separately would emit orphan root chat spans with null parentSpanId)
        List<JsonNode> chatSpans = spans.stream()
                .filter(s -> "chat".equals(s.path("operation").asText()))
                .toList();
        assertFalse(chatSpans.isEmpty());
        for (JsonNode chat : chatSpans) {
            String parentId = chat.path("parentSpanId").asText("");
            assertFalse(parentId.isBlank(), "Orphan duplicate chat span detected: " + chat);
            assertTrue(spans.stream().anyMatch(p -> parentId.equals(p.path("spanId").asText())
                    && "invoke_agent".equals(p.path("operation").asText())));
        }
    }

    @Test
    void byokRoutesPerRequestWithoutLeakingKeysAndFallsBackCleanlyToOfflineDemo() throws Exception {
        AtomicInteger mockCalls = new AtomicInteger();
        AtomicReference<String> lastAuthHeader = new AtomicReference<>();
        AtomicReference<String> lastModel = new AtomicReference<>();
        AtomicReference<String> lastSystemPrompt = new AtomicReference<>();
        AtomicReference<Boolean> force401EchoSecret = new AtomicReference<>(false);

        HttpServer mockLlm = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockLlm.createContext("/v1/chat/completions", exchange -> {
            mockCalls.incrementAndGet();
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            lastAuthHeader.set(auth);
            String reqText = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JsonNode reqJson = HttpJsonSupport.mapper().readTree(reqText);
            lastModel.set(reqJson.path("model").asText());
            if (reqJson.has("messages") && reqJson.get("messages").isArray() && !reqJson.get("messages").isEmpty()) {
                JsonNode first = reqJson.get("messages").get(0);
                String role = first.path("role").asText();
                if ("system".equals(role) || "developer".equals(role)) {
                    lastSystemPrompt.set(first.path("content").asText());
                }
            }

            if (Boolean.TRUE.equals(force401EchoSecret.get())) {
                byte[] errBytes = ("{\"error\":{\"message\":\"Invalid key " + auth + "\"}}").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(401, errBytes.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(errBytes);
                }
                return;
            }

            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                String sse = ""
                        + "data: {\"id\":\"mock-1\",\"model\":\"visitor-custom-model\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"BYOK_LIVE_OK\"}}]}\n\n"
                        + "data: {\"id\":\"mock-1\",\"choices\":[{\"index\":0,\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":12,\"completion_tokens\":4}}\n\n"
                        + "data: [DONE]\n\n";
                out.write(sse.getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        });
        mockLlm.start();

        try {
            String mockBaseUrl = "http://127.0.0.1:" + mockLlm.getAddress().getPort() + "/v1";
            String visitorKey = "sk-visitor-secret-999";

            app = OpenHuskyShowcaseApp.start(0, true, Duration.ZERO);
            URI base = app.baseUri();

            // 1. CORS preflight allows BYOK & language headers
            HttpRequest preflight = HttpRequest.newBuilder(base.resolve("/shop/agui/run"))
                    .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                    .build();
            HttpResponse<String> preflightResp = http.send(preflight, HttpResponse.BodyHandlers.ofString());
            assertEquals(204, preflightResp.statusCode());
            String allowHeaders = preflightResp.headers().firstValue("Access-Control-Allow-Headers").orElse("");
            assertTrue(allowHeaders.contains("X-OpenHusky-Api-Key"));
            assertTrue(allowHeaders.contains("X-OpenHusky-Lang"));

            // 2. POST /api/llm/test succeeds against visitor's custom base URL + model
            HttpResponse<String> testOk = post(
                    base.resolve("/api/llm/test"),
                    """
                    {"provider":"openai-compat","baseUrl":"%s","model":"visitor-custom-model","apiKey":"%s"}
                    """.formatted(mockBaseUrl, visitorKey),
                    null
            );
            assertEquals(200, testOk.statusCode());
            JsonNode okJson = HttpJsonSupport.mapper().readTree(testOk.body());
            assertTrue(okJson.path("ok").asBoolean());
            assertEquals("openai-compat", okJson.path("provider").asText());
            assertEquals("visitor-custom-model", okJson.path("model").asText());
            assertEquals("Bearer " + visitorKey, lastAuthHeader.get());
            assertEquals("visitor-custom-model", lastModel.get());

            // 3. Reject non-http(s) baseUrl scheme cleanly with 400
            HttpResponse<String> badScheme = post(
                    base.resolve("/api/llm/test"),
                    """
                    {"provider":"openai-compat","baseUrl":"file:///etc/passwd","model":"m","apiKey":"%s"}
                    """.formatted(visitorKey),
                    null
            );
            assertEquals(400, badScheme.statusCode());
            assertFalse(badScheme.body().contains(visitorKey));

            // 4. Upstream error redacts visitor API key
            force401EchoSecret.set(true);
            HttpResponse<String> testErr = post(
                    base.resolve("/api/llm/test"),
                    """
                    {"provider":"openai-compat","baseUrl":"%s","model":"visitor-custom-model","apiKey":"%s"}
                    """.formatted(mockBaseUrl, visitorKey),
                    null
            );
            assertEquals(502, testErr.statusCode());
            assertFalse(testErr.body().contains(visitorKey), "Visitor API key must be redacted from error response");
            force401EchoSecret.set(false);

            // 5. /shop/agui/run with BYOK headers calls visitor's mock LLM & propagates zh hint
            int callsBeforeShopRun = mockCalls.get();
            List<JsonNode> byokEvents = postSseWithHeaders(
                    base.resolve("/shop/agui/run"),
                    """
                    {"threadId":"shop-byok-thread","messages":[{"role":"user","content":"Recommend shoes"}]}
                    """,
                    Map.of(
                            "X-OpenHusky-Provider", "openai-compat",
                            "X-OpenHusky-Base-Url", mockBaseUrl,
                            "X-OpenHusky-Model", "visitor-custom-model",
                            "X-OpenHusky-Api-Key", visitorKey,
                            "X-OpenHusky-Lang", "zh"
                    )
            );
            assertEquals(callsBeforeShopRun + 1, mockCalls.get());
            assertEquals("Bearer " + visitorKey, lastAuthHeader.get());
            assertTrue(lastSystemPrompt.get() != null && lastSystemPrompt.get().contains("Simplified Chinese"));
            String byokText = byokEvents.stream()
                    .filter(e -> "TEXT_MESSAGE_CONTENT".equals(e.path("type").asText()))
                    .map(e -> e.path("delta").asText())
                    .reduce("", String::concat);
            assertEquals("BYOK_LIVE_OK", byokText);

            // 6. Subsequent request on SAME threadId WITHOUT BYOK headers does NOT touch mock LLM & falls back to Offline Demo
            int callsAfterByok = mockCalls.get();
            List<JsonNode> fallbackEvents = postSse(
                    base.resolve("/shop/agui/run"),
                    """
                    {"threadId":"shop-byok-thread","messages":[{"role":"user","content":"Best running shoes under $250"}]}
                    """,
                    null
            );
            assertEquals(callsAfterByok, mockCalls.get(), "Must NOT reuse previous visitor's BYOK client");
            String fallbackText = fallbackEvents.stream()
                    .filter(e -> "TEXT_MESSAGE_CONTENT".equals(e.path("type").asText()))
                    .map(e -> e.path("delta").asText())
                    .reduce("", String::concat);
            assertTrue(fallbackText.contains("CloudStride") || fallbackText.contains("Strider Pace Pro"));

            // 7. /support/agui/run with BYOK headers calls visitor's mock LLM, then falls back cleanly
            List<JsonNode> supByokEvents = postSseWithHeaders(
                    base.resolve("/support/agui/run"),
                    """
                    {"threadId":"sup-byok-thread","messages":[{"role":"user","content":"Check my invoice"}]}
                    """,
                    Map.of(
                            "Authorization", "Bearer nimbus-cloud:cust-acme-ops",
                            "X-OpenHusky-Provider", "openai-compat",
                            "X-OpenHusky-Base-Url", mockBaseUrl,
                            "X-OpenHusky-Model", "visitor-custom-model",
                            "X-OpenHusky-Api-Key", visitorKey
                    )
            );
            assertEquals(callsAfterByok + 1, mockCalls.get());
            String supByokText = supByokEvents.stream()
                    .filter(e -> "TEXT_MESSAGE_CONTENT".equals(e.path("type").asText()))
                    .map(e -> e.path("delta").asText())
                    .reduce("", String::concat);
            assertEquals("BYOK_LIVE_OK", supByokText);

            List<JsonNode> supFallbackEvents = postSse(
                    base.resolve("/support/agui/run"),
                    """
                    {"threadId":"sup-byok-thread","messages":[{"role":"user","content":"Check INV-9042"}]}
                    """,
                    "Bearer nimbus-cloud:cust-acme-ops"
            );
            assertEquals(callsAfterByok + 1, mockCalls.get());
            String supFallbackText = supFallbackEvents.stream()
                    .filter(e -> "TEXT_MESSAGE_CONTENT".equals(e.path("type").asText()))
                    .map(e -> e.path("delta").asText())
                    .reduce("", String::concat);
            assertTrue(supFallbackText.contains("INV-9042"));
        } finally {
            mockLlm.stop(0);
        }
    }

    @Test
    void bilingualChineseOfflineFlowsWorkForBothDemos() throws Exception {
        app = OpenHuskyShowcaseApp.start(0, true, Duration.ZERO);
        URI base = app.baseUri();

        // 1. Demo 1 Chinese discovery & structured comparison
        List<JsonNode> shopZhEvents = postSseWithHeaders(
                base.resolve("/shop/agui/run"),
                """
                {"threadId":"shop-zh-1","messages":[{"role":"user","content":"推荐 $250 以内最好的跑鞋"}]}
                """,
                Map.of("X-OpenHusky-Lang", "zh")
        );
        String shopZhText = shopZhEvents.stream()
                .filter(e -> "TEXT_MESSAGE_CONTENT".equals(e.path("type").asText()))
                .map(e -> e.path("delta").asText())
                .reduce("", String::concat);
        assertTrue(shopZhText.contains("精选") || shopZhText.contains("库存"), "Expected Chinese response, got: " + shopZhText);

        HttpResponse<String> cmpZhResp = postWithHeaders(
                base.resolve("/shop/api/compare"),
                "{\"skus\":[\"HG-AUD-PULSE\",\"HG-AUD-STUDIO\"]}",
                Map.of("X-OpenHusky-Lang", "zh")
        );
        assertEquals(200, cmpZhResp.statusCode());
        JsonNode cmpZh = HttpJsonSupport.mapper().readTree(cmpZhResp.body()).path("comparison");
        assertTrue(cmpZh.path("summary").asText().contains("对比"));
        assertTrue(cmpZh.path("winnerReason").asText().contains("领先"));

        // 2. Demo 2 Chinese TrailPeak refund + memory flow
        List<JsonNode> supZhEvents = postSseWithHeaders(
                base.resolve("/support/agui/run"),
                """
                {"threadId":"sup-zh-tp-1","messages":[{"role":"user","content":"帮我查一下订单 ORD-TP-7721 的状态"}]}
                """,
                Map.of(
                        "Authorization", "Bearer trail-peak:cust-alex-mercer",
                        "X-OpenHusky-Lang", "zh"
                )
        );
        String supZhText = supZhEvents.stream()
                .filter(e -> "TEXT_MESSAGE_CONTENT".equals(e.path("type").asText()))
                .map(e -> e.path("delta").asText())
                .reduce("", String::concat);
        assertTrue(supZhText.contains("质保期"), "Expected Chinese response, got: " + supZhText);
    }

    private HttpResponse<String> get(URI uri, String auth) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri).GET();
        if (auth != null) {
            b.header("Authorization", auth);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(URI uri, String body, String auth) throws Exception {
        return postWithHeaders(uri, body, auth != null ? Map.of("Authorization", auth) : Map.of());
    }

    private HttpResponse<String> postWithHeaders(URI uri, String body, Map<String, String> headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (headers != null) {
            headers.forEach(b::header);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private List<JsonNode> postSse(URI uri, String body, String auth) throws Exception {
        return postSseWithHeaders(uri, body, auth != null ? Map.of("Authorization", auth) : Map.of());
    }

    private List<JsonNode> postSseWithHeaders(URI uri, String body, Map<String, String> headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (headers != null) {
            headers.forEach(b::header);
        }
        HttpResponse<InputStream> resp = http.send(b.build(), HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, resp.statusCode());
        List<JsonNode> events = new java.util.ArrayList<>();
        try (InputStream is = resp.body()) {
            AgUiSseCodec.readSseStream(is, AbortSignal.none(), events::add);
        }
        return events;
    }
}
