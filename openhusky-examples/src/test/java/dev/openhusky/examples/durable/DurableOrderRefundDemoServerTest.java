package dev.openhusky.examples.durable;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.openhusky.ai.transport.ProviderConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.junit.jupiter.api.Assertions.*;

class DurableOrderRefundDemoServerTest {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();

    @Test
    @Timeout(20)
    void demoServerSupportsAgUiSseHitlApprovalAndUnknownEffectReconciliation() throws Exception {
        try (DurableOrderRefundDemoServer demo = DurableOrderRefundDemoServer.startOffline(0)) {
            HttpClient http = HttpClient.newHttpClient();
            String base = demo.baseUrl();

            // 1. Live SSE lookup + cross-tenant 403
            HttpResponse<String> sse = http.send(HttpRequest.newBuilder(URI.create(base + "/agui/turns"))
                    .header("Content-Type", "application/json")
                    .header("Accept", "text/event-stream")
                    .header("X-User", "alice")
                    .header("X-Tenant", "acme")
                    .POST(HttpRequest.BodyPublishers.ofString(
                            "{\"sessionId\":\"demo-s1\",\"prompt\":\"Lookup ORD-555\",\"idempotencyKey\":\"demo-k1\"}"))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, sse.statusCode(), sse.body());
            assertTrue(sse.body().contains("RUN_STARTED"));
            assertTrue(sse.body().contains("RUN_FINISHED"));
            assertTrue(sse.body().contains("180"));
            assertEquals(1, demo.lookupCalls());

            HttpResponse<String> dedup = http.send(HttpRequest.newBuilder(URI.create(base + "/agui/turns"))
                    .header("Content-Type", "application/json")
                    .header("X-User", "alice")
                    .header("X-Tenant", "acme")
                    .POST(HttpRequest.BodyPublishers.ofString(
                            "{\"sessionId\":\"demo-s1\",\"prompt\":\"Lookup ORD-555\",\"idempotencyKey\":\"demo-k1\"}"))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(202, dedup.statusCode());
            String lookupTurnId = MAPPER.readTree(dedup.body()).get("turnId").asText();

            HttpResponse<String> denied = http.send(HttpRequest.newBuilder(URI.create(base + "/agui/turns/" + lookupTurnId))
                    .header("X-User", "mallory")
                    .header("X-Tenant", "other-tenant")
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(403, denied.statusCode());

            // 2. HITL Approval suspend -> approve via /demo/approvals -> single refund execution
            HttpResponse<String> refundSub = http.send(HttpRequest.newBuilder(URI.create(base + "/agui/turns"))
                    .header("Content-Type", "application/json")
                    .header("X-User", "alice")
                    .header("X-Tenant", "acme")
                    .POST(HttpRequest.BodyPublishers.ofString(
                            "{\"sessionId\":\"demo-s2\",\"prompt\":\"Please refund ORD-555\"}"))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(202, refundSub.statusCode());
            String refundTurnId = MAPPER.readTree(refundSub.body()).get("turnId").asText();

            JsonNode waiting = waitForStatus(http, base, refundTurnId, "SUSPENDED_WAITING_APPROVAL");
            String approvalId = waiting.get("activeApprovalId").asText();
            assertEquals(0, demo.refundCalls());

            // Invalid approval payloads (missing or non-boolean 'approved') must return 400 and never execute refund
            HttpResponse<String> missingApproved = http.send(HttpRequest.newBuilder(URI.create(base + "/demo/approvals"))
                    .header("Content-Type", "application/json")
                    .header("X-User", "alice")
                    .header("X-Tenant", "acme")
                    .POST(HttpRequest.BodyPublishers.ofString(
                            "{\"turnId\":\"" + refundTurnId + "\",\"approvalId\":\"" + approvalId + "\"}"))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(400, missingApproved.statusCode(), missingApproved.body());
            assertEquals(0, demo.refundCalls());

            HttpResponse<String> invalidApproved = http.send(HttpRequest.newBuilder(URI.create(base + "/demo/approvals"))
                    .header("Content-Type", "application/json")
                    .header("X-User", "alice")
                    .header("X-Tenant", "acme")
                    .POST(HttpRequest.BodyPublishers.ofString(
                            "{\"turnId\":\"" + refundTurnId + "\",\"approvalId\":\"" + approvalId + "\",\"approved\":\"yes\"}"))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(400, invalidApproved.statusCode(), invalidApproved.body());
            assertEquals(0, demo.refundCalls());

            HttpResponse<String> approveResp = http.send(HttpRequest.newBuilder(URI.create(base + "/demo/approvals"))
                    .header("Content-Type", "application/json")
                    .header("X-User", "alice")
                    .header("X-Tenant", "acme")
                    .POST(HttpRequest.BodyPublishers.ofString(
                            "{\"turnId\":\"" + refundTurnId + "\",\"approvalId\":\"" + approvalId + "\",\"approved\":true}"))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, approveResp.statusCode(), approveResp.body());

            JsonNode refundDone = waitForStatus(http, base, refundTurnId, "COMPLETED");
            assertEquals(1, demo.refundCalls());
            assertTrue(refundDone.get("finalOutputText").asText().contains("RF-DEMO-2026"));

            // 3. Fail-closed crash on charge_card -> SUSPENDED_UNKNOWN_EFFECT -> non-ops 403 -> ops reconcile -> zero double-charge
            demo.armNextChargeCrash();
            HttpResponse<String> chargeSub = http.send(HttpRequest.newBuilder(URI.create(base + "/agui/turns"))
                    .header("Content-Type", "application/json")
                    .header("X-User", "alice")
                    .header("X-Tenant", "acme")
                    .POST(HttpRequest.BodyPublishers.ofString(
                            "{\"sessionId\":\"demo-s3\",\"prompt\":\"Charge ORD-777\"}"))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(202, chargeSub.statusCode());
            String chargeTurnId = MAPPER.readTree(chargeSub.body()).get("turnId").asText();

            waitForStatus(http, base, chargeTurnId, "SUSPENDED_UNKNOWN_EFFECT");
            assertEquals(1, demo.chargeCalls());

            HttpResponse<String> nonOpsReconcile = http.send(HttpRequest.newBuilder(URI.create(base + "/demo/reconcile"))
                    .header("Content-Type", "application/json")
                    .header("X-User", "alice")
                    .header("X-Tenant", "acme")
                    .POST(HttpRequest.BodyPublishers.ofString(
                            "{\"turnId\":\"" + chargeTurnId + "\",\"receipt\":\"RCP-VERIFIED\"}"))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(403, nonOpsReconcile.statusCode());

            HttpResponse<String> opsReconcile = http.send(HttpRequest.newBuilder(URI.create(base + "/demo/reconcile"))
                    .header("Content-Type", "application/json")
                    .header("X-User", "ops-admin")
                    .header("X-Tenant", "acme")
                    .POST(HttpRequest.BodyPublishers.ofString(
                            "{\"turnId\":\"" + chargeTurnId + "\",\"receipt\":\"RCP-VERIFIED\"}"))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, opsReconcile.statusCode(), opsReconcile.body());

            JsonNode chargeDone = waitForStatus(http, base, chargeTurnId, "COMPLETED");
            assertEquals(1, demo.chargeCalls(), "Must not double-charge after reconciliation");
            assertTrue(chargeDone.get("finalOutputText").asText().contains("RCP-VERIFIED"));
        }
    }

    private static JsonNode waitForStatus(HttpClient http, String base, String turnId, String target) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000L;
        JsonNode last = null;
        while (System.currentTimeMillis() < deadline) {
            HttpResponse<String> resp = http.send(HttpRequest.newBuilder(URI.create(base + "/agui/turns/" + turnId))
                    .header("X-User", "alice")
                    .header("X-Tenant", "acme")
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 200) {
                last = MAPPER.readTree(resp.body());
                if (target.equals(last.path("status").asText())) {
                    return last;
                }
            }
            Thread.sleep(40L);
        }
        fail("Timed out waiting for turn " + turnId + " -> " + target + "; last=" + last);
        return last;
    }
}
