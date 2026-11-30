---
layout: home

hero:
  name: OpenHusky
  text: 面向 Java 的持久化、可嵌入 Agent 运行时基座
  tagline: 纯净 Java 21 虚拟线程微内核、多厂商流式模型网关、只追加可分叉会话树、支持实时纠偏的执行循环、Fail-Closed 人工审批权限，以及 MCP / Agent Skills / AG-UI 开放协议适配。
  image:
    src: /logo.svg
    alt: OpenHusky 徽标
  actions:
    - theme: brand
      text: 快速开始
      link: /zh/guide/getting-started
    - theme: alt
      text: 接口文档
      link: /zh/reference/api-core
    - theme: alt
      text: 体验在线演示 ↗
      link: https://demo.openhusky.dev
    - theme: alt
      text: GitHub
      link: https://github.com/openhusky-ai/openhusky

features:
  - icon: ⚡
    title: 纯净微内核与并行 @Tool
    details: 基于 JDK 21 虚拟线程的 AgentLoop，零 Spring / 零 Reactor 强依赖。声明式 @Tool 扫描支持 PARALLEL_SAFE 工具并发执行与 SEQUENTIAL 工具串行保护。
  - icon: 🌳
    title: 持久化可分叉会话树
    details: 事件溯源的只追加会话树，原生支持 fork 分叉、rewind 时间回溯、RFC 6902 状态增量与切点安全压缩；SessionStore SPI 内置内存、JSONL 与 SQLite WAL + FTS5。
  - icon: 🎛️
    title: 运行中双队列实时控制
    details: 支持在工具边界通过 steer() 实时纠偏、followUp() 排队追问、会话中途无损切换模型与推理深度，并通过联动 AbortSignal 协作式取消。
  - icon: 🛡️
    title: Fail-Closed 审批与多租户隔离
    details: 默认拒绝的工具权限模型与交互式 ApprovalHandler 人工确认；TENANT_ISOLATED 与 PRINCIPAL_ISOLATED 策略贯穿运行时与 HTTP 鉴权边界。
  - icon: 🔌
    title: 开放协议矩阵（MCP / Skills / AG-UI）
    details: 原生支持 MCP 2025-11-25（Stdio 与 Streamable HTTP）、agentskills.io 渐进式披露与 AGENTS.md，以及完整 AG-UI v1.0 SSE 流式协议。
  - icon: 🧱
    title: L0–L3 执行沙箱与 OTel GenAI 追踪
    details: 手脑分离的 AgentSandbox 隔离平面（内存 / 宿主机边界 / Bubblewrap & Seatbelt / Docker），以及支持虚拟线程与子 Agent 穿透的 OpenTelemetry GenAI 追踪。
---

<HomeCodeShowcase lang="zh" />

<ArchitectureDiagram lang="zh" />

<HomeShowcase lang="zh" />
