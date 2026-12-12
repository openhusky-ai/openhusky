# `openhusky-devui`

Publishable, zero-Node, zero-framework embedded developer workbench for OpenHusky business agents — built on JDK's `com.sun.net.httpserver`, `openhusky-core`, `openhusky-agui`, and an embedded vanilla HTML/CSS/JS SPA (enforced by `DevUiArchitectureGuardrailTest`).

## Maven Coordinates

```xml
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-devui</artifactId>
    <version>0.7.1</version>
</dependency>

<!-- Optional: add openhusky-eval to unlock 1-click Cassette (.jsonl) & EvalSet (.json) export -->
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-eval</artifactId>
    <version>0.7.1</version>
</dependency>
```

*(Version managed automatically when importing `dev.openhusky:openhusky-bom:0.7.1`.)*

## Capabilities

- **One-Line Local Launch**: `OpenHuskyDevUi.serve(runtime, 8089)` starts an embedded HTTP server on `127.0.0.1:8089` with zero npm/Node build steps.
- **Multi-Agent Live Workbench**: Register multiple named `AgentRuntime`s (`.agent("triage", triageRuntime).agent("billing", billingRuntime)`) and switch between them live in the UI.
- **Live AG-UI Streaming & Interactive HITL**: Real-time SSE token/thinking/tool-call streaming, live `STATE_DELTA` inspection, mid-run `steer` / `abort`, and interactive HITL Approve / Approve-with-Modified-Arguments / Reject for both `ApprovalMode.BLOCKING` and `ApprovalMode.SUSPEND`.
- **Session & Execution Inspector**: Inspect session lists, full append-only branch entries, projected state snapshots, active `AgentProfile` handoffs, and tool details.
- **Optional 1-Click Eval Export**: When `openhusky-eval` is present on the classpath, export any inspected session directly as a lossless `TrajectoryCassette` (`.jsonl`) or declarative `EvalSet` (`.json`) via `DevUiEvalExporter` (cleanly degrades with HTTP `501` when `openhusky-eval` is absent).
- **Fail-Closed Security Defaults**: Binds strictly to `127.0.0.1` by default and refuses non-loopback hosts unless `allowRemote(true)` or a `principalResolver(AgUiHttpPrincipalResolver)` is explicitly configured; supports `readOnly(true)` mode for safe production inspection.

## Quickstart

### 1. Standalone Pure-JDK Launch (One Line)

```java
import dev.openhusky.devui.OpenHuskyDevUi;

try (OpenHuskyDevUi devUi = OpenHuskyDevUi.serve(runtime, 8089)) {
    System.out.println("OpenHusky DevUI running at " + devUi.baseUrl());
    // Press Ctrl+C or block until shutdown
}
```

### 2. Multi-Agent & Custom Auth Configuration

```java
import dev.openhusky.devui.OpenHuskyDevUi;

try (OpenHuskyDevUi devUi = OpenHuskyDevUi.builder()
        .agent("triage", triageRuntime)
        .agent("billing", billingRuntime)
        .defaultAgent("triage")
        .host("127.0.0.1")
        .port(8089)
        .basePath("/openhusky-ui")
        .readOnly(false)
        .start()) {
    System.out.println("DevUI -> " + devUi.baseUrl());
}
```

### 3. Spring Boot Auto-Configuration

When both `openhusky-devui` and `openhusky-spring-boot-starter` are on the classpath, enable the mounted Spring MVC workbench in `application.yml` (disabled by default):

```yaml
openhusky:
  devui:
    enabled: true
    path: /openhusky-ui
    read-only: false
    allow-remote: false # Provide a SpringDevUiPrincipalResolver bean for authenticated remote access
```

## Testing

```bash
./mvnw -B -ntp test -pl extensions/openhusky-devui
```
