---
layout: home

hero:
  name: OpenHusky
  text: 面向 Java 的生产级 Agent Harness 与可嵌入运行时
  tagline: 零框架 Java 17+ 微内核（JDK 21+ 自动启用原生虚拟线程），专为高并发 C 端应用、电商导购/商家助手、编程工作台与企业级 ToB 自动化而生——流式提前执行与零额外轮次展示工具、纯 JDBC Fencing 多 Pod 集群、零密钥挂起式 HITL、L0–L4 沙箱、AG-UI/A2A/MCP/Skills 及零副作用回放与 RL 评测闭环。
  image:
    src: /logo.svg
    alt: OpenHusky 徽标
  actions:
    - theme: brand
      text: 快速开始
      link: /zh/guide/getting-started
    - theme: alt
      text: 为什么选择 OpenHusky
      link: /zh/guide/what-is-openhusky
    - theme: alt
      text: 集群与协议扩展
      link: /zh/integrations/cluster
    - theme: alt
      text: 在线演示 ↗
      link: https://demo.openhusky.dev

features:
  - icon: ⚡
    title: 零框架微内核与零额外轮次展示工具
    details: Java 17+ AgentLoop（JDK 21+ 自动原生虚拟线程），核心零 Spring / Reactor / Netty / JPA（13 套 ArchUnit 守卫）。流式 eagerToolExecution(true) 降低尾延迟，endsTurnOnSuccess() 展示型工具落盘 ToolMessage 后直接 END_TURN，省去整轮 LLM 往返。
  - icon: ☸️
    title: 无状态多 Pod Fencing 集群与严格取消边界
    details: 基于纯 JDBC PostgreSQL / MySQL 无额外中间件部署：单调 Fencing 租约杜绝脑裂覆写，持久化跨 Pod steer()/followUp()/abort()，配合请求级联 AbortSignal、三阶段 CancelTiming 与 SIGTERM 优雅排空守住恢复边界。
  - icon: 🌳
    title: 双轨 UI（AG-UI details + STATE_DELTA）与会话树
    details: 模型仅决策轻量 ID，服务端校验归属并回填权威事实至 ToolResult.details（不耗模型 Token、刷新由 MESSAGES_SNAPSHOT 原位还原），全局工作区经 RFC 6902 STATE_DELTA 同步，底层由只追加会话树支撑 fork、rewindTo 与切点安全压缩。
  - icon: 🛡️
    title: Fail-Closed 安全、多租户与跨 Pod 挂起式 HITL
    details: 工具执行默认拒绝；高风险写操作通过 ApprovalMode.SUSPEND 零密钥持久化挂起，立即释放虚拟线程与租约，支持审批改写参数并在数小时后于任意 Pod 恢复，端到端落实 TENANT_ISOLATED 租户隔离。
  - icon: 🔌
    title: 全栈开放协议矩阵与 L0–L4 执行沙箱
    details: 原生可续传 Last-Event-ID AG-UI v1.0 SSE、Agent2Agent（A2A）客户端与服务端、MCP 2025-11-25（Stdio / Streamable HTTP + OAuth 2.1 PKCE）、渐进式 agentskills.io 与 Prompt Caching，以及厂商中立 L0–L4 沙箱（含 InstaBox Firecracker 适配器）。
  - icon: 🧪
    title: 细粒度观测、零副作用离线回放与 RL 评测闭环
    details: 独立统计 TTFT / 生成 / 审批等待 / 工具执行 / 取消清理延迟 + OTel GenAI 2025–2026 追踪；openhusky-eval 提供脱敏 JSONL 轨迹、Fail-Closed 零副作用离线回放、混沌 FaultInjector、ATIF v1.2 / OpenAI RL 导出与 pass@k / pass^k 评测。
---

<HomeCodeShowcase lang="zh" />

<ArchitectureDiagram lang="zh" />

<HomeShowcase lang="zh" />
