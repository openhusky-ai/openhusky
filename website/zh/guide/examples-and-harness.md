# 在线演示与 Harness 工作台

OpenHusky 提供两个第一方参考应用（`openhusky-examples` 与 `openhusky-harness`），端到端验证电商导购、多租户企业 SaaS 客服以及编程智能体工作台。

## 统一交互式旗舰 Showcase（`https://demo.openhusky.dev`）

**OpenHusky Unified Showcase**（`OpenHuskyShowcaseApp`）运行在单个纯 JDK 21 虚拟线程 `HttpServer` 之上，无需 Spring、Netty 或独立前端构建步骤。

- **零 API Key 离线剧本模式**：内置确定性模拟 Provider，无需配置任何外部密钥即可完整体验并行工具、状态增量、HITL 审批与 OTel 链路。
- **浏览器内 BYOK 直连大模型**：在设置面板填入你的 OpenAI、Anthropic、Gemini、DeepSeek 或 LiteLLM Key，即可将任意对话无缝切换为真实大模型执行（密钥仅通过请求头透传，绝不落盘）。

### Demo 1：HuskyGear 电商导购 Copilot（`/shop/*`）

集成 10 款真实感 SKU 的互动商店，演示消费级 Agent 体验：
- **并行工具检索**：`search_catalog`、`get_product_reviews` 与 `check_inventory` 在虚拟线程上并发执行，并实时推送 `openhusky:tool_progress`。
- **实时 `STATE_DELTA` 同步**：`highlight_products` 与 `add_to_cart` 通过 `ToolResult.okWithState(...)` 下发增量状态，自动映射为 `/storefront/*` 下的 RFC 6902 Patch。
- **运行中纠偏与中止**：随时通过 `POST /shop/agui/steer` 介入纠偏或 `POST /shop/agui/abort` 取消执行。
- **Fail-Closed HITL 结账审批**：`place_order` 自动挂起并通过 `AgUiApprovalBroker` 等待人工确认（`POST /shop/agui/approve`）。
- **强类型对比矩阵**：`POST /shop/api/compare` 调用 `session.promptStructured(..., ProductComparison.class)` 返回结构化对比。

### Demo 2：多租户企业客服与分诊台（`/support/*`）

共享同一 `InMemorySessionStore` 的双租户企业客服台：
- **租户实时切换**：一键在 **NimbusCloud B2B SaaS**（`Bearer nimbus-cloud:alice`）与 **TrailPeak 户外零售**（`Bearer trail-peak:bob`）之间切换。
- **严格 401 / 403 边界**：`AgUiHttpPrincipalResolver` + `SessionAccessPolicy.TENANT_ISOLATED` 拦截缺失 Token（`401`）与跨租户会话访问（`403`）。
- **渐进式 Skills SOP**：按租户隔离的 `SkillRegistry`（`InMemorySkillSource`）通过 `load_skill` 与 `read_skill_resource` 加载退款与 SLA 手册。
- **跨会话客户记忆旁路**：`CustomerMemorySidecar` 串联 `eventListener`、`systemPromptSupplier` 与 `@Tool`（`remember_customer_fact`）。
- **结构化工单分诊**：`POST /support/api/triage` 调用 `session.promptStructured(..., TicketTriage.class)`。
- **实时 OTel 瀑布流**：内存 `SpanProcessor` 按 `openhusky.tenant.id` 实时过滤并渲染 `invoke_agent` / `chat` / `execute_tool` 耗时瀑布。

### 在本地启动 Showcase

```bash
# 离线演示模式（访问 http://localhost:8080）
./mvnw -B -ntp -pl openhusky-examples -am compile exec:java

# 自定义端口或关闭工具模拟延迟
./mvnw -B -ntp -pl openhusky-examples -am compile exec:java -Dexec.args="--port=9090 --delay-ms=0"
```

设置环境变量 `OPENHUSKY_API_KEY`、`OPENAI_API_KEY`、`ANTHROPIC_API_KEY`、`DEEPSEEK_API_KEY` 或 `GEMINI_API_KEY` 任一一项，后端将自动切换为真实大模型驱动。

---

## 编程智能体工作台（`openhusky-harness`）

`openhusky-harness` 是构建在 OpenHusky 底座之上的官方编程工作台，采用纯 JDK 21 HTTP 守护进程（`HarnessMain` + SQLite FTS5 + AG-UI v1.0）搭配 React 19 + TypeScript + Tailwind CSS UI：

- 沙箱化工作区工具（`LocalOsSandbox` / `LocalHostSandbox` + `SandboxToolkit`）
- `AGENTS.md` 与 `.skills/` 挂载至执行平面
- 只读 `SubagentTool`（`research_subagent`）与可选 `mcp.json` / OAuth 2.1 MCP 桥接
- 4 档 `PermissionPolicy` 实时切换（`read-only`、`approval-required`、`auto-accept-edits`、`full-access`）
- 会话树分叉（`fork`）、时间回溯（`rewind`）、FTS5 全文检索与模型/推理深度切换

```bash
./mvnw -pl openhusky-harness -am test-compile exec:java \
  -Dexec.mainClass="dev.openhusky.harness.HarnessMain" \
  -Dexec.args="--port 3080 --workspace /tmp/openhusky-harness-ws"
```
