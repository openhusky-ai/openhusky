# `openhusky-sandbox-instabox`

Pure JDK 17+ (automatic JDK 21+ Virtual Threads via `HuskyExecutors`) Tier L4 `RemoteSandboxProvider` and `RemoteAgentSandbox` extension for [InstaBox](https://api.instabox.sh) — zero Spring, zero Netty, zero Servlet API, zero JDBC, zero third-party HTTP SDKs.

## Features

- **`InstaBoxSandboxProvider`**: pure-JDK `java.net.http.HttpClient` implementation of `RemoteSandboxProvider` (`create`, `attach`, `destroy`) with async `202` `/v1/operations/{id}` long-polling, idempotent writes (`Idempotency-Key`), and explicit delete confirmation (`X-Confirm-Delete`).
- **`InstaBoxSandbox`**: implements `RemoteAgentSandbox` (`handle`, `suspend`, `resume`, `isRunning`) + full `AgentSandbox` file/exec contract:
  - SSE streaming `exec` (`/v1/machines/{id}/exec`) with cooperative `AbortSignal` cancellation, line callbacks (`onOutputLine`), bounded tail buffers, and JSON fallback.
  - HTTP `Range` file reads (`readBytes` with 0-byte `416` handling), streaming reads (`openReadStream`), parent-creating writes (`writeBytes`), and shell-free `argv` deletion.
  - Automatic wake/resume + single retry on `409 machine_not_running` or `409 operation_conflict`.
  - InstaBox activity leases (`acquireActivityLease` / `releaseActivityLease`) to prevent idle auto-suspend during long agent turns.
  - Strict `SandboxPaths` workspace confinement + server-reported `X-Instabox-File-Path` symlink escape validation.
- **Credential-free cross-pod handoff**: `INSTABOX_API_KEY` stays strictly in memory on `InstaBoxSandboxProvider` and is NEVER serialized into `SandboxHandle` or `SessionStore`.

## Maven Dependency

Import `dev.openhusky:openhusky-bom` (or specify the version directly):

```xml
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-sandbox-instabox</artifactId>
</dependency>
```

Transitively brings `dev.openhusky:openhusky-sandbox` (which provides `SandboxHandle`, `RemoteSandboxSpec`, `RemoteAgentSandbox`, `RemoteSandboxProvider`, `SandboxToolkit`, and `openhusky-core`).

## Quickstart: Provision, Suspend & Cross-Pod Reattach

```java
import dev.openhusky.sandbox.SandboxToolkit;
import dev.openhusky.sandbox.instabox.InstaBoxSandbox;
import dev.openhusky.sandbox.instabox.InstaBoxSandboxProvider;
import dev.openhusky.sandbox.remote.RemoteSandboxSpec;
import dev.openhusky.sandbox.remote.SandboxHandle;

import java.nio.charset.StandardCharsets;

// Reads INSTABOX_API_KEY (and optional INSTABOX_BASE_URL) from environment
InstaBoxSandboxProvider provider = InstaBoxSandboxProvider.fromEnv();

// Brain Pod A: provision, run Agent tools, suspend, persist credential-free SandboxHandle
SandboxHandle handle;
try (InstaBoxSandbox sandbox = provider.create(RemoteSandboxSpec.builder()
        .name("coding-agent-ws")
        .workspaceRoot("/data/home/workspace")
        .vcpus(2)
        .memoryMb(4096)
        .autoSuspendAfterSeconds(1800)
        .build())) {
    sandbox.writeBytes("notes.txt", "checkpoint-from-pod-a".getBytes(StandardCharsets.UTF_8));
    // Mount all 6 standard sandbox tools onto AgentRuntime:
    // AgentRuntime.builder()...tools(SandboxToolkit.tools(sandbox))...
    sandbox.suspend();
    handle = sandbox.handle();
} // close() releases only local client state — remote VM remains intact & suspended

// Persist handle.toStateMap() inside SessionEntry.StatePatchEntry (zero credentials!)
String serializedHandle = handle.toJson();

// Brain Pod B: restore handle from SessionStore, reattach & auto-resume
SandboxHandle restored = SandboxHandle.fromJson(serializedHandle);
try (InstaBoxSandbox reattached = provider.attach(restored)) {
    byte[] data = reattached.readBytes("notes.txt", 4096);
}

// Permanent cleanup when the workflow finishes
provider.destroy(restored);
```

## Reference Template for Other L4 Providers

`openhusky-sandbox-instabox` is intentionally structured as a clean, copy-friendly template for building additional vendor-specific Tier L4 extensions against the vendor-neutral SPI in `openhusky-sandbox` (`dev.openhusky.sandbox.remote`), such as:

- **Daytona** (`extensions/openhusky-sandbox-daytona`)
- **Runloop** (`extensions/openhusky-sandbox-runloop`)
- **E2B** (`extensions/openhusky-sandbox-e2b`)
- **Kubernetes `agent-sandbox`** (`extensions/openhusky-sandbox-k8s`)

To author a new provider extension:
1. Create a module under `extensions/openhusky-sandbox-<vendor>` with `<parent><relativePath>../../pom.xml</relativePath></parent>` depending ONLY on `dev.openhusky:openhusky-sandbox`.
2. Implement `RemoteSandboxProvider` (`providerId()`, `create(...)`, `attach(...)`, `destroy(...)`) keeping all vendor credentials strictly in memory on the provider.
3. Implement `RemoteAgentSandbox` (`handle()`, `suspend()`, `resume()`, `isRunning()` + `AgentSandbox` file/exec operations) using `SandboxPaths` for POSIX workspace confinement and `ProviderConfig.effectiveHttpClient()` / `ProviderConfig.sharedObjectMapper()` for zero-framework I/O.
4. Add an offline JDK `HttpServer` wire test + ArchUnit guardrail test (like `InstaBoxSandboxTest` and `InstaBoxSandboxArchitectureGuardrailTest`).

## Testing

```bash
# Offline unit, wire & ArchUnit tests
./mvnw -B -ntp test -pl extensions/openhusky-sandbox-instabox -am

# Live integration test (requires INSTABOX_API_KEY and INSTABOX_MACHINE_ID)
./mvnw -B -ntp -Plive-tests -pl extensions/openhusky-sandbox-instabox -am -Dtest=InstaBoxLiveIntegrationTest test
```
