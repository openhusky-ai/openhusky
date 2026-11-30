---
layout: home

hero:
  name: OpenHusky
  text: The Durable, Embeddable Agent Runtime for Java
  tagline: Pure Java 21 virtual-thread microkernel, streaming multi-provider LLM gateway, append-only tree sessions, steerable loop, fail-closed HITL permissions, and open protocol adapters (MCP, Skills, AG-UI).
  image:
    src: /logo.svg
    alt: OpenHusky Emblem
  actions:
    - theme: brand
      text: Get Started
      link: /guide/getting-started
    - theme: alt
      text: API Reference
      link: /reference/api-core
    - theme: alt
      text: Try Live Demo ↗
      link: https://demo.openhusky.dev
    - theme: alt
      text: GitHub
      link: https://github.com/openhusky-ai/openhusky

features:
  - icon: ⚡
    title: Pure Microkernel & Parallel @Tool
    details: Pure JDK 21 virtual-thread AgentLoop with zero Spring or Reactor lock-in. Declarative @Tool scanning runs PARALLEL_SAFE lookups concurrently while serializing state-mutating calls.
  - icon: 🌳
    title: Durable Tree Sessions
    details: Event-sourced append-only session trees with fork, time-travel rewind, RFC 6902 state patches, and cut-point-safe compaction. Pluggable SessionStore SPI (In-Memory, JSONL, SQLite WAL + FTS5).
  - icon: 🎛️
    title: Live Mid-Run Control
    details: Dual queues let callers steer() an active run at tool boundaries, queue followUp() turns, switch models/reasoning effort mid-session, or cancel cooperatively via linked AbortSignal.
  - icon: 🛡️
    title: Fail-Closed HITL & Multi-Tenant
    details: Tool execution defaults to explicit allowlists and interactive ApprovalHandler decisions. TENANT_ISOLATED and PRINCIPAL_ISOLATED policies enforce strict session boundaries end-to-end.
  - icon: 🔌
    title: Open Protocols (MCP, Skills, AG-UI)
    details: Native MCP 2025-11-25 client (Stdio & Streamable HTTP), progressive agentskills.io + AGENTS.md loading, and full AG-UI v1.0 SSE streaming with RFC 6902 STATE_DELTA sync.
  - icon: 🧱
    title: Sandbox Plane (L0–L3) & OTel GenAI
    details: Decoupled AgentSandbox isolation (In-Memory, Host Jail, Bubblewrap/Seatbelt, Docker) plus OpenTelemetry GenAI spans across virtual-thread tools and nested SubagentTool runs.
---

<HomeCodeShowcase lang="en" />

<ArchitectureDiagram lang="en" />

<HomeShowcase lang="en" />
