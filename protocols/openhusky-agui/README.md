# `openhusky-agui`

Pure JDK 21 **AG-UI v1.0** (`docs.ag-ui.com`) protocol adapter for `openhusky-core` — zero Spring, zero Jakarta/Javax Servlet API, zero Netty, zero Project Reactor, zero JDBC.

## Features

- **Full AG-UI v1.0 Event Model (`AgUiEvent`, `AgUiEventType`, `JsonPatchOp`)**: Sealed interface covering all 21 AG-UI v1.0 events (`RUN_*`, `STEP_*`, `TEXT_MESSAGE_*`, `REASONING_*`, `TOOL_CALL_*`, `STATE_SNAPSHOT`, `STATE_DELTA` with RFC 6902 + RFC 6901 `~0`/`~1` escaping, `MESSAGES_SNAPSHOT`, and `CUSTOM`).
- **Stateful Bracketing Mapper (`AgUiEventMapper`)**: Translates `openhusky-core` `AgentEvent`s while strictly enforcing AG-UI open/close lifecycle invariants across reasoning, text messages, streaming vs non-streaming tool calls, steps, errors, and `husky:*` custom events.
- **SSE & JSON Codec (`AgUiSseCodec`, `AgUiRunInput`)**: Dedicated `NON_NULL` `ObjectMapper` copy, linear streaming SSE parser reusing `SseReader`, and multimodal `RunAgentInput` decoding (`TextBlock` + `ImageBlock`).
- **Container-Agnostic Execution & HITL (`AgUiRunner`, `AgUiApprovalBroker`)**: Thread-keyed session tracking for mid-run `steer()`, `abort()`, and virtual-thread-friendly `CompletableFuture` approval resolution, plus initial `STATE_SNAPSHOT` emission on resumed threads.
- **Built-in JDK HTTP Adapter (`AgUiJdkHttpHandler`)**: Zero-dependency `com.sun.net.httpserver.HttpHandler` serving `POST` SSE `/run` (or `/` / `""`), `/steer`, `/abort`, `/approve`, CORS `OPTIONS`, `ReentrantLock` frame writes, and client-disconnect `AbortSignal` propagation.

## Quickstart

```java
AgUiApprovalBroker approvalBroker = new AgUiApprovalBroker();
AgentRuntime runtime = AgentRuntime.builder()
        .provider(provider)
        .model(model)
        .approvalHandler(approvalBroker)
        .build();

AgUiRunner runner = AgUiRunner.builder(runtime)
        .approvalBroker(approvalBroker)
        .build();

HttpServer server = HttpServer.create(new InetSocketAddress(8080), 0);
server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
server.createContext("/ag-ui", AgUiJdkHttpHandler.of(runner));
server.start();
```

## Testing

```bash
./mvnw -B -ntp test -pl protocols/openhusky-agui
```

## RFC-033 可恢复交互

已认证用户用 `GET /turns/{turnId}/interaction` 获取待办，用 `POST /turns/{turnId}/interaction/answer` 提交 `{"interactionId":"…","requestId":"…","answer":{"order":"B"}}`。使用表单实际字段名，重试复用同一请求 ID。匿名返回 401，无权或不存在返回 404。外部结果仅允许宿主通过受信服务身份回填。详见[接入、验证与回滚指南](../../docs/guides/rfc-033-interactions-verification.md)。
