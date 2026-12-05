package dev.openhusky.sandbox.remote;

/**
 * Vendor-agnostic factory and lifecycle provider for Tier L4 remote sandboxes
 * (e.g. cloud microVMs, E2B, Daytona, Runloop, Kubernetes Agent Sandbox).
 */
public interface RemoteSandboxProvider {

    /**
     * Stable provider identifier matching {@link SandboxHandle#provider()} (e.g. {@code "daytona"}, {@code "e2b"}).
     */
    String providerId();

    /**
     * Provisions a new remote sandbox matching {@code spec} and returns an attached handle.
     */
    RemoteAgentSandbox create(RemoteSandboxSpec spec);

    /**
     * Attaches to an existing remote sandbox described by {@code handle} (for stateless cross-pod handoff).
     */
    RemoteAgentSandbox attach(SandboxHandle handle);

    /**
     * Permanently deletes the remote sandbox and its storage.
     */
    void destroy(SandboxHandle handle);
}
