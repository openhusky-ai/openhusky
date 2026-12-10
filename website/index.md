---
layout: home

hero:
  name: OpenHusky
  text: The Embeddable Agent Runtime for Java
  tagline: Zero-framework microkernel for Java 17+ with native JDK 21 virtual threads. Build, govern, debug, and scale production AI agents without Spring or reactive lock-in.
  image:
    src: /logo.svg
    alt: OpenHusky Emblem
  actions:
    - theme: brand
      text: Get Started
      link: /guide/getting-started
    - theme: alt
      text: Production Manual
      link: /manual/spring-boot-integration
    - theme: alt
      text: Live Demo ↗
      link: https://demo.openhusky.dev

features:
  - icon: ⚡
    title: Zero-Framework Microkernel
    details: Runs on plain Java 17+ with native JDK 21 virtual threads. Zero Spring, Reactor, or Netty lock-in across core modules.
  - icon: 🛡️
    title: Guardrails & Quotas
    details: Default-deny tool permissions, streaming PII redaction, and per-tenant concurrency or cost caps keep agents safe in production.
  - icon: 🔀
    title: Multi-Agent & Flow
    details: Combine same-session specialist handoffs, isolated subagents, and deterministic sequential, parallel, or loop pipelines in one runtime.
  - icon: ☸️
    title: Stateless Multi-Pod Scale
    details: Scale horizontally over standard PostgreSQL or MySQL with fencing leases, resumable streams, and durable cross-pod human approvals.
  - icon: 🔌
    title: Protocols & Sandboxes
    details: First-class AG-UI streaming, bidirectional MCP, Agent2Agent, Agent Skills, and pluggable sandboxes from local OS isolation to Firecracker.
  - icon: 🧪
    title: DevUI & Offline Eval
    details: Launch an embedded browser workbench in one line, then replay redacted trajectories offline with deterministic pass@k reports.
---

<HomeCodeShowcase lang="en" />

<ArchitectureDiagram lang="en" />

<HomeShowcase lang="en" />
