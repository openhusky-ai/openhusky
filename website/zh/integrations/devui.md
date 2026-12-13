# 嵌入式 DevUI 工作台（`openhusky-devui`）

`extensions/openhusky-devui` 为任意 OpenHusky 业务 Agent 提供一行启动的**零 Node、零 OTel 采集端、纯 JAR 内嵌可视化调试台**。本地开发可一行 `OpenHuskyDevUi.serve(runtime, 8089)` 启动，Spring Boot 中则以 Fail-Closed 模式挂载至 `/openhusky-ui`。

## 依赖引入

::: code-group

```xml [Maven]
<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>dev.openhusky</groupId>
            <artifactId>openhusky-bom</artifactId>
            <version>0.7.2</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
    </dependencies>
</dependencyManagement>

<dependencies>
    <dependency>
        <groupId>dev.openhusky</groupId>
        <artifactId>openhusky-devui</artifactId>
    </dependency>
</dependencies>
```

```kotlin [Gradle (Kotlin DSL)]
dependencies {
    implementation(platform("dev.openhusky:openhusky-bom:0.7.2"))
    implementation("dev.openhusky:openhusky-devui")
}
```

:::

## 一行启动与多 Agent 装配

```java
import dev.openhusky.devui.OpenHuskyDevUi;

// 默认严格绑定 http://127.0.0.1:8089 并注册 "default" Agent
try (AgentRuntime runtime = buildAgentRuntime();
     OpenHuskyDevUi devUi = OpenHuskyDevUi.serve(runtime, 8089)) {
    System.out.println("DevUI running at " + devUi.baseUrl());
    Thread.currentThread().join();
}
```

同时检视多个 `AgentRuntime`、复用已有 `AgUiRunner` / `AgUiApprovalBroker`，或开启只读巡检模式：

```java
try (OpenHuskyDevUi devUi = OpenHuskyDevUi.builder()
        .agent("triage", triageRuntime)
        .agent("billing", billingRuntime)
        .defaultAgent("triage")
        .host("127.0.0.1")
        .port(8089)
        .readOnly(false)
        .start()) {
    Thread.currentThread().join();
}
```

::: info 审批 Broker 提示
当使用 `ApprovalMode.BLOCKING` 且 `AgentRuntime` 已绑定自定义 `AgUiApprovalBroker` 时，请通过 `.approvalBroker(broker)` 或 `.agent(name, runtime, existingRunner)` 传入同一实例；而 `ApprovalMode.SUSPEND` 无需共享 Broker，可直接配合任意 `SessionStore` 工作。
:::

## 五大内置巡检视图

DevUI 基于 JDK `com.sun.net.httpserver`（`DevUiJdkHttpServer`）运行，直接从 `SessionStore` 与 AG-UI 实时流重建全部调试数据——**无需搭建 OTel Collector、Docker Compose 或前端构建**：

| 巡检视图 | 展示内容 |
| :--- | :--- |
| **1. 瀑布流 Trace 甘特图** | 按步还原 LLM 调用耗时、工具执行条形图、Eager vs. 串行时序、Token 明细与错误标注。 |
| **2. 逐步状态 Diff** | 逐轮展示各命名空间（`/plan`、`/cart`、`/billing` 等）的 `StatePatchEntry` 变更前后对比，包含 `null` 键删除标记。 |
| **3. 压缩与分支树** | 可视化呈现会话节点树与 `CompactionEntry` 检查点，支持一键 **`rewindTo`** 或 **`fork`** 测试不同分支提示词。 |
| **4. Handoff 交接时间线** | 按时间轴展示同会话 `ProfileChangeEntry` 切换（如 `triage` → `billing`）及交接原因。 |
| **5. 统一 HITL 审批队列** | 实时弹出待审批工具与入参 JSON，支持在线改写参数并批准（`approveOnce`、`approveForSession`）或拒绝（同时兼容 `BLOCKING` 与 `SUSPEND`）。 |

## 一键导出 `EvalSet` 与 Cassette（`DevUiEvalExporter`）

当类路径包含 `openhusky-eval`（`<optional>true</optional>` 桥接位于 `DevUiEvalExporter`）时，DevUI 自动激活以下导出端点（未引入 `openhusky-eval` 时优雅返回 HTTP `501`）：

- `GET /api/agents/{agent}/sessions/{sessionId}/export/evalset` — 导出可直接交给 CI `EvalSetRunner` 运行的声明式 `EvalSet` JSON。
- `GET /api/agents/{agent}/sessions/{sessionId}/export/cassette` — 导出用于确定性离线回放的 `TrajectoryCassette` JSONL 文件。

无需手写测试夹具，即可打通 **开发调试 → 视图巡检 → 一键导出 → CI 回归门禁** 闭环。

## Fail-Closed 安全默认项与 Spring Boot 挂载（`/openhusky-ui`）

DevUI 从设计上保证即使误部署到生产环境也不会匿名暴露 Agent 内部状态：

1. **Spring Boot 默认关闭**：`openhusky.devui.enabled` 默认为 `false`。
2. **默认仅限回环地址**：独立版 `OpenHuskyDevUi` 拒绝绑定非 `127.0.0.1` 地址（除非显式设置 `.allowRemote(true)` 或 `.principalResolver(...)`）；Spring Boot 默认拦截非回环请求及代理转发请求（`X-Forwarded-For`）并返回 **HTTP `403`**（除非设置 `openhusky.devui.allow-remote=true`）。
3. **远程访问强制鉴权**：开启 `allow-remote: true` 时若未提供 `SpringDevUiPrincipalResolver` Bean，Spring Boot **直接阻断启动**（除非显式确认 `allow-anonymous-remote: true`）。
4. **可选只读巡检模式**：设置 `openhusky.devui.read-only: true` 后，所有写操作路由（运行、纠偏、中止、审批、回退、分叉、压缩、删除）全部返回 **HTTP `403`**。

```yaml
# application-dev.yml
openhusky:
  devui:
    enabled: true
    path: /openhusky-ui
    allow-remote: false
    read-only: false
```

## 下一步

- [离线回放与评测](/zh/integrations/eval) — 将 DevUI 导出的会话转化为确定性 CI 回归门禁。
- [检查点、回放与分支](/zh/durable/checkpoints) — 深入了解 DevUI 会话树背后的数据结构。
- [示例项目与 Harness 工作台](/zh/manual/examples-and-harness) — 离线运行 `DevUiAndEvalLoopExample` 完整体验调试→导出→评测闭环。
- [Spring Boot 配置参考](/zh/reference/configuration) — 查看 `openhusky.devui.*` 全部配置项。
