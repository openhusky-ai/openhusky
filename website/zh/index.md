---
layout: home

hero:
  name: OpenHusky
  text: 面向 Java 的持久化、可嵌入 Agent 运行时基座
  tagline: 兼容 Java 17+（JDK 21+ 自动启用原生虚拟线程）的轻量 Agent 微内核、多厂商流式模型网关、无状态多 Pod JDBC 集群、流式提前工具执行、默认拒绝权限审批，以及 AG-UI、A2A、MCP、Skills、L0–L4 沙箱、OTel GenAI 与无损轨迹回放评测。
  image:
    src: /logo.svg
    alt: OpenHusky 徽标
  actions:
    - theme: brand
      text: 快速开始
      link: /zh/guide/getting-started
    - theme: alt
      text: 集群与协议扩展
      link: /zh/integrations/cluster
    - theme: alt
      text: 参考手册
      link: /zh/reference/api-core
    - theme: alt
      text: 在线演示 ↗
      link: https://demo.openhusky.dev

features:
  - icon: ⚡
    title: Agent 微内核与流式提前 @Tool 执行
    details: 兼容 Java 17+（JDK 21+ 自动启用原生虚拟线程）的轻量 AgentLoop，零 Spring 与零 Reactor 强制依赖。支持 PARALLEL_SAFE 并行调度与可选流式 eagerToolExecution(true)，收到 ToolCallEnd 即提前执行。
  - icon: ☸️
    title: 无状态多 Pod 集群与挂起恢复式 HITL
    details: 基于 PostgreSQL / MySQL（openhusky-session-jdbc + openhusky-cluster-jdbc）无粘性会话部署：单调 Fencing 租约、跨 Pod steer/followUp/abort、零密钥 ApprovalMode.SUSPEND 跨节点恢复与 Last-Event-ID 断线续传。
  - icon: 🌳
    title: 事件溯源会话树与运行中实时控制
    details: 只追加会话树原生支持 fork 分叉、时间回溯 rewindTo、保留 null 语义的状态补丁与切点安全压缩；双队列支持 steer()/followUp()、中途热切换模型及三阶段 CancelTiming 取消观测。
  - icon: 🛡️
    title: 默认拒绝（Fail-Closed）审批与多租户隔离
    details: 工具调用默认拒绝，支持阻塞式与挂起式 HITL 审批及参数改写放行。TENANT_ISOLATED 与 PRINCIPAL_ISOLATED 策略端到端贯穿持久化、工具注入、AG-UI 与 A2A 边界。
  - icon: 🔌
    title: 开放协议矩阵（AG-UI、A2A、MCP、Skills）
    details: 原生 AG-UI v1.0 可续传 SSE 与 STATE_DELTA、Agent2Agent（A2A）客户端与服务端（input-required ↔ HITL）、MCP 2025-11-25（Stdio / Streamable HTTP + OAuth 2.1 PKCE）以及渐进式 Skills 与 AGENTS.md。
  - icon: 🧪
    title: L0–L4 沙箱、OTel GenAI 与无损回放评测
    details: 厂商中立 AgentSandbox（L0–L3 + L4 远端 SPI 及 InstaBox Firecracker）、OTel GenAI 2025–2026 parts[] 追踪，以及 openhusky-eval 无损录制、零副作用回放、混沌注入、ATIF v1.2 导出与 pass@k / pass^k 评测。
---

<HomeCodeShowcase lang="zh" />

<ArchitectureDiagram lang="zh" />

<HomeShowcase lang="zh" />
