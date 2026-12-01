package dev.openhusky.examples.showcase;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.examples.common.DemoProviderFactory;
import dev.openhusky.examples.common.DemoProviderFactory.ProviderSelection;
import dev.openhusky.examples.common.HttpJsonSupport;
import dev.openhusky.examples.common.StaticResourceHandler;
import dev.openhusky.examples.shop.ShopBackend;
import dev.openhusky.examples.support.SupportBackend;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Unified Interactive Showcase Web App hosting both:
 * <ol>
 *   <li><b>HuskyGear Shop Copilot</b> ({@code /shop/api/*}, {@code /shop/agui/*})</li>
 *   <li><b>Enterprise Support Desk</b> ({@code /support/api/*}, {@code /support/agui/*})</li>
 * </ol>
 * on a single pure JDK 21 virtual-thread {@link HttpServer} with zero external frameworks.
 */
public final class OpenHuskyShowcaseApp implements AutoCloseable {

    private final HttpServer server;
    private final ExecutorService executor;
    private final ShopBackend shopBackend;
    private final SupportBackend supportBackend;
    private final Duration simulatedToolDelay;

    private OpenHuskyShowcaseApp(
            HttpServer server,
            ExecutorService executor,
            ShopBackend shopBackend,
            SupportBackend supportBackend,
            Duration simulatedToolDelay
    ) {
        this.server = server;
        this.executor = executor;
        this.shopBackend = shopBackend;
        this.supportBackend = supportBackend;
        this.simulatedToolDelay = simulatedToolDelay;
    }

    public static void main(String[] args) throws Exception {
        int port = 8080;
        boolean forceMock = false;
        long delayMs = 550L;

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if ("--mock".equals(arg)) {
                forceMock = true;
            } else if (arg.startsWith("--port=")) {
                port = Integer.parseInt(arg.substring("--port=".length()));
            } else if ("--port".equals(arg) && i + 1 < args.length) {
                port = Integer.parseInt(args[++i]);
            } else if (arg.startsWith("--delay-ms=")) {
                delayMs = Long.parseLong(arg.substring("--delay-ms=".length()));
            } else if ("--delay-ms".equals(arg) && i + 1 < args.length) {
                delayMs = Long.parseLong(args[++i]);
            }
        }

        OpenHuskyShowcaseApp app = start(port, forceMock, Duration.ofMillis(delayMs));
        Runtime.getRuntime().addShutdownHook(new Thread(app::close, "openhusky-showcase-shutdown"));

        ProviderSelection status = app.shopBackend.providerSelection();
        System.out.println("============================================================");
        System.out.println("  OpenHusky Unified Interactive Showcase");
        System.out.println("  URL  : http://localhost:" + app.port());
        System.out.println("  Mode : " + status.displayLabel() + " (toolDelay=" + delayMs + "ms)");
        System.out.println("  Demos: HuskyGear Shop Copilot  |  Enterprise Support Desk");
        System.out.println("============================================================");

        Thread.currentThread().join();
    }

    public static OpenHuskyShowcaseApp start(int port, boolean forceMock, Duration simulatedToolDelay) throws IOException {
        Duration effectiveDelay = simulatedToolDelay == null ? Duration.ZERO : simulatedToolDelay;
        ShopBackend shopBackend = new ShopBackend(forceMock, effectiveDelay);
        SupportBackend supportBackend = new SupportBackend(forceMock);

        ExecutorService executor = HuskyExecutors.newVirtualOrCachedExecutor();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.setExecutor(executor);

        server.createContext("/", new StaticResourceHandler("web/showcase"));
        server.createContext("/api/status", exchange -> handleStatus(exchange, shopBackend, supportBackend, effectiveDelay));
        server.createContext("/api/llm/test", exchange -> handleLlmTest(exchange, executor));
        server.createContext("/shop/agui", shopBackend.aguiHandler());
        server.createContext("/shop/api", shopBackend.apiHandler());
        server.createContext("/support/agui", supportBackend.aguiHandler());
        server.createContext("/support/api", supportBackend.apiHandler());

        server.start();
        return new OpenHuskyShowcaseApp(server, executor, shopBackend, supportBackend, effectiveDelay);
    }

    private static void handleStatus(
            HttpExchange exchange,
            ShopBackend shopBackend,
            SupportBackend supportBackend,
            Duration simulatedToolDelay
    ) throws IOException {
        if (HttpJsonSupport.handlePreflight(exchange)) {
            return;
        }
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            HttpJsonSupport.sendError(exchange, 405, "Method Not Allowed");
            return;
        }
        ProviderSelection shopSel = shopBackend.providerSelection();
        ProviderSelection supportSel = supportBackend.providerSelection();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("mode", shopSel.mode());
        payload.put("live", shopSel.live());
        payload.put("provider", shopSel.providerId());
        payload.put("model", shopSel.modelId());
        payload.put("label", shopSel.displayLabel());
        payload.put("supportLabel", supportSel.displayLabel());
        payload.put("simulatedToolDelayMs", simulatedToolDelay.toMillis());
        payload.put("demos", List.of("shop", "support"));
        HttpJsonSupport.sendJson(exchange, 200, payload);
    }

    private static void handleLlmTest(HttpExchange exchange, ExecutorService executor) throws IOException {
        if (HttpJsonSupport.handlePreflight(exchange)) {
            return;
        }
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            HttpJsonSupport.sendError(exchange, 405, "Method Not Allowed");
            return;
        }

        String headerKey = exchange.getRequestHeaders().getFirst(DemoProviderFactory.HEADER_API_KEY);
        String rawApiKey = headerKey;
        final ProviderSelection selection;
        try {
            JsonNode body = HttpJsonSupport.readJsonObject(exchange);
            String bodyKey = text(body, "apiKey");
            if (rawApiKey == null || rawApiKey.isBlank()) {
                rawApiKey = bodyKey;
            }
            Optional<ProviderSelection> resolved = (headerKey != null && !headerKey.isBlank())
                    ? DemoProviderFactory.fromHttpHeaders(exchange.getRequestHeaders())
                    : DemoProviderFactory.fromValues(
                            text(body, "provider"),
                            text(body, "baseUrl"),
                            text(body, "model"),
                            bodyKey);
            if (resolved.isEmpty()) {
                HttpJsonSupport.sendJson(exchange, 400, Map.of(
                        "ok", false,
                        "error", "API key is required"
                ));
                return;
            }
            selection = resolved.get();
        } catch (IllegalArgumentException ex) {
            HttpJsonSupport.sendJson(exchange, 400, Map.of(
                    "ok", false,
                    "error", safeError(ex.getMessage(), rawApiKey, "Invalid LLM configuration")
            ));
            return;
        } catch (Exception ex) {
            HttpJsonSupport.sendJson(exchange, 400, Map.of(
                    "ok", false,
                    "error", safeError(ex.getMessage(), rawApiKey, "Invalid request body")
            ));
            return;
        }

        long startedNanos = System.nanoTime();
        LlmClient client = LlmClient.of(selection.provider());
        ChatRequest pingRequest = ChatRequest.builder(selection.model())
                .messages(List.of(Message.UserMessage.of("Reply with OK")))
                .maxOutputTokens(16)
                .build();

        try (AbortSignal.Controller controller = AbortSignal.create()) {
            CompletableFuture<?> future = CompletableFuture.supplyAsync(
                    () -> client.complete(pingRequest, controller.signal()), executor);
            try {
                future.get(15, TimeUnit.SECONDS);
                long latencyMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos));
                Map<String, Object> ok = new LinkedHashMap<>();
                ok.put("ok", true);
                ok.put("provider", selection.providerId());
                ok.put("model", selection.modelId());
                ok.put("latencyMs", latencyMs);
                HttpJsonSupport.sendJson(exchange, 200, ok);
            } catch (TimeoutException te) {
                controller.abort("Connection test timed out after 15s");
                future.cancel(true);
                HttpJsonSupport.sendJson(exchange, 502, Map.of(
                        "ok", false,
                        "error", "Connection test timed out after 15s"
                ));
            } catch (ExecutionException ee) {
                Throwable cause = ee.getCause() != null ? ee.getCause() : ee;
                HttpJsonSupport.sendJson(exchange, 502, Map.of(
                        "ok", false,
                        "error", safeError(cause.getMessage(), rawApiKey, "Connection failed")
                ));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                controller.abort("Interrupted");
                HttpJsonSupport.sendJson(exchange, 502, Map.of(
                        "ok", false,
                        "error", "Connection test interrupted"
                ));
            }
        }
    }

    private static String safeError(String raw, String apiKey, String fallback) {
        String redacted = DemoProviderFactory.redactSecret(raw, apiKey);
        return (redacted == null || redacted.isBlank()) ? fallback : redacted;
    }

    private static String text(JsonNode node, String field) {
        JsonNode child = node.get(field);
        return (child != null && child.isTextual()) ? child.asText() : null;
    }

    public int port() {
        return server.getAddress().getPort();
    }

    public URI baseUri() {
        return URI.create("http://127.0.0.1:" + port());
    }

    public ShopBackend shopBackend() {
        return shopBackend;
    }

    public SupportBackend supportBackend() {
        return supportBackend;
    }

    @Override
    public void close() {
        server.stop(0);
        shopBackend.close();
        supportBackend.close();
        HuskyExecutors.close(executor);
    }
}
