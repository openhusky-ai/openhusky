---
layout: home

hero:
  name: OpenHusky
  text: Production Agent Harness & Embeddable Runtime for Java
  tagline: Zero-framework Java 17+ microkernel (native JDK 21+ Virtual Threads) engineered for high-concurrency consumer apps, e-commerce copilots, coding workbenches & enterprise automation — eager parallel & zero-round-trip presentation tools, stateless multi-pod fencing clusters, fail-closed suspend HITL, L0–L4 sandboxes, AG-UI/A2A/MCP/Skills, and zero-side-effect replay & RL eval.
  image:
    src: /logo.svg
    alt: OpenHusky Emblem
  actions:
    - theme: brand
      text: Get Started
      link: /guide/getting-started
    - theme: alt
      text: Why OpenHusky
      link: /guide/what-is-openhusky
    - theme: alt
      text: Multi-Pod & Protocols
      link: /integrations/cluster
    - theme: alt
      text: Live Demo ↗
      link: https://demo.openhusky.dev

features:
  - icon: ⚡
    title: Zero-Framework Microkernel & Zero-Round-Trip Tools
    details: Java 17+ AgentLoop (native JDK 21+ Virtual Threads) with zero Spring, Reactor, Netty, or JPA lock-in (13 ArchUnit suites). Streaming eagerToolExecution(true) cuts tail latency, while endsTurnOnSuccess() presentation tools persist ToolMessage and close END_TURN — saving an entire LLM round-trip.
  - icon: ☸️
    title: Stateless Multi-Pod Fencing Cluster & Cancel Boundaries
    details: Pure-JDBC PostgreSQL/MySQL clustering with zero extra middleware. Monotonic fencing leases stop split-brain pods, durable cross-pod steer()/followUp()/abort() keep runs controllable, and request-scoped AbortSignal + 3-stage CancelTiming + SIGTERM draining enforce strict recovery boundaries.
  - icon: 🌳
    title: Dual-Track UI (AG-UI details + STATE_DELTA) & Tree Sessions
    details: Model passes lightweight IDs while your server enriches verified UI cards into ToolResult.details (excluded from LLM tokens, restored on reload via MESSAGES_SNAPSHOT) and syncs workspace state via RFC 6902 STATE_DELTA — backed by append-only tree sessions (fork, rewindTo, cut-point-safe compaction).
  - icon: 🛡️
    title: Fail-Closed Security, Multi-Tenancy & Suspend HITL
    details: Tools default to deny. High-risk actions (orders, refunds, code edits) suspend durably with ApprovalMode.SUSPEND and zero secrets persisted, release virtual threads & leases immediately, support modified-argument approval, and resume hours later on any pod with TENANT_ISOLATED boundaries.
  - icon: 🔌
    title: Open Protocol Matrix & L0–L4 Sandboxes
    details: Native resumable Last-Event-ID AG-UI v1.0 SSE, Agent2Agent (A2A) Client & Server, MCP 2025-11-25 (Stdio & Streamable HTTP + OAuth 2.1 PKCE), progressive agentskills.io + Prompt Caching, and vendor-neutral L0–L4 AgentSandbox (bwrap/Seatbelt, Docker, L4 Remote SPI & InstaBox Firecracker).
  - icon: 🧪
    title: Fine-Grained Telemetry, Fail-Closed Replay & RL Eval
    details: Separate TTFT/generation/approval/tool/cancel latency accounting + OTel GenAI 2025–2026 tracing. openhusky-eval delivers redacted JSONL cassettes, fail-closed zero-side-effect offline replay, chaos FaultInjector regression testing, ATIF v1.2 / OpenAI RL export, and pass@k / pass^k grading.
---

<HomeCodeShowcase lang="en" />

<ArchitectureDiagram lang="en" />

<HomeShowcase lang="en" />
