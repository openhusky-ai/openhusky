package io.github.huskyruntime.studio;

import io.github.huskyruntime.agui.AgUiRunInput;
import io.github.huskyruntime.agui.AgUiRunner;
import io.github.huskyruntime.ai.model.ContentBlock;
import io.github.huskyruntime.ai.model.Message;
import io.github.huskyruntime.ai.model.ReasoningEffort;
import io.github.huskyruntime.ai.model.TokenUsage;
import io.github.huskyruntime.core.context.ContextPipeline;
import io.github.huskyruntime.core.event.AgentEvent;
import io.github.huskyruntime.core.runtime.AgentSession;
import io.github.huskyruntime.core.runtime.RunTerminationReason;
import io.github.huskyruntime.core.tool.Principal;
import io.github.huskyruntime.session.SessionEntry;
import io.github.huskyruntime.session.SessionHeader;
import io.github.huskyruntime.session.SessionProjection;
import io.github.huskyruntime.session.SessionProjector;
import io.github.huskyruntime.session.SessionQuery;
import io.github.huskyruntime.session.SessionStore;
import io.github.huskyruntime.session.SessionSummary;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Coordinates durable SQLite-backed sessions, per-session profiles, live model/permission switches,
 * fork/rewind/compact operations, and live {@code IDLE}/{@code RUNNING}/{@code WAITING_APPROVAL} status.
 */
public final class StudioSessionManager {

    private static final String META_PROFILE_ID = "profileId";
    private static final String CUSTOM_PERMISSION_TYPE = "studio:permission_mode";
    private static final String CUSTOM_RUN_ERROR_TYPE = "studio:run_error";
    private static final String CUSTOM_MODEL_RETRY_TYPE = "studio:model_retry";

    public record PendingApprovalDto(
            String approvalId,
            String toolCallId,
            String toolName,
            String argumentsJson,
            String reason,
            String timestamp
    ) {}

    public record UsageDto(
            int inputTokens,
            int outputTokens,
            int cacheReadTokens,
            int cacheWriteTokens,
            int totalTokens
    ) {
        static UsageDto from(TokenUsage usage) {
            TokenUsage u = usage == null ? TokenUsage.ZERO : usage;
            return new UsageDto(u.inputTokens(), u.outputTokens(), u.cacheReadTokens(), u.cacheWriteTokens(), u.totalTokens());
        }
    }

    public record SessionSummaryDto(
            String id,
            String title,
            String profileId,
            String modelId,
            String reasoningEffort,
            String permissionMode,
            String status,
            List<PendingApprovalDto> pendingApprovals,
            int entryCount,
            int messageCount,
            String parentSessionId,
            String parentEntryId,
            String leafEntryId,
            String createdAt,
            String updatedAt,
            UsageDto usage,
            int contextTokens
    ) {}

    public record SessionDetailDto(
            String id,
            String title,
            String profileId,
            String modelId,
            String reasoningEffort,
            String permissionMode,
            String status,
            List<PendingApprovalDto> pendingApprovals,
            int entryCount,
            int messageCount,
            String parentSessionId,
            String parentEntryId,
            String leafEntryId,
            String createdAt,
            String updatedAt,
            UsageDto usage,
            int contextTokens,
            List<Map<String, Object>> entries,
            Map<String, Map<String, Object>> projectedState
    ) {}

    private static final class ManagedSession {
        final String id;
        final String profileId;
        final AgentSession agentSession;
        final ReentrantLock lock = new ReentrantLock();
        volatile String modelId;
        volatile ReasoningEffort reasoningEffort;
        volatile StudioPermissionMode permissionMode;
        final Map<String, PendingApprovalDto> pendingApprovals = new ConcurrentHashMap<>();
        volatile String lastUserPrompt;

        ManagedSession(
                String id,
                String profileId,
                AgentSession agentSession,
                String modelId,
                ReasoningEffort reasoningEffort,
                StudioPermissionMode permissionMode
        ) {
            this.id = id;
            this.profileId = profileId;
            this.agentSession = agentSession;
            this.modelId = modelId;
            this.reasoningEffort = reasoningEffort;
            this.permissionMode = permissionMode;
        }
    }

    private final SessionStore store;
    private final StudioProfiles profiles;
    private final StudioModelRegistry modelRegistry;
    private final ConcurrentHashMap<String, ManagedSession> activeHandles = new ConcurrentHashMap<>();
    private final ReentrantLock lifecycleLock = new ReentrantLock();
    private volatile AgUiRunner runner;

    public StudioSessionManager(
            SessionStore store,
            StudioProfiles profiles,
            StudioModelRegistry modelRegistry
    ) {
        this.store = Objects.requireNonNull(store, "store");
        this.profiles = Objects.requireNonNull(profiles, "profiles");
        this.modelRegistry = Objects.requireNonNull(modelRegistry, "modelRegistry");
    }

    public void attachRunner(AgUiRunner runner) {
        this.runner = Objects.requireNonNull(runner, "runner");
    }

    public List<SessionSummaryDto> listSessions(String query, int limit) {
        int effectiveLimit = limit <= 0 ? SessionQuery.DEFAULT_LIMIT : Math.min(limit, 200);
        SessionQuery sessionQuery = SessionQuery.builder()
                .textQuery(query)
                .includeForkedChildren(true)
                .limit(effectiveLimit)
                .build();
        List<SessionSummary> summaries = store.list(sessionQuery);
        List<SessionSummaryDto> out = new ArrayList<>(summaries.size());
        for (SessionSummary summary : summaries) {
            out.add(toSummaryDto(summary));
        }
        return out;
    }

    public SessionSummaryDto createSession(
            String title,
            String profileId,
            String modelId,
            String reasoningEffortRaw,
            String permissionModeRaw
    ) {
        String effectiveProfileId = resolveProfileId(profileId);
        StudioProfiles.ProfileDescriptor profile = profiles.require(effectiveProfileId);
        StudioModelRegistry.RegisteredModel model = (modelId == null || modelId.isBlank())
                ? modelRegistry.defaultModel()
                : modelRegistry.require(modelId);
        ReasoningEffort effort = parseEffort(reasoningEffortRaw, ReasoningEffort.NONE);
        StudioPermissionMode permMode = (permissionModeRaw == null || permissionModeRaw.isBlank())
                ? profile.defaultPermissionMode()
                : StudioPermissionMode.fromId(permissionModeRaw);

        String sessionId = UUID.randomUUID().toString();
        SessionHeader header = SessionHeader.builder(sessionId)
                .agentId(effectiveProfileId)
                .metadata(Map.of(META_PROFILE_ID, effectiveProfileId))
                .build();
        store.create(header);

        if (title != null && !title.isBlank()) {
            store.append(sessionId, new SessionEntry.SessionInfoEntry(
                    UUID.randomUUID().toString(),
                    null,
                    Instant.now(),
                    title.trim(),
                    Map.of()
            ));
        }

        ManagedSession managed = openAndConfigureHandle(header, profile, model, effort, permMode, true);
        activeHandles.put(sessionId, managed);
        return toSummaryDto(store.getHeader(sessionId).orElse(header), managed);
    }

    public Optional<SessionDetailDto> getSessionDetail(String sessionId) {
        SessionHeader.requireSafeSessionId(sessionId);
        Optional<SessionHeader> headerOpt = store.getHeader(sessionId);
        if (headerOpt.isEmpty()) {
            return Optional.empty();
        }
        SessionHeader header = headerOpt.get();
        List<SessionEntry> branch = store.getActiveBranch(sessionId);
        ManagedSession managed = ensureHandle(header, branch);
        return Optional.of(toDetailDto(header, branch, managed));
    }

    public AgentSession resolveForAgUiRun(AgUiRunInput input, Principal principal) {
        String threadId = input.effectiveThreadId();
        SessionHeader.requireSafeSessionId(threadId);
        lifecycleLock.lock();
        try {
            Optional<SessionHeader> existing = store.getHeader(threadId);
            if (existing.isEmpty()) {
                Map<String, Object> props = input.forwardedProps();
                String profileId = resolveProfileId(stringProp(props, "profileId"));
                StudioProfiles.ProfileDescriptor profile = profiles.require(profileId);
                String modelId = stringProp(props, "modelId");
                StudioModelRegistry.RegisteredModel model = (modelId != null)
                        ? modelRegistry.require(modelId)
                        : modelRegistry.defaultModel();
                ReasoningEffort effort = parseEffort(stringProp(props, "reasoningEffort"), ReasoningEffort.NONE);
                String permRaw = stringProp(props, "permissionMode");
                StudioPermissionMode permMode = permRaw != null
                        ? StudioPermissionMode.fromId(permRaw)
                        : profile.defaultPermissionMode();

                SessionHeader header = SessionHeader.builder(threadId)
                        .principalId(principal != null ? principal.id() : SessionHeader.DEFAULT_PRINCIPAL_ID)
                        .agentId(profileId)
                        .metadata(Map.of(META_PROFILE_ID, profileId))
                        .build();
                store.create(header);
                ManagedSession managed = openAndConfigureHandle(header, profile, model, effort, permMode, true);
                activeHandles.put(threadId, managed);
                return managed.agentSession;
            }
            SessionHeader header = existing.get();
            List<SessionEntry> branch = store.getActiveBranch(threadId);
            ManagedSession managed = ensureHandle(header, branch);
            return managed.agentSession;
        } finally {
            lifecycleLock.unlock();
        }
    }

    public SessionSummaryDto forkSession(String sourceSessionId, String fromEntryId, String title) {
        SessionHeader.requireSafeSessionId(sourceSessionId);
        SessionHeader sourceHeader = store.getHeader(sourceSessionId)
                .orElseThrow(() -> new IllegalArgumentException("Session not found: " + sourceSessionId));

        List<SessionEntry> sourceBranch = store.getActiveBranch(sourceSessionId);
        ManagedSession sourceManaged = ensureHandle(sourceHeader, sourceBranch);

        String effectiveFrom = (fromEntryId != null && !fromEntryId.isBlank()) ? fromEntryId.trim() : null;
        String newId = UUID.randomUUID().toString();
        SessionHeader targetHeader = SessionHeader.builder(newId)
                .tenantId(sourceHeader.tenantId())
                .principalId(sourceHeader.principalId())
                .agentId(sourceManaged.profileId)
                .parentSessionId(sourceSessionId)
                .parentEntryId(effectiveFrom)
                .metadata(Map.of(META_PROFILE_ID, sourceManaged.profileId))
                .build();

        store.fork(sourceSessionId, effectiveFrom, targetHeader);
        if (title != null && !title.isBlank()) {
            store.appendToLeaf(newId, leaf -> new SessionEntry.SessionInfoEntry(
                    UUID.randomUUID().toString(),
                    leaf,
                    Instant.now(),
                    title.trim(),
                    Map.of()
            ));
        }

        StudioProfiles.ProfileDescriptor profile = profiles.require(sourceManaged.profileId);
        StudioModelRegistry.RegisteredModel model = modelRegistry.find(sourceManaged.modelId)
                .orElseGet(modelRegistry::defaultModel);
        ManagedSession forkedManaged = openAndConfigureHandle(
                targetHeader,
                profile,
                model,
                sourceManaged.reasoningEffort,
                sourceManaged.permissionMode,
                false
        );
        activeHandles.put(newId, forkedManaged);
        SessionHeader saved = store.getHeader(newId).orElse(targetHeader);
        return toSummaryDto(saved, forkedManaged);
    }

    public SessionDetailDto rewindSession(String sessionId, String entryId) {
        SessionHeader.requireSafeSessionId(sessionId);
        if (entryId == null || entryId.isBlank()) {
            throw new IllegalArgumentException("Field 'entryId' is required");
        }
        if (isRunning(sessionId)) {
            throw new IllegalStateException("Cannot rewind session while a run is in progress");
        }
        SessionHeader header = store.getHeader(sessionId)
                .orElseThrow(() -> new IllegalArgumentException("Session not found: " + sessionId));
        List<SessionEntry> branch = store.getActiveBranch(sessionId);
        ManagedSession managed = ensureHandle(header, branch);
        managed.lock.lock();
        try {
            managed.agentSession.rewindTo(entryId.trim());
            List<SessionEntry> rewoundBranch = store.getActiveBranch(sessionId);
            syncHandleFromBranch(managed, rewoundBranch);
            return toDetailDto(header, rewoundBranch, managed);
        } finally {
            managed.lock.unlock();
        }
    }

    public SessionSummaryDto updateModel(String sessionId, String modelId, String reasoningEffortRaw) {
        SessionHeader.requireSafeSessionId(sessionId);
        SessionHeader header = store.getHeader(sessionId)
                .orElseThrow(() -> new IllegalArgumentException("Session not found: " + sessionId));
        List<SessionEntry> branch = store.getActiveBranch(sessionId);
        ManagedSession managed = ensureHandle(header, branch);

        StudioModelRegistry.RegisteredModel targetModel = (modelId != null && !modelId.isBlank())
                ? modelRegistry.require(modelId)
                : modelRegistry.find(managed.modelId).orElseGet(modelRegistry::defaultModel);
        ReasoningEffort targetEffort = (reasoningEffortRaw != null && !reasoningEffortRaw.isBlank())
                ? parseEffort(reasoningEffortRaw, managed.reasoningEffort)
                : managed.reasoningEffort;

        managed.lock.lock();
        try {
            boolean modelChanged = !targetModel.spec().id().equals(managed.agentSession.activeModel().id());
            boolean effortChanged = reasoningEffortRaw != null && !reasoningEffortRaw.isBlank()
                    && targetEffort != managed.agentSession.activeReasoningEffort();
            managed.modelId = targetModel.spec().id();
            managed.reasoningEffort = targetEffort;
            if (modelChanged) {
                managed.agentSession.setModel(targetModel.spec(), targetModel.client(), targetEffort);
            } else if (effortChanged) {
                managed.agentSession.setReasoningEffort(targetEffort);
            }
        } finally {
            managed.lock.unlock();
        }
        return toSummaryDto(header, managed);
    }

    public SessionSummaryDto updatePermissionMode(String sessionId, String modeRaw) {
        SessionHeader.requireSafeSessionId(sessionId);
        StudioPermissionMode mode = StudioPermissionMode.fromId(modeRaw);
        SessionHeader header = store.getHeader(sessionId)
                .orElseThrow(() -> new IllegalArgumentException("Session not found: " + sessionId));
        List<SessionEntry> branch = store.getActiveBranch(sessionId);
        ManagedSession managed = ensureHandle(header, branch);

        managed.lock.lock();
        try {
            managed.permissionMode = mode;
            managed.agentSession.setPermissionPolicy(mode.policy(), mode.id());
            store.appendToLeaf(sessionId, leaf -> new SessionEntry.CustomEntry(
                    UUID.randomUUID().toString(),
                    leaf,
                    Instant.now(),
                    CUSTOM_PERMISSION_TYPE,
                    Map.of("mode", mode.id()),
                    false
            ));
        } finally {
            managed.lock.unlock();
        }
        return toSummaryDto(header, managed);
    }

    public Map<String, Object> compactSession(String sessionId) {
        SessionHeader.requireSafeSessionId(sessionId);
        if (isRunning(sessionId)) {
            throw new IllegalStateException("Cannot compact session while a run is in progress");
        }
        SessionHeader header = store.getHeader(sessionId)
                .orElseThrow(() -> new IllegalArgumentException("Session not found: " + sessionId));
        List<SessionEntry> branch = store.getActiveBranch(sessionId);
        ManagedSession managed = ensureHandle(header, branch);

        boolean compacted = managed.agentSession.compactNow();
        List<SessionEntry> updatedBranch = store.getActiveBranch(sessionId);
        SessionDetailDto detail = toDetailDto(header, updatedBranch, managed);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("compacted", compacted);
        result.put("session", detail);
        return result;
    }

    public boolean deleteSession(String sessionId) {
        SessionHeader.requireSafeSessionId(sessionId);
        if (runner != null && runner.isRunning(sessionId)) {
            runner.abort(sessionId, "Session deleted");
        }
        activeHandles.remove(sessionId);
        return store.delete(sessionId);
    }

    /**
     * Evicts cached {@link AgentSession} handles for idle sessions so newly hot-reloaded
     * providers, MCP tools, or web search tools take effect on the next turn without disrupting active runs.
     */
    public void invalidateIdleHandles() {
        lifecycleLock.lock();
        try {
            activeHandles.keySet().removeIf(sessionId -> !isRunning(sessionId));
        } finally {
            lifecycleLock.unlock();
        }
    }

    private ManagedSession ensureHandle(SessionHeader header, List<SessionEntry> branch) {
        ManagedSession existing = activeHandles.get(header.id());
        if (existing != null) {
            return existing;
        }
        lifecycleLock.lock();
        try {
            existing = activeHandles.get(header.id());
            if (existing != null) {
                return existing;
            }
            String profileId = extractProfileId(header);
            StudioProfiles.ProfileDescriptor profile = profiles.find(profileId)
                    .orElseGet(() -> profiles.require(StudioProfiles.CODING_OPS));

            SessionProjection projection = SessionProjector.project(branch);
            StudioModelRegistry.RegisteredModel model = resolveModelFromProjection(projection);
            ReasoningEffort effort = resolveEffortFromProjection(projection);
            StudioPermissionMode permMode = resolvePermissionFromBranch(branch, profile.defaultPermissionMode());

            ManagedSession created = openAndConfigureHandle(header, profile, model, effort, permMode, false);
            activeHandles.put(header.id(), created);
            return created;
        } finally {
            lifecycleLock.unlock();
        }
    }

    private ManagedSession openAndConfigureHandle(
            SessionHeader header,
            StudioProfiles.ProfileDescriptor profile,
            StudioModelRegistry.RegisteredModel model,
            ReasoningEffort effort,
            StudioPermissionMode permMode,
            boolean persistInitialState
    ) {
        Principal principal = new Principal(header.principalId(), header.tenantId(), Map.of());
        AgentSession session = profile.runtime().openSession(header.id(), principal);
        ManagedSession managed = new ManagedSession(
                header.id(),
                profile.id(),
                session,
                model.spec().id(),
                effort,
                permMode
        );
        if (persistInitialState) {
            session.setModel(model.spec(), model.client(), effort);
            session.setPermissionPolicy(permMode.policy(), permMode.id());
            store.appendToLeaf(header.id(), leaf -> new SessionEntry.CustomEntry(
                    UUID.randomUUID().toString(),
                    leaf,
                    Instant.now(),
                    CUSTOM_PERMISSION_TYPE,
                    Map.of("mode", permMode.id()),
                    false
            ));
        } else {
            // Apply runtime config without appending duplicate entries during reload/fork
            syncRuntimeWithoutEntries(managed, model, effort, permMode);
        }
        subscribeEvents(managed);
        return managed;
    }

    private static void syncRuntimeWithoutEntries(
            ManagedSession managed,
            StudioModelRegistry.RegisteredModel model,
            ReasoningEffort effort,
            StudioPermissionMode permMode
    ) {
        // Set permission policy (does not write to SessionStore)
        managed.agentSession.setPermissionPolicy(permMode.policy(), permMode.id());
        managed.modelId = model.spec().id();
        managed.reasoningEffort = effort;
        managed.permissionMode = permMode;
        // Note: AgentSession.setModel appends a ModelChangeEntry. Only call it if the active model differs
        // from runtime default so reloading existing sessions doesn't spam ModelChangeEntry.
        if (!model.spec().id().equals(managed.agentSession.activeModel().id())
                || effort != managed.agentSession.activeReasoningEffort()) {
            // If different from runtime default, ensure the session uses the right model/client/effort atomically
            managed.agentSession.setModel(model.spec(), model.client(), effort);
        }
    }

    private void syncHandleFromBranch(ManagedSession managed, List<SessionEntry> branch) {
        StudioProfiles.ProfileDescriptor profile = profiles.require(managed.profileId);
        SessionProjection projection = SessionProjector.project(branch);
        StudioModelRegistry.RegisteredModel model = resolveModelFromProjection(projection);
        ReasoningEffort effort = resolveEffortFromProjection(projection);
        StudioPermissionMode permMode = resolvePermissionFromBranch(branch, profile.defaultPermissionMode());
        managed.modelId = model.spec().id();
        managed.reasoningEffort = effort;
        managed.permissionMode = permMode;
        managed.agentSession.setPermissionPolicy(permMode.policy(), permMode.id());
    }

    private void subscribeEvents(ManagedSession managed) {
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
                        new PendingApprovalDto(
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
                        managed.reasoningEffort = parseEffort(mc.reasoningEffort(), managed.reasoningEffort);
                    }
                }
                case AgentEvent.PermissionPolicyChanged ppc -> {
                    if (ppc.modeName() != null && !ppc.modeName().isBlank()) {
                        try {
                            managed.permissionMode = StudioPermissionMode.fromId(ppc.modeName());
                        } catch (IllegalArgumentException ignored) {
                            // Ignore custom mode names not in StudioPermissionMode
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
                    CUSTOM_MODEL_RETRY_TYPE,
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
                    CUSTOM_RUN_ERROR_TYPE,
                    Map.of("message", message),
                    false
            ));
        } catch (Exception ignored) {
            // Best-effort error recording
        }
    }

    private void autoTitleIfBlank(ManagedSession managed) {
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

    private SessionSummaryDto toSummaryDto(SessionSummary summary) {
        List<SessionEntry> branch = store.getActiveBranch(summary.id());
        Optional<SessionHeader> headerOpt = store.getHeader(summary.id());
        ManagedSession managed = activeHandles.get(summary.id());

        String profileId = managed != null
                ? managed.profileId
                : headerOpt.map(StudioSessionManager::extractProfileId).orElse(resolveProfileId(summary.agentId()));
        StudioProfiles.ProfileDescriptor profile = profiles.find(profileId)
                .orElseGet(() -> profiles.require(StudioProfiles.CODING_OPS));

        SessionProjection projection = SessionProjector.project(branch);
        String modelId = managed != null ? managed.modelId : resolveModelFromProjection(projection).spec().id();
        ReasoningEffort effort = managed != null ? managed.reasoningEffort : resolveEffortFromProjection(projection);
        StudioPermissionMode permMode = managed != null
                ? managed.permissionMode
                : resolvePermissionFromBranch(branch, profile.defaultPermissionMode());

        String title = (summary.title() != null && !summary.title().isBlank())
                ? summary.title()
                : projection.title();

        return buildSummaryDto(
                summary.id(),
                title,
                profile.id(),
                modelId,
                effort,
                permMode,
                managed,
                summary.entryCount(),
                branch,
                summary.parentSessionId(),
                headerOpt.map(SessionHeader::parentEntryId).orElse(null),
                summary.leafEntryId(),
                summary.createdAt(),
                summary.updatedAt()
        );
    }

    private SessionSummaryDto toSummaryDto(SessionHeader header, ManagedSession managed) {
        List<SessionEntry> branch = store.getActiveBranch(header.id());
        List<SessionEntry> allEntries = store.getAllEntries(header.id());
        SessionProjection projection = SessionProjector.project(branch);
        Instant updatedAt = branch.isEmpty() ? header.createdAt() : branch.getLast().timestamp();
        String leaf = store.currentLeafId(header.id()).orElse(null);

        return buildSummaryDto(
                header.id(),
                projection.title(),
                managed.profileId,
                managed.modelId,
                managed.reasoningEffort,
                managed.permissionMode,
                managed,
                allEntries.size(),
                branch,
                header.parentSessionId(),
                header.parentEntryId(),
                leaf,
                header.createdAt(),
                updatedAt
        );
    }

    private SessionSummaryDto buildSummaryDto(
            String id,
            String title,
            String profileId,
            String modelId,
            ReasoningEffort effort,
            StudioPermissionMode permMode,
            ManagedSession managed,
            int entryCount,
            List<SessionEntry> branch,
            String parentSessionId,
            String parentEntryId,
            String leafEntryId,
            Instant createdAt,
            Instant updatedAt
    ) {
        List<PendingApprovalDto> approvals = managed == null
                ? List.of()
                : List.copyOf(managed.pendingApprovals.values());
        String status = resolveStatus(id, approvals);
        BranchStats stats = computeBranchStats(branch);

        return new SessionSummaryDto(
                id,
                title,
                profileId,
                modelId,
                effort.name(),
                permMode.id(),
                status,
                approvals,
                entryCount,
                stats.messageCount(),
                parentSessionId,
                parentEntryId,
                leafEntryId,
                createdAt != null ? createdAt.toString() : null,
                updatedAt != null ? updatedAt.toString() : null,
                UsageDto.from(stats.usage()),
                stats.contextTokens()
        );
    }

    private SessionDetailDto toDetailDto(SessionHeader header, List<SessionEntry> branch, ManagedSession managed) {
        SessionProjection projection = SessionProjector.project(branch);
        List<SessionEntry> allEntries = store.getAllEntries(header.id());
        Instant updatedAt = branch.isEmpty() ? header.createdAt() : branch.getLast().timestamp();
        String leaf = store.currentLeafId(header.id()).orElse(null);
        List<PendingApprovalDto> approvals = managed == null
                ? List.of()
                : List.copyOf(managed.pendingApprovals.values());
        String status = resolveStatus(header.id(), approvals);
        BranchStats stats = computeBranchStats(branch);

        List<Map<String, Object>> encodedEntries = new ArrayList<>(branch.size());
        for (SessionEntry entry : branch) {
            encodedEntries.add(encodeEntryForUi(entry));
        }

        return new SessionDetailDto(
                header.id(),
                projection.title(),
                managed.profileId,
                managed.modelId,
                managed.reasoningEffort.name(),
                managed.permissionMode.id(),
                status,
                approvals,
                allEntries.size(),
                stats.messageCount(),
                header.parentSessionId(),
                header.parentEntryId(),
                leaf,
                header.createdAt().toString(),
                updatedAt.toString(),
                UsageDto.from(stats.usage()),
                stats.contextTokens(),
                encodedEntries,
                projection.state()
        );
    }

    private String resolveStatus(String sessionId, List<PendingApprovalDto> approvals) {
        if (!isRunning(sessionId)) {
            return "IDLE";
        }
        return approvals.isEmpty() ? "RUNNING" : "WAITING_APPROVAL";
    }

    private boolean isRunning(String sessionId) {
        return runner != null && runner.isRunning(sessionId);
    }

    private StudioModelRegistry.RegisteredModel resolveModelFromProjection(SessionProjection projection) {
        if (projection.activeModel() != null) {
            Optional<StudioModelRegistry.RegisteredModel> found = modelRegistry.find(projection.activeModel().modelId());
            if (found.isPresent()) {
                return found.get();
            }
        }
        return modelRegistry.defaultModel();
    }

    private static ReasoningEffort resolveEffortFromProjection(SessionProjection projection) {
        if (projection.activeModel() != null) {
            return parseEffort(projection.activeModel().reasoningEffort(), ReasoningEffort.NONE);
        }
        return ReasoningEffort.NONE;
    }

    private static StudioPermissionMode resolvePermissionFromBranch(
            List<SessionEntry> branch,
            StudioPermissionMode fallback
    ) {
        StudioPermissionMode resolved = fallback;
        for (SessionEntry entry : branch) {
            if (entry instanceof SessionEntry.CustomEntry ce && CUSTOM_PERMISSION_TYPE.equals(ce.type())) {
                Object modeObj = ce.payload().get("mode");
                if (modeObj instanceof String raw) {
                    try {
                        resolved = StudioPermissionMode.fromId(raw);
                    } catch (IllegalArgumentException ignored) {
                        // Ignore unknown stored mode
                    }
                }
            }
        }
        return resolved;
    }

    private record BranchStats(int messageCount, TokenUsage usage, int contextTokens) {}

    private static BranchStats computeBranchStats(List<SessionEntry> branch) {
        int msgCount = 0;
        TokenUsage total = TokenUsage.ZERO;
        int lastCompactionIdx = -1;
        for (int i = 0; i < branch.size(); i++) {
            SessionEntry entry = branch.get(i);
            if (entry instanceof SessionEntry.CompactionEntry) {
                lastCompactionIdx = i;
            } else if (entry instanceof SessionEntry.MessageEntry me) {
                msgCount++;
                if (me.message() instanceof Message.AssistantMessage am && am.usage() != null) {
                    total = total.plus(am.usage());
                }
            }
        }

        // Current context window occupancy: use the latest provider-reported AssistantMessage usage
        // after the last CompactionEntry (+ estimated tokens of any subsequent trailing messages),
        // or fall back to projected active-window estimate immediately after compaction.
        int lastReportedIdx = -1;
        int lastReportedTokens = 0;
        for (int i = lastCompactionIdx + 1; i < branch.size(); i++) {
            if (branch.get(i) instanceof SessionEntry.MessageEntry me
                    && me.message() instanceof Message.AssistantMessage am
                    && am.usage() != null
                    && am.usage().totalTokens() > 0) {
                lastReportedIdx = i;
                lastReportedTokens = am.usage().totalTokens();
            }
        }

        int contextTokens;
        if (lastReportedIdx >= 0) {
            List<Message> trailing = new ArrayList<>();
            for (int i = lastReportedIdx + 1; i < branch.size(); i++) {
                if (branch.get(i) instanceof SessionEntry.MessageEntry me) {
                    trailing.add(me.message());
                }
            }
            contextTokens = lastReportedTokens + ContextPipeline.estimateTokens(trailing);
        } else {
            List<Message> projected = SessionProjector.project(branch).messages();
            contextTokens = ContextPipeline.estimateTokens(projected);
        }

        return new BranchStats(msgCount, total, contextTokens);
    }

    private static Map<String, Object> encodeEntryForUi(SessionEntry entry) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", entry.id());
        map.put("parentId", entry.parentId());
        map.put("timestamp", entry.timestamp().toString());
        switch (entry) {
            case SessionEntry.MessageEntry me -> {
                map.put("entryType", "message");
                Message msg = me.message();
                map.put("role", switch (msg) {
                    case Message.SystemMessage ignored -> "system";
                    case Message.UserMessage ignored -> "user";
                    case Message.AssistantMessage ignored -> "assistant";
                    case Message.ToolMessage ignored -> "tool";
                });
                if (!msg.metadata().isEmpty()) {
                    map.put("metadata", msg.metadata());
                }
                List<Map<String, Object>> blocks = new ArrayList<>(msg.content().size());
                for (ContentBlock cb : msg.content()) {
                    blocks.add(encodeContentBlock(cb));
                }
                map.put("blocks", blocks);
                if (msg instanceof Message.AssistantMessage am) {
                    if (am.stopReason() != null) {
                        map.put("stopReason", am.stopReason().name());
                    }
                    if (am.usage() != null) {
                        map.put("usage", UsageDto.from(am.usage()));
                    }
                }
            }
            case SessionEntry.CompactionEntry ce -> {
                map.put("entryType", "compaction");
                map.put("summary", ce.summary());
                map.put("firstKeptEntryId", ce.firstKeptEntryId());
                map.put("tokensBefore", ce.tokensBefore());
            }
            case SessionEntry.StatePatchEntry sp -> {
                map.put("entryType", "state_patch");
                map.put("namespace", sp.namespace());
                map.put("patch", sp.patch());
            }
            case SessionEntry.ModelChangeEntry mc -> {
                map.put("entryType", "model_change");
                map.put("providerId", mc.providerId());
                map.put("modelId", mc.modelId());
                map.put("reasoningEffort", mc.reasoningEffort());
            }
            case SessionEntry.SessionInfoEntry si -> {
                map.put("entryType", "session_info");
                map.put("title", si.title());
            }
            case SessionEntry.CustomEntry ce -> {
                map.put("entryType", "custom");
                map.put("type", ce.type());
                map.put("payload", ce.payload());
            }
        }
        return map;
    }

    private static Map<String, Object> encodeContentBlock(ContentBlock cb) {
        Map<String, Object> map = new LinkedHashMap<>();
        switch (cb) {
            case ContentBlock.TextBlock tb -> {
                map.put("type", "text");
                map.put("text", tb.text());
            }
            case ContentBlock.ThinkingBlock th -> {
                map.put("type", "thinking");
                map.put("thinking", th.thinking());
            }
            case ContentBlock.ImageBlock img -> {
                map.put("type", "image");
                map.put("mediaType", img.mediaType());
                if (img.url() != null && !img.url().isBlank()) {
                    map.put("url", img.url());
                } else if (img.base64Data() != null && !img.base64Data().isBlank()) {
                    String mediaType = (img.mediaType() != null && !img.mediaType().isBlank())
                            ? img.mediaType()
                            : "image/png";
                    map.put("url", "data:" + mediaType + ";base64," + img.base64Data());
                }
            }
            case ContentBlock.ToolCallBlock tc -> {
                map.put("type", "tool_call");
                map.put("id", tc.id());
                map.put("name", tc.name());
                map.put("argumentsJson", tc.argumentsJson());
            }
            case ContentBlock.ToolResultBlock tr -> {
                map.put("type", "tool_result");
                map.put("toolCallId", tr.toolCallId());
                map.put("toolName", tr.toolName());
                map.put("content", tr.plainText());
                map.put("isError", tr.isError());
            }
        }
        return map;
    }

    private String resolveProfileId(String requested) {
        if (requested == null || requested.isBlank()) {
            return StudioProfiles.CODING_OPS;
        }
        String trimmed = requested.trim();
        return profiles.find(trimmed).isPresent() ? trimmed : StudioProfiles.CODING_OPS;
    }

    private static String extractProfileId(SessionHeader header) {
        Object raw = header.metadata().get(META_PROFILE_ID);
        if (raw instanceof String s && !s.isBlank()) {
            return s.trim();
        }
        if (header.agentId() != null && !header.agentId().isBlank()) {
            return header.agentId().trim();
        }
        return StudioProfiles.CODING_OPS;
    }

    private static ReasoningEffort parseEffort(String raw, ReasoningEffort fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return ReasoningEffort.valueOf(raw.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return fallback;
        }
    }

    private static String stringProp(Map<String, Object> props, String key) {
        if (props == null) {
            return null;
        }
        Object v = props.get(key);
        return (v instanceof String s && !s.isBlank()) ? s.trim() : null;
    }
}
