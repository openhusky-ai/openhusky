# AG-UI 流式协议

`openhusky-agui` 完整实现 **AG-UI v1.0**（Agent-User Interaction Protocol）前后端双向流式协议，且保持纯 JDK 零 Servlet 依赖。无论是接入 CopilotKit、自研 React/Vue 聊天界面，还是移动端 SSE 客户端，你都可以直接通过标准事件流推送文本增量、工具调用、状态补丁、人工审批与引用溯源。

## 依赖引入

```xml
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-agui</artifactId>
</dependency>
```

## 核心组件与 HTTP 端点

- **`AgUiRunner`**：连接 `AgentRuntime` 与 AG-UI 事件流的无状态执行器，内置 `EventStreamLog` 持久化序列号分配、并发控制与 `AgUiApprovalBroker` 桥接。
- **`AgUiJdkHttpHandler`**：基于 JDK 内置 `com.sun.net.httpserver` 的零框架处理器；在 Spring Boot 中则由 `openhusky-spring-boot-starter` 自动装配标准 Spring MVC 控制器（支持单 Agent `/agui/*` 及多 Agent `/agui/{agent}/*`）。

| 端点 | 方法 | 用途 |
| :--- | :--- | :--- |
| `/agui/run` | `POST` | 启动或续跑会话，返回 `text/event-stream` SSE 事件流 |
| `/agui/runs/{runId}/events` | `GET` | 配合 `Last-Event-ID` 断线重连与跨 Pod 追尾事件流 |
| `/agui/threads/{threadId}/status` | `GET` | 查询当前线程运行态、挂起审批信息与投影状态 |
| `/agui/steer` | `POST` | 运行中实时纠偏 |
| `/agui/follow-up` | `POST` | 追加队列追问 |
| `/agui/abort` | `POST` | 优雅中止正在执行的 Run |
| `/agui/approve` | `POST` | 提交审批决策（`APPROVE_ONCE` / `APPROVE_SESSION` / `REJECT` 及参数改写），在 `SUSPEND` 模式下自动返回续跑 SSE 流 |

## 快速托管（纯 JDK）

```java
import com.sun.net.httpserver.HttpServer;
import dev.openhusky.agui.AgUiJdkHttpHandler;
import dev.openhusky.agui.AgUiRunner;
import dev.openhusky.ai.util.HuskyExecutors;

import java.net.InetSocketAddress;

AgUiRunner runner = AgUiRunner.builder(runtime)
        .eventStreamLog(eventStreamLog) // 单机用 InMemoryEventStreamLog，集群用 JdbcEventStreamLog
        .build();

AgUiJdkHttpHandler handler = AgUiJdkHttpHandler.builder(runner)
        .principalResolver(exchange -> resolvePrincipalFromJwt(exchange))
        .build();

HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 8080), 0);
server.setExecutor(HuskyExecutors.newVirtualOrCachedExecutor("agui-http-"));
server.createContext("/agui", handler);
server.start();
```

## 断线重连：`Last-Event-ID` 断点续传

移动端切后台或代理超时断连是常态。通过 `AgUiRunner.runSequenced(...)` 与 `EventStreamLog`（内存或 `JdbcEventStreamLog`）：

1. 每条下发给客户端的 SSE 事件均带有单调递增的 `id: <seq>`。
2. 客户端重连时只需请求 `GET /agui/runs/{runId}/events` 并携带 `Last-Event-ID: <lastSeq>`（或通过 `afterSeq` 查询参数）。
3. 任意 Pod 上的 `AgUiRunStreamTailer` 自动从断点之后补发漏掉的事件并平滑衔接实时流，直到 `RUN_FINISHED` 或 `RUN_ERROR`。

## 0.7.1 协议映射与治理特性

### 标准事件与 OpenHusky 扩展自定义事件

`AgUiEventMapper` 自动将内核 `AgentEvent` 映射为标准 AG-UI 事件与强语义 `CUSTOM` 事件：

| 场景 | AG-UI 事件类型 | 说明 |
| :--- | :--- | :--- |
| 文本流与思考流 | `TEXT_MESSAGE_*` / `REASONING_*` | 支持标准文本与深度思考通道分离 |
| 工具调用与结果 | `TOOL_CALL_START/ARGS/END/RESULT` | 结果详情自动携带结构化 `Citation` 列表（来自 `KnowledgeToolkit`） |
| 任务计划与状态同步 | `STATE_SNAPSHOT` / `STATE_DELTA` | `PlanToolkit` 写入 `StatePatchEntry("plan")` 自动生成 JSON Patch (`STATE_DELTA`) 实时刷新进度条 |
| 同会话专家交接 | `CUSTOM` (`openhusky:agent_handoff`) | 携带 `fromProfileId`、`toProfileId`、`reason`、`handoffCount` |
| 输入/输出安全护栏 | `CUSTOM` (`openhusky:guardrail_triggered`) | 携带 `direction`、`guardrailName`、`code`、`action` |
| 租户配额超限 | `CUSTOM` (`openhusky:quota_exceeded`) + HTTP `429` | 准入期超限直接返回 **HTTP `429 Too Many Requests`**（含 `Retry-After`）；步间超限优雅发出事件并结束 |
| 人工审批与唤醒 | `openhusky:approval_requested/resolved`、`openhusky:background_task_updated`、`openhusky:schedule_updated` | 完整覆盖挂起审批、后台子代理与定时唤醒状态 |

### 关键 HTTP 状态码映射

- **`401 / 403`**：`AgUiAuthException` 或 `SessionAccessDeniedException`（跨租户访问拦截）。
- **`409`**：同一会话并发冲突（`ConcurrentRunPolicy.REJECT`）或审批状态冲突。
- **`413`**：请求体超过 `maxRequestBodyBytes`（默认 4 MiB）。
- **`429`**：`QuotaExceededException`，自动附加 `Retry-After` 头。

## 下一步

- [嵌入式 DevUI](/zh/integrations/devui) — 直接基于 AG-UI 协议构建的零配置本地调试台
- [多 Pod JDBC 集群](/zh/integrations/cluster) — 使用 `JdbcEventStreamLog` 实现跨 Pod 的 SSE 断点续传
- [Spring Boot 集成手册](/zh/manual/spring-boot-integration) — 通过 `openhusky.agui.mvc.*` 零代码暴露生产级 AG-UI 端点
