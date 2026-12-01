---
layout: home

hero:
  name: OpenHusky
  text: 面向 Java 的持久化、可嵌入 Agent 运行时基座
  tagline: 兼容 Java 17+（JDK 21+ 自动启用原生虚拟线程）的轻量 Agent 微内核、多厂商流式模型网关、事件溯源会话树、运行中实时纠偏、默认拒绝（Fail-Closed）权限审批，以及开放协议适配（AG-UI、MCP、Skills、沙箱、OTel）。
  image:
    src: /logo.svg
    alt: OpenHusky 徽标
  actions:
    - theme: brand
      text: 快速开始
      link: /zh/guide/getting-started
    - theme: alt
      text: 协议与扩展
      link: /zh/integrations/ag-ui
    - theme: alt
      text: 参考手册
      link: /zh/reference/api-core
    - theme: alt
      text: 在线演示 ↗
      link: https://demo.openhusky.dev

features:
  - icon: ⚡
    title: Agent 运行时微内核与并发 @Tool
    details: 兼容 Java 17+（JDK 21+ 自动启用原生虚拟线程）的轻量 AgentLoop，零 Spring 与零 Reactor 强制依赖。声明式 @Tool 扫描支持 PARALLEL_SAFE 工具并发调度与 SEQUENTIAL 工具串行隔离。
  - icon: 🌳
    title: 事件溯源会话树
    details: 只追加会话树原生支持 fork 分叉、时间回溯 rewindTo、保留 null 语义的状态增量补丁与切点安全上下文压缩；SessionStore SPI 内置内存、JSONL 与 SQLite WAL + FTS5。
  - icon: 🎛️
    title: 运行中实时纠偏与后续指令队列
    details: 双队列控制模型支持在工具执行边界通过 steer() 实时纠偏、followUp() 排队追问、会话中途无损切换模型与推理深度，并通过联动 AbortSignal 实现协作式取消。
  - icon: 🛡️
    title: 默认拒绝（Fail-Closed）审批与多租户隔离
    details: 工具调用默认拒绝，需显式白名单或通过 ApprovalDecision.Handler 进行人工审批（HITL）。TENANT_ISOLATED 与 PRINCIPAL_ISOLATED 策略端到端贯穿运行时与 HTTP 鉴权边界。
  - icon: 🔌
    title: 开放协议与技能规范（AG-UI、MCP、Skills）
    details: 原生支持 AG-UI v1.0 SSE 流式协议与 RFC 6902 STATE_DELTA 同步、MCP 2025-11-25 客户端（Stdio 与 Streamable HTTP + OAuth 2.1 PKCE）以及渐进式 agentskills.io 与 AGENTS.md 加载。
  - icon: 🧱
    title: 沙箱执行层与 OTel GenAI 可观测性
    details: 通过 AgentSandbox 实现运行时内核与执行面解耦（L0 内存、L1 宿主机路径约束、L2 Bubblewrap/Seatbelt、L3 Docker），并提供跨虚拟线程上下文传播的 OpenTelemetry GenAI 追踪。
---

<HomeCodeShowcase lang="zh" />

<ArchitectureDiagram lang="zh" />

<HomeShowcase lang="zh" />
