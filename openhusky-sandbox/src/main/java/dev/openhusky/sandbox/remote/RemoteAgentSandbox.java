package dev.openhusky.sandbox.remote;

import dev.openhusky.sandbox.AgentSandbox;

/**
 * Tier L4 remote cloud/VM {@link AgentSandbox} with explicit suspend/resume lifecycle
 * and a serializable {@link SandboxHandle} for cross-pod reattachment.
 *
 * <p>Calling {@link #close()} releases only local client resources and MUST NOT destroy the
 * remote sandbox; permanent deletion is performed via {@link RemoteSandboxProvider#destroy(SandboxHandle)}.</p>
 */
public interface RemoteAgentSandbox extends AgentSandbox {

    /**
     * Returns the immutable, credential-free handle identifying this remote sandbox.
     */
    SandboxHandle handle();

    /**
     * Suspends/pauses the remote sandbox while preserving its persistent workspace disk.
     */
    void suspend();

    /**
     * Wakes, resumes, or starts the remote sandbox until it is running and ready for I/O.
     */
    void resume();

    /**
     * Returns {@code true} if the remote sandbox is currently in the running state.
     */
    boolean isRunning();
}
