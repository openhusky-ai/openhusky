# 嵌入式 DevUI

`openhusky-devui` 为任意 OpenHusky 业务 Agent 提供一行启动的**零外部依赖可视化开发工作台**。它打包在纯 JAR 中（默认构建零 Node / pnpm 依赖），基于 JDK 内置 HTTP 服务与 AG-UI 协议运行，让你无需部署 OTel 后端、数据库后台或前端工程即可深度调试生产 Agent。

## 依赖引入

```xml
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-devui</artifactId>
</dependency>
```

::: tip 可选评测导出联动
当类路径同时存在 `openhusky-eval`（`<optional>true</optional>`）时，DevUI 自动激活一键导出 **EvalSet JSON** 与 **TrajectoryCassette** 功能；未引入时其余调试能力完整可用。
:::

## 一行启动与多 Agent 装配

### 单 Agent 极速启动

```java
import dev.openhusky.devui.OpenHuskyDevUi;

try (OpenHuskyDevUi devUi = OpenHuskyDevUi.serve(runtime, 8089)) {
    System.out.println("打开浏览器访问: " + devUi.baseUrl()); // http://127.0.0.1:8089
    Thread.currentThread().join();
}
```

### 多 Agent 注册与定制

```java
try (OpenHuskyDevUi devUi = OpenHuskyDevUi.builder()
        .agent("triage", triageRuntime)
        .agent("billing", billingRuntime)
        .defaultAgent("triage")
        .port(8089)
        .build()) {
    System.out.println("多 Agent DevUI: " + devUi.baseUrl());
    Thread.currentThread().join();
}
```

::: info 审批 Broker 提示
当使用 `ApprovalMode.BLOCKING` 且 `AgentRuntime` 已绑定自定义 `AgUiApprovalBroker` 时，请通过 `.approvalBroker(broker)` 或 `.agent(name, runtime, existingRunner)` 传入同一实例；而使用 `ApprovalMode.SUSPEND` 时无需共享 Broker，直接支持任何 `SessionStore`。
:::

## 核心调试能力

- **多 Agent 即时切换**：左侧自由切换已注册的任意业务 Agent，实时流式对话与 Steer / Follow-up / Abort 控制。
- **零 OTel 瀑布流 Trace**：直接从会话与事件流重建每步 `LLM Call`、`Tool Execution`、审批等待与 Handoff 的甘特时间轴，显示精确耗时与 Token 明细。
- **逐步状态 Diff 与 Plan 视图**：逐个检查每个步骤写入的 `StatePatchEntry` 变更前后对比，自动高亮 `PlanToolkit` 步骤进度。
- **会话树操作（Compaction / Fork / Rewind）**：在界面上直接触发上下文压缩、从任意历史节点分叉（Fork）新会话或回退（Rewind）重跑。
- **统一 HITL 审批面板**：实时弹出待审批工具与入参 JSON，支持批准、拒绝及审批参数改写。
- **一键导出评测资产**：点击导出即可把当前调试会话转为声明式 `EvalSet` JSON（`GET /api/agents/{agent}/sessions/{id}/export/evalset`）或回放 Cassette，无缝衔接到 CI 回归套件。

## Spring Boot 集成与 Fail-Closed 安全默认项

在 Spring Boot 应用中引入 `openhusky-devui` 后，Starter **默认完全关闭** DevUI 自动装配，确保绝不会意外把调试台暴露到生产公网：

```yaml
# 仅在 local / dev profile 中显式开启
openhusky:
  devui:
    enabled: true            # 默认 false（Fail-Closed）
    path: /openhusky-ui      # 挂载在 Spring MVC DispatcherServlet 下
    allow-remote: false      # 默认拒绝非 127.0.0.1 / 经代理转发的请求（返回 403）
    read-only: false         # 设为 true 可禁用一切写操作路由，仅作只读会话巡检
```

若确需在受控内网远程访问，除了显式设置 `allow-remote: true` 外，还必须注册 `SpringDevUiPrincipalResolver` 完成身份鉴权（否则应用拒绝启动，除非再显式开启 `allow-anonymous-remote: true`）。

## 下一步

- [离线回放与评测](/zh/integrations/eval) — 将 DevUI 导出的 `EvalSet` 接入自动化 CI 回归门禁
- [示例项目与 Harness 工作台](/zh/manual/examples-and-harness) — 一键运行 `DevUiAndEvalLoopExample` 完整体验“调试→导出→评测→Diff”闭环
