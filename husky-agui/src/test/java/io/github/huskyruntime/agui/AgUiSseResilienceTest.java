package io.github.huskyruntime.agui;

import com.sun.net.httpserver.HttpServer;
import io.github.huskyruntime.ai.model.ChatRequest;
import io.github.huskyruntime.ai.model.ChatResponse;
import io.github.huskyruntime.ai.model.Message;
import io.github.huskyruntime.ai.model.ModelSpec;
import io.github.huskyruntime.ai.model.StopReason;
import io.github.huskyruntime.ai.model.StreamEvent;
import io.github.huskyruntime.ai.model.TokenUsage;
import io.github.huskyruntime.ai.provider.AbortSignal;
import io.github.huskyruntime.ai.provider.LlmProvider;
import io.github.huskyruntime.core.event.AgentEvent;
import io.github.huskyruntime.core.runtime.AgentRuntime;
import io.github.huskyruntime.core.runtime.AgentSession;
import io.github.huskyruntime.core.runtime.RunTerminationReason;
import io.github.huskyruntime.core.tool.Principal;
import io.github.huskyruntime.session.InMemorySessionStore;
import io.github.huskyruntime.session.SessionProjector;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class AgUiSseResilienceTest {

    private static final ModelSpec MODEL = ModelSpec.custom("mock-resilience-model", 32_000, 2048);

    private HttpServer server;
    private ExecutorService serverExecutor;
    private final HttpClient httpClient = HttpClient.newHttpClient();

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
        if (serverExecutor != null) {
            serverExecutor.close();
        }
    }

    private int startServer(AgUiJdkHttpHandler handler) throws Exception {
        serverExecutor = Executors.newVirtualThreadPerTaskExecutor();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(serverExecutor);
        server.createContext("/ag-ui", handler);
        server.start();
        return server.getAddress().getPort();
    }

    @Test
    void heartbeatEmitsCommentFramesDuringSlowStep() throws Exception {
        CountDownLatch heartbeatsObserved = new CountDownLatch(1);
        LlmProvider slowProvider = (ChatRequest req, AbortSignal signal, Consumer<StreamEvent> onEvent) -> {
            try {
                assertTrue(heartbeatsObserved.await(5, TimeUnit.SECONDS), "Timed out waiting for client to read keepalive");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            onEvent.accept(new StreamEvent.TextDelta("finished"));
            return new ChatResponse(
                    Message.AssistantMessage.text("finished"),
                    StopReason.END_TURN,
                    TokenUsage.ZERO,
                    MODEL.id()
            );
        };

        try (AgentRuntime runtime = AgentRuntime.builder().provider(slowProvider).model(MODEL).build()) {
            AgUiRunner runner = AgUiRunner.builder(runtime).build();
            AgUiJdkHttpHandler handler = AgUiJdkHttpHandler.builder(runner)
                    .heartbeatInterval(Duration.ofMillis(50))
                    .build();
            int port = startServer(handler);

            HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/ag-ui/run"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(
                            "{\"threadId\":\"thread-hb\",\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}]}"))
                    .build();
            HttpResponse<InputStream> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofInputStream());
            assertEquals(200, resp.statusCode());

            List<String> keepalives = new CopyOnWriteArrayList<>();
            List<String> dataLines = new CopyOnWriteArrayList<>();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(resp.body(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.startsWith(":")) {
                        keepalives.add(line);
                        if (keepalives.size() >= 2) {
                            heartbeatsObserved.countDown();
                        }
                    } else if (line.startsWith("data:")) {
                        dataLines.add(line);
                    }
                }
            }

            assertTrue(keepalives.size() >= 2, "Expected at least 2 SSE keepalive frames, got: " + keepalives);
            assertTrue(keepalives.stream().allMatch(": keepalive"::equals));
            assertTrue(dataLines.stream().anyMatch(l -> l.contains("\"RUN_FINISHED\"")));
        }
    }

    @Test
    void defaultDetachPolicyAllowsDurableRunToCompleteAndPersistAfterClientDisconnect() throws Exception {
        InMemorySessionStore store = new InMemorySessionStore();
        CountDownLatch providerEntered = new CountDownLatch(1);
        CountDownLatch allowProviderFinish = new CountDownLatch(1);
        CountDownLatch runFinished = new CountDownLatch(1);
        AtomicBoolean signalAbortedObserved = new AtomicBoolean(false);
        AtomicReference<RunTerminationReason> terminationObserved = new AtomicReference<>();

        LlmProvider provider = (ChatRequest req, AbortSignal signal, Consumer<StreamEvent> onEvent) -> {
            providerEntered.countDown();
            try {
                assertTrue(allowProviderFinish.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (signal.isAborted()) {
                signalAbortedObserved.set(true);
            }
            onEvent.accept(new StreamEvent.TextDelta("durable-assistant-reply"));
            return new ChatResponse(
                    Message.AssistantMessage.text("durable-assistant-reply"),
                    StopReason.END_TURN,
                    TokenUsage.ZERO,
                    MODEL.id()
            );
        };

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .sessionStore(store)
                .build()) {
            AgentSession session = runtime.openSession("thread-detach", Principal.anonymous());
            session.subscribe(event -> {
                if (event instanceof AgentEvent.RunFinished rf) {
                    terminationObserved.set(rf.terminationReason());
                    runFinished.countDown();
                }
            });

            AgUiRunner runner = AgUiRunner.builder(runtime)
                    .sessionResolver((in, p) -> session)
                    .build();
            // Default DisconnectPolicy must be DETACH.
            AgUiJdkHttpHandler handler = AgUiJdkHttpHandler.builder(runner)
                    .heartbeatInterval(Duration.ofMillis(30))
                    .build();
            int port = startServer(handler);

            String payload = "{\"threadId\":\"thread-detach\",\"messages\":[{\"role\":\"user\",\"content\":\"persist me\"}]}";
            try (Socket socket = new Socket("127.0.0.1", port)) {
                socket.setSoTimeout(5000);
                OutputStream out = socket.getOutputStream();
                byte[] bodyBytes = payload.getBytes(StandardCharsets.UTF_8);
                String headers = "POST /ag-ui/run HTTP/1.1\r\n"
                        + "Host: 127.0.0.1:" + port + "\r\n"
                        + "Content-Type: application/json\r\n"
                        + "Content-Length: " + bodyBytes.length + "\r\n"
                        + "Connection: close\r\n\r\n";
                out.write(headers.getBytes(StandardCharsets.UTF_8));
                out.write(bodyBytes);
                out.flush();

                BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                String line;
                boolean sawRunStarted = false;
                while ((line = reader.readLine()) != null) {
                    if (line.contains("\"RUN_STARTED\"")) {
                        sawRunStarted = true;
                        break;
                    }
                }
                assertTrue(sawRunStarted, "Expected RUN_STARTED before closing client TCP socket");
            }

            assertTrue(providerEntered.await(5, TimeUnit.SECONDS));
            // Allow heartbeats to hit the closed socket and detect disconnect.
            Thread.sleep(200);
            allowProviderFinish.countDown();

            assertTrue(runFinished.await(5, TimeUnit.SECONDS), "Durable run should finish despite client disconnect");
            assertFalse(signalAbortedObserved.get(), "Default DETACH policy must NOT abort AbortSignal");
            assertEquals(RunTerminationReason.COMPLETED, terminationObserved.get());

            List<Message> persisted = SessionProjector.deriveMessages(store.getActiveBranch("thread-detach"));
            assertTrue(persisted.stream().anyMatch(m ->
                            m instanceof Message.AssistantMessage am
                                    && "durable-assistant-reply".equals(am.plainText())),
                    "Final assistant message must be persisted even after client disconnect");
        }
    }

    @Test
    void explicitAbortPolicyAbortsRunOnClientDisconnect() throws Exception {
        CountDownLatch providerEntered = new CountDownLatch(1);
        CountDownLatch runFinished = new CountDownLatch(1);
        AtomicBoolean signalAbortedObserved = new AtomicBoolean(false);
        AtomicReference<RunTerminationReason> terminationObserved = new AtomicReference<>();

        LlmProvider blockingProvider = (ChatRequest req, AbortSignal signal, Consumer<StreamEvent> onEvent) -> {
            providerEntered.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!signal.isAborted() && System.nanoTime() < deadline) {
                try {
                    Thread.sleep(15);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if (signal.isAborted()) {
                signalAbortedObserved.set(true);
            }
            signal.throwIfAborted();
            return new ChatResponse(Message.AssistantMessage.text("unreachable"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        try (AgentRuntime runtime = AgentRuntime.builder().provider(blockingProvider).model(MODEL).build()) {
            AgentSession session = runtime.openSession("thread-abort-disconnect", Principal.anonymous());
            session.subscribe(event -> {
                if (event instanceof AgentEvent.RunFinished rf) {
                    terminationObserved.set(rf.terminationReason());
                    runFinished.countDown();
                }
            });

            AgUiRunner runner = AgUiRunner.builder(runtime)
                    .sessionResolver((in, p) -> session)
                    .build();
            AgUiJdkHttpHandler handler = AgUiJdkHttpHandler.builder(runner)
                    .heartbeatInterval(Duration.ofMillis(30))
                    .disconnectPolicy(AgUiJdkHttpHandler.DisconnectPolicy.ABORT)
                    .build();
            int port = startServer(handler);

            String payload = "{\"threadId\":\"thread-abort-disconnect\",\"messages\":[{\"role\":\"user\",\"content\":\"wait\"}]}";
            try (Socket socket = new Socket("127.0.0.1", port)) {
                socket.setSoTimeout(5000);
                OutputStream out = socket.getOutputStream();
                byte[] bodyBytes = payload.getBytes(StandardCharsets.UTF_8);
                String headers = "POST /ag-ui/run HTTP/1.1\r\n"
                        + "Host: 127.0.0.1:" + port + "\r\n"
                        + "Content-Type: application/json\r\n"
                        + "Content-Length: " + bodyBytes.length + "\r\n"
                        + "Connection: close\r\n\r\n";
                out.write(headers.getBytes(StandardCharsets.UTF_8));
                out.write(bodyBytes);
                out.flush();

                BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                String line;
                boolean sawRunStarted = false;
                while ((line = reader.readLine()) != null) {
                    if (line.contains("\"RUN_STARTED\"")) {
                        sawRunStarted = true;
                        break;
                    }
                }
                assertTrue(sawRunStarted);
            }

            assertTrue(providerEntered.await(5, TimeUnit.SECONDS));
            assertTrue(runFinished.await(5, TimeUnit.SECONDS), "ABORT policy must abort and finish run promptly");
            assertTrue(signalAbortedObserved.get(), "ABORT policy must trigger AbortSignal when broken pipe is detected");
            assertEquals(RunTerminationReason.ABORTED, terminationObserved.get());
        }
    }
}
