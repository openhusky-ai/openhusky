---
layout: home

hero:
  name: OpenHusky
  text: The Durable, Embeddable Agent Runtime for Java
  tagline: Java 17+ embeddable agent microkernel (auto-enabling native JDK 21+ Virtual Threads), streaming multi-provider LLM gateway, stateless multi-pod JDBC cluster, opt-in eager tool execution, fail-closed HITL approvals, L0–L4 sandboxes, AG-UI, A2A, MCP, Skills, OTel GenAI, and lossless trajectory replay & eval.
  image:
    src: /logo.svg
    alt: OpenHusky Emblem
  actions:
    - theme: brand
      text: Get Started
      link: /guide/getting-started
    - theme: alt
      text: Multi-Pod & Protocols
      link: /integrations/cluster
    - theme: alt
      text: API Reference
      link: /reference/api-core
    - theme: alt
      text: Live Demo ↗
      link: https://demo.openhusky.dev

features:
  - icon: ⚡
    title: Agent Microkernel & Eager Parallel @Tool
    details: Lightweight Java 17+ AgentLoop (auto-enabling native JDK 21+ Virtual Threads) with zero Spring or Reactor lock-in. Declarative @Tool scanning executes PARALLEL_SAFE lookups concurrently — with opt-in streaming eagerToolExecution(true) on mid-stream ToolCallEnd.
  - icon: ☸️
    title: Stateless Multi-Pod Cluster & Suspend HITL
    details: "Deploy behind any stateless L7 load balancer using PostgreSQL or MySQL (openhusky-session-jdbc + openhusky-cluster-jdbc): monotonic fencing leases, durable cross-pod steer/followUp/abort, zero-secret ApprovalMode.SUSPEND resume, and Last-Event-ID SSE replay."
  - icon: 🌳
    title: Event-Sourced Tree Sessions & Live Control
    details: Append-only session trees with fork, time-travel rewind, null-preserving state patches, and cut-point-safe compaction. Dual queues let callers steer() or followUp() active runs, hot-switch models, and cancel cooperatively via 3-stage CancelTiming.
  - icon: 🛡️
    title: Fail-Closed Authorization & Multi-Tenancy
    details: Tool execution defaults to explicit allowlists and interactive or suspended HITL approvals (with modified arguments). TENANT_ISOLATED and PRINCIPAL_ISOLATED policies enforce strict session boundaries across persistence, tools, AG-UI, and A2A.
  - icon: 🔌
    title: Open Protocols (AG-UI, A2A, MCP, Skills)
    details: Native AG-UI v1.0 resumable SSE + STATE_DELTA, Agent2Agent (A2A) Client & Server (input-required ↔ HITL), MCP 2025-11-25 client (Stdio & Streamable HTTP + OAuth 2.1 PKCE), and progressive agentskills.io + AGENTS.md loading.
  - icon: 🧪
    title: L0–L4 Sandboxes, OTel GenAI & Fail-Closed Eval
    details: Vendor-neutral AgentSandbox (L0–L3 + L4 Remote SPI & InstaBox Firecracker), OTel GenAI 2025–2026 parts[] tracing, and openhusky-eval for lossless JSONL cassettes, zero-side-effect replay, chaos FaultInjector, ATIF v1.2 export, and pass@k / pass^k eval.
---

<HomeCodeShowcase lang="en" />

<ArchitectureDiagram lang="en" />

<HomeShowcase lang="en" />
