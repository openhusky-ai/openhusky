# 测试、异常体系与故障排查

本手册提供 OpenHusky 的离线单元测试策略、Spring Boot 集成测试范式、全模块异常层次参考以及常见工程故障排查方案。

---

## 1. 零 API Key 确定性离线单元测试

`LlmProvider` 是一个标准的 `@FunctionalInterface`（仅含 `ChatResponse stream(ChatRequest, AbortSignal, Consumer<StreamEvent>)`）。在 JUnit 5 中，只需编写脚本化 `LlmProvider` 即可在纯内存、无网络、毫秒级耗时下确定性验证工具循环、并发批调度、HITL 审批、实时 `steer` 与上下文压缩逻辑。

```java
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.StreamEvent;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.tool.Principal;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

class OrderAgentTest {

    @Test
    void executesToolLoopAndApprovalDeterministically() {
        AtomicInteger step = new AtomicInteger(0);
        LlmProvider scripted = (req, signal, onEvent) -> {
            if (step.getAndIncrement() == 0) {
                var call = new ContentBlock.ToolCallBlock("tc-1", "refund_order", "{\"orderId\":\"#1042\",\"reason\":\"damaged\"}");
                var msg = new Message.AssistantMessage(List.of(call), StopReason.TOOL_USE, TokenUsage.ZERO, Map.of());
                return new ChatResponse(msg, StopReason.TOOL_USE, TokenUsage.ZERO, req.model().id());
            }
            String reply = "订单 #1042 退款已人工审批并处理完成。";
            onEvent.accept(new StreamEvent.TextDelta(reply));
            return new ChatResponse(Message.AssistantMessage.text(reply), StopReason.END_TURN, TokenUsage.ZERO, req.model().id());
        };

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(scripted)
                .model(ModelSpec.custom("mock-model", 128_000, 4_096))
                .toolsFrom(new OrderTools())
                .permissionPolicy(PermissionPolicy.failClosed()
                        .requireApproval("refund_order")
                        .build())
                .approvalHandler((req, signal) -> ApprovalDecision.approveOnce())
                .build()) {

            AgentSession session = runtime.openSession("test-order-1042", Principal.of("u-1", "tenant-a"));
            RunResult result = session.prompt("请退掉损坏的订单 #1042");

            assertEquals("订单 #1042 退款已人工审批并处理完成。", result.finalText());
            assertEquals(2, result.stepsExecuted());
        }
    }
}
```

### 基于真实生产轨迹的零副作用回放与 `pass@k` 评测（`openhusky-eval`）

对于线上复杂对话的回归验证，推荐引入 `dev.openhusky:openhusky-eval`（RFC-017）：使用 `TrajectoryRecorder` 录制默认脱敏的 JSONL Cassette，通过 `ReplayToolInterceptor` + `ReplayLlmProvider` 100% 离线零副作用回放，并结合 `FaultInjector` 与零 JUnit 依赖的 `EvalRunner` / `TrajectoryAssertions` 评估 `pass@k` 与 `pass^k` 稳定性。详见[轨迹录制、回放与评测](/zh/integrations/eval)。

### 覆盖复杂场景的测试技巧

- **验证 `steer()` 跳过未执行工具**：在脚本化 Provider 首次调用的 `SEQUENTIAL` 工具内部调用 `session.steer("新指令")`，`ToolBatchExecutor` 会跳过队列中下一个工具并合成跳过结果，在下一推理步检查 `req.messages()` 即可断言纠偏消息已注入。
- **验证上下文压缩与紧急溢出恢复**：在脚本化 Provider 第 1 步抛出 `new ContextOverflowException("context limit exceeded")` 并记录入参长度，`AgentLoop` 会自动触发 `CompactionMode.EMERGENCY` 压缩并在第 2 步重放精简后的消息列表。

---

## 2. Spring Boot 自动装配与 MVC SSE 测试

在 Spring Boot 3.4+ 中，可结合 `ApplicationContextRunner`、`WebApplicationContextRunner` 与 `MockMvc` 异步调度验证自动装配、AOP 代理透传与默认拒绝的 MVC 控制器行为。

### 测试自动装配与 CGLIB AOP 代理（`ApplicationContextRunner`）

```java
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.spring.OpenHuskyAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(OpenHuskyAutoConfiguration.class));

@Test
void autoConfiguresRuntimeWithProxiedOpenHuskyTools() {
    LlmProvider scripted = (req, sig, onEvent) -> new ChatResponse(
            Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, "gpt-4.1");

    contextRunner
            .withPropertyValues("openhusky.permissions.mode=ALLOW_ALL")
            .withBean(LlmProvider.class, () -> scripted)
            .withUserConfiguration(AopToolsTestConfig.class) // 包含 @EnableAspectJAutoProxy 与 @OpenHuskyTools
            .run(context -> {
                AgentRuntime runtime = context.getBean(AgentRuntime.class);
                assertThat(runtime.tools()).containsKey("refund_order");
            });
}
```

### 测试 AG-UI Spring MVC `SseEmitter` 异步流（`WebApplicationContextRunner` + `MockMvc`）

使用 `MockMvc` 测试返回 `SseEmitter` 的 `/agui/run` 接口时，需先校验 `request().asyncStarted()`，再通过 `mockMvc.perform(asyncDispatch(mvcResult))` 消费流式响应：

```java
MvcResult asyncResult = mockMvc.perform(post("/agui/run")
                .contentType(MediaType.APPLICATION_JSON)
                .header("X-User-Id", "alice")
                .content("""
                        {"threadId":"t-1","messages":[{"role":"user","content":"hello"}]}
                        """))
        .andExpect(request().asyncStarted())
        .andReturn();

mockMvc.perform(asyncDispatch(asyncResult))
        .andExpect(status().isOk())
        .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM));
```

---

## 3. 全模块异常层次参考

下表汇总全部核心模块已验证的受检/非受检异常类型及其重试与 HTTP 映射语义：

### 模型网关异常（`dev.openhusky.ai.error` / `dev.openhusky.ai.provider`）

所有厂商传输异常均继承自 `LlmException`（包含 `providerId()`、`statusCode()`、`isRetryable()`、`responseBody()`）：

| 异常类 | HTTP 触发条件 | `isRetryable()` | `RetryInterceptor` / `FallbackProvider` / `AgentLoop` 行为 |
|---|---|---|---|
| `LlmException` | 根异常基类 | 视子类而定 | `HttpErrorClassifier` 统一标准化映射基类 |
| `RateLimitException` | HTTP `429` | `true` | 携带解析后的 `Optional<Duration> retryAfter()`；触发退避重试与故障转移冷却 |
| `TransientLlmException` | HTTP `408`、`425`、`5xx`、`529` 或网络瞬态错误 | `true` | 触发指数退避重试与故障转移冷却 |
| `AuthException` | HTTP `401`、`403` | `false` | `RetryInterceptor` 不在同一密钥上重试；`FallbackProvider` 会冷却当前路由并尝试备用路由 |
| `InvalidRequestException` | 其他 HTTP `4xx` 参数错误 | `false` | 两者均直接向上抛出，不重试不切换 |
| `ContextOverflowException` | HTTP `400`/`413`/`422` 匹配溢出模式 | `false` | 两者均透传，交由 `AgentLoop` 触发 `CompactionMode.EMERGENCY` 紧急压缩并重放一次 |
| `AbortSignal.AbortedException` | 协作式取消触发 | — | 立即中止所有等待、流读取与子 Agent 委派 |

### 会话、核心运行时与协议异常

| 模块 | 异常类 | 触发原因与处理建议 |
|---|---|---|
| `openhusky-session` | `SessionException` | 会话创建冲突、叶子不匹配、SQLite/IO 读写错误的根异常。 |
| `openhusky-session` | `SessionCorruptionException` | 持久化 JSON/JSONL 格式损坏、缺少必填字段或 `sessionId` 含非法路径字符；`AgUiJdkHttpHandler` / MVC 映射为 `400`。 |
| `openhusky-session` | `SessionFormatException` | 持久化文件或 SQLite `PRAGMA user_version` 高于当前运行时支持版本（Fail-Closed 版本门控）。 |
| `openhusky-session` | `StaleSessionWriteException` | 乐观锁或 Fencing 写入冲突（`appendToLeafIfMatch` / `appendToLeafFenced`），表明会话租约已被其他 Pod 接管。 |
| `openhusky-core` | `SessionAccessDeniedException` | 违反 `SessionAccessPolicy` 跨租户或跨主体访问/检索会话；消息隐去真实归属，HTTP 层映射为 `403 Forbidden`。 |
| `openhusky-core` | `ConcurrentRunException` | `ConcurrentRunPolicy.REJECT` 下命中活跃会话并发冲突，HTTP 层映射为 `409 Conflict`。 |
| `openhusky-core` | `PendingApprovalConflictException` | `PendingApprovalPolicy.REJECT_UNTIL_RESOLVED` 下存在未决挂起审批时拒绝新提问。 |
| `openhusky-core` | `RuntimeShuttingDownException` | 调用 `AgentRuntime.shutdownGracefully(...)` 后拒绝新请求，HTTP 层映射为 `503 Service Unavailable`。 |
| `openhusky-core` | `StructuredOutputException` | `promptStructured(...)` 重试耗尽仍无法通过校验或提前终止；携带 `rawText()` 与 `runResult()`。 |
| `openhusky-agui` | `AgUiAuthException` | `AgUiHttpPrincipalResolver` / `SpringAgUiPrincipalResolver` 鉴权拒绝；通过 `unauthorized(...)`（`401`）或 `forbidden(...)`（`403`）构造。 |
| `openhusky-a2a` | `A2aAuthException` | `A2aHttpPrincipalResolver` / `SpringA2aPrincipalResolver` 鉴权拒绝（`401` / `403`）。 |
| `openhusky-mcp` | `McpException` | MCP 传输、JSON-RPC 或 HTTP 错误；携带 `jsonRpcCode()`、`httpStatus()` 与 `wwwAuthenticate()`。 |
| `openhusky-skills` | `SkillException` | Frontmatter 校验失败、路径穿越（`..`）或二进制资源读取拒绝。 |
| `openhusky-sandbox` | `SandboxException` | 工作区越界、路径非法、文件超限、L2 OS 沙箱不可用或 L4 远端沙箱调用失败。 |
| `openhusky-eval` | `ReplayMissException` | Fail-Closed 工具回放未命中（`ReplayMissPolicy.FAIL_CLOSED_THROW`），携带期望与实际参数结构化 Diff。 |

---

## 4. 常见工程故障排查（Troubleshooting FAQ）

### Q1：`IllegalStateException: Parameter name unavailable for @Tool method ... compile with -parameters`

- **原因**：业务 `@Tool` 方法参数未显式填写 `@ToolParam(name = "...")`，且编译期未向 `javac` 传递 `-parameters` 标志，导致参数名被擦除为 `arg0`。
- **解决方案**：在 Maven `maven-compiler-plugin` 中配置 `<parameters>true</parameters>`（或 Gradle 添加 `-parameters`），或者为每个参数显式注解 `@ToolParam(name = "...")`。

### Q2：`UnsupportedClassVersionError: class file version 61.0`（或 `0.3.0` 的 `65.0`）

- **原因**：OpenHusky 自 `0.3.1+` 起统一以 **JDK 17（Class Version `61.0`）** 编译并兼容 JDK 17 / JDK 21+（`0.3.0` 及更早版本为 JDK 21 / `65.0`），当前运行环境版本低于最低要求。
- **解决方案**：确保运行时与构建环境的 `JAVA_HOME` 至少为 **JDK 17 LTS**（推荐 **JDK 21 LTS** 以自动开启原生虚拟线程）；若此前在 JDK 17 上使用了 `0.3.0`，请升级至 `0.3.1+`。

### Q3：Spring Boot 引入了 `openhusky-agui` 与 `spring-boot-starter-web`，但 `/agui/run` 返回 404

- **原因**：`OpenHuskyAgUiMvcAutoConfiguration` 采用 **默认拒绝**（Fail-Closed）策略：当容器中既不存在 `SpringAgUiPrincipalResolver` Bean，也未显式配置 `openhusky.agui.mvc.allow-anonymous=true` 时，自动装配会主动跳过创建 `OpenHuskyAgUiMvcController`。
- **解决方案**：生产环境请注册一个 `SpringAgUiPrincipalResolver` Bean 提取已鉴权的用户身份；仅在本地内网调试时显式设置 `openhusky.agui.mvc.allow-anonymous=true`。

### Q4：调用 `openSession` 或 `POST /agui/steer` 抛出 `SessionAccessDeniedException`（HTTP 403）

- **原因**：`SessionAccessPolicy` 默认为 `TENANT_ISOLATED`。创建会话时的 `Principal.tenantId()` 与后续请求携带的 `Principal.tenantId()` 不一致（例如 `openSession("s1", Principal.of("u1", "tenant-a"))` 之后用 `Principal.anonymous()` 访问，其默认 `tenantId` 为 `"default"`）。
- **解决方案**：检查认证解析器提取的 `tenantId` 是否与会话创建时一致；若需单用户严格隔离请保持 `PRINCIPAL_ISOLATED`，仅在单租户迁移场景下显式配置 `openhusky.runtime.session-access-policy=UNRESTRICTED`。

### Q5：配置多场景 `AgentRuntime` Bean 后启动报错 `NoUniqueBeanDefinitionException`

- **原因**：容器内注册了多个 `AgentRuntime` Bean，但未在注入点指定 `@Qualifier`，或自动装配的 `OpenHuskyAgUiAutoConfiguration` 期望单一 `AgentRuntime` 候选。
- **解决方案**：在业务注入点添加 `@Qualifier("shopRuntime")`；若同时需要多套 `AgUiRunner`，请在自定义 `@Configuration` 中分别为每个命名 Runtime 手动声明对应的 `AgUiRunner` Bean。

### Q6：`LocalOsSandbox.exec(...)` 抛出 `OS sandbox unavailable (no bwrap or sandbox-exec detected) and fallbackPolicy is FAIL_CLOSED`

- **原因**：运行所在 Linux 容器或宿主未安装 `bubblewrap`（`bwrap`）或未开启用户命名空间权限（常见于最小化 Docker 镜像）。
- **解决方案**：
  - 在宿主或基础镜像安装 `bubblewrap` 并确保容器具备运行权限；
  - 若当前运行环境本身已经是强隔离容器（如 Kubernetes Pod / Docker 容器），可改用 L1 `LocalHostSandbox` 或外层容器调度 `DockerSandbox`，或在明确知晓风险的前提下配置 `FallbackPolicy.ALLOW_HOST_FALLBACK`。

### Q7：长对话触发 `ContextOverflowException` 后是否会自动恢复？

- **行为说明**：`AgentLoop` 在单步捕获 `ContextOverflowException` 时，会自动以 `CompactionMode.EMERGENCY` 触发 `ContextPipeline` 将旧历史压缩为摘要并保留最后至少 1 条边界安全消息后重放一次。若单条输入消息或单次工具返回本身即超出模型 `contextWindow`，则无法继续缩减并会重新抛出该异常。
- **最佳实践**：务必注册 `OutputOffloadToolInterceptor` 防止单次工具返回超大文本占用上下文，并为自定义模型正确设置 `ModelSpec.contextWindow()` 与 `maxOutputTokens()`。
