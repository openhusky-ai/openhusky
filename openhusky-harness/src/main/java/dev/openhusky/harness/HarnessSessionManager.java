package dev.openhusky.harness;

import dev.openhusky.agui.AgUiRunInput;
import dev.openhusky.agui.AgUiRunner;
import dev.openhusky.ai.model.ReasoningEffort;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.SessionAccessDeniedException;
import dev.openhusky.core.subagent.SubagentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionHeader;
import dev.openhusky.session.SessionProjection;
import dev.openhusky.session.SessionProjector;
import dev.openhusky.session.SessionQuery;
import dev.openhusky.session.SessionStore;
import dev.openhusky.session.SessionSummary;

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
 * Coordinates durable SQLite-backed sessions, coding-harness profile mapping, live model/permission switches,
 * fork/rewind/compact operations, and live {@code IDLE}/{@code RUNNING}/{@code WAITING_APPROVAL} status.
 */
public final class HarnessSessionManager {

    static final String META_PROFILE_ID = "profileId";
    // Keep studio:* custom entry types unchanged so existing SQLite session histories decode cleanly
    static final String CUSTOM_PERMISSION_TYPE = "studio:permission_mode";
    static final String CUSTOM_RUN_ERROR_TYPE = "studio:run_error";
    static final String CUSTOM_MODEL_RETRY_TYPE = "studio:model_retry";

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

    static final class ManagedSession {
        final String id;
        final String profileId;
        final AgentSession agentSession;
        final ReentrantLock lock = new ReentrantLock();
        volatile String modelId;
        volatile ReasoningEffort reasoningEffort;
        volatile HarnessPermissionMode permissionMode;
        final Map<String, PendingApprovalDto> pendingApprovals = new ConcurrentHashMap<>();
        volatile String lastUserPrompt;

        ManagedSession(
                String id,
                String profileId,
                AgentSession agentSession,
                String modelId,
                ReasoningEffort reasoningEffort,
                HarnessPermissionMode permissionMode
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
    private final HarnessProfiles profiles;
    private final HarnessModelRegistry modelRegistry;
    private final HarnessSessionEventRecorder eventRecorder;
    private final HarnessSessionViewMapper viewMapper;
    private final ConcurrentHashMap<String, ManagedSession> activeHandles = new ConcurrentHashMap<>();
    private final ReentrantLock lifecycleLock = new ReentrantLock();
    private volatile AgUiRunner runner;

    public HarnessSessionManager(
            SessionStore store,
            HarnessProfiles profiles,
            HarnessModelRegistry modelRegistry
    ) {
        this.store = Objects.requireNonNull(store, "store");
        this.profiles = Objects.requireNonNull(profiles, "profiles");
        this.modelRegistry = Objects.requireNonNull(modelRegistry, "modelRegistry");
        this.eventRecorder = new HarnessSessionEventRecorder(this.store, this.profiles);
        this.viewMapper = new HarnessSessionViewMapper(this.store, this.profiles, this.modelRegistry, this::isRunning);
    }

    public void attachRunner(AgUiRunner runner) {
        this.runner = Objects.requireNonNull(runner, "runner");
    }

    public List<SessionSummaryDto> listSessions(String query, int limit) {
        int effectiveLimit = limit <= 0 ? SessionQuery.DEFAULT_LIMIT : Math.min(limit, 200);
        int pageSize = Math.min(Math.max(effectiveLimit * 2, 50), 200);
        List<SessionSummaryDto> out = new ArrayList<>(effectiveLimit);
        int offset = 0;
        while (out.size() < effectiveLimit) {
            SessionQuery sessionQuery = SessionQuery.builder()
                    .textQuery(query)
                    .includeForkedChildren(true)
                    .limit(pageSize)
                    .offset(offset)
                    .build();
            List<SessionSummary> batch = store.list(sessionQuery);
            if (batch.isEmpty()) {
                break;
            }
            for (SessionSummary summary : batch) {
                if (isSubagentSession(summary)) {
                    continue;
                }
                out.add(viewMapper.toSummaryDto(summary, activeHandles.get(summary.id())));
                if (out.size() >= effectiveLimit) {
                    break;
                }
            }
            if (batch.size() < pageSize) {
                break;
            }
            offset += batch.size();
        }
        return out;
    }

    private boolean isSubagentSession(SessionSummary summary) {
        if (SubagentTool.isLegacySubagentSessionId(summary.id(), summary.parentSessionId())) {
            return true;
        }
        if (summary.parentSessionId() == null) {
            return false;
        }
        return store.getHeader(summary.id()).map(SubagentTool::isSubagentSession).orElse(false);
    }

    public SessionSummaryDto createSession(
            String title,
            String profileId,
            String modelId,
            String reasoningEffortRaw,
            String permissionModeRaw
    ) {
        String effectiveProfileId = viewMapper.resolveProfileId(profileId);
        HarnessProfiles.ProfileDescriptor profile = profiles.require(effectiveProfileId);
        HarnessModelRegistry.RegisteredModel model = (modelId == null || modelId.isBlank())
                ? modelRegistry.defaultModel()
                : modelRegistry.require(modelId);
        ReasoningEffort effort = HarnessSessionViewMapper.parseEffort(reasoningEffortRaw, ReasoningEffort.NONE);
        HarnessPermissionMode permMode = (permissionModeRaw == null || permissionModeRaw.isBlank())
                ? profile.defaultPermissionMode()
                : HarnessPermissionMode.fromId(permissionModeRaw);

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
        return viewMapper.toSummaryDto(store.getHeader(sessionId).orElse(header), managed);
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
        return Optional.of(viewMapper.toDetailDto(header, branch, managed));
    }

    public AgentSession resolveForAgUiRun(AgUiRunInput input, Principal principal) {
        String threadId = input.effectiveThreadId();
        SessionHeader.requireSafeSessionId(threadId);
        lifecycleLock.lock();
        try {
            Optional<SessionHeader> existing = store.getHeader(threadId);
            if (existing.isEmpty()) {
                Map<String, Object> props = input.forwardedProps();
                String profileId = viewMapper.resolveProfileId(stringProp(props, "profileId"));
                HarnessProfiles.ProfileDescriptor profile = profiles.require(profileId);
                String modelId = stringProp(props, "modelId");
                HarnessModelRegistry.RegisteredModel model = (modelId != null)
                        ? modelRegistry.require(modelId)
                        : modelRegistry.defaultModel();
                ReasoningEffort effort = HarnessSessionViewMapper.parseEffort(
                        stringProp(props, "reasoningEffort"), ReasoningEffort.NONE);
                String permRaw = stringProp(props, "permissionMode");
                HarnessPermissionMode permMode = permRaw != null
                        ? HarnessPermissionMode.fromId(permRaw)
                        : profile.defaultPermissionMode();

                SessionHeader header = SessionHeader.builder(threadId)
                        .tenantId(principal != null ? principal.tenantId() : SessionHeader.DEFAULT_TENANT_ID)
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
            String profileId = HarnessSessionViewMapper.extractProfileId(header);
            HarnessProfiles.ProfileDescriptor profile = profiles.find(profileId)
                    .orElseGet(() -> profiles.require(HarnessProfiles.CODING_OPS));
            if (!profile.runtime().sessionAccessPolicy().permits(header, principal)) {
                throw new SessionAccessDeniedException(threadId, profile.runtime().sessionAccessPolicy());
            }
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

        HarnessProfiles.ProfileDescriptor profile = profiles.require(sourceManaged.profileId);
        HarnessModelRegistry.RegisteredModel model = modelRegistry.find(sourceManaged.modelId)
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
        return viewMapper.toSummaryDto(saved, forkedManaged);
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
            return viewMapper.toDetailDto(header, rewoundBranch, managed);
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

        HarnessModelRegistry.RegisteredModel targetModel = (modelId != null && !modelId.isBlank())
                ? modelRegistry.require(modelId)
                : modelRegistry.find(managed.modelId).orElseGet(modelRegistry::defaultModel);
        ReasoningEffort targetEffort = (reasoningEffortRaw != null && !reasoningEffortRaw.isBlank())
                ? HarnessSessionViewMapper.parseEffort(reasoningEffortRaw, managed.reasoningEffort)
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
        return viewMapper.toSummaryDto(header, managed);
    }

    public SessionSummaryDto updatePermissionMode(String sessionId, String modeRaw) {
        SessionHeader.requireSafeSessionId(sessionId);
        HarnessPermissionMode mode = HarnessPermissionMode.fromId(modeRaw);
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
        return viewMapper.toSummaryDto(header, managed);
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
        SessionDetailDto detail = viewMapper.toDetailDto(header, updatedBranch, managed);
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

    boolean isRunning(String sessionId) {
        return runner != null && runner.isRunning(sessionId);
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
            String profileId = HarnessSessionViewMapper.extractProfileId(header);
            HarnessProfiles.ProfileDescriptor profile = profiles.find(profileId)
                    .orElseGet(() -> profiles.require(HarnessProfiles.CODING_OPS));

            SessionProjection projection = SessionProjector.project(branch);
            HarnessModelRegistry.RegisteredModel model = viewMapper.resolveModelFromProjection(projection);
            ReasoningEffort effort = HarnessSessionViewMapper.resolveEffortFromProjection(projection);
            HarnessPermissionMode permMode = HarnessSessionViewMapper.resolvePermissionFromBranch(
                    branch, profile.defaultPermissionMode());

            ManagedSession created = openAndConfigureHandle(header, profile, model, effort, permMode, false);
            activeHandles.put(header.id(), created);
            return created;
        } finally {
            lifecycleLock.unlock();
        }
    }

    private ManagedSession openAndConfigureHandle(
            SessionHeader header,
            HarnessProfiles.ProfileDescriptor profile,
            HarnessModelRegistry.RegisteredModel model,
            ReasoningEffort effort,
            HarnessPermissionMode permMode,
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
        eventRecorder.subscribe(managed);
        return managed;
    }

    private static void syncRuntimeWithoutEntries(
            ManagedSession managed,
            HarnessModelRegistry.RegisteredModel model,
            ReasoningEffort effort,
            HarnessPermissionMode permMode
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
        HarnessProfiles.ProfileDescriptor profile = profiles.require(managed.profileId);
        SessionProjection projection = SessionProjector.project(branch);
        HarnessModelRegistry.RegisteredModel model = viewMapper.resolveModelFromProjection(projection);
        ReasoningEffort effort = HarnessSessionViewMapper.resolveEffortFromProjection(projection);
        HarnessPermissionMode permMode = HarnessSessionViewMapper.resolvePermissionFromBranch(
                branch, profile.defaultPermissionMode());
        managed.modelId = model.spec().id();
        managed.reasoningEffort = effort;
        managed.permissionMode = permMode;
        managed.agentSession.setPermissionPolicy(permMode.policy(), permMode.id());
    }

    private static String stringProp(Map<String, Object> props, String key) {
        if (props == null) {
            return null;
        }
        Object v = props.get(key);
        return (v instanceof String s && !s.isBlank()) ? s.trim() : null;
    }
}
