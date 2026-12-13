---
layout: home

hero:
  name: OpenHusky
  text: Production-Grade Embeddable Agent Runtime & Durable Harness for Java
  tagline: Zero-framework Java 17+ microkernel (native JDK 21+ Virtual Threads) unifying an embeddable Agent Loop, Harness governance, and Crash-Resilient Durable Execution over plain JDBC.
  image:
    src: /logo.svg
    alt: OpenHusky Emblem
  actions:
    - theme: brand
      text: Get Started
      link: /guide/getting-started
    - theme: alt
      text: Durable Execution
      link: /durable/
    - theme: alt
      text: Live Demo ↗
      link: https://demo.openhusky.dev

features:
  - icon: 🛡️
    title: Crash-Resilient Durable Execution
    details: Tool WAL journaling, DB-clock fencing leases, automatic kill -9 recovery, and fail-closed unknown-effect reconciliation over plain JDBC or custom SPIs.
  - icon: ⚡
    title: Zero-Framework Microkernel
    details: Pure Java 17+ with native JDK 21+ virtual threads. One unified AgentLoop powers both in-process runs and distributed workers without framework lock-in.
  - icon: 🔒
    title: Guardrails & Tenant Quotas
    details: Default-deny tool permissions, streaming PII redaction, keyword blocklists, and per-tenant concurrency or daily cost caps keep agents safe in production.
  - icon: 🔀
    title: Multi-Agent & Flow
    details: Combine same-session specialist handoffs, isolated subagents, and deterministic sequential, parallel, route, or loop pipelines in one runtime.
  - icon: 🔌
    title: Protocols & Sandboxes
    details: First-class resumable AG-UI streaming, bidirectional MCP, Agent2Agent, Agent Skills, and pluggable L0–L4 sandboxes from local OS isolation to Firecracker.
  - icon: 🧪
    title: DevUI & Offline Eval
    details: Launch an embedded browser workbench in one line, then replay redacted trajectories offline with deterministic pass@k and pass^k reports.
---

<HomeCodeShowcase lang="en" />

<HomeLayers lang="en" part="layers" />

<ArchitectureDiagram lang="en" />

<HomeShowcase lang="en" />

<HomeLayers lang="en" part="faq" />
