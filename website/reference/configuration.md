# Spring Boot Configuration Reference (`openhusky.*`)

Exhaustive reference for `OpenHuskyProperties` (`openhusky-spring-boot-starter`, version `0.7.2`), verified directly against Java source defaults. All `Duration` properties accept standard Spring Boot duration syntax (e.g., `200ms`, `30s`, `5m`, `24h`).

## Top-Level Properties

| Property | Type | Default | Description |
| --- | --- | --- | --- |
| `openhusky.enabled` | `boolean` | `true` | Master switch for OpenHusky auto-configuration. |
| `openhusky.default-model` | `String` | `null` | Default alias in `openhusky.models.<alias>` when multiple models are configured. |
| `openhusky.default-agent` | `String` | `null` | Default agent name in `openhusky.agents.<name>` when multiple agents are configured. |

## Providers (`openhusky.provider.*` & `openhusky.providers.<name>.*`)

Use `openhusky.provider.*` for single-provider setups or `openhusky.providers.<name>.*` for multi-provider routing.

| Property | Type | Default | Description |
| --- | --- | --- | --- |
| `type` | `String` | `null` | Wire protocol: `openai`, `openai-responses`, `anthropic`, `gemini`, `deepseek`, `qwen`, `zhipu`, `mistral`, `openrouter`, `ollama`, `litellm`, `volcengine-ark`, `azure-openai`, `azure-openai-responses`, `vertex-ai-express`, `vertex-ai`. |
| `api-key` | `String` | `""` | Provider API key. |
| `base-url` | `String` | `null` | Custom endpoint overriding provider default. |
| `model` | `String` | `"gpt-4.1"` | Model ID resolved via `ModelCatalog.defaults()` or custom `ModelSpec`. |
| `context-window` | `Integer` | `null` | Explicit context window override (`128000` for unknown models). |
| `max-output-tokens` | `Integer` | `null` | Explicit max output tokens override (`8192` for unknown models). |
| `deployment` | `String` | `null` | Azure OpenAI legacy deployment name (requires `api-version`). |
| `api-version` | `String` | `null` | Azure OpenAI legacy `api-version` query parameter. |
| `project` | `String` | `null` | GCP project ID for `type=vertex-ai`. |
| `location` | `String` | `null` | GCP region or `"global"` for `type=vertex-ai`. |
| `auth-bean` | `String` | `null` | Spring bean name of a `RequestAuth` bean for dynamic IAM/OAuth auth. |
| `headers` | `Map<String,String>` | `{}` | Custom default HTTP headers sent on every request. |
| `retry-enabled` | `boolean` | `true` | Wraps `LlmProvider` with `RetryInterceptor.defaults()`. |
| `connect-timeout` | `Duration` | `30s` | Outbound TCP/TLS connect timeout (`ProviderConfig.DEFAULT_CONNECT_TIMEOUT`). |
| `read-timeout` | `Duration` | `5m` | Read / TTFB timeout before response headers arrive (`ProviderConfig.DEFAULT_READ_TIMEOUT`). |
| `stream-idle-timeout` | `Duration` | `120s` | Max idle gap between SSE chunks (`0s` disables; `ProviderConfig.DEFAULT_STREAM_IDLE_TIMEOUT`). |
| `stream-total-timeout` | `Duration` | `30m` | Max total wall-clock duration for a stream (`0s` disables; `ProviderConfig.DEFAULT_STREAM_TOTAL_TIMEOUT`). |

## Models (`openhusky.models.<alias>.*`)

| Property | Type | Default | Description |
| --- | --- | --- | --- |
| `provider` | `String` | `null` | Key referencing `openhusky.providers.<key>`. |
| `model` | `String` | `null` | Target model ID. |
| `context-window` / `max-output-tokens` | `Integer` | `null` | Optional overrides for `ModelSpec`. |
| `reasoning-effort` | `ReasoningEffort` | `null` | Default reasoning effort (`NONE`, `LOW`, `MEDIUM`, `HIGH`). |
| `retry-enabled` | `Boolean` | `null` | Overrides provider-level `retry-enabled`. |
| `primary` | `boolean` | `false` | Marks this alias as the primary default model. |
| `fallback.cooldown` | `Duration` | `60s` | Per-route failure cooldown in `FallbackProvider`. |
| `fallback.routes[i].{provider,model,context-window,max-output-tokens}` | `List` | `[]` | Ordered failover routes. |

## Agents (`openhusky.agents.<name>.*`)

Every agent inherits defaults from `openhusky.runtime.*` and `openhusky.permissions.*` unless overridden:

| Property | Type | Default | Description |
| --- | --- | --- | --- |
| `model` | `String` | `null` | Logical alias in `openhusky.models.<alias>`. |
| `primary` | `boolean` | `false` | Marks this agent as the primary `@Primary` `AgentRuntime`. |
| `system-prompt` | `String` | inherits | Per-agent system prompt. |
| `temperature`, `max-output-tokens`, `max-steps-per-turn`, `reasoning-effort`, `cache-retention`, `cache-key`, `tool-timeout`, `approval-timeout`, `max-total-tokens-per-run`, `max-run-duration`, `session-access-policy`, `eager-tool-execution`, `buffer-output-until-parallel-guardrails-pass`, `doom-loop-guard-enabled`, `output-offload-max-bytes` | overrides | inherits | Per-agent runtime overrides. |
| `otel-agent-name` | `String` | agent name | `gen_ai.agent.name` reported on spans and metrics. |
| `tools` | `List<String>` | `[]` | Optional explicit tool filter list. |
| `permissions.*` | `Permissions` | inherits | Per-agent tool permission policy. |
| `a2a.{description,version,public-url}` | `String` | inherits | Per-agent `AgentCard` overrides. |

## Runtime (`openhusky.runtime.*`) & Permissions (`openhusky.permissions.*`)

| Property | Type | Default | Description |
| --- | --- | --- | --- |
| `openhusky.runtime.system-prompt` | `String` | `""` | Default system prompt. |
| `openhusky.runtime.temperature` | `Double` | `null` | Optional sampling temperature. |
| `openhusky.runtime.max-output-tokens` | `Integer` | `null` | Optional per-step max output tokens. |
| `openhusky.runtime.max-steps-per-turn` | `int` | `32` | Max LLM/tool steps per user turn. |
| `openhusky.runtime.reasoning-effort` | `ReasoningEffort` | `NONE` | `NONE`, `LOW`, `MEDIUM`, `HIGH`. |
| `openhusky.runtime.cache-retention` | `CacheRetention` | `SHORT` | Prompt cache retention (`NONE`, `SHORT`, `LONG`). |
| `openhusky.runtime.cache-key` | `String` | `null` | Optional explicit prompt cache key. |
| `openhusky.runtime.tool-timeout` | `Duration` | `2m` | Per-tool execution timeout. |
| `openhusky.runtime.approval-timeout` | `Duration` | `null` | Optional runtime-level HITL timeout. |
| `openhusky.runtime.max-total-tokens-per-run` | `int` | `0` | Per-run token ceiling (`0` disables). |
| `openhusky.runtime.max-run-duration` | `Duration` | `null` | Optional per-run wall-clock ceiling. |
| `openhusky.runtime.session-access-policy` | `SessionAccessPolicy` | `TENANT_ISOLATED` | `TENANT_ISOLATED`, `PRINCIPAL_ISOLATED`, `SHARED_TENANT`, `UNRESTRICTED`. |
| `openhusky.runtime.doom-loop-guard-enabled` | `boolean` | `true` | Enables `DoomLoopGuardInterceptor.defaults()`. |
| `openhusky.runtime.output-offload-max-bytes` | `int` | `32768` | Inline tool output spill threshold (`<= 0` disables). |
| `openhusky.runtime.eager-tool-execution` | `boolean` | `false` | Starts `PARALLEL_SAFE` allowed tools during LLM streaming. |
| `openhusky.runtime.buffer-output-until-parallel-guardrails-pass` | `boolean` | `true` | Buffers outbound deltas until parallel input guardrails pass. |
| `openhusky.permissions.mode` | `Mode` | `FAIL_CLOSED` | `FAIL_CLOSED`, `READ_ONLY`, `REQUIRE_APPROVAL_FOR_WRITES`, `ALLOW_ALL`. |
| `openhusky.permissions.allow-read-only-tools` | `boolean` | `false` | Permits `readOnly=true` tools under `FAIL_CLOSED`. |
| `openhusky.permissions.allow` / `require-approval` / `deny` | `List<String>` | `[]` | Exact tool names or `*` prefix wildcards. |
| `openhusky.tools.auto-scan` | `boolean` | `true` | Auto-registers `@OpenHuskyTools` and `AgentTool` beans. |

## Durable Turn Runtime (`openhusky.durable.*`)

Opt-in properties backing `OpenHuskyDurableAutoConfiguration` and `DurableTurnRuntime`:

| Property | Type | Default | Description |
| --- | --- | --- | --- |
| `openhusky.durable.enabled` | `boolean` | **`false`** | Opt-in switch enabling `DurableTurnRuntime`, `SmartLifecycle` drain, `OtelDurableTurnObserver`, and `DurableAgUiStreamBridge` auto-configuration. |
| `openhusky.durable.worker-enabled` | `boolean` | `true` | Whether this pod runs background worker pollers (`false` for API-only ingress pods). |
| `openhusky.durable.max-concurrent-turns` | `int` | `8` | Maximum concurrent durable turns executed simultaneously on this pod (`DurableTurnRuntime.DEFAULT_MAX_CONCURRENT_TURNS`). |
| `openhusky.durable.poll-interval` | `Duration` | `100ms` | Worker polling interval for runnable turns (`DEFAULT_POLL_INTERVAL`). |
| `openhusky.durable.heartbeat-interval` | `Duration` | `null` | Unified lease + turn heartbeat renewal interval (defaults to `leaseTtl / 3` when unset). |
| `openhusky.durable.default-max-attempts` | `int` | `3` | Default maximum crash/transient recovery attempts per turn (`TurnSubmission.DEFAULT_MAX_ATTEMPTS`). |
| `openhusky.durable.default-max-yields` | `int` | `5` | Default maximum cooperative shutdown yields per turn before charging recovery budget (`TurnSubmission.DEFAULT_MAX_YIELDS`). |
| `openhusky.durable.base-retry-backoff` | `Duration` | `1s` | Base backoff delay for transient retries and crash reclamation (`DEFAULT_BASE_RETRY_BACKOFF`). |
| `openhusky.durable.max-retry-backoff` | `Duration` | `60s` | Maximum exponential retry backoff ceiling (`DEFAULT_MAX_RETRY_BACKOFF`). |
| `openhusky.durable.max-queued-per-session` | `int` | `0` | Max queued/active turns per session (`<= 0` means unlimited). |
| `openhusky.durable.max-queued-per-tenant` | `int` | `0` | Max queued/active turns per tenant (`<= 0` means unlimited). |
| `openhusky.durable.turn-retention` | `Duration` | `7d` | Retention period for terminal turns (`COMPLETED`, `FAILED`, `CANCELLED`). |
| `openhusky.durable.reaper-interval` | `Duration` | `5s` | Stale-running crash reaper interval (`DEFAULT_REAPER_INTERVAL`). |
| `openhusky.durable.cleanup-interval` | `Duration` | `5m` | Terminal-turn retention cleanup interval (`DEFAULT_CLEANUP_INTERVAL`). |
| `openhusky.durable.graceful-shutdown-timeout` | `Duration` | `15s` | Cooperative `SmartLifecycle` graceful drain timeout on Spring context shutdown (`COOPERATIVE_YIELD`). |

## Session (`openhusky.session.*`), Cluster (`openhusky.cluster.*`) & Wakeup (`openhusky.wakeup.*`)

| Property | Type | Default | Description |
| --- | --- | --- | --- |
| `openhusky.session.store` | `StoreType` | `IN_MEMORY` | `IN_MEMORY`, `JSONL`, `SQLITE`, `JDBC`. |
| `openhusky.session.path` | `String` | `null` | Directory (`JSONL`) or DB file (`SQLITE`). |
| `openhusky.session.jdbc.{schema-auto-init,table-prefix}` | `Boolean` / `String` | inherits / `null` | Standalone JDBC session schema overrides. |
| `openhusky.cluster.mode` | `Mode` | `IN_MEMORY` | `IN_MEMORY` or `JDBC` (stateless multi-Pod; wires `JdbcTurnStore` / `JdbcToolExecutionJournal` / `JdbcApprovalStore` when `durable.enabled=true`). |
| `openhusky.cluster.approval-mode` | `ApprovalMode` | `null` | `BLOCKING` or `SUSPEND`. |
| `openhusky.cluster.concurrent-run-policy` | `ConcurrentRunPolicy` | `REJECT` | `REJECT`, `STEER`, `FOLLOW_UP`, `INTERRUPT`. |
| `openhusky.cluster.pending-approval-policy` | `PendingApprovalPolicy` | `SUPERSEDE_AND_CONTINUE` | Behavior when a new prompt arrives during suspended HITL. |
| `openhusky.cluster.lease-ttl` | `Duration` | `30s` | Exclusive session fencing lease TTL. |
| `openhusky.cluster.graceful-shutdown-timeout` | `Duration` | `15s` | Max drain time on `SIGTERM`. |
| `openhusky.cluster.schema-auto-init` | `boolean` | `false` | Auto-create cluster tables (keep `false` in prod). |
| `openhusky.cluster.table-prefix` | `String` | `null` | Custom SQL table prefix (default `openhusky_`). |
| `openhusky.cluster.control-poll-interval` | `Duration` | `200ms` | Polling interval for `JdbcRunControlPlane`. |
| `openhusky.cluster.event-stream-poll-interval` | `Duration` | `100ms` | Polling interval for `JdbcEventStreamLog` tailers. |
| `openhusky.wakeup.enabled` | `boolean` | `false` | Opt-in switch for `ScheduleDispatcher` & `BackgroundSubagentManager`. |
| `openhusky.wakeup.schedule-poll-interval` / `schedule-claim-lease` | `Duration` | `500ms` / `30s` | Schedule polling & distributed claim lease. |
| `openhusky.wakeup.min-interval` / `default-ttl` | `Duration` | `60s` / `7d` | Min schedule interval & default expiration TTL. |
| `openhusky.wakeup.default-max-fires` / `default-jitter-max-ms` / `max-failures` | `int` / `long` | `100` / `5000` / `5` | Schedule firing caps, jitter, and dead-letter threshold. |
| `openhusky.wakeup.max-active-per-session` / `max-active-per-tenant` | `int` | `10` / `200` | Active schedule quotas. |
| `openhusky.wakeup.max-autonomous-wakeups-without-human-input` | `int` | `50` | Autonomous loop circuit breaker. |
| `openhusky.wakeup.register-schedule-tools` / `register-subagent-control-tools` | `boolean` | `true` / `true` | Auto-registers `ScheduleToolkit` & `SubagentControlToolkit`. |
| `openhusky.wakeup.max-concurrent-subagents-per-session` / `max-subagents-per-session` / `global-max-concurrent-subagents` | `int` | `5` / `20` / `32` | Background subagent concurrency & total caps. |
| `openhusky.wakeup.subagent-timeout` / `subagent-collect-window` / `allow-completion-wakeups` | `Duration` / `boolean` | `15m` / `200ms` / `true` | Subagent runtime ceiling, debounce coalescing, idle wakeup. |

## AG-UI (`openhusky.agui.*`), A2A (`openhusky.a2a.*`) & DevUI (`openhusky.devui.*`)

| Property | Type | Default | Description |
| --- | --- | --- | --- |
| `openhusky.agui.enabled` | `boolean` | `true` | Enables `AgUiRunner` & `AgUiApprovalBroker`. |
| `openhusky.agui.approval-timeout` | `Duration` | `5m` | Timeout for `AgUiApprovalBroker`. |
| `openhusky.agui.emit-initial-state-snapshot` | `boolean` | `true` | Emits initial `STATE_SNAPSHOT` after `RUN_STARTED`. |
| `openhusky.agui.mvc.{enabled,base-path,allow-anonymous}` | `boolean` / `String` | `true` / `"/agui"` / `false` | Spring MVC controller toggle, path, and fail-closed auth flag. |
| `openhusky.agui.mvc.{heartbeat-interval,disconnect-policy,startup-timeout,sse-timeout,max-request-body-bytes}` | mixed | `15s` / `DETACH` / `30s` / `30m` / `4MiB` | SSE keepalive, client disconnect handling (`DETACH`/`ABORT`), timeouts, and body limit. |
| `openhusky.a2a.{enabled,mvc-enabled,rpc-path,allow-anonymous,public-agent-card}` | mixed | `true` / `true` / `"/a2a"` / `false` / `true` | A2A runner, Spring MVC endpoint, fail-closed RPC auth, and `/.well-known/agent-card.json` visibility. |
| `openhusky.a2a.{agent-name,agent-description,agent-version,public-url,streaming-enabled}` | mixed | `"openhusky-agent"`, `"OpenHusky AI Agent"`, `"1.0.0"`, `""`, `true` | Default `AgentCard` metadata. |
| `openhusky.a2a.{heartbeat-interval,startup-timeout,sse-timeout,max-request-body-bytes}` | mixed | `15s` / `30s` / `30m` / `4MiB` | A2A SSE transport limits. |
| `openhusky.devui.enabled` | `boolean` | **`false`** | Fail-closed: never activates unless explicitly enabled. |
| `openhusky.devui.path` | `String` | `"/openhusky-ui"` | Spring MVC mount path. |
| `openhusky.devui.allow-remote` / `allow-anonymous-remote` | `boolean` | `false` / `false` | Rejects non-loopback & forwarded traffic (`403`) unless explicitly authorized. |
| `openhusky.devui.read-only` | `boolean` | `false` | Disables all mutating routes (`403`) for safe staging inspection. |
| `openhusky.devui.{heartbeat-interval,startup-timeout,sse-timeout,max-request-body-bytes}` | mixed | `15s` / `30s` / `30m` / `4MiB` | DevUI SSE transport limits. |

## OTel (`openhusky.otel.*`), Micrometer (`openhusky.metrics.micrometer.*`), MCP (`openhusky.mcp.*`) & Skills (`openhusky.skills.*`)

| Property | Type | Default | Description |
| --- | --- | --- | --- |
| `openhusky.otel.{enabled,agent-name,metrics-enabled}` | mixed | `true` / `"openhusky-agent"` / `true` | OTel spans + core/durable metrics toggle & default agent name. |
| `openhusky.otel.{content-capture-mode,capture-content,max-captured-chars,record-lifecycle-span-events,emit-legacy-gen-ai-system}` | mixed | `NO_CONTENT` / `false` / `4096` / `true` / `true` | PII-safe content capture, truncation cap, lifecycle span events, and legacy `gen_ai.system` compatibility. |
| `openhusky.metrics.micrometer.enabled` | `Boolean` | `null` (auto) | Auto-activates when `MeterRegistry` exists and OTel metrics are inactive. |
| `openhusky.mcp.{enabled,resilient-startup,naming,session-mode}` | mixed | `true` / `false` / `MCP_PREFIXED` / `TENANT_SCOPED_STATEFUL` | MCP client defaults (`SHARED_STATEFUL`, `STATELESS`, `TENANT_SCOPED_STATEFUL`). |
| `openhusky.mcp.{max-scoped-sessions,session-idle-ttl,auto-refresh,refresh-debounce,refresh-ttl}` | mixed | `1024` / `30m` / `true` / `200ms` / `5m` | Scoped session LRU/TTL and `tools/list_changed` hot-refresh settings. |
| `openhusky.mcp.{auto-register-tools,register-resource-tools,resource-max-chars,resource-max-bytes,include-server-instructions,config-file}` | mixed | `true` / `false` / `32000` / `65536` / `false` / `null` | Tool, resource toolkit, and server instruction auto-wiring. |
| `openhusky.mcp.servers.<name>.{enabled,transport,url,headers,command,env,timeout,trust-read-only-hint,agents}` | mixed | `true` / `null` / ... / `30s` / `false` / `[]` | Per-server HTTP or stdio configuration (`trust-read-only-hint` defaults fail-closed `false`). |
| `openhusky.skills.{enabled,locations,strict,max-resource-bytes,auto-register-tools,append-to-system-prompt}` | mixed | `true` / `[]` / `false` / `65536` / `true` / `true` | `SKILL.md` discovery directories/classpath prefixes and prompt composition. |

## Artifacts (`openhusky.artifact.*`), Memory (`openhusky.memory.*`) & Knowledge (`openhusky.knowledge.*`)

| Property | Type | Default | Description |
| --- | --- | --- | --- |
| `openhusky.artifact.store` | `Store` | `NONE` | `NONE`, `MEMORY`, `LOCAL`, `JDBC`. |
| `openhusky.artifact.{local-dir,max-inline-chars,max-object-bytes,max-total-bytes,max-entries,ttl}` | mixed | `null` / `null` / `10MiB` / `64MiB` / `1024` / `24h` | Artifact storage directory, spill threshold, size caps, and TTL. |
| `openhusky.artifact.{register-toolkit,allow-user-scope,allow-tenant-scope}` | `boolean` | `true` / `true` / `false` | Toolkit registration and scope access boundaries (tenant scope fail-closed). |
| `openhusky.artifact.jdbc.{schema-auto-init,table-prefix}` | `Boolean` / `String` | inherits | Optional JDBC overrides. |
| `openhusky.memory.store` | `Store` | `NONE` | `NONE`, `MEMORY`, `JDBC`. |
| `openhusky.memory.{namespace,share-across-agents,max-entries,default-recall-limit,max-content-chars,default-ttl}` | mixed | `"default"` / `false` / `10000` / `10` / `4096` / `null` | Cross-session memory scoping, recall defaults, and TTL. |
| `openhusky.memory.{register-toolkit,async-ingestion-enabled}` | `boolean` | `true` / `true` | Auto-registers `MemoryToolkit` and `AsyncMemoryIngestionListener` (when a `MemoryExtractor` bean exists). |
| `openhusky.memory.jdbc.{schema-auto-init,table-prefix}` | `Boolean` / `String` | inherits | Optional JDBC overrides. |
| `openhusky.knowledge.{register-toolkit,tool-name,tool-description,default-top-k,max-top-k,max-snippet-chars,max-chunk-chars,allowed-filter-keys}` | mixed | `true` / `"search_knowledge"` / `null` / `5` / `20` / `300` / `2000` / `[]` | Auto-wraps any `KnowledgeRetriever` bean into `KnowledgeToolkit` with fail-closed filter key allowlisting. |

## Next Steps

- [Spring Boot Integration Manual](/manual/spring-boot-integration) — Practical YAML examples, `OpenHuskyDurableAutoConfiguration`, and Java bean customization patterns.
- [Module Matrix](/reference/modules) — Check which modules activate each property group.
