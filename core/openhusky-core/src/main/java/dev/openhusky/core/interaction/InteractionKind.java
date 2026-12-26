package dev.openhusky.core.interaction;

/**
 * Type of durable resumable interaction requested by an {@link InteractionTool} (RFC-033 §3.1).
 */
public enum InteractionKind {
    /** Structured form answered by the authenticated originating user. */
    USER,
    /** Asynchronous external job dispatched via an {@link ExternalJobAdapter} and completed by a verified service callback. */
    EXTERNAL
}
