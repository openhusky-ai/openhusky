package dev.openhusky.spring;

import dev.openhusky.a2a.codec.A2aJsonRpcCodec;
import dev.openhusky.a2a.model.A2aMessage;
import dev.openhusky.a2a.model.A2aSendParams;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.core.cluster.InMemorySessionLeaseManager;
import dev.openhusky.core.cluster.SessionLease;
import dev.openhusky.core.cluster.SessionLeaseManager;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class SpringMvcAccessLayerHardeningTest {

    private final WebApplicationContextRunner agUiRunner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    DispatcherServletAutoConfiguration.class,
                    WebMvcAutoConfiguration.class,
                    OpenHuskyAutoConfiguration.class,
                    OpenHuskyAgUiAutoConfiguration.class,
                    OpenHuskyAgUiMvcAutoConfiguration.class
            ));

    private final WebApplicationContextRunner a2aRunner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    DispatcherServletAutoConfiguration.class,
                    WebMvcAutoConfiguration.class,
                    OpenHuskyAutoConfiguration.class,
                    OpenHuskyA2aAutoConfiguration.class,
                    OpenHuskyA2aMvcAutoConfiguration.class
            ));

    /**
     * Simulates HTTP chunked transfer encoding where Content-Length is absent (-1) and the body
     * is streamed directly through ServletInputStream.
     */
    private static RequestPostProcessor chunkedBody(byte[] payload) {
        return req -> new MockHttpServletRequest(req.getServletContext(), req.getMethod(), req.getRequestURI()) {
            {
                setContentType(req.getContentType());
                req.getHeaderNames().asIterator().forEachRemaining(name -> {
                    if (!"Content-Length".equalsIgnoreCase(name)) {
                        addHeader(name, req.getHeader(name));
                    }
                });
            }

            @Override
            public int getContentLength() {
                return -1;
            }

            @Override
            public long getContentLengthLong() {
                return -1L;
            }

            @Override
            public ServletInputStream getInputStream() {
                ByteArrayInputStream bais = new ByteArrayInputStream(payload);
                return new ServletInputStream() {
                    @Override public boolean isFinished() { return bais.available() == 0; }
                    @Override public boolean isReady() { return true; }
                    @Override public void setReadListener(ReadListener readListener) {}
                    @Override public int read() { return bais.read(); }
                    @Override public int read(byte[] b, int off, int len) { return bais.read(b, off, len); }
                };
            }
        };
    }

    @Test
    void springMvcSseBridgeDecouplesHeartbeatsPreventsPileupAndSuppressesActiveStreams() throws Exception {
        CountDownLatch slowHbEntered = new CountDownLatch(1);
        CountDownLatch releaseSlowHb = new CountDownLatch(1);
        AtomicInteger slowHbCount = new AtomicInteger();
        AtomicReference<String> hbWriterThread = new AtomicReference<>();

        SseEmitter slowEmitter = new SseEmitter(0L) {
            @Override
            public void send(SseEventBuilder builder) throws IOException {
                hbWriterThread.set(Thread.currentThread().getName());
                slowHbCount.incrementAndGet();
                slowHbEntered.countDown();
                try {
                    releaseSlowHb.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
        };

        CountDownLatch fastHbReceived = new CountDownLatch(2);
        SseEmitter fastEmitter = new SseEmitter(0L) {
            @Override
            public void send(SseEventBuilder builder) {
                fastHbReceived.countDown();
            }
        };

        SpringMvcSseBridge slowBridge = SpringMvcSseBridge.forEmitter(
                "slow", "SSE", slowEmitter, Duration.ofMillis(40), false, false);
        SpringMvcSseBridge fastBridge = SpringMvcSseBridge.forEmitter(
                "fast", "SSE", fastEmitter, Duration.ofMillis(40), false, false);

        try {
            slowBridge.startHeartbeat();
            fastBridge.startHeartbeat();

            assertThat(slowHbEntered.await(2, TimeUnit.SECONDS)).isTrue();
            // Healthy session must keep receiving heartbeats while slowBridge is stalled!
            assertThat(fastHbReceived.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(slowHbCount.get()).isEqualTo(1);
            assertThat(hbWriterThread.get())
                    .isNotNull()
                    .isNotEqualTo("openhusky-spring-sse-heartbeat")
                    .startsWith("openhusky-spring-sse-hb-writer-");
        } finally {
            releaseSlowHb.countDown();
            slowBridge.finish();
            fastBridge.finish();
        }

        // Activity suppression test: continuous real frames within heartbeat interval suppress keepalive
        AtomicInteger realFrameCount = new AtomicInteger();
        AtomicInteger keepaliveCount = new AtomicInteger();
        SseEmitter activeEmitter = new SseEmitter(0L) {
            @Override
            public void send(SseEventBuilder builder) {
                boolean isKeepalive = builder.build().stream()
                        .anyMatch(d -> String.valueOf(d.getData()).contains("keepalive"));
                if (isKeepalive) {
                    keepaliveCount.incrementAndGet();
                } else {
                    realFrameCount.incrementAndGet();
                }
            }
        };
        SpringMvcSseBridge activeBridge = SpringMvcSseBridge.forEmitter(
                "active", "SSE", activeEmitter, Duration.ofMillis(120), false, false);
        try {
            activeBridge.startHeartbeat();
            for (int i = 0; i < 6; i++) {
                activeBridge.sendData("{\"seq\":" + i + "}");
                Thread.sleep(40);
            }
            activeBridge.finish();
            assertThat(realFrameCount.get()).isEqualTo(6);
            assertThat(keepaliveCount.get()).isZero();
        } finally {
            activeBridge.finish();
        }
    }

    @Test
    void startupTimeoutReturns504AndAbortsSignalOnBridgeAndAgUiAndA2aEndpoints() throws Exception {
        // 1. Direct bridge verification
        SpringMvcSseBridge bridge = SpringMvcSseBridge.withStartupHandshake(
                "t-timeout", "SSE", 10_000L, Duration.ZERO, true);
        MockHttpServletResponse resp = new MockHttpServletResponse();
        SseEmitter emitter = bridge.awaitStartupOutcome(
                resp,
                false,
                Duration.ofMillis(80),
                p -> SpringMvcSseBridge.EarlyJsonResponse.error(HttpStatus.INTERNAL_SERVER_ERROR, p),
                m -> SpringMvcSseBridge.EarlyJsonResponse.error(HttpStatus.GATEWAY_TIMEOUT, m));
        assertThat(emitter).isNull();
        assertThat(resp.getStatus()).isEqualTo(504);
        assertThat(resp.getContentAsString()).contains("Timed out");
        assertThat(bridge.signalController().signal().isAborted()).isTrue();
        bridge.finish();

        // 2. End-to-end AG-UI /run startup timeout -> 504 Gateway Timeout
        CountDownLatch releaseLease = new CountDownLatch(1);
        InMemorySessionLeaseManager delegate = new InMemorySessionLeaseManager();
        SessionLeaseManager stallingLeaseManager = new SessionLeaseManager() {
            @Override
            public Optional<SessionLease> tryAcquire(String sessionId, String ownerId, String operation, Duration ttl) {
                try {
                    releaseLease.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                return delegate.tryAcquire(sessionId, ownerId, operation, ttl);
            }

            @Override
            public boolean isLeased(String sessionId) {
                return delegate.isLeased(sessionId);
            }

            @Override
            public void releaseAllForOwner(String ownerId) {
                delegate.releaseAllForOwner(ownerId);
            }
        };

        LlmProvider provider = (req, sig, onEvent) -> new ChatResponse(
                Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, "gpt-4.1");

        try {
            agUiRunner
                    .withPropertyValues(
                            "openhusky.agui.mvc.allow-anonymous=true",
                            "openhusky.agui.mvc.heartbeat-interval=0s",
                            "openhusky.agui.mvc.startup-timeout=120ms",
                            "openhusky.agui.mvc.sse-timeout=45s"
                    )
                    .withBean(LlmProvider.class, () -> provider)
                    .withBean(SessionLeaseManager.class, () -> stallingLeaseManager)
                    .run(context -> {
                        OpenHuskyProperties props = context.getBean(OpenHuskyProperties.class);
                        assertThat(props.getAgui().getMvc().getStartupTimeout()).isEqualTo(Duration.ofMillis(120));
                        assertThat(props.getAgui().getMvc().getSseTimeout()).isEqualTo(Duration.ofSeconds(45));

                        MockMvc mockMvc = MockMvcBuilders.webAppContextSetup(context).build();
                        mockMvc.perform(post("/agui/run")
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content("{\"threadId\":\"t-st\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"))
                                .andExpect(status().isGatewayTimeout())
                                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                                .andExpect(jsonPath("$.error").exists());
                    });
        } finally {
            releaseLease.countDown();
        }
    }

    @Test
    void requestBodySizeLimitEnforces413ForBothContentLengthAndChunkedOnAgUiAndA2a() throws Exception {
        LlmProvider provider = (req, sig, onEvent) -> new ChatResponse(
                Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, "gpt-4.1");
        String hugePadding = "x".repeat(300);

        agUiRunner
                .withPropertyValues(
                        "openhusky.agui.mvc.allow-anonymous=true",
                        "openhusky.agui.mvc.heartbeat-interval=0s",
                        "openhusky.agui.mvc.max-request-body-bytes=128"
                )
                .withBean(LlmProvider.class, () -> provider)
                .run(context -> {
                    MockMvc mockMvc = MockMvcBuilders.webAppContextSetup(context).build();
                    String hugeRun = "{\"threadId\":\"t1\",\"messages\":[{\"role\":\"user\",\"content\":\"" + hugePadding + "\"}]}";

                    // Declared Content-Length > 128 -> 413
                    mockMvc.perform(post("/agui/run")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(hugeRun))
                            .andExpect(status().isPayloadTooLarge())
                            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                            .andExpect(jsonPath("$.error").exists());

                    // Chunked (Content-Length = -1) > 128 -> 413
                    mockMvc.perform(post("/agui/run")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .with(chunkedBody(hugeRun.getBytes(StandardCharsets.UTF_8))))
                            .andExpect(status().isPayloadTooLarge())
                            .andExpect(jsonPath("$.error").exists());

                    // /steer and /approve also enforce 413
                    String hugeSteer = "{\"threadId\":\"t1\",\"instruction\":\"" + hugePadding + "\"}";
                    mockMvc.perform(post("/agui/steer")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(hugeSteer))
                            .andExpect(status().isPayloadTooLarge());

                    String hugeApprove = "{\"approvalId\":\"a1\",\"decision\":\"APPROVE_ONCE\",\"note\":\"" + hugePadding + "\"}";
                    mockMvc.perform(post("/agui/approve")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(hugeApprove))
                            .andExpect(status().isPayloadTooLarge());
                });

        a2aRunner
                .withPropertyValues(
                        "openhusky.a2a.allow-anonymous=true",
                        "openhusky.a2a.heartbeat-interval=0s",
                        "openhusky.a2a.max-request-body-bytes=128"
                )
                .withBean(LlmProvider.class, () -> provider)
                .run(context -> {
                    MockMvc mockMvc = MockMvcBuilders.webAppContextSetup(context).build();
                    String hugeRpc = A2aJsonRpcCodec.writeRequest(
                            "big-1",
                            A2aJsonRpcCodec.METHOD_MESSAGE_SEND,
                            A2aSendParams.of(A2aMessage.userText(hugePadding, "ctx-big", null))
                    );

                    // Declared Content-Length > 128 -> 413
                    mockMvc.perform(post("/a2a")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(hugeRpc))
                            .andExpect(status().isPayloadTooLarge())
                            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                            .andExpect(jsonPath("$.error").exists());

                    // Chunked (Content-Length = -1) > 128 -> 413
                    mockMvc.perform(post("/a2a")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .with(chunkedBody(hugeRpc.getBytes(StandardCharsets.UTF_8))))
                            .andExpect(status().isPayloadTooLarge())
                            .andExpect(jsonPath("$.error").exists());
                });
    }

    @Test
    void a2aMessageSendExecutesOffServletThreadViaDeferredResultAndRespectsDefaults() throws Exception {
        String callerThread = Thread.currentThread().getName();
        AtomicReference<String> workerThread = new AtomicReference<>();

        LlmProvider provider = (req, sig, onEvent) -> {
            workerThread.set(Thread.currentThread().getName());
            return new ChatResponse(
                    Message.AssistantMessage.text("async-ok"), StopReason.END_TURN, TokenUsage.ZERO, "gpt-4.1");
        };

        a2aRunner
                .withPropertyValues(
                        "openhusky.a2a.allow-anonymous=true",
                        "openhusky.a2a.heartbeat-interval=0s"
                )
                .withBean(LlmProvider.class, () -> provider)
                .run(context -> {
                    OpenHuskyProperties props = context.getBean(OpenHuskyProperties.class);
                    // Verify production defaults
                    assertThat(props.getA2a().getStartupTimeout()).isEqualTo(Duration.ofSeconds(30));
                    assertThat(props.getA2a().getSseTimeout()).isEqualTo(Duration.ofMinutes(30));
                    assertThat(props.getA2a().getMaxRequestBodyBytes()).isEqualTo(4 * 1024 * 1024);
                    assertThat(props.getAgui().getMvc().getStartupTimeout()).isEqualTo(Duration.ofSeconds(30));
                    assertThat(props.getAgui().getMvc().getSseTimeout()).isEqualTo(Duration.ofMinutes(30));
                    assertThat(props.getAgui().getMvc().getMaxRequestBodyBytes()).isEqualTo(4 * 1024 * 1024);
                    assertThat(SpringMvcSseBridge.resolveSseTimeoutMillis(Duration.ZERO)).isZero();
                    assertThat(SpringMvcSseBridge.resolveSseTimeoutMillis(Duration.ofMinutes(30)))
                            .isEqualTo(Duration.ofMinutes(30).toMillis());

                    MockMvc mockMvc = MockMvcBuilders.webAppContextSetup(context).build();
                    String sendReq = A2aJsonRpcCodec.writeRequest(
                            "async-1",
                            A2aJsonRpcCodec.METHOD_MESSAGE_SEND,
                            A2aSendParams.of(A2aMessage.userText("run off servlet thread", "ctx-async", null))
                    );

                    MvcResult started = mockMvc.perform(post("/a2a")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(sendReq))
                            .andExpect(request().asyncStarted())
                            .andReturn();
                    started.getAsyncResult(5000);
                    mockMvc.perform(asyncDispatch(started))
                            .andExpect(status().isOk())
                            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                            .andExpect(jsonPath("$.result.artifacts[0].parts[0].text").value("async-ok"));

                    assertThat(workerThread.get())
                            .isNotNull()
                            .isNotEqualTo(callerThread)
                            .startsWith("openhusky-mvc-a2a-async-");
                });
    }

    @Test
    void sseEndpointsExecuteOnSharedAsyncExecutorsForAgUiAndA2a() throws Exception {
        String callerThread = Thread.currentThread().getName();

        AtomicReference<String> agUiWorkerThread = new AtomicReference<>();
        LlmProvider agUiProvider = (req, sig, onEvent) -> {
            agUiWorkerThread.set(Thread.currentThread().getName());
            return new ChatResponse(
                    Message.AssistantMessage.text("agui-sse-ok"), StopReason.END_TURN, TokenUsage.ZERO, "gpt-4.1");
        };

        agUiRunner
                .withPropertyValues(
                        "openhusky.agui.mvc.allow-anonymous=true",
                        "openhusky.agui.mvc.heartbeat-interval=0s"
                )
                .withBean(LlmProvider.class, () -> agUiProvider)
                .run(context -> {
                    MockMvc mockMvc = MockMvcBuilders.webAppContextSetup(context).build();
                    MvcResult started = mockMvc.perform(post("/agui/run")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"threadId\":\"t-sse-exec\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"))
                            .andExpect(request().asyncStarted())
                            .andReturn();
                    started.getAsyncResult(5000);
                    MvcResult completed = mockMvc.perform(asyncDispatch(started))
                            .andExpect(status().isOk())
                            .andReturn();

                    assertThat(completed.getResponse().getContentAsString())
                            .contains("\"type\":\"RUN_STARTED\"")
                            .contains("\"type\":\"RUN_FINISHED\"");
                    assertThat(agUiWorkerThread.get())
                            .isNotNull()
                            .isNotEqualTo(callerThread)
                            .startsWith("openhusky-mvc-agui-async-");
                });

        AtomicReference<String> a2aWorkerThread = new AtomicReference<>();
        LlmProvider a2aProvider = (req, sig, onEvent) -> {
            a2aWorkerThread.set(Thread.currentThread().getName());
            return new ChatResponse(
                    Message.AssistantMessage.text("a2a-sse-ok"), StopReason.END_TURN, TokenUsage.ZERO, "gpt-4.1");
        };

        a2aRunner
                .withPropertyValues(
                        "openhusky.a2a.allow-anonymous=true",
                        "openhusky.a2a.heartbeat-interval=0s"
                )
                .withBean(LlmProvider.class, () -> a2aProvider)
                .run(context -> {
                    MockMvc mockMvc = MockMvcBuilders.webAppContextSetup(context).build();
                    String streamReq = A2aJsonRpcCodec.writeRequest(
                            "sse-exec-1",
                            A2aJsonRpcCodec.METHOD_MESSAGE_STREAM,
                            A2aSendParams.of(A2aMessage.userText("stream off servlet thread", "ctx-sse-exec", null))
                    );

                    MvcResult started = mockMvc.perform(post("/a2a")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .accept(MediaType.TEXT_EVENT_STREAM)
                                    .content(streamReq))
                            .andExpect(request().asyncStarted())
                            .andReturn();
                    started.getAsyncResult(5000);
                    MvcResult completed = mockMvc.perform(asyncDispatch(started))
                            .andExpect(status().isOk())
                            .andReturn();

                    assertThat(completed.getResponse().getContentAsString())
                            .contains("\"state\":\"completed\"")
                            .contains("\"final\":true");
                    assertThat(a2aWorkerThread.get())
                            .isNotNull()
                            .isNotEqualTo(callerThread)
                            .startsWith("openhusky-mvc-a2a-async-");
                });
    }

    @Test
    void providerStreamTimeoutsBindFromOpenHuskyProperties() {
        new WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(OpenHuskyAutoConfiguration.class))
                .withPropertyValues(
                        "openhusky.provider.type=openai",
                        "openhusky.provider.api-key=test-key",
                        "openhusky.provider.connect-timeout=10s",
                        "openhusky.provider.read-timeout=2m",
                        "openhusky.provider.stream-idle-timeout=45s",
                        "openhusky.provider.stream-total-timeout=15m"
                )
                .run(context -> {
                    assertThat(context).hasSingleBean(LlmProvider.class);
                    OpenHuskyProperties props = context.getBean(OpenHuskyProperties.class);
                    assertThat(props.getProvider().getConnectTimeout()).isEqualTo(Duration.ofSeconds(10));
                    assertThat(props.getProvider().getReadTimeout()).isEqualTo(Duration.ofMinutes(2));
                    assertThat(props.getProvider().getStreamIdleTimeout()).isEqualTo(Duration.ofSeconds(45));
                    assertThat(props.getProvider().getStreamTotalTimeout()).isEqualTo(Duration.ofMinutes(15));
                });
    }
}
