package dev.openhusky.core.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.tool.Bm25ToolSearchStrategy;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolDiscoveryConfig;
import dev.openhusky.core.tool.ToolSearchRequest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static dev.openhusky.core.runtime.ToolDiscoveryBenchmarkTest.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

@Tag("live")
class ToolDiscoveryEmbeddingLiveTest {
    private static final String TARGET = "locate_missing_baggage";
    private static final String QUERY = "My suitcase did not arrive at the airport";

    @Test
    void zeroLexicalHitsStillExecuteTheRightToolOnce() {
        String endpoint = System.getenv("LITELLM_BASE_URL");
        String key = System.getenv("LITELLM_API_KEY");
        String model = System.getenv("LITELLM_EMBEDDING_MODEL");
        assumeTrue(endpoint != null && !endpoint.isBlank() && key != null && !key.isBlank()
                && model != null && !model.isBlank());

        var executions = new AtomicInteger();
        var tools = wrapCounter(List.of(
                richTool(TARGET, "Find lost luggage by flight identifier and bag tag"),
                richTool("refund_payment", "Reverse an invoice charge"),
                richTool("read_calendar", "List scheduled meetings"),
                richTool("export_audit_log", "Download employee access events"),
                richTool("forbidden", QUERY)), TARGET, executions);

        var searches = new AtomicInteger();
        var discovery = ToolDiscoveryConfig.builder()
                .classifier(tool -> ToolDiscoveryConfig.Exposure.deferred("svc"))
                .searchStrategy(request -> {
                    searches.incrementAndGet();
                    assertEquals(QUERY, request.query());
                    assertEquals(1, request.limit());
                    assertEquals(4, request.candidates().size());
                    assertTrue(request.candidates().stream().noneMatch(c -> c.name().equals("forbidden")));
                    assertTrue(new Bm25ToolSearchStrategy().search(request).isEmpty());
                    return rank(request, endpoint, key, model);
                }).build();

        var steps = new AtomicInteger();
        try (var runtime = AgentRuntime.builder()
                .model(ModelSpec.custom("gpt-4o-mini", 128_000, 4_096))
                .tools(tools).toolDiscovery(discovery)
                .permissionPolicy(PermissionPolicy.failClosed()
                        .allow(TARGET, "refund_payment", "read_calendar", "export_audit_log")
                        .deny("forbidden").build())
                .provider((request, signal, sink) -> {
                    int step = steps.incrementAndGet();
                    var expected = step == 2 || step == 3 ? List.of("search_tools", TARGET) : List.of("search_tools");
                    assertEquals(expected, request.tools().stream().map(ToolSpec::name).toList());
                    return switch (step) {
                        case 1 -> toolCall("find", "search_tools", "{\"query\":\"" + QUERY + "\",\"limit\":1}");
                        case 2 -> toolCall("run", TARGET, "{\"targetId\":\"test-bag\"}");
                        case 3 -> toolCall("clear", "search_tools", "{\"reset\":true}");
                        default -> text("done");
                    };
                }).build()) {
            runtime.openSession("embedding", Principal.of("tester")).prompt(QUERY);
            assertEquals(4, steps.get());
            assertEquals(1, searches.get());
            assertEquals(1, executions.get());
        }
    }

    private static List<String> rank(ToolSearchRequest request, String endpoint, String key, String model) {
        var json = ProviderConfig.sharedObjectMapper();
        var inputs = new ArrayList<String>();
        inputs.add(request.query());
        request.candidates().forEach(c -> inputs.add(c.name() + " " + c.description()));
        request.signal().throwIfAborted();
        try {
            var post = HttpRequest.newBuilder(URI.create(endpoint.replaceFirst("/+$", "") + "/embeddings"))
                    .header("Authorization", "Bearer " + key).header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(20))
                    .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(
                            Map.of("model", model, "input", inputs)))).build();
            var response = ProviderConfig.sharedHttpClient().send(post, HttpResponse.BodyHandlers.ofByteArray());
            request.signal().throwIfAborted();
            assertEquals(200, response.statusCode());
            var vectors = new JsonNode[inputs.size()];
            for (var row : json.readTree(response.body()).required("data")) {
                vectors[row.required("index").intValue()] = row.required("embedding");
            }
            var scores = new HashMap<String, Double>();
            for (int i = 1; i < vectors.length; i++) {
                scores.put(request.candidates().get(i - 1).name(), cosine(vectors[0], vectors[i]));
            }
            return scores.keySet().stream().sorted(Comparator.comparingDouble(scores::get).reversed()).toList();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private static double cosine(JsonNode a, JsonNode b) {
        assertEquals(a.size(), b.size());
        double dot = 0, normA = 0, normB = 0;
        for (int i = 0; i < a.size(); i++) {
            double x = a.get(i).doubleValue(), y = b.get(i).doubleValue();
            dot += x * y;
            normA += x * x;
            normB += y * y;
        }
        assertTrue(normA > 0 && normB > 0);
        return dot / Math.sqrt(normA * normB);
    }
}
