package dev.openhusky.core.durable;

import dev.openhusky.ai.model.Message;
import dev.openhusky.session.ActiveSessionWindow;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionHead;
import dev.openhusky.session.SessionStore;

import java.util.List;
import java.util.Optional;

/**
 * Shared fail-closed durable adoption guard (RFC-028 §3.2) ensuring an existing session with an
 * active inline {@code PendingApprovalEntry} or an unclosed inline {@code AssistantMessage(tool_calls)}
 * at the branch tail cannot be adopted into durable mode until the inline state is resolved or cancelled.
 */
public final class DurableSessionAdoptionGuard {

    private DurableSessionAdoptionGuard() {}

    public static void verifySafeForDurableAdoption(SessionStore sessionStore, String sessionId) {
        if (sessionStore == null || sessionId == null || sessionId.isBlank()) {
            return;
        }
        Optional<SessionHead> headOpt = sessionStore.loadHead(sessionId);
        if (headOpt.isEmpty()) {
            return;
        }
        SessionHead head = headOpt.get();
        verifyApproval(sessionId, head.snapshot().activePendingApproval());
        sessionStore.loadActiveWindow(sessionId).ifPresent(window -> verifyBatch(sessionId, window.entries()));
    }

    public static void verifySafeForDurableAdoption(ActiveSessionWindow window) {
        String sessionId = window.header().id();
        verifyApproval(sessionId, window.project().activePendingApproval());
        verifyBatch(sessionId, window.entries());
    }

    private static void verifyApproval(String sessionId, Optional<SessionEntry.PendingApprovalEntry> approval) {
        if (approval.isPresent()) {
            throw new DurableSessionConflictException(
                    sessionId,
                    "Session '" + sessionId + "' has an active inline pending approval ('" + approval.get().approvalId()
                            + "'); resolve or cancel it before adopting durable mode");
        }
    }

    private static void verifyBatch(String sessionId, List<SessionEntry> entries) {
        for (int i = entries.size() - 1; i >= 0; i--) {
            SessionEntry entry = entries.get(i);
            if (entry instanceof SessionEntry.MessageEntry me) {
                if (me.message() instanceof Message.AssistantMessage am && am.hasToolCalls()) {
                    throw new DurableSessionConflictException(
                            sessionId,
                            "Session '" + sessionId + "' has an unclosed inline AssistantMessage tool-call batch ('"
                                    + me.id() + "'); resolve or clean up before adopting durable mode");
                }
                break;
            }
        }
    }
}
