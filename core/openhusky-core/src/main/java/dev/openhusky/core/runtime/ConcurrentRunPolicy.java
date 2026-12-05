package dev.openhusky.core.runtime;

/**
 * Policy controlling how an incoming {@link AgentSession#prompt} request is handled when
 * another run currently holds the active lease for the same session.
 */
public enum ConcurrentRunPolicy {
    /** Reject concurrent runs immediately with {@link dev.openhusky.core.cluster.SessionBusyException}. Default. */
    REJECT,
    /** Enqueue the incoming user message as a mid-turn Steer signal for the active run. */
    STEER,
    /** Enqueue the incoming user message into the durable Follow-Up queue. */
    FOLLOW_UP,
    /** Publish Abort to the active run, wait up to a bounded grace window for lease release, then start. */
    INTERRUPT
}
