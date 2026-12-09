package dev.openhusky.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.mcp.oauth.McpOAuthClient;
import dev.openhusky.mcp.oauth.McpOAuthToken;
import dev.openhusky.mcp.oauth.OAuthMcpAuthProvider;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class OAuthMcpAuthProviderConcurrencyTest {

    private static final ObjectMapper MAPPER = McpProtocol.mapper();

    @Test
    void concurrent401SuccessWaveRefreshesTokenEndpointExactlyOnce() throws Exception {
        AtomicInteger tokenEndpointHits = new AtomicInteger();
        CountDownLatch refreshEntered = new CountDownLatch(1);
        CountDownLatch releaseRefresh = new CountDownLatch(1);

        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        ExecutorService serverExec = HuskyExecutors.newVirtualOrCachedExecutor("mcp-oauth-test-srv-");
        server.setExecutor(serverExec);
        server.createContext("/token", exchange -> {
            int hit = tokenEndpointHits.incrementAndGet();
            refreshEntered.countDown();
            try {
                releaseRefresh.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            ObjectNode resp = MAPPER.createObjectNode();
            resp.put("access_token", "tok-v" + (hit + 1));
            resp.put("token_type", "Bearer");
            resp.put("refresh_token", "ref-v" + (hit + 1));
            resp.put("expires_in", 3600);
            sendJson(exchange, 200, resp);
        });
        server.start();

        ExecutorService callers = HuskyExecutors.newVirtualOrCachedExecutor("mcp-401-caller-");
        try {
            String tokenUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/token";
            McpOAuthToken initial = new McpOAuthToken(
                    "tok-v1", "Bearer", "ref-v1", Instant.now().plusSeconds(3600),
                    "mcp:tools", "client-1", null, tokenUrl, "http://127.0.0.1/mcp");

            AtomicInteger persistedCallbacks = new AtomicInteger();
            OAuthMcpAuthProvider provider = new OAuthMcpAuthProvider(
                    initial, new McpOAuthClient(), t -> persistedCallbacks.incrementAndGet());

            int concurrency = 16;
            CountDownLatch ready = new CountDownLatch(concurrency);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<Boolean>> futures = new ArrayList<>(concurrency);
            for (int i = 0; i < concurrency; i++) {
                futures.add(callers.submit(() -> {
                    ready.countDown();
                    go.await(5, TimeUnit.SECONDS);
                    return provider.onUnauthorized(401, "Bearer error=\"invalid_token\"", "Bearer tok-v1");
                }));
            }

            assertTrue(ready.await(5, TimeUnit.SECONDS));
            go.countDown();
            assertTrue(refreshEntered.await(5, TimeUnit.SECONDS));
            // Give the remaining 15 waiters a moment to queue on refreshLock
            Thread.sleep(60);
            releaseRefresh.countDown();

            for (Future<Boolean> f : futures) {
                assertTrue(f.get(5, TimeUnit.SECONDS), "Every waiter in the 401 wave should retry with refreshed token");
            }
            assertEquals(1, tokenEndpointHits.get(), "Token endpoint MUST be called exactly once for 16 concurrent 401s");
            assertEquals(1, persistedCallbacks.get(), "onTokenRefreshed should fire exactly once");
            assertEquals("Bearer tok-v2", provider.authorizationHeaders().get("Authorization"));

            // Late-arriving 401 for the already-superseded tok-v1 must also avoid re-refreshing
            assertTrue(provider.onUnauthorized(401, "Bearer error=\"invalid_token\"", "Bearer tok-v1"));
            assertEquals(1, tokenEndpointHits.get(), "Late 401 for superseded token must not trigger another refresh");
        } finally {
            server.stop(0);
            HuskyExecutors.close(serverExec);
            HuskyExecutors.close(callers);
        }
    }

    @Test
    void concurrent401FailureWaveCallsTokenEndpointExactlyOnceAndRecoversAfterUpdateToken() throws Exception {
        AtomicInteger tokenEndpointHits = new AtomicInteger();
        CountDownLatch refreshEntered = new CountDownLatch(1);
        CountDownLatch releaseRefresh = new CountDownLatch(1);
        AtomicInteger responseStatus = new AtomicInteger(400);

        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        ExecutorService serverExec = HuskyExecutors.newVirtualOrCachedExecutor("mcp-oauth-fail-srv-");
        server.setExecutor(serverExec);
        server.createContext("/token", exchange -> {
            tokenEndpointHits.incrementAndGet();
            refreshEntered.countDown();
            try {
                releaseRefresh.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            if (responseStatus.get() == 200) {
                ObjectNode ok = MAPPER.createObjectNode();
                ok.put("access_token", "tok-recovered");
                ok.put("token_type", "Bearer");
                ok.put("refresh_token", "ref-recovered");
                ok.put("expires_in", 3600);
                sendJson(exchange, 200, ok);
            } else {
                ObjectNode err = MAPPER.createObjectNode();
                err.put("error", "invalid_grant");
                sendJson(exchange, 400, err);
            }
        });
        server.start();

        ExecutorService callers = HuskyExecutors.newVirtualOrCachedExecutor("mcp-401-fail-caller-");
        try {
            String tokenUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/token";
            McpOAuthToken initial = new McpOAuthToken(
                    "tok-dead", "Bearer", "ref-dead", Instant.now().plusSeconds(3600),
                    "mcp:tools", "client-1", null, tokenUrl, "http://127.0.0.1/mcp");

            OAuthMcpAuthProvider provider = new OAuthMcpAuthProvider(initial, new McpOAuthClient(), null);

            int concurrency = 16;
            CountDownLatch ready = new CountDownLatch(concurrency);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<Boolean>> futures = new ArrayList<>(concurrency);
            for (int i = 0; i < concurrency; i++) {
                futures.add(callers.submit(() -> {
                    ready.countDown();
                    go.await(5, TimeUnit.SECONDS);
                    return provider.onUnauthorized(401, "Bearer error=\"invalid_token\"", "Bearer tok-dead");
                }));
            }

            assertTrue(ready.await(5, TimeUnit.SECONDS));
            go.countDown();
            assertTrue(refreshEntered.await(5, TimeUnit.SECONDS));
            Thread.sleep(60);
            releaseRefresh.countDown();

            for (Future<Boolean> f : futures) {
                assertFalse(f.get(5, TimeUnit.SECONDS), "Failed refresh wave must return false to all waiters");
            }
            assertEquals(1, tokenEndpointHits.get(),
                    "Failed refresh wave MUST call token endpoint exactly once (no thundering herd)");

            // Another 401 for the exact same failed generation must still be suppressed
            assertFalse(provider.onUnauthorized(401, "Bearer error=\"invalid_token\"", "Bearer tok-dead"));
            assertEquals(1, tokenEndpointHits.get(),
                    "Repeated 401 for already-failed token generation must not re-storm token endpoint");

            // After re-authentication installs a new token generation, refresh works again
            responseStatus.set(200);
            provider.updateToken(new McpOAuthToken(
                    "tok-fresh", "Bearer", "ref-fresh", Instant.now().plusSeconds(3600),
                    "mcp:tools", "client-1", null, tokenUrl, "http://127.0.0.1/mcp"));
            assertTrue(provider.onUnauthorized(401, "Bearer error=\"invalid_token\"", "Bearer tok-fresh"));
            assertEquals(2, tokenEndpointHits.get());
            assertEquals("Bearer tok-recovered", provider.authorizationHeaders().get("Authorization"));
        } finally {
            server.stop(0);
            HuskyExecutors.close(serverExec);
            HuskyExecutors.close(callers);
        }
    }

    @Test
    void streamableHttpTransportPassesFailedAuthHeaderAcrossConcurrent401s() throws Exception {
        AtomicInteger tokenEndpointHits = new AtomicInteger();

        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        ExecutorService serverExec = HuskyExecutors.newVirtualOrCachedExecutor("mcp-e2e-401-srv-");
        server.setExecutor(serverExec);

        server.createContext("/token", exchange -> {
            tokenEndpointHits.incrementAndGet();
            try {
                Thread.sleep(50);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            ObjectNode ok = MAPPER.createObjectNode();
            ok.put("access_token", "tok-new");
            ok.put("token_type", "Bearer");
            ok.put("refresh_token", "ref-new");
            ok.put("expires_in", 3600);
            sendJson(exchange, 200, ok);
        });

        server.createContext("/mcp", exchange -> {
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            byte[] reqBytes = exchange.getRequestBody().readAllBytes();
            if (!"Bearer tok-new".equals(auth)) {
                exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer error=\"invalid_token\"");
                byte[] err = "{\"error\":\"unauthorized\"}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(401, err.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(err);
                }
                return;
            }
            long id = MAPPER.readTree(reqBytes).path("id").asLong();
            ObjectNode rpcResp = MAPPER.createObjectNode();
            rpcResp.put("jsonrpc", "2.0");
            rpcResp.put("id", id);
            rpcResp.putObject("result").put("ok", true);
            sendJson(exchange, 200, rpcResp);
        });
        server.start();

        ExecutorService callers = HuskyExecutors.newVirtualOrCachedExecutor("mcp-e2e-401-caller-");
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            McpOAuthToken initial = new McpOAuthToken(
                    "tok-old", "Bearer", "ref-old", Instant.now().plusSeconds(3600),
                    "mcp:tools", "client-1", null, base + "/token", base + "/mcp");
            OAuthMcpAuthProvider authProvider = new OAuthMcpAuthProvider(initial, new McpOAuthClient(), null);

            try (StreamableHttpMcpTransport transport = StreamableHttpMcpTransport.builder(base + "/mcp")
                    .authProvider(authProvider)
                    .requestTimeout(Duration.ofSeconds(5))
                    .build()) {
                int n = 8;
                CountDownLatch ready = new CountDownLatch(n);
                CountDownLatch go = new CountDownLatch(1);
                List<Future<McpTransport.Response>> futures = new ArrayList<>(n);
                for (int i = 1; i <= n; i++) {
                    long reqId = i;
                    futures.add(callers.submit(() -> {
                        ready.countDown();
                        go.await(5, TimeUnit.SECONDS);
                        return transport.sendRequest(reqId, "tools/list", MAPPER.createObjectNode(),
                                Duration.ofSeconds(5), AbortSignal.none(), null);
                    }));
                }
                assertTrue(ready.await(5, TimeUnit.SECONDS));
                go.countDown();

                for (Future<McpTransport.Response> f : futures) {
                    McpTransport.Response resp = f.get(5, TimeUnit.SECONDS);
                    assertTrue(resp.result().path("ok").asBoolean());
                }
                assertEquals(1, tokenEndpointHits.get(),
                        "8 concurrent StreamableHttpMcpTransport 401s must refresh token endpoint exactly once");
            }
        } finally {
            server.stop(0);
            HuskyExecutors.close(serverExec);
            HuskyExecutors.close(callers);
        }
    }

    @Test
    void transient503RefreshFailureSuppressesWaveThenSelfHealsAfterCooldown() throws Exception {
        AtomicInteger tokenEndpointHits = new AtomicInteger();
        AtomicInteger responseStatus = new AtomicInteger(503);
        CountDownLatch refreshEntered = new CountDownLatch(1);
        CountDownLatch releaseRefresh = new CountDownLatch(1);

        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        ExecutorService serverExec = HuskyExecutors.newVirtualOrCachedExecutor("mcp-oauth-503-srv-");
        server.setExecutor(serverExec);
        server.createContext("/token", exchange -> {
            int hit = tokenEndpointHits.incrementAndGet();
            if (hit == 1) {
                refreshEntered.countDown();
                try {
                    releaseRefresh.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
            if (responseStatus.get() == 200) {
                ObjectNode ok = MAPPER.createObjectNode();
                ok.put("access_token", "tok-healed");
                ok.put("token_type", "Bearer");
                ok.put("refresh_token", "ref-healed");
                ok.put("expires_in", 3600);
                sendJson(exchange, 200, ok);
            } else {
                ObjectNode err = MAPPER.createObjectNode();
                err.put("error", "temporarily_unavailable");
                sendJson(exchange, 503, err);
            }
        });
        server.start();

        ExecutorService callers = HuskyExecutors.newVirtualOrCachedExecutor("mcp-401-503-caller-");
        try {
            String tokenUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/token";
            McpOAuthToken initial = new McpOAuthToken(
                    "tok-v1", "Bearer", "ref-v1", null,
                    "mcp:tools", "client-1", null, tokenUrl, "http://127.0.0.1/mcp");

            OAuthMcpAuthProvider provider = new OAuthMcpAuthProvider(
                    initial, new McpOAuthClient(), null, Duration.ofMillis(80));

            int concurrency = 8;
            CountDownLatch ready = new CountDownLatch(concurrency);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<Boolean>> futures = new ArrayList<>(concurrency);
            for (int i = 0; i < concurrency; i++) {
                futures.add(callers.submit(() -> {
                    ready.countDown();
                    go.await(5, TimeUnit.SECONDS);
                    return provider.onUnauthorized(401, "Bearer error=\"invalid_token\"", "Bearer tok-v1");
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            go.countDown();
            assertTrue(refreshEntered.await(5, TimeUnit.SECONDS));
            Thread.sleep(40);
            releaseRefresh.countDown();

            for (Future<Boolean> f : futures) {
                assertFalse(f.get(5, TimeUnit.SECONDS));
            }
            assertEquals(1, tokenEndpointHits.get(), "Concurrent 503 wave must hit token endpoint once");

            // Immediate trailing 401 within cooldown must still be suppressed
            assertFalse(provider.onUnauthorized(401, "Bearer error=\"invalid_token\"", "Bearer tok-v1"));
            assertEquals(1, tokenEndpointHits.get(), "Trailing 401 within cooldown must not hammer IdP");

            // Once IdP recovers and cooldown elapses, next 401 MUST self-heal (no permanent lockout)
            responseStatus.set(200);
            Thread.sleep(110);
            assertTrue(provider.onUnauthorized(401, "Bearer error=\"invalid_token\"", "Bearer tok-v1"));
            assertEquals(2, tokenEndpointHits.get());
            assertEquals("Bearer tok-healed", provider.authorizationHeaders().get("Authorization"));
        } finally {
            server.stop(0);
            HuskyExecutors.close(serverExec);
            HuskyExecutors.close(callers);
        }
    }

    @Test
    void concurrentAndSequentialProactiveRefreshPermanent400SuppressesBothPathsUntilUpdateToken() throws Exception {
        AtomicInteger tokenEndpointHits = new AtomicInteger();
        AtomicInteger responseStatus = new AtomicInteger(400);
        CountDownLatch refreshEntered = new CountDownLatch(1);
        CountDownLatch releaseRefresh = new CountDownLatch(1);

        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        ExecutorService serverExec = HuskyExecutors.newVirtualOrCachedExecutor("mcp-proactive-400-srv-");
        server.setExecutor(serverExec);
        server.createContext("/token", exchange -> {
            int hit = tokenEndpointHits.incrementAndGet();
            if (hit == 1) {
                refreshEntered.countDown();
                try {
                    releaseRefresh.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
            if (responseStatus.get() == 200) {
                ObjectNode ok = MAPPER.createObjectNode();
                ok.put("access_token", "tok-recovered");
                ok.put("token_type", "Bearer");
                ok.put("refresh_token", "ref-recovered");
                ok.put("expires_in", 3600);
                sendJson(exchange, 200, ok);
            } else {
                ObjectNode err = MAPPER.createObjectNode();
                err.put("error", "invalid_grant");
                sendJson(exchange, 400, err);
            }
        });
        server.start();

        ExecutorService callers = HuskyExecutors.newVirtualOrCachedExecutor("mcp-proactive-400-caller-");
        try {
            String tokenUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/token";
            McpOAuthToken expired = new McpOAuthToken(
                    "tok-expired", "Bearer", "ref-dead", Instant.now().minusSeconds(60),
                    "mcp:tools", "client-1", null, tokenUrl, "http://127.0.0.1/mcp");

            AtomicInteger persistedCallbacks = new AtomicInteger();
            OAuthMcpAuthProvider provider = new OAuthMcpAuthProvider(
                    expired, new McpOAuthClient(), t -> persistedCallbacks.incrementAndGet());

            int concurrency = 16;
            CountDownLatch ready = new CountDownLatch(concurrency);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<Map<String, String>>> futures = new ArrayList<>(concurrency);
            for (int i = 0; i < concurrency; i++) {
                futures.add(callers.submit(() -> {
                    ready.countDown();
                    go.await(5, TimeUnit.SECONDS);
                    return provider.authorizationHeaders();
                }));
            }

            assertTrue(ready.await(5, TimeUnit.SECONDS));
            go.countDown();
            assertTrue(refreshEntered.await(5, TimeUnit.SECONDS));
            Thread.sleep(60);
            releaseRefresh.countDown();

            for (Future<Map<String, String>> f : futures) {
                assertEquals("Bearer tok-expired", f.get(5, TimeUnit.SECONDS).get("Authorization"));
            }
            assertEquals(1, tokenEndpointHits.get(),
                    "Concurrent proactive 400 wave MUST call token endpoint exactly once");
            assertEquals(0, persistedCallbacks.get());

            // Sequential proactive calls on the same failed generation must remain suppressed
            for (int i = 0; i < 5; i++) {
                assertEquals("Bearer tok-expired", provider.authorizationHeaders().get("Authorization"));
            }
            assertEquals(1, tokenEndpointHits.get(),
                    "Sequential proactive calls after permanent 400 must not re-storm token endpoint");

            // Cross-path: reactive 401 on the same failed generation must also be suppressed
            assertFalse(provider.onUnauthorized(401, "Bearer error=\"invalid_token\"", "Bearer tok-expired"));
            assertEquals(1, tokenEndpointHits.get(),
                    "Reactive 401 after proactive permanent 400 must remain suppressed");

            // Installing a new token generation via updateToken() clears suppression and restores refresh
            responseStatus.set(200);
            provider.updateToken(new McpOAuthToken(
                    "tok-fresh-expired", "Bearer", "ref-fresh", Instant.now().minusSeconds(60),
                    "mcp:tools", "client-1", null, tokenUrl, "http://127.0.0.1/mcp"));
            assertEquals("Bearer tok-recovered", provider.authorizationHeaders().get("Authorization"));
            assertEquals(2, tokenEndpointHits.get());
            assertEquals(1, persistedCallbacks.get());
        } finally {
            server.stop(0);
            HuskyExecutors.close(serverExec);
            HuskyExecutors.close(callers);
        }
    }

    @Test
    void reactive401Permanent400SuppressesSubsequentProactiveAuthorizationHeadersRefresh() throws Exception {
        AtomicInteger tokenEndpointHits = new AtomicInteger();
        AtomicInteger responseStatus = new AtomicInteger(400);

        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        ExecutorService serverExec = HuskyExecutors.newVirtualOrCachedExecutor("mcp-rev-400-srv-");
        server.setExecutor(serverExec);
        server.createContext("/token", exchange -> {
            tokenEndpointHits.incrementAndGet();
            if (responseStatus.get() == 200) {
                ObjectNode ok = MAPPER.createObjectNode();
                ok.put("access_token", "tok-rev-recovered");
                ok.put("token_type", "Bearer");
                ok.put("refresh_token", "ref-rev-recovered");
                ok.put("expires_in", 3600);
                sendJson(exchange, 200, ok);
            } else {
                ObjectNode err = MAPPER.createObjectNode();
                err.put("error", "invalid_grant");
                sendJson(exchange, 400, err);
            }
        });
        server.start();

        ExecutorService callers = HuskyExecutors.newVirtualOrCachedExecutor("mcp-rev-400-caller-");
        try {
            String tokenUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/token";
            McpOAuthToken expired = new McpOAuthToken(
                    "tok-rev-dead", "Bearer", "ref-rev-dead", Instant.now().minusSeconds(60),
                    "mcp:tools", "client-1", null, tokenUrl, "http://127.0.0.1/mcp");

            OAuthMcpAuthProvider provider = new OAuthMcpAuthProvider(expired, new McpOAuthClient(), null);

            // Reactive 401 hits permanent 400 invalid_grant
            assertFalse(provider.onUnauthorized(401, "Bearer error=\"invalid_token\"", "Bearer tok-rev-dead"));
            assertEquals(1, tokenEndpointHits.get());

            // Subsequent sequential proactive calls must be suppressed
            for (int i = 0; i < 3; i++) {
                assertEquals("Bearer tok-rev-dead", provider.authorizationHeaders().get("Authorization"));
            }
            assertEquals(1, tokenEndpointHits.get(),
                    "Proactive authorizationHeaders() must respect permanent failure recorded by onUnauthorized()");

            // Subsequent concurrent proactive calls must also be suppressed
            int concurrency = 8;
            CountDownLatch ready = new CountDownLatch(concurrency);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<Map<String, String>>> futures = new ArrayList<>(concurrency);
            for (int i = 0; i < concurrency; i++) {
                futures.add(callers.submit(() -> {
                    ready.countDown();
                    go.await(5, TimeUnit.SECONDS);
                    return provider.authorizationHeaders();
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            go.countDown();
            for (Future<Map<String, String>> f : futures) {
                assertEquals("Bearer tok-rev-dead", f.get(5, TimeUnit.SECONDS).get("Authorization"));
            }
            assertEquals(1, tokenEndpointHits.get());

            // Recovery after updateToken()
            responseStatus.set(200);
            provider.updateToken(new McpOAuthToken(
                    "tok-rev-fresh", "Bearer", "ref-rev-fresh", Instant.now().minusSeconds(60),
                    "mcp:tools", "client-1", null, tokenUrl, "http://127.0.0.1/mcp"));
            assertEquals("Bearer tok-rev-recovered", provider.authorizationHeaders().get("Authorization"));
            assertEquals(2, tokenEndpointHits.get());
        } finally {
            server.stop(0);
            HuskyExecutors.close(serverExec);
            HuskyExecutors.close(callers);
        }
    }

    @Test
    void proactiveRefreshTransient503SuppressesWaveAndCooldownThenSelfHeals() throws Exception {
        AtomicInteger tokenEndpointHits = new AtomicInteger();
        AtomicInteger responseStatus = new AtomicInteger(503);
        CountDownLatch refreshEntered = new CountDownLatch(1);
        CountDownLatch releaseRefresh = new CountDownLatch(1);

        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        ExecutorService serverExec = HuskyExecutors.newVirtualOrCachedExecutor("mcp-proactive-503-srv-");
        server.setExecutor(serverExec);
        server.createContext("/token", exchange -> {
            int hit = tokenEndpointHits.incrementAndGet();
            if (hit == 1) {
                refreshEntered.countDown();
                try {
                    releaseRefresh.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
            if (responseStatus.get() == 200) {
                ObjectNode ok = MAPPER.createObjectNode();
                ok.put("access_token", "tok-proactive-healed");
                ok.put("token_type", "Bearer");
                ok.put("refresh_token", "ref-proactive-healed");
                ok.put("expires_in", 3600);
                sendJson(exchange, 200, ok);
            } else {
                ObjectNode err = MAPPER.createObjectNode();
                err.put("error", "temporarily_unavailable");
                sendJson(exchange, 503, err);
            }
        });
        server.start();

        ExecutorService callers = HuskyExecutors.newVirtualOrCachedExecutor("mcp-proactive-503-caller-");
        try {
            String tokenUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/token";
            McpOAuthToken expired = new McpOAuthToken(
                    "tok-exp-503", "Bearer", "ref-503", Instant.now().minusSeconds(60),
                    "mcp:tools", "client-1", null, tokenUrl, "http://127.0.0.1/mcp");

            AtomicInteger persistedCallbacks = new AtomicInteger();
            OAuthMcpAuthProvider provider = new OAuthMcpAuthProvider(
                    expired, new McpOAuthClient(), t -> persistedCallbacks.incrementAndGet(), Duration.ofMillis(120));

            int concurrency = 8;
            CountDownLatch ready = new CountDownLatch(concurrency);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<Map<String, String>>> futures = new ArrayList<>(concurrency);
            for (int i = 0; i < concurrency; i++) {
                futures.add(callers.submit(() -> {
                    ready.countDown();
                    go.await(5, TimeUnit.SECONDS);
                    return provider.authorizationHeaders();
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            go.countDown();
            assertTrue(refreshEntered.await(5, TimeUnit.SECONDS));
            Thread.sleep(40);
            releaseRefresh.countDown();

            for (Future<Map<String, String>> f : futures) {
                assertEquals("Bearer tok-exp-503", f.get(5, TimeUnit.SECONDS).get("Authorization"));
            }
            assertEquals(1, tokenEndpointHits.get(), "Concurrent proactive 503 wave must hit token endpoint once");

            // Immediate trailing proactive and reactive calls within cooldown must remain suppressed
            assertEquals("Bearer tok-exp-503", provider.authorizationHeaders().get("Authorization"));
            assertFalse(provider.onUnauthorized(401, "Bearer error=\"invalid_token\"", "Bearer tok-exp-503"));
            assertEquals(1, tokenEndpointHits.get(), "Trailing calls within cooldown must not hammer IdP");

            // Once IdP recovers and cooldown elapses, next proactive call MUST self-heal
            responseStatus.set(200);
            Thread.sleep(160);
            assertEquals("Bearer tok-proactive-healed", provider.authorizationHeaders().get("Authorization"));
            assertEquals(2, tokenEndpointHits.get());
            assertEquals(1, persistedCallbacks.get());

            // Subsequent calls use the freshly healed non-expired token without hitting /token again
            assertEquals("Bearer tok-proactive-healed", provider.authorizationHeaders().get("Authorization"));
            assertEquals(2, tokenEndpointHits.get());
        } finally {
            server.stop(0);
            HuskyExecutors.close(serverExec);
            HuskyExecutors.close(callers);
        }
    }

    @Test
    void proactiveRefreshWithNullTokenEndpointRecordsPermanentFailureAndDoesNotReattempt() throws Exception {
        AtomicInteger tokenEndpointHits = new AtomicInteger();

        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        ExecutorService serverExec = HuskyExecutors.newVirtualOrCachedExecutor("mcp-null-ep-srv-");
        server.setExecutor(serverExec);
        server.createContext("/token", exchange -> {
            tokenEndpointHits.incrementAndGet();
            ObjectNode ok = MAPPER.createObjectNode();
            ok.put("access_token", "tok-ep-recovered");
            ok.put("token_type", "Bearer");
            ok.put("refresh_token", "ref-ep-recovered");
            ok.put("expires_in", 3600);
            sendJson(exchange, 200, ok);
        });
        server.start();

        ExecutorService callers = HuskyExecutors.newVirtualOrCachedExecutor("mcp-null-ep-caller-");
        try {
            String tokenUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/token";
            McpOAuthToken missingEndpoint = new McpOAuthToken(
                    "tok-no-ep", "Bearer", "ref-no-ep", Instant.now().minusSeconds(60),
                    "mcp:tools", "client-1", null, null, "http://127.0.0.1/mcp");

            AtomicInteger persistedCallbacks = new AtomicInteger();
            // Zero transient cooldown ensures transient misclassification would keep re-attempting.
            OAuthMcpAuthProvider provider = new OAuthMcpAuthProvider(
                    missingEndpoint, new McpOAuthClient(), t -> persistedCallbacks.incrementAndGet(), Duration.ZERO);

            int concurrency = 8;
            CountDownLatch ready = new CountDownLatch(concurrency);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<Map<String, String>>> futures = new ArrayList<>(concurrency);
            for (int i = 0; i < concurrency; i++) {
                futures.add(callers.submit(() -> {
                    ready.countDown();
                    go.await(5, TimeUnit.SECONDS);
                    return provider.authorizationHeaders();
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            go.countDown();
            for (Future<Map<String, String>> f : futures) {
                assertEquals("Bearer tok-no-ep", f.get(5, TimeUnit.SECONDS).get("Authorization"));
            }

            // Repeated sequential proactive & reactive calls must remain permanently suppressed
            for (int i = 0; i < 5; i++) {
                assertEquals("Bearer tok-no-ep", provider.authorizationHeaders().get("Authorization"));
            }
            assertFalse(provider.onUnauthorized(401, "Bearer error=\"invalid_token\"", "Bearer tok-no-ep"));
            assertEquals(0, persistedCallbacks.get());

            // Verify permanent failure (not transient) was recorded once without repeated refresh attempts
            assertEquals(0L, readLongField(provider, "permanentFailedGeneration"));
            assertEquals(-1L, readLongField(provider, "transientFailedGeneration"));
            assertEquals(1L, readLongField(provider, "refreshAttemptSeq"));

            // Installing a token with a valid tokenEndpoint clears permanent failure and refreshes cleanly
            provider.updateToken(new McpOAuthToken(
                    "tok-with-ep", "Bearer", "ref-with-ep", Instant.now().minusSeconds(60),
                    "mcp:tools", "client-1", null, tokenUrl, "http://127.0.0.1/mcp"));
            assertEquals("Bearer tok-ep-recovered", provider.authorizationHeaders().get("Authorization"));
            assertEquals(1, tokenEndpointHits.get());
            assertEquals(1, persistedCallbacks.get());
        } finally {
            server.stop(0);
            HuskyExecutors.close(serverExec);
            HuskyExecutors.close(callers);
        }
    }

    private static long readLongField(Object target, String fieldName) throws Exception {
        Field field = target.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        return field.getLong(target);
    }

    private static void sendJson(HttpExchange exchange, int status, ObjectNode body) throws IOException {
        byte[] bytes = MAPPER.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
