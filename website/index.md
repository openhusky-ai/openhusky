---
layout: home

hero:
  name: OpenHusky
  text: The Durable, Embeddable Agent Runtime for Java
  tagline: Java 17+ embeddable agent microkernel (auto-enabling native JDK 21+ Virtual Threads), streaming multi-provider LLM gateway, event-sourced tree sessions, mid-run steering, fail-closed HITL authorization, and open protocol adapters (AG-UI, MCP, Skills, Sandbox, OTel).
  image:
    src: /logo.svg
    alt: OpenHusky Emblem
  actions:
    - theme: brand
      text: Get Started
      link: /guide/getting-started
    - theme: alt
      text: Integrations
      link: /integrations/ag-ui
    - theme: alt
      text: API Reference
      link: /reference/api-core
    - theme: alt
      text: Live Demo ↗
      link: https://demo.openhusky.dev

features:
  - icon: ⚡
    title: Agent Runtime Microkernel & Parallel @Tool
    details: Lightweight Java 17+ AgentLoop (auto-enabling native JDK 21+ Virtual Threads) with zero Spring or Reactor lock-in. Declarative @Tool scanning executes PARALLEL_SAFE lookups concurrently while serializing state-mutating calls.
  - icon: 🌳
    title: Event-Sourced Tree Sessions
    details: Append-only session trees with fork, time-travel rewind, null-preserving state patches, and cut-point-safe context compaction. Pluggable SessionStore SPI (In-Memory, JSONL, SQLite WAL + FTS5).
  - icon: 🎛️
    title: Mid-Run Steering & Follow-Up Queues
    details: Dual queues let callers steer() an active run at tool boundaries, enqueue followUp() turns, hot-switch models or reasoning effort mid-session, and cancel cooperatively via linked AbortSignal.
  - icon: 🛡️
    title: Fail-Closed Authorization & Multi-Tenancy
    details: Tool execution defaults to explicit allowlists and interactive ApprovalDecision.Handler decisions. TENANT_ISOLATED and PRINCIPAL_ISOLATED policies enforce strict session boundaries end-to-end.
  - icon: 🔌
    title: Open Protocols (AG-UI, MCP, Skills)
    details: Native AG-UI v1.0 SSE streaming with RFC 6902 STATE_DELTA sync, MCP 2025-11-25 client (Stdio & Streamable HTTP with OAuth 2.1 PKCE), and progressive agentskills.io + AGENTS.md loading.
  - icon: 🧱
    title: Execution Sandbox Plane & OTel GenAI
    details: Control Plane & Execution Plane Separation via AgentSandbox (L0 In-Memory, L1 Host Jail, L2 Bubblewrap/Seatbelt, L3 Docker) and OpenTelemetry GenAI spans across virtual threads.
---

<HomeCodeShowcase lang="en" />

<ArchitectureDiagram lang="en" />

<HomeShowcase lang="en" />
