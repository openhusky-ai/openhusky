package dev.openhusky.core.runtime;

/**
 * Policy controlling what happens when a new {@link AgentSession#prompt} arrives while the
 * session branch has an unresolved suspended {@link dev.openhusky.session.SessionEntry.PendingApprovalEntry}.
 */
public enum PendingApprovalPolicy {
    /**
     * Marks the dangling approval {@code SUPERSEDED}, appends a complete {@code Message.ToolMessage}
     * closing all tool calls from the suspended assistant turn, and proceeds with the new user message.
     * Guarantees LLM providers never reject the conversation for unclosed tool calls. Default.
     */
    SUPERSEDE_AND_CONTINUE,
    /**
     * Rejects new prompts with {@link PendingApprovalConflictException} until the pending approval
     * is resolved via {@link AgentSession#resumeApproval}.
     */
    REJECT_UNTIL_RESOLVED
}
