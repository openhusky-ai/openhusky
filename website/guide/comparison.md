# Architectural Design Trade-Offs

OpenHusky `0.7.2` is built as an **embeddable Agent Runtime & Durable Harness** rather than a thin prompt-chaining library or an opinionated application framework. Every module boundary reflects deliberate engineering trade-offs aimed at long-lived, multi-tenant, crash-resilient Java backends.

::: info Purpose of This Page
Rather than trying to bundle every database driver or application container, OpenHusky draws sharp boundaries around what belongs in the runtime kernel and what stays behind narrow SPIs. This page explains the rationale behind those choices.
:::

## 1. Zero-Framework Microkernel vs. Heavy Container Coupling

- **Choice**: `openhusky-core`, `openhusky-ai`, `openhusky-session`, all protocol modules, `openhusky-flow`, `openhusky-eval`, `openhusky-devui`, and `openhusky-cluster-jdbc` depend strictly on **Java 17+**, **Jackson**, and **SLF4J**—never on Spring, Project Reactor, Netty, JPA/Hibernate, or the Servlet API. Spring Boot 3.x auto-configuration lives strictly in the outer `openhusky-spring-boot-starter` adapter.
- **Why**: Enterprise Java services run across plain JDK workers, embedded CLI tools, Quarkus/Micronaut services, and Spring Boot microservices. Keeping the kernel framework-free prevents dependency conflicts, keeps startup fast, and avoids forcing teams into reactive callback chains just to stream LLM responses.
- **Trade-off**: Outside `openhusky-spring-boot-starter`, you wire `AgentRuntime` and `DurableTurnRuntime` explicitly using fluent Java builders rather than classpath magic.

## 2. Java 17+ & Virtual Threads (`HuskyExecutors`) vs. Reactive Pipelines

- **Choice**: Compile to **Java 17 LTS**, route all concurrency through `HuskyExecutors` (automatically enabling native Virtual Threads on **JDK 21+**), and guard critical sections exclusively with `ReentrantLock` rather than `synchronized` over blocking I/O.
- **Why**: Agent execution combines long-lived HTTP/SSE streams, parallel tool calls, database lease heartbeats, and human-in-the-loop pauses. Imperative Java over JDK 21+ Virtual Threads delivers high concurrency while keeping stack traces, debugging, and interceptor chains straightforward—without sacrificing JDK 17 compatibility.
- **Trade-off**: Callers running on JDK 17 get named daemon platform threads instead of virtual threads until they upgrade their runtime JVM to JDK 21+.

## 3. Thin `KnowledgeRetriever` SPI vs. Bundled Vector-DB Drivers

- **Choice**: OpenHusky's entire RAG contract (`KnowledgeRetriever`, `KnowledgeRequest`, `KnowledgeChunk`, `KnowledgeToolkit`, `Citation`) is under 300 lines of pure Java with zero embedded PDF parsers, embedding clients, or vector-DB SDKs.
- **Why**: Production teams already standardize on PostgreSQL `pgvector`, Elasticsearch, OpenSearch, or internal hybrid search microservices. Bundling dozens of third-party vector drivers bloats transitive dependencies and forces version conflicts onto host applications.
- **Trade-off**: Implementing a new vector backend takes a ~15-line `KnowledgeRetriever` adapter (see [Memory, Artifacts & Knowledge](/guide/memory-and-knowledge)) instead of picking from a built-in driver list.

## 4. Pure-JDBC Cluster + SPI vs. Mandatory External Brokers

- **Choice**: `openhusky-cluster-jdbc` implements distributed session leases, strict per-session FIFO turn queues, two-phase control commands (`steer`/`abort`/`inject`), write-ahead tool journaling, cross-pod HITL approvals, and resumable `Last-Event-ID` SSE streams directly over PostgreSQL, MySQL, or H2—with **zero** required Redis, Kafka, or dedicated workflow servers. Meanwhile, `openhusky-core` contains zero `java.sql.*` imports; every durable seam is a pure-Java SPI.
- **Why**: Almost every Java production service already runs an ACID relational database. Leveraging database-clock fencing (`CURRENT_TIMESTAMP` / `UTC_TIMESTAMP(6)`) eliminates an entire tier of split-brain infrastructure and keeps operational complexity low.
- **Trade-off**: For workloads with massive multi-region event throughput beyond a single relational cluster, you implement the pure-Java SPIs (`TurnStore`, `ToolExecutionJournal`, `SessionLeaseManager`, `RunControlPlane`, `EventStreamLog`) or embed OpenHusky behind your existing scheduler via `DurableExecutionBridge`.

## 5. Unified `AgentLoop` vs. Separate In-Process and Durable Engines

- **Choice**: Both `AgentSession.prompt()` (`DirectTurnHost`) and `DurableTurnRuntime.submit()` (`DurableTurnHost`) execute the exact same `AgentLoop.runTurn(TurnFrame, Phase, TurnExecutionHost)` state machine (RFC-029).
- **Why**: Maintaining one loop for interactive chat and a separate workflow engine for durable background runs inevitably causes subtle behavioral drift in guardrails, quotas, handoffs, compaction, and event ordering.
- **Trade-off**: Features that rely on single-JVM speculative state—specifically `EagerToolDispatcher` and `promptStructured()`—are disabled in v1 `DurableTurnHost` so every step transition stays deterministically checkpointable across pod crashes.

## 6. Fail-Closed Unknown-Effect Recovery vs. Blind Automatic Retries

- **Choice**: When a worker crashes (`kill -9`) or times out mid-execution of a non-`readOnly` tool, `ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION` (the fail-closed default) halts the turn in `SUSPENDED_UNKNOWN_EFFECT` rather than retrying automatically or feeding an error back to the LLM.
- **Why**: Neither OpenHusky nor the LLM can know whether an external payment, refund, or state mutation succeeded before the process died. Blindly retrying—or letting the model re-issue the call with a new `toolCallId`—risks duplicate financial or operational side effects.
- **Trade-off**: Write tools that truly lack idempotency protection require an operator workflow (`TurnReconciliationPolicy` + `reconcileUnknownEffect(...)`), unless explicitly opted into `AUTO_RETRY` or `FAIL_TO_MODEL` where downstream APIs are strictly idempotent or benign.

## Summary of Design Boundaries

| Area | OpenHusky Optimizes For | Explicit Non-Goal / Boundary |
| --- | --- | --- |
| **Runtime Coupling** | Embeddable, ArchUnit-enforced microkernel with optional Spring Boot 3.x starter | Taking over the host JVM's web server or DI container |
| **RAG & Ingestion** | Tenant-scoped `KnowledgeRetriever` SPI + structured `Citation` extraction | Shipping document ETL parsers or 20+ vector-DB client SDKs |
| **Distributed Durability** | Plain-JDBC ACID coordination (`V1`–`V5`) + pure-Java SPIs | Requiring proprietary external orchestrators or message brokers |
| **Mutating Tool Crashes** | Zero duplicate side effects (`ohv1:` keys + `SUSPENDED_UNKNOWN_EFFECT`) | Silently retrying unverified write mutations after `kill -9` |
| **Security Posture** | Fail-closed permissions, tenant isolation, and operator RBAC (`denyAll()`) | Implicit open tool execution or ambient `ThreadLocal` identity |

## Next Steps

- [Architecture & Design](/guide/architecture) — Explore the Three-Layer Progressive Architecture and 21-module ArchUnit layout.
- [Durable Execution Overview](/durable/) — See how `DurableTurnRuntime` and `DurableTurnHost` deliver crash-safe durability over plain JDBC.
- [Memory, Artifacts & Knowledge](/guide/memory-and-knowledge) — Implement a tenant-isolated `KnowledgeRetriever` in 15 lines.
