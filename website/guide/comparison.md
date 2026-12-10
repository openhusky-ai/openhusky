# Framework Comparison

OpenHusky `0.7.0` is built as an **embeddable Agent Runtime & Harness** rather than a prompt-chaining SDK or a Spring-coupled abstraction layer. This page compares OpenHusky honestly against the leading Java agent ecosystems so you can pick the right tool for your workload.

## Side-by-Side Capability Matrix

| Capability | OpenHusky `0.7.0` | Spring AI | LangChain4j | Google ADK (Java) | AgentScope Java |
| --- | --- | --- | --- | --- | --- |
| **Core Framework Coupling** | Zero-framework core (JDK 17+, Jackson, SLF4J); optional Spring Boot 3.x starter | Tightly coupled to Spring Boot / Spring ecosystem | Zero-framework core + Spring Boot starter | RxJava 3 reactive core | Reactor / Netty oriented |
| **Concurrency Model** | Native JDK 21+ Virtual Threads (JDK 17 fallback via `HuskyExecutors`) | Servlet / WebFlux (Reactor) | Blocking threads / optional async | RxJava `Flowable` / `Single` | Reactive streams |
| **Session Model** | Event-sourced append-only tree (`fork`, `rewind`, `BranchSnapshot`, OCC) | Linear `ChatMemory` message list | Linear `ChatMemory` store | Linear `Session` + state map | MsgHub / linear memory |
| **Live Turn Control** | First-class `steer`, `followUp`, `abort`, non-destructive `Command.Inject` | Manual cancel only | Manual cancel only | Limited mid-turn steering | Basic interruption |
| **Tool Latency Optimizations** | `eagerToolExecution(true)` during LLM stream + 0-RTT `endsTurnOnSuccess()` | Batch after LLM step | Batch after LLM step | Batch after LLM step | Batch after LLM step |
| **Stateless Multi-Pod Cluster** | Pure JDBC fencing leases, `RunControlPlane`, `EventStreamLog`, `SqlDialect` SPI | App-managed | App-managed | Cloud Run / Vertex managed | Custom deployment |
| **HITL Approval Modes** | `BLOCKING` + stateless cross-Pod `SUSPEND` with arg editing & resume | Advisor / custom | Custom | Tool confirmation hooks | Custom |
| **Guardrails & Tenant Quotas** | Built-in `InputGuardrail` (`BLOCKING` + `PARALLEL_TRIPWIRE`), streaming `OutputStreamGuardrail`, `QuotaPolicy` (HTTP `429`) | `CallAdvisor` / `StreamAdvisor` | `InputGuardrail` / `OutputGuardrail` | Callbacks / plugins | Hooks |
| **Multi-Agent Orchestration** | `SubagentTool`, Same-Session `AgentProfile` Handoff, `openhusky-flow` DAGs, A2A | Manual orchestration | Agentic / workflow extensions | `SequentialAgent`, `ParallelAgent`, `LoopAgent`, transfer | MsgHub / Pipeline |
| **Protocols** | AG-UI v1.0, Bidirectional MCP `2025-11-25` (Client + Pure-JDK Server), A2A, Agent Skills | MCP Client/Server | MCP Client, A2A extensions | MCP Client, A2A | MCP Client |
| **Offline Eval & DevUI** | Fail-closed replay, `FaultInjector`, 3-vote `LlmJudgeGrader`, `EvalSetDiff`, offline HTML, 1-line `OpenHuskyDevUi` | `Evaluator` interfaces | Basic test helpers | ADK Web UI + Eval sets | Studio UI |
| **Built-in Vector DB Ecosystem** | Thin `<300 LOC` `KnowledgeRetriever` SPI (bring your own ES/pgvector/Spring AI) | 20+ built-in `VectorStore` adapters | 20+ built-in `EmbeddingStore` adapters | Vertex AI Search / RAG | Custom retrievers |

## Honest Trade-Offs

### When OpenHusky Shines
- **High-concurrency & low-TTFT user experiences**: Streaming eager execution starts safe read-only tools before the LLM finishes emitting its tool batch, and 0-RTT presentation tools return rich UI cards without paying for a second LLM round-trip.
- **Stateless Kubernetes production operations**: OpenHusky ships a complete pure-JDBC cluster layer (PostgreSQL, MySQL, extensible `SqlDialect` SPI) with fencing leases, cross-Pod `steer`/`abort`/`inject`, resumable `Last-Event-ID` SSE streams, and durable suspended HITL checkpoints.
- **Strict enterprise governance**: Fail-closed `PermissionPolicy`, `Principal`-scoped sessions/artifacts/memories/RAG, streaming PII/secret masking, and cross-run tenant rate/token/cost quotas are built into the kernel rather than bolted on.
- **Zero-side-effect CI verification**: Record a real session in `OpenHuskyDevUi`, export an `EvalSet`, replay deterministically offline with `ReplayToolProvider`, inject chaos faults, and gate PRs with `EvalSetDiff`.

### When Another Framework Fits Better
- **You want 20+ turnkey VectorStore / DocumentReader integrations out of the box**: OpenHusky deliberately avoids bundling ETL parsers and vector-store drivers. Instead, implement the single-method `KnowledgeRetriever` interface to wrap Spring AI `VectorStore`, LangChain4j `EmbeddingStore`, Elasticsearch, or pgvector — see [Memory, Artifacts & Knowledge](/guide/memory-and-knowledge).
- **You are deeply standardized on Vertex AI Agent Engine / Google Cloud managed runtimes**: Google ADK integrates natively with Vertex-managed session and memory services. (OpenHusky still connects directly to Vertex AI Gemini via `Providers.vertexAiGemini(...)` + `RequestAuth`.)
- **You only need simple single-shot prompt templates in an existing Spring AI app**: Spring AI's `ChatClient` is lightweight if you do not need stateful agent loops, tree sessions, HITL suspension, or multi-Pod coordination.

::: info Using Spring AI or LangChain4j alongside OpenHusky
Because OpenHusky's core modules are zero-framework and its RAG boundary is a single functional interface (`KnowledgeRetriever`), teams routinely keep their existing Spring AI `VectorStore` or Elasticsearch retrieval pipeline while running the agent loop, guardrails, HITL, AG-UI streaming, and multi-Pod clustering on OpenHusky.
:::

## Next Steps

- [What is OpenHusky?](/guide/what-is-openhusky) — Review the microkernel architecture and ArchUnit boundaries.
- [Memory, Artifacts & Knowledge](/guide/memory-and-knowledge) — See ready-to-use `KnowledgeRetriever` bridges for Spring AI, LangChain4j, and Elasticsearch.
- [Multi-Agent & Flow Orchestration](/guide/multi-agent-and-flow) — Compare `SubagentTool`, Same-Session Handoffs, `openhusky-flow`, and A2A.
