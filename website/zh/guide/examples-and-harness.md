# 参考应用：Showcase 与 Harness 工作台

OpenHusky 仓库包含两个端到端参考应用模块——`openhusky-examples`（统一交互式双场景 Showcase，部署于 [demo.openhusky.dev](https://demo.openhusky.dev)）与 `openhusky-harness`（独立编程智能体工作台）——用于验证真实业务流与全部运行时原语的集成效果。

---

## 1. 统一交互式 Showcase（`openhusky-examples`）

`OpenHuskyShowcaseApp` 构建于单个标准 JDK 17+ `com.sun.net.httpserver.HttpServer`（JDK 21+ 自动启用虚拟线程）之上，同时托管两个完整业务演示场景与静态前端资源，零 Spring、零 Netty、零前端打包依赖。

### 核心运行特性

- **零密钥离线剧本模式**：未设置任何模型 API Key 时，自动加载确定性模拟 `LlmProvider`，可完整验证并发工具调度、`STATE_DELTA` 状态同步、运行中纠偏、HITL 审批与 OTel 链路瀑布。
- **环境变量与 BYOK 实时直连**：当配置了环境变量密钥或在页面设置中填入 BYOK（Bring Your Own Key）凭证后，请求自动切换为真实大模型驱动；BYOK 密钥仅通过请求头 `X-OpenHusky-Api-Key` 透传并经过日志脱敏保护（`SecretRedactingLlmProvider`），绝不落盘。

### 场景一：HuskyGear 电商导购 Copilot（`/shop/*`）

- **并发检索与实时进度**：同时调用 `PARALLEL_SAFE` 工具检索 10 款户外商品 SKU、库存与评价，并通过 `ToolContext.emitProgress(...)` 推送 `openhusky:tool_progress` 事件。
- **实时共享状态增量**：高亮推荐商品与更新购物车通过 `ToolResult.okWithState(text, "storefront", delta)` 持久化 `StatePatchEntry` 并广播 RFC 6902 `STATE_DELTA`。
- **运行中控制与 HITL 结账审批**：前端支持通过 `/shop/agui/steer` 实时调整预算/品类条件，或通过 `/shop/agui/abort` 中止运行；高风险下单工具触发 `AgUiApprovalBroker` 挂起等待人工通过 `/shop/agui/approve` 确认。
- **结构化对比矩阵**：`/shop/api/compare` 端点调用 `session.promptStructured(..., ProductComparison.class)` 返回强类型结构化对比结果。

### 场景二：多租户企业客服与分诊台（`/support/*`）

- **双租户实时隔离切换**：共享同一 `InMemorySessionStore`，支持在 **NimbusCloud B2B SaaS**（`nimbus-cloud`）与 **TrailPeak 户外零售**（`trail-peak`）之间切换。
- **HTTP `401` / `403` 强制校验**：`AgUiHttpPrincipalResolver` 校验请求身份并结合 `SessionAccessPolicy.TENANT_ISOLATED` 拦截缺失凭证（`401`）与跨租户会话访问（`403`）。
- **租户隔离的渐进式 Skills**：使用 `InMemorySkillSource` 为不同租户隔离加载退款政策与 SLA 排障指南，由 `load_skill` 与 `read_skill_resource` 按需披露。
- **跨会话客户记忆旁路**：`CustomerMemorySidecar` 串联 `eventListener`、`systemPromptSupplier` 与 `@Tool`（`remember_customer_fact`）。
- **结构化工单分诊与实时 OTel 瀑布**：`/support/api/triage` 使用 `promptStructured` 生成结构化分诊结论；内存 `InMemoryOtelCollector` 按 `openhusky.tenant.id` 实时渲染 `invoke_agent` / `chat` / `execute_tool` 耗时瀑布流。

### 本地启动与 CLI 参数

```bash
# 默认离线演示模式（监听 127.0.0.1:8080）
./mvnw -B -ntp -pl openhusky-examples -am compile exec:java

# 指定端口、工具模拟延迟或强制启用离线模拟模式
./mvnw -B -ntp -pl openhusky-examples -am compile exec:java \
  -Dexec.args="--port=9090 --delay-ms=0 --mock"
```

支持的 CLI 参数与环境变量（源码 `OpenHuskyShowcaseApp.java` / `DemoProviderFactory.java`）：

| 参数 / 环境变量 | 默认值 | 说明 |
|---|---|---|
| `--port` / `--port=<n>` | `8080` | HTTP 服务监听端口。 |
| `--delay-ms` / `--delay-ms=<ms>` | `550` | 模拟工具执行延迟（毫秒）。 |
| `--mock` | `false` | 强制使用离线模拟模式，忽略环境变量中的 API Key。 |
| `OPENHUSKY_API_KEY` | — | 优先识别的通用 API Key（配合 `OPENHUSKY_PROVIDER`、`OPENHUSKY_MODEL`、`OPENHUSKY_BASE_URL`）。 |
| `OPENAI_API_KEY` / `ANTHROPIC_API_KEY` / `DEEPSEEK_API_KEY` / `GEMINI_API_KEY` | — | 按厂商自动启用对应在线模型（及可选的 `*_BASE_URL`、`*_MODEL`）。 |

---

## 2. 编程智能体工作台（`openhusky-harness`）

`openhusky-harness`（`dev.openhusky:openhusky-harness:0.6.0`）是构建在 OpenHusky 全套运行时与扩展模块之上的编程智能体工作台，后端为基于标准 JDK 17+（JDK 21+ 自动虚拟线程）的 HTTP 守护进程（`HarnessMain` / `HarnessServer`），内置 SQLite WAL + FTS5 持久化、AG-UI v1.0 流式服务以及预编译前端静态界面：

- **沙箱化工作区工具**：集成 `LocalHostSandbox` 或 `--os-sandbox` 启用的 `LocalOsSandbox`（Linux `bwrap` / macOS Seatbelt），暴露 `SandboxToolkit` 全部 6 项文件与命令原语。
- **上下文工程与技能**：通过 `InstructionLoader` 加载工作区层级 `AGENTS.md`，并将 `.skills/` 挂载至执行平面供 `SkillToolkit` 与脚本执行协同使用。
- **只读调研子 Agent 与 MCP 桥接**：内置 `research_subagent`（`SubagentTool`），支持加载 `mcp.json`（含 OAuth 2.1 PKCE 流程）。
- **四档权限预设切换**：支持 `read-only`、`approval-required`、`auto-accept-edits`、`full-access` 实时切换。
- **会话树操作与全文检索**：完整支持 `fork`、`rewindTo`、SQLite FTS5 搜索以及运行期模型/推理深度切换。

### 本地启动与 CLI / 环境变量配置

```bash
./mvnw -B -ntp -pl openhusky-harness -am test-compile exec:java \
  -Dexec.mainClass="dev.openhusky.harness.HarnessMain" \
  -Dexec.args="--port 3080 --workspace /tmp/openhusky-harness-ws --os-sandbox"
```

支持的 CLI 参数与对应环境变量（源码 `HarnessConfig.java`）：

| CLI 参数 | 环境变量 | 默认值 | 说明 |
|---|---|---|---|
| `--host` | `OPENHUSKY_HARNESS_HOST` | `127.0.0.1` | 绑定监听主机地址。 |
| `--port` | `OPENHUSKY_HARNESS_PORT` | `3080` | 监听端口（`0`–`65535`）。 |
| `--workspace` | `OPENHUSKY_HARNESS_WORKSPACE` | 临时目录 | 目标工作区根目录路径。 |
| `--db` | `OPENHUSKY_HARNESS_DB` | `<workspace>/.openhusky/studio.db` | SQLite 会话数据库文件路径。 |
| `--skills-dir` | `OPENHUSKY_HARNESS_SKILLS_DIR` | 空（支持逗号分隔多路径） | 追加加载的技能目录路径。 |
| `--mcp-config` | `OPENHUSKY_HARNESS_MCP_CONFIG` | `null` | `mcp.json` 配置文件路径。 |
| `--web-dir` | `OPENHUSKY_HARNESS_WEB_DIR` | `null`（使用内置静态资源） | 覆盖前端静态资源目录。 |
| `--os-sandbox` | `OPENHUSKY_HARNESS_OS_SANDBOX` | `false` | 启用 L2 OS 级沙箱（`bwrap` / Seatbelt）。 |
| `--config-mode` / `--readonly-config` | `OPENHUSKY_HARNESS_CONFIG_MODE` | `EDITABLE` | 配置模式：`EDITABLE` 或 `READONLY`（只读锁定配置）。 |
| `--settings-file` | `OPENHUSKY_HARNESS_SETTINGS_FILE` | `<workspace>/.openhusky/studio-settings.json` | 持久化工作台设置文件路径。 |
