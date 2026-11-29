package dev.openhusky.harness;

import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionProjector;
import dev.openhusky.session.SessionStore;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Subscribes to {@link dev.openhusky.core.runtime.AgentSession} lifecycle events for a
 * {@link HarnessSessionManager.ManagedSession}: maintains live pending approvals and model/permission state,
 * derives automatic titles on blank sessions, and records retry/run-error custom entries.
 */
final class HarnessSessionEventRecorder {

    private final SessionStore store;
    private final HarnessProfiles profiles;

    HarnessSessionEventRecorder(SessionStore store, HarnessProfiles profiles) {
        this.store = Objects.requireNonNull(store, "store");
        this.profiles = Objects.requireNonNull(profiles, "profiles");
    }

    void subscribe(HarnessSessionManager.ManagedSession managed) {
        managed.agentSession.subscribe(event -> {
            switch (event) {
                case AgentEvent.RunStarted ignored -> managed.pendingApprovals.clear();
                case AgentEvent.TurnStarted ts -> {
                    if (managed.lastUserPrompt == null && ts.userPrompt() != null && !ts.userPrompt().isBlank()) {
                        managed.lastUserPrompt = ts.userPrompt().trim();
                    }
                }
                case AgentEvent.ApprovalRequested ar -> managed.pendingApprovals.put(
                        ar.approvalId(),
                        new HarnessSessionManager.PendingApprovalDto(
                                ar.approvalId(),
                                ar.toolCallId(),
                                ar.toolName(),
                                ar.argumentsJson(),
                                ar.reason(),
                                ar.timestamp() != null ? ar.timestamp().toString() : Instant.now().toString()
                        )
                );
                case AgentEvent.ApprovalResolved ar -> managed.pendingApprovals.remove(ar.approvalId());
                case AgentEvent.ModelChanged mc -> {
                    if (mc.modelId() != null && !mc.modelId().isBlank()) {
                        managed.modelId = mc.modelId();
                    }
                    if (mc.reasoningEffort() != null && !mc.reasoningEffort().isBlank()) {
                        managed.reasoningEffort = HarnessSessionViewMapper.parseEffort(
                                mc.reasoningEffort(), managed.reasoningEffort);
                    }
                }
                case AgentEvent.PermissionPolicyChanged ppc -> {
                    if (ppc.modeName() != null && !ppc.modeName().isBlank()) {
                        try {
                            managed.permissionMode = HarnessPermissionMode.fromId(ppc.modeName());
                        } catch (IllegalArgumentException ignored) {
                            // Ignore custom mode names not in HarnessPermissionMode
                        }
                    }
                }
                case AgentEvent.RunFinished rf -> {
                    managed.pendingApprovals.clear();
                    autoTitleIfBlank(managed);
                    RunTerminationReason reason = rf.terminationReason();
                    if (reason != null) {
                        switch (reason) {
                            case MAX_STEPS -> recordRunError(
                                    managed.id,
                                    "Stopped: reached maximum steps per turn (" + profiles.maxStepsPerTurn()
                                            + "). Send \"continue\" or raise Max Steps in Settings to keep going."
                            );
                            case TOKEN_BUDGET_EXHAUSTED -> recordRunError(
                                    managed.id,
                                    "Stopped: reached token budget limit for this run."
                            );
                            case DURATION_BUDGET_EXHAUSTED -> recordRunError(
                                    managed.id,
                                    "Stopped: reached maximum duration limit for this run."
                            );
                            case MODEL_MAX_TOKENS -> recordRunError(
                                    managed.id,
                                    "Response truncated: model reached its maximum output token limit."
                            );
                            default -> {}
                        }
                    }
                }
                case AgentEvent.ModelRetryScheduled mrs -> recordModelRetry(managed.id, mrs);
                case AgentEvent.RunError re -> {
                    managed.pendingApprovals.clear();
                    recordRunError(managed.id, re.message());
                }
                default -> {}
            }
        });
    }

    private void recordModelRetry(String sessionId, AgentEvent.ModelRetryScheduled mrs) {
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("attempt", mrs.attempt());
            payload.put("maxRetries", mrs.maxRetries());
            payload.put("delayMs", Math.max(0L, mrs.delayMs()));
            payload.put("reason", mrs.reason() != null ? mrs.reason() : "");
            Instant ts = mrs.timestamp() != null ? mrs.timestamp() : Instant.now();
            store.appendToLeaf(sessionId, leaf -> new SessionEntry.CustomEntry(
                    UUID.randomUUID().toString(),
                    leaf,
                    ts,
                    HarnessSessionManager.CUSTOM_MODEL_RETRY_TYPE,
                    payload,
                    false
            ));
        } catch (Exception ignored) {
            // Best-effort retry telemetry recording
        }
    }

    private void recordRunError(String sessionId, String rawMessage) {
        try {
            String message = (rawMessage != null && !rawMessage.isBlank())
                    ? rawMessage.trim()
                    : "Run failed";
            store.appendToLeaf(sessionId, leaf -> new SessionEntry.CustomEntry(
                    UUID.randomUUID().toString(),
                    leaf,
                    Instant.now(),
                    HarnessSessionManager.CUSTOM_RUN_ERROR_TYPE,
                    Map.of("message", message),
                    false
            ));
        } catch (Exception ignored) {
            // Best-effort error recording
        }
    }

    private void autoTitleIfBlank(HarnessSessionManager.ManagedSession managed) {
        String prompt = managed.lastUserPrompt;
        try {
            List<SessionEntry> branch = store.getActiveBranch(managed.id);
            String projectedTitle = SessionProjector.project(branch).title();
            if (projectedTitle != null && !projectedTitle.isBlank()) {
                return;
            }
            String autoTitle = deriveAutoTitle(prompt, branch);
            if (autoTitle == null || autoTitle.isBlank()) {
                return;
            }
            store.appendToLeaf(managed.id, leaf -> new SessionEntry.SessionInfoEntry(
                    UUID.randomUUID().toString(),
                    leaf,
                    Instant.now(),
                    autoTitle,
                    Map.of("autoGenerated", true)
            ));
        } catch (Exception ignored) {
            // Best-effort auto-titling
        }
    }

    private static String deriveAutoTitle(String lastUserPrompt, List<SessionEntry> branch) {
        if (lastUserPrompt != null && !lastUserPrompt.isBlank()) {
            String singleLine = lastUserPrompt.replaceAll("\\s+", " ").trim();
            return singleLine.length() > 56 ? singleLine.substring(0, 53) + "..." : singleLine;
        }
        boolean foundUserImage = false;
        for (SessionEntry entry : branch) {
            if (entry instanceof SessionEntry.MessageEntry me && me.message() instanceof Message.UserMessage um) {
                String text = um.plainText();
                if (text != null && !text.isBlank()) {
                    String singleLine = text.replaceAll("\\s+", " ").trim();
                    return singleLine.length() > 56 ? singleLine.substring(0, 53) + "..." : singleLine;
                }
                for (ContentBlock cb : um.content()) {
                    if (cb instanceof ContentBlock.ImageBlock) {
                        foundUserImage = true;
                        break;
                    }
                }
            }
        }
        return foundUserImage ? "[Image]" : null;
    }
}
