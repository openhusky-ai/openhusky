package dev.openhusky.core.subagent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.durable.DurableErrorSanitizer;
import dev.openhusky.core.durable.DurableOwnership;
import dev.openhusky.core.durable.DurableTurnObserver;
import dev.openhusky.core.durable.DurableTurnRuntime;
import dev.openhusky.core.durable.TurnRecord;
import dev.openhusky.core.durable.TurnStatus;
import dev.openhusky.core.durable.TurnSubmission;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.event.EventContext;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.PendingApprovalInfo;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.schedule.ScheduleStore;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.SessionHeader;
import dev.openhusky.session.SessionStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Coordinates unified sync-and-async background subagent execution (RFC-018 §3.2).
 *
 * <p>Features AgentScope-style {@code waitSeconds} (immediate async at {@code 0}, synchronous wait
 * with seamless timeout-to-background transition at {@code > 0}), detached child lifecycle with
 * {@link ParentClosePolicy#CANCEL_ON_PARENT_ABORT} cascade, concurrency and recursion guardrails,
 * debounce-window coalescing of parallel sibling completions into a single {@code Command.Inject},
 * periodic heartbeats, multi-pod orphan reaping, and optional {@link ScheduleStore}
 * {@code TimerCondition} early cancellation.</p>
 */
public final class BackgroundSubagentManager implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(BackgroundSubagentManager.class);
    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();

    public static final String SOURCE_SUBAGENT = "SUBAGENT";
    static final String META_SUBAGENT_TASK_ID = "openhusky.subagent.taskId";
    static final String META_SUBAGENT_PARENT_SESSION_ID = "openhusky.subagent.parentSessionId";
    static final String META_SUBAGENT_NAME = "openhusky.subagent.name";
    static final String META_SUBAGENT_DELIVERY_MODE = "openhusky.subagent.deliveryMode";
    static final String META_SUBAGENT_DELEGATION_DEPTH = "openhusky.subagent.delegationDepth";

    private final AgentRuntime parentRuntime;
    private final DurableTurnRuntime durableTurnRuntime;
    private final BackgroundTaskStore taskStore;
    private final ScheduleStore scheduleStore;
    private final int maxConcurrentPerSession;
    private final int maxChildrenPerSession;
    private final int globalMaxConcurrent;
    private final int maxDelegationDepth;
    private final Duration childTimeout;
    private final boolean allowCompletionWakeups;
    private final Duration collectWindow;
    private final Duration heartbeatInterval;
    private final Duration orphanTimeout;
    private final Clock clock;

    private final ConcurrentHashMap<String, AgentRuntime> childRuntimes = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, DurableTurnRuntime> childDurableRuntimes = new ConcurrentHashMap<>();
    private final Set<DurableTurnRuntime> observedDurableRuntimes = ConcurrentHashMap.newKeySet();
    private final CopyOnWriteArrayList<AutoCloseable> durableObserverSubscriptions = new CopyOnWriteArrayList<>();
    private final ConcurrentHashMap<String, LocalExecution> localExecutions = new ConcurrentHashMap<>();
    private final ReentrantLock admissionLock = new ReentrantLock();
    private final ReentrantLock collectLock = new ReentrantLock();
    private final Map<String, PendingCollectBuffer> collectBuffers = new LinkedHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final ScheduledThreadPoolExecutor maintenanceScheduler;
    private final AutoCloseable parentEventSubscription;

    private BackgroundSubagentManager(Builder builder) {
        this.parentRuntime = Objects.requireNonNull(builder.parentRuntime, "parentRuntime");
        this.durableTurnRuntime = builder.durableTurnRuntime;
        this.taskStore = builder.taskStore != null ? builder.taskStore : new InMemoryBackgroundTaskStore();
        this.scheduleStore = builder.scheduleStore;
        this.maxConcurrentPerSession = builder.maxConcurrentPerSession;
        this.maxChildrenPerSession = builder.maxChildrenPerSession;
        this.globalMaxConcurrent = builder.globalMaxConcurrent;
        this.maxDelegationDepth = builder.maxDelegationDepth;
        this.childTimeout = builder.childTimeout != null ? builder.childTimeout : Duration.ofMinutes(15);
        this.allowCompletionWakeups = builder.allowCompletionWakeups;
        this.collectWindow = builder.collectWindow != null ? builder.collectWindow : Duration.ofMillis(200);
        this.heartbeatInterval = builder.heartbeatInterval != null ? builder.heartbeatInterval : Duration.ofSeconds(10);
        this.orphanTimeout = builder.orphanTimeout != null ? builder.orphanTimeout : Duration.ofSeconds(60);
        this.clock = builder.clock != null ? builder.clock : Clock.systemUTC();
        this.childRuntimes.putAll(builder.childRuntimes);
        this.childDurableRuntimes.putAll(builder.childDurableRuntimes);

        this.maintenanceScheduler = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "openhusky-bg-subagent-maint-" + parentRuntime.instanceId());
            t.setDaemon(true);
            return t;
        });
        this.maintenanceScheduler.setRemoveOnCancelPolicy(true);

        long hbMs = Math.max(50L, this.heartbeatInterval.toMillis());
        this.maintenanceScheduler.scheduleWithFixedDelay(this::safeHeartbeatAndReap, hbMs, hbMs, TimeUnit.MILLISECONDS);

        this.parentEventSubscription = this.parentRuntime.addEventListener(this::onParentRuntimeEvent);

        if (this.durableTurnRuntime != null) {
            observeDurableRuntime(this.durableTurnRuntime);
        }
        for (DurableTurnRuntime childDtr : this.childDurableRuntimes.values()) {
            observeDurableRuntime(childDtr);
        }
    }

    public static Builder builder(AgentRuntime parentRuntime) {
        return new Builder(parentRuntime);
    }

    public BackgroundTaskStore taskStore() {
        return taskStore;
    }

    public AgentRuntime parentRuntime() {
        return parentRuntime;
    }

    public DurableTurnRuntime durableTurnRuntime() {
        return durableTurnRuntime;
    }

    public void registerSubagent(String name, AgentRuntime childRuntime) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Subagent name must not be blank");
        }
        Objects.requireNonNull(childRuntime, "childRuntime");
        childRuntimes.put(name.trim(), childRuntime);
    }

    public void registerSubagent(String name, AgentRuntime childRuntime, DurableTurnRuntime childDurableRuntime) {
        registerSubagent(name, childRuntime);
        if (childDurableRuntime != null) {
            childDurableRuntimes.put(name.trim(), childDurableRuntime);
            observeDurableRuntime(childDurableRuntime);
        }
    }

    /**
     * Unified AgentScope-style launch entry point used by {@link SubagentTool}:
     * <ul>
     *   <li>{@code waitSeconds == 0}: dispatches in background and returns immediately with {@code RUNNING}.</li>
     *   <li>{@code waitSeconds > 0}: waits up to {@code waitSeconds} (respecting parent {@link AbortSignal});
     *       returns direct synchronous {@link ToolResult} if finished in time (suppressing redundant inject),
     *       or seamlessly leaves running in background on timeout with {@code transitionedToBackground=true}.</li>
     * </ul>
     */
    public ToolResult launchOrWait(ToolContext context,
                                   String subagentName,
                                   AgentRuntime childRuntime,
                                   String task,
                                   String requestedSessionId,
                                   boolean inheritHistory,
                                   int toolMaxDelegationDepth,
                                   int waitSeconds,
                                   SubagentDeliveryMode deliveryMode,
                                   ParentClosePolicy parentClosePolicy) {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(childRuntime, "childRuntime");
        if (closed.get() || parentRuntime.isShuttingDown()) {
            return ToolResult.error("BackgroundSubagentManager is shutting down; cannot launch new subagent task");
        }

        int effectiveMaxDepth = Math.min(this.maxDelegationDepth, Math.max(1, toolMaxDelegationDepth));
        int depth = 0;
        Object depthObj = context.attributes().get(SubagentTool.ATTR_DELEGATION_DEPTH);
        if (depthObj instanceof Number num) {
            depth = num.intValue();
        }
        if (depth >= effectiveMaxDepth) {
            return ToolResult.error("Maximum subagent delegation depth (" + effectiveMaxDepth + ") exceeded");
        }

        registerSubagent(subagentName, childRuntime);

        Principal principal = context.principal();
        String parentSessionId = context.sessionId();
        SubagentDeliveryMode effectiveDelivery = deliveryMode != null ? deliveryMode : SubagentDeliveryMode.WAKEUP;
        ParentClosePolicy effectivePolicy = parentClosePolicy != null
                ? parentClosePolicy
                : ParentClosePolicy.CANCEL_ON_PARENT_ABORT;
        int effectiveWait = Math.max(0, waitSeconds);

        // Resolve or create child session
        SessionStore store = childRuntime.sessionStore();
        final String childSessionId;
        if (requestedSessionId != null) {
            Optional<SessionHeader> existing;
            try {
                SessionHeader.requireSafeSessionId(requestedSessionId);
                existing = store.getHeader(requestedSessionId);
            } catch (RuntimeException ex) {
                return ToolResult.error("Unknown subagent session_id: " + requestedSessionId);
            }
            if (existing.isEmpty()) {
                return ToolResult.error("Unknown subagent session_id: " + requestedSessionId);
            }
            SessionHeader header = existing.get();
            if (!Objects.equals(header.tenantId(), principal.tenantId())) {
                return ToolResult.error("Subagent session_id '" + requestedSessionId + "' belongs to a different tenant");
            }
            if (!Objects.equals(header.principalId(), principal.id())) {
                return ToolResult.error("Subagent session_id '" + requestedSessionId + "' belongs to a different principal");
            }
            if (!Objects.equals(header.parentSessionId(), parentSessionId)) {
                return ToolResult.error("Subagent session_id '" + requestedSessionId + "' belongs to a different parent session");
            }
            childSessionId = requestedSessionId;
        } else {
            childSessionId = parentSessionId + "-sub-" + UUID.randomUUID().toString().substring(0, 8);
            SessionHeader childHeader = SessionHeader.builder(childSessionId)
                    .agentId(childRuntime.agentId())
                    .tenantId(principal.tenantId())
                    .principalId(principal.id())
                    .parentSessionId(parentSessionId)
                    .metadata(Map.of(
                            SubagentTool.META_SESSION_KIND, SubagentTool.SESSION_KIND_SUBAGENT,
                            SubagentTool.META_SUBAGENT_TOOL, subagentName
                    ))
                    .build();
            if (inheritHistory && store.getHeader(parentSessionId).isPresent()) {
                store.fork(parentSessionId, null, childHeader);
            } else {
                store.create(childHeader);
            }
        }

        String taskId = "task-" + UUID.randomUUID().toString().substring(0, 12);
        Instant now = clock.instant();
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("resumed", requestedSessionId != null);
        if (resolveDurableRuntime(subagentName) != null) {
            details.put("durableTurnId", UUID.randomUUID().toString());
        }
        BackgroundTaskRecord record = new BackgroundTaskRecord(
                taskId,
                parentSessionId,
                childSessionId,
                subagentName,
                principal.tenantId(),
                principal.id(),
                task,
                BackgroundTaskStatus.RUNNING,
                effectiveDelivery,
                effectivePolicy,
                null,
                null,
                details,
                parentRuntime.instanceId(),
                now,
                now,
                now,
                null,
                depth + 1
        );

        String guardrailError = admitNewTask(record);
        if (guardrailError != null) {
            return ToolResult.error(guardrailError);
        }

        emitTaskUpdated(record, principal, "Subagent task started", now);
        LocalExecution exec = spawnChildExecution(
                record, childRuntime, principal, task, effectiveWait <= 0, context.runId());
        return awaitOrReturnRunning(exec, record, effectiveWait, context.abortSignal(), false);
    }

    /**
     * Continues an existing background subagent conversation by sending another message to its
     * {@code childSessionId}, supporting the same {@code waitSeconds} sync-or-async contract.
     */
    public ToolResult sendToTask(String parentSessionId,
                                 Principal principal,
                                 String taskId,
                                 String message,
                                 int waitSeconds,
                                 AbortSignal parentSignal) {
        Objects.requireNonNull(parentSessionId, "parentSessionId");
        Principal effectivePrincipal = principal != null ? principal : Principal.anonymous();
        if (taskId == null || taskId.isBlank()) {
            return ToolResult.error("Missing required argument: task_id");
        }
        if (message == null || message.isBlank()) {
            return ToolResult.error("Missing required argument: message");
        }
        if (closed.get() || parentRuntime.isShuttingDown()) {
            return ToolResult.error("BackgroundSubagentManager is shutting down");
        }

        Optional<BackgroundTaskRecord> found = getTask(parentSessionId, effectivePrincipal, taskId);
        if (found.isEmpty()) {
            return ToolResult.error("Unknown or unauthorized subagent task_id: " + taskId);
        }
        BackgroundTaskRecord record = found.get();
        if (record.status() == BackgroundTaskStatus.RUNNING) {
            return ToolResult.error("Subagent task '" + taskId + "' is currently RUNNING; wait for completion or stop it first");
        }
        AgentRuntime childRuntime = childRuntimes.get(record.subagentName());
        if (childRuntime == null) {
            return ToolResult.error("No subagent runtime registered for '" + record.subagentName() + "'");
        }

        Instant now = clock.instant();
        admissionLock.lock();
        try {
            if (taskStore.countRunningByParentSession(parentSessionId) >= maxConcurrentPerSession) {
                return ToolResult.error("Maximum concurrent background subagents per session ("
                        + maxConcurrentPerSession + ") reached");
            }
            if (taskStore.countRunningGlobal() >= globalMaxConcurrent) {
                return ToolResult.error("Global concurrent background subagent limit ("
                        + globalMaxConcurrent + ") reached");
            }
            Map<String, Object> details = new LinkedHashMap<>(record.details());
            if (resolveDurableRuntime(record.subagentName()) != null) {
                details.put("durableTurnId", UUID.randomUUID().toString());
            } else {
                details.remove("durableTurnId");
            }
            if (!taskStore.markResumedRunning(taskId, parentRuntime.instanceId(), now, details)) {
                return ToolResult.error("Subagent task '" + taskId + "' could not be resumed (already RUNNING)");
            }
        } finally {
            admissionLock.unlock();
        }

        BackgroundTaskRecord resumedRecord = taskStore.get(taskId).orElse(record);
        emitTaskUpdated(resumedRecord, effectivePrincipal, "Subagent task resumed with follow-up message", now);

        int effectiveWait = Math.max(0, waitSeconds);
        LocalExecution exec = spawnChildExecution(
                resumedRecord, childRuntime, effectivePrincipal, message, effectiveWait <= 0, null);
        return awaitOrReturnRunning(exec, resumedRecord, effectiveWait, parentSignal != null ? parentSignal : AbortSignal.none(), true);
    }

    /**
     * Cancels a running (or suspended) background subagent locally and publishes a cross-pod
     * {@link RunControlPlane.Command.Abort} for its {@code childSessionId}.
     */
    public boolean stopTask(String parentSessionId, Principal principal, String taskId, String reason) {
        Objects.requireNonNull(parentSessionId, "parentSessionId");
        Principal effectivePrincipal = principal != null ? principal : Principal.anonymous();
        Optional<BackgroundTaskRecord> found = getTask(parentSessionId, effectivePrincipal, taskId);
        if (found.isEmpty()) {
            return false;
        }
        BackgroundTaskRecord record = found.get();
        String effectiveReason = (reason == null || reason.isBlank()) ? "Stopped by parent" : reason.trim();

        LocalExecution exec = localExecutions.get(taskId);
        if (exec != null) {
            exec.externallyStopped.set(true);
            exec.controller.abort(effectiveReason);
        }

        DurableTurnRuntime childDtr = resolveDurableRuntime(record.subagentName());
        String durableTurnId = record.details().get("durableTurnId") instanceof String id ? id : null;
        if (childDtr != null && durableTurnId != null) {
            try {
                childDtr.cancelTurn(effectivePrincipal, durableTurnId, effectiveReason);
            } catch (RuntimeException ex) {
                LOG.error("Failed to cancel durable turn " + durableTurnId + " for task " + taskId, ex);
            }
        }

        AgentRuntime childRuntime = childRuntimes.get(record.subagentName());
        if (childRuntime != null && durableTurnId == null) {
            try {
                childRuntime.controlPlane().publish(new RunControlPlane.Command.Abort(
                        UUID.randomUUID().toString(),
                        record.childSessionId(),
                        null,
                        effectiveReason,
                        effectivePrincipal.id(),
                        clock.instant()
                ));
            } catch (RuntimeException ex) {
                LOG.warn("Failed to publish cross-pod abort for child session '{}': {}",
                        record.childSessionId(), ex.getMessage(), ex);
            }
        }

        Instant now = clock.instant();
        boolean marked = taskStore.markTerminalIfRunningAndBound(
                taskId, durableTurnId,
                BackgroundTaskStatus.CANCELLED,
                null,
                effectiveReason,
                Map.of("cancelledBy", effectivePrincipal.id()),
                now
        );
        if (marked) {
            cancelMatchingTimers(record.parentSessionId(), taskId, now);
            emitTaskUpdated(
                    taskStore.get(taskId).orElse(record),
                    effectivePrincipal,
                    effectiveReason,
                    now
            );
        }
        return marked || exec != null;
    }

    public List<BackgroundTaskRecord> listTasks(String parentSessionId, Principal principal) {
        if (parentSessionId == null || parentSessionId.isBlank()) {
            return List.of();
        }
        Principal effectivePrincipal = principal != null ? principal : Principal.anonymous();
        List<BackgroundTaskRecord> raw = taskStore.listByParentSession(parentSessionId);
        if (raw.isEmpty()) {
            return List.of();
        }
        List<BackgroundTaskRecord> visible = new ArrayList<>(raw.size());
        for (BackgroundTaskRecord record : raw) {
            if (isAuthorized(record, parentSessionId, effectivePrincipal)) {
                visible.add(record);
            }
        }
        return visible.isEmpty() ? List.of() : List.copyOf(visible);
    }

    public Optional<BackgroundTaskRecord> getTask(String parentSessionId, Principal principal, String taskId) {
        if (parentSessionId == null || parentSessionId.isBlank() || taskId == null || taskId.isBlank()) {
            return Optional.empty();
        }
        Principal effectivePrincipal = principal != null ? principal : Principal.anonymous();
        return taskStore.get(taskId).filter(record -> isAuthorized(record, parentSessionId, effectivePrincipal));
    }

    /**
     * Scans {@link BackgroundTaskStore#findStaleRunning} and transitions orphaned tasks (whose worker
     * heartbeat expired) to {@link BackgroundTaskStatus#ORPHANED}, notifying parents as configured.
     *
     * @return number of stale tasks marked {@code ORPHANED}
     */
    public int reapOrphansNow() {
        Instant now = clock.instant();
        Instant cutoff = now.minus(orphanTimeout);
        List<BackgroundTaskRecord> stale = taskStore.findStaleRunning(cutoff, 50);
        int reaped = 0;
        for (BackgroundTaskRecord record : stale) {
            if (localExecutions.containsKey(record.taskId())) {
                // Still actively running in this JVM; refresh heartbeat instead of reaping
                taskStore.updateHeartbeat(record.taskId(), parentRuntime.instanceId(), now);
                continue;
            }
            DurableTurnRuntime childDtr = resolveDurableRuntime(record.subagentName());
            if (childDtr != null && record.details().get("durableTurnId") instanceof String durableTurnId) {
                Optional<TurnRecord> durableTurn = childDtr.turnStore().getTurn(durableTurnId);
                if (durableTurn.isPresent()) {
                    TurnRecord turn = durableTurn.get();
                    if (!turn.status().isTerminal() && turn.status() != TurnStatus.SUSPENDED_WAITING_APPROVAL) {
                        // DurableTurnRuntime owns crash recovery for this child turn; keep alive.
                        taskStore.updateHeartbeat(record.taskId(), parentRuntime.instanceId(), now);
                        continue;
                    }
                    onDurableChildTurnUpdated(turn);
                    continue;
                }
            }
            String errMsg = "Background subagent worker heartbeat expired (orphaned)";
            boolean marked = taskStore.markTerminalIfRunningAndBound(
                    record.taskId(), record.details().get("durableTurnId") instanceof String id ? id : null,
                    BackgroundTaskStatus.ORPHANED,
                    null,
                    errMsg,
                    Map.of("orphanedAt", now.toString()),
                    now
            );
            if (marked) {
                reaped++;
                Principal principal = reconstructPrincipal(record);
                BackgroundTaskRecord updated = taskStore.get(record.taskId()).orElse(record);
                cancelMatchingTimers(record.parentSessionId(), record.taskId(), now);
                emitTaskUpdated(updated, principal, errMsg, now);
                if (record.deliveryMode() == SubagentDeliveryMode.WAKEUP) {
                    enqueueNotification(
                            record.parentSessionId(),
                            principal,
                            new CompletedNotification(
                                    record.taskId(),
                                    record.childSessionId(),
                                    record.subagentName(),
                                    BackgroundTaskStatus.ORPHANED,
                                    null,
                                    errMsg,
                                    null,
                                    null
                            )
                    );
                }
            }
        }
        return reaped;
    }

    private String admitNewTask(BackgroundTaskRecord record) {
        admissionLock.lock();
        try {
            if (taskStore.countRunningByParentSession(record.parentSessionId()) >= maxConcurrentPerSession) {
                return "Maximum concurrent background subagents per session (" + maxConcurrentPerSession + ") reached";
            }
            if (taskStore.countTotalByParentSession(record.parentSessionId()) >= maxChildrenPerSession) {
                return "Maximum total background subagents per session (" + maxChildrenPerSession + ") reached";
            }
            if (taskStore.countRunningGlobal() >= globalMaxConcurrent) {
                return "Global concurrent background subagent limit (" + globalMaxConcurrent + ") reached";
            }
            taskStore.create(record);
            return null;
        } finally {
            admissionLock.unlock();
        }
    }

    private LocalExecution spawnChildExecution(BackgroundTaskRecord record,
                                               AgentRuntime childRuntime,
                                               Principal principal,
                                               String message,
                                               boolean initialAsyncDeliveryEnabled,
                                               String parentRunId) {
        AbortSignal.Controller childController = AbortSignal.create();
        LocalExecution exec = new LocalExecution(
                record.taskId(),
                record.parentSessionId(),
                record.childSessionId(),
                record.subagentName(),
                record.deliveryMode(),
                record.parentClosePolicy(),
                principal,
                childController,
                initialAsyncDeliveryEnabled
        );
        localExecutions.put(record.taskId(), exec);

        DurableTurnRuntime childDtr = resolveDurableRuntime(record.subagentName());
        if (childDtr != null) {
            return submitDurableChildExecution(exec, record, childDtr, principal, message, parentRunId);
        }

        ScheduledFuture<?> timeoutFuture = null;
        if (!childTimeout.isZero() && !childTimeout.isNegative()) {
            timeoutFuture = maintenanceScheduler.schedule(() -> {
                exec.timedOut.set(true);
                childController.abort("Background subagent timed out after " + childTimeout);
            }, childTimeout.toMillis(), TimeUnit.MILLISECONDS);
        }
        final ScheduledFuture<?> timeoutHandle = timeoutFuture;

        parentRuntime.toolExecutor().execute(() -> {
            try {
                AgentSession childSession = childRuntime.openSession(record.childSessionId(), principal);
                Map<String, Object> inherited = new LinkedHashMap<>();
                inherited.put(SubagentTool.ATTR_DELEGATION_DEPTH, record.delegationDepth());
                inherited.put(ToolContext.ATTR_INTERNAL_IS_SUBAGENT, Boolean.TRUE);
                inherited.put(ToolContext.ATTR_INTERNAL_PARENT_SESSION_ID, record.parentSessionId());
                if (parentRunId != null && !parentRunId.isBlank()) {
                    inherited.put(ToolContext.ATTR_INTERNAL_PARENT_RUN_ID, parentRunId);
                }
                inherited.put(ToolContext.ATTR_INTERNAL_TRIGGER_SOURCE, "SUBAGENT");
                RunResult result = childSession.promptWithParentSignal(
                        Message.UserMessage.of(message),
                        childController.signal(),
                        inherited,
                        null
                );
                handleChildCompleted(exec, record, result, null);
            } catch (AbortSignal.AbortedException aborted) {
                handleChildAborted(exec, record, DurableErrorSanitizer.toolFailureMessage(aborted));
            } catch (Throwable ex) {
                handleChildCompleted(exec, record, null, ex);
            } finally {
                if (timeoutHandle != null) {
                    timeoutHandle.cancel(false);
                }
                localExecutions.remove(record.taskId(), exec);
                childController.close();
            }
        });
        return exec;
    }

    private DurableTurnRuntime resolveDurableRuntime(String subagentName) {
        if (subagentName != null) {
            DurableTurnRuntime specific = childDurableRuntimes.get(subagentName);
            if (specific != null) {
                return specific;
            }
        }
        return durableTurnRuntime;
    }

    private void observeDurableRuntime(DurableTurnRuntime dtr) {
        if (dtr == null || !observedDurableRuntimes.add(dtr)) {
            return;
        }
        AutoCloseable sub = dtr.addObserver(new DurableTurnObserver() {
            @Override
            public void onTurnCompleted(TurnRecord turn, DurableOwnership ownership) {
                onDurableChildTurnUpdated(turn);
            }

            @Override
            public void onTurnFailed(TurnRecord turn, DurableOwnership ownership, String errorCode) {
                onDurableChildTurnUpdated(turn);
            }

            @Override
            public void onTurnCancelled(TurnRecord turn, DurableOwnership ownership) {
                onDurableChildTurnUpdated(turn);
            }

            @Override
            public void onTurnSuspendedWaitingApproval(TurnRecord turn, DurableOwnership ownership) {
                onDurableChildTurnUpdated(turn);
            }
        });
        durableObserverSubscriptions.add(sub);
    }

    private LocalExecution submitDurableChildExecution(LocalExecution exec,
                                                       BackgroundTaskRecord record,
                                                       DurableTurnRuntime childDtr,
                                                       Principal principal,
                                                       String message,
                                                       String parentRunId) {
        observeDurableRuntime(childDtr);
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put(META_SUBAGENT_TASK_ID, record.taskId());
        metadata.put(META_SUBAGENT_PARENT_SESSION_ID, record.parentSessionId());
        metadata.put(META_SUBAGENT_NAME, record.subagentName());
        metadata.put(META_SUBAGENT_DELIVERY_MODE, record.deliveryMode().name());
        metadata.put(META_SUBAGENT_DELEGATION_DEPTH, record.delegationDepth());
        if (parentRunId != null && !parentRunId.isBlank()) {
            metadata.put("openhusky.subagent.parentRunId", parentRunId);
        }

        String expectedTurnId = (String) record.details().get("durableTurnId");
        exec.durableTurnId = expectedTurnId;
        TurnSubmission submission = TurnSubmission.builder(record.childSessionId(), message)
                .turnId(expectedTurnId)
                .idempotencyKey("subagent:" + record.taskId() + ":" + expectedTurnId)
                .source(SOURCE_SUBAGENT)
                .metadata(metadata)
                .build();
        try {
            TurnRecord submitted = childDtr.submit(principal, submission);
            if (!expectedTurnId.equals(submitted.turnId())) {
                throw new IllegalStateException("Unexpected durable turn for task " + record.taskId());
            }
            if (!childTimeout.isZero() && !childTimeout.isNegative()) {
                exec.timeoutHandle = maintenanceScheduler.schedule(() -> {
                    exec.timedOut.set(true);
                    try {
                        childDtr.cancelTurn(principal, submitted.turnId(),
                                "Background subagent timed out after " + childTimeout);
                    } catch (RuntimeException ex) {
                        LOG.error("Failed to cancel timed-out durable subagent turn " + submitted.turnId(), ex);
                    }
                }, childTimeout.toMillis(), TimeUnit.MILLISECONDS);
            }
        } catch (Throwable ex) {
            localExecutions.remove(record.taskId(), exec);
            exec.controller.close();
            handleChildCompleted(exec, record, null, ex);
        }
        return exec;
    }

    private void onDurableChildTurnUpdated(TurnRecord turn) {
        if (turn == null || closed.get() || !SOURCE_SUBAGENT.equals(turn.source())) {
            return;
        }
        Object taskIdObj = turn.metadata().get(META_SUBAGENT_TASK_ID);
        if (!(taskIdObj instanceof String taskId) || taskId.isBlank()) {
            return;
        }
        Optional<BackgroundTaskRecord> recordOpt = taskStore.get(taskId);
        if (recordOpt.isEmpty()) {
            return;
        }
        BackgroundTaskRecord record = recordOpt.get();

        // P0-6: Strictly verify authoritative task binding BEFORE mutating localExecutions or taskStore!
        if (!Objects.equals(record.childSessionId(), turn.sessionId())) {
            LOG.warn("Ignoring forged/mismatched durable subagent notification for task '{}': expected childSessionId='{}', got '{}'",
                    taskId, record.childSessionId(), turn.sessionId());
            return;
        }
        if (!Objects.equals(record.tenantId(), turn.tenantId())
                || !Objects.equals(record.principalId(), turn.principalId())) {
            LOG.warn("Ignoring forged/mismatched durable subagent notification for task '{}': tenant/principal mismatch (turnId='{}')",
                    taskId, turn.turnId());
            return;
        }
        Object parentSessionMeta = turn.metadata().get(META_SUBAGENT_PARENT_SESSION_ID);
        if (parentSessionMeta != null && !Objects.equals(record.parentSessionId(), String.valueOf(parentSessionMeta))) {
            LOG.warn("Ignoring forged/mismatched durable subagent notification for task '{}': parentSessionId mismatch (turnId='{}')",
                    taskId, turn.turnId());
            return;
        }
        if (!turn.turnId().equals(record.details().get("durableTurnId"))) {
            return;
        }
        LocalExecution existingExec = localExecutions.get(taskId);
        if (existingExec != null && !turn.turnId().equals(existingExec.durableTurnId)) {
            existingExec = null;
        }

        if (turn.status() != TurnStatus.COMPLETED
                && turn.status() != TurnStatus.SUSPENDED_WAITING_APPROVAL
                && turn.status() != TurnStatus.CANCELLED
                && turn.status() != TurnStatus.FAILED) {
            return;
        }

        LocalExecution exec = (existingExec != null && localExecutions.remove(taskId, existingExec))
                ? existingExec
                : null;
        if (exec != null) {
            ScheduledFuture<?> th = exec.timeoutHandle;
            if (th != null) {
                th.cancel(false);
            }
            exec.controller.close();
        }

        Instant now = clock.instant();
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("taskId", record.taskId());
        details.put("childSessionId", record.childSessionId());
        details.put("durableTurnId", turn.turnId());
        details.put("stepsExecuted", turn.checkpoint().totalSteps());
        details.put("turnsExecuted", turn.checkpoint().turnIndex());
        if (turn.terminationReason() != null) {
            details.put("terminationReason", turn.terminationReason().name());
        }

        ChildOutcome outcome;
        boolean transitioned;
        if (turn.status() == TurnStatus.COMPLETED) {
            String finalText = turn.finalOutputText() != null ? turn.finalOutputText() : "";
            transitioned = taskStore.markTerminalIfRunningAndBound(
                    taskId, turn.turnId(), BackgroundTaskStatus.COMPLETED, finalText, null, details, now);
            outcome = new ChildOutcome(BackgroundTaskStatus.COMPLETED, finalText, null, details, null, null, true);
        } else if (turn.status() == TurnStatus.SUSPENDED_WAITING_APPROVAL) {
            String approvalId = turn.checkpoint().activeApprovalId();
            if (approvalId != null) {
                details.put("approvalId", approvalId);
            }
            transitioned = taskStore.markSuspendedIfRunningAndBound(taskId, turn.turnId(), approvalId, null, now);
            outcome = new ChildOutcome(
                    BackgroundTaskStatus.SUSPENDED_WAITING_APPROVAL,
                    null,
                    "Subagent suspended waiting for tool approval",
                    details,
                    approvalId,
                    null,
                    true
            );
        } else if (turn.status() == TurnStatus.CANCELLED) {
            boolean timedOut = exec != null && exec.timedOut.get();
            if (timedOut) {
                String errMsg = turn.cancelReason() != null ? turn.cancelReason() : "Background subagent timed out";
                transitioned = taskStore.markTerminalIfRunningAndBound(
                        taskId, turn.turnId(), BackgroundTaskStatus.FAILED, null, errMsg, details, now);
                outcome = new ChildOutcome(BackgroundTaskStatus.FAILED, null, errMsg, details, null, null, true);
            } else {
                String cancelMsg = turn.cancelReason() != null ? turn.cancelReason() : "Subagent cancelled";
                transitioned = taskStore.markTerminalIfRunningAndBound(
                        taskId, turn.turnId(), BackgroundTaskStatus.CANCELLED, null, cancelMsg, details, now);
                outcome = new ChildOutcome(BackgroundTaskStatus.CANCELLED, null, cancelMsg, details, null, null, false);
            }
        } else if (turn.status() == TurnStatus.FAILED) {
            String errMsg = turn.errorMessage() != null ? turn.errorMessage() : "Durable subagent turn failed";
            transitioned = taskStore.markTerminalIfRunningAndBound(
                    taskId, turn.turnId(), BackgroundTaskStatus.FAILED, null, errMsg, details, now);
            outcome = new ChildOutcome(BackgroundTaskStatus.FAILED, null, errMsg, details, null, null, true);
        } else {
            return;
        }

        if (!transitioned) {
            if (exec != null) {
                exec.notificationSent.set(true);
                exec.outcomeFuture.complete(outcome);
            }
            return;
        }
        if (exec != null) {
            finishChildOutcome(exec, record, outcome, now);
            return;
        }

        Principal principal = reconstructPrincipal(record);
        BackgroundTaskRecord latest = taskStore.get(taskId).orElse(record);
        String summary = outcome.resultText != null
                ? truncate(outcome.resultText, 240)
                : (outcome.errorMessage != null ? truncate(outcome.errorMessage, 240) : outcome.status.name());
        cancelMatchingTimers(record.parentSessionId(), taskId, now);
        emitTaskUpdated(latest, principal, summary, now);
        if (outcome.shouldNotifyParent && record.deliveryMode() == SubagentDeliveryMode.WAKEUP) {
            enqueueNotification(
                    record.parentSessionId(),
                    principal,
                    new CompletedNotification(
                            record.taskId(),
                            record.childSessionId(),
                            record.subagentName(),
                            outcome.status,
                            outcome.resultText,
                            outcome.errorMessage,
                            outcome.approvalId,
                            outcome.approvalToolName
                    )
            );
        }
    }

    private void handleChildCompleted(LocalExecution exec,
                                      BackgroundTaskRecord record,
                                      RunResult result,
                                      Throwable failure) {
        Instant now = clock.instant();
        ChildOutcome outcome;
        if (failure != null) {
            String errMsg = DurableErrorSanitizer.sanitizeOrFallback(failure.getMessage(), "Subagent failed");
            Map<String, Object> details = Map.of("childSessionId", record.childSessionId(), "taskId", record.taskId());
            taskStore.markTerminalIfRunning(
                    record.taskId(), BackgroundTaskStatus.FAILED, null, errMsg, details, now);
            outcome = new ChildOutcome(BackgroundTaskStatus.FAILED, null, errMsg, details, null, null, true);
        } else if (result.terminationReason() == RunTerminationReason.SUSPENDED_WAITING_APPROVAL) {
            PendingApprovalInfo pa = result.pendingApproval().orElse(null);
            String approvalId = pa != null ? pa.approvalId() : null;
            String toolName = pa != null ? pa.toolName() : null;
            taskStore.markSuspendedIfRunning(record.taskId(), approvalId, toolName, now);
            Map<String, Object> details = buildRunDetails(record, result);
            if (approvalId != null) {
                details.put("approvalId", approvalId);
            }
            if (toolName != null) {
                details.put("approvalToolName", toolName);
            }
            outcome = new ChildOutcome(
                    BackgroundTaskStatus.SUSPENDED_WAITING_APPROVAL,
                    null,
                    "Subagent suspended waiting for tool approval",
                    details,
                    approvalId,
                    toolName,
                    true
            );
        } else if (result.stopReason() == StopReason.ABORTED) {
            handleChildAborted(exec, record, exec.controller.signal().reason());
            return;
        } else if (result.stopReason() == StopReason.ERROR
                || result.terminationReason() == RunTerminationReason.QUOTA_EXCEEDED) {
            String fallbackErr = result.terminationReason() == RunTerminationReason.QUOTA_EXCEEDED
                    ? "Subagent halted: tenant quota exceeded"
                    : "Subagent ended with ERROR";
            String errText = result.finalText().isBlank() ? fallbackErr : result.finalText();
            Map<String, Object> details = buildRunDetails(record, result);
            taskStore.markTerminalIfRunning(
                    record.taskId(), BackgroundTaskStatus.FAILED, null, errText, details, now);
            outcome = new ChildOutcome(BackgroundTaskStatus.FAILED, null, errText, details, null, null, true);
        } else {
            String finalText = result.finalText();
            Map<String, Object> details = buildRunDetails(record, result);
            taskStore.markTerminalIfRunning(
                    record.taskId(), BackgroundTaskStatus.COMPLETED, finalText, null, details, now);
            outcome = new ChildOutcome(BackgroundTaskStatus.COMPLETED, finalText, null, details, null, null, true);
        }

        finishChildOutcome(exec, record, outcome, now);
    }

    private void handleChildAborted(LocalExecution exec, BackgroundTaskRecord record, String reason) {
        Instant now = clock.instant();
        Map<String, Object> details = Map.of("childSessionId", record.childSessionId(), "taskId", record.taskId());
        if (exec.timedOut.get()) {
            String errMsg = reason != null ? reason : "Background subagent timed out";
            taskStore.markTerminalIfRunning(
                    record.taskId(), BackgroundTaskStatus.FAILED, null, errMsg, details, now);
            finishChildOutcome(exec, record,
                    new ChildOutcome(BackgroundTaskStatus.FAILED, null, errMsg, details, null, null, true), now);
            return;
        }
        String cancelMsg = reason != null ? reason : "Subagent cancelled";
        taskStore.markTerminalIfRunning(
                record.taskId(), BackgroundTaskStatus.CANCELLED, null, cancelMsg, details, now);
        // Externally cancelled tasks should NOT wake up the parent with an inject
        finishChildOutcome(exec, record,
                new ChildOutcome(BackgroundTaskStatus.CANCELLED, null, cancelMsg, details, null, null, false), now);
    }

    private void finishChildOutcome(LocalExecution exec,
                                    BackgroundTaskRecord record,
                                    ChildOutcome outcome,
                                    Instant now) {
        BackgroundTaskRecord latest = taskStore.get(record.taskId()).orElse(record);
        String summary = outcome.resultText != null
                ? truncate(outcome.resultText, 240)
                : (outcome.errorMessage != null ? truncate(outcome.errorMessage, 240) : outcome.status.name());
        cancelMatchingTimers(record.parentSessionId(), record.taskId(), now);
        emitTaskUpdated(latest, exec.principal, summary, now);

        // Complete future BEFORE checking asyncDeliveryEnabled so the 2-flag handshake is race-free
        exec.outcomeFuture.complete(outcome);
        maybeDeliverAsyncNotification(exec, outcome);
    }

    private void maybeDeliverAsyncNotification(LocalExecution exec, ChildOutcome outcome) {
        if (!outcome.shouldNotifyParent || exec.deliveryMode != SubagentDeliveryMode.WAKEUP) {
            return;
        }
        if (exec.asyncDeliveryEnabled.get() && exec.notificationSent.compareAndSet(false, true)) {
            enqueueNotification(
                    exec.parentSessionId,
                    exec.principal,
                    new CompletedNotification(
                            exec.taskId,
                            exec.childSessionId,
                            exec.subagentName,
                            outcome.status,
                            outcome.resultText,
                            outcome.errorMessage,
                            outcome.approvalId,
                            outcome.approvalToolName
                    )
            );
        }
    }

    private ToolResult awaitOrReturnRunning(LocalExecution exec,
                                            BackgroundTaskRecord record,
                                            int waitSeconds,
                                            AbortSignal parentSignal,
                                            boolean isFollowUp) {
        if (waitSeconds <= 0) {
            return buildRunningResult(record, false);
        }

        CompletableFuture<ChildOutcome> waitRace = new CompletableFuture<>();
        exec.outcomeFuture.whenComplete((outcome, err) -> {
            if (err != null) {
                waitRace.completeExceptionally(err);
            } else {
                waitRace.complete(outcome);
            }
        });
        AutoCloseable abortHook = parentSignal.onAbort(() ->
                waitRace.completeExceptionally(new AbortSignal.AbortedException(
                        parentSignal.reason() != null ? parentSignal.reason() : "Parent aborted")));
        try {
            if (parentSignal.isAborted()) {
                if (exec.parentClosePolicy == ParentClosePolicy.CANCEL_ON_PARENT_ABORT) {
                    stopTask(record.parentSessionId(), exec.principal, record.taskId(), "Parent aborted");
                }
                throw new AbortSignal.AbortedException(
                        parentSignal.reason() != null ? parentSignal.reason() : "Parent aborted");
            }
            ChildOutcome outcome = waitRace.get(waitSeconds, TimeUnit.SECONDS);
            return buildSyncResult(record, outcome, isFollowUp);
        } catch (TimeoutException timeout) {
            // Seamless AgentScope-style transition to background: enable async delivery now
            exec.asyncDeliveryEnabled.set(true);
            ChildOutcome lateOutcome = exec.outcomeFuture.getNow(null);
            if (lateOutcome != null) {
                maybeDeliverAsyncNotification(exec, lateOutcome);
            }
            return buildRunningResult(record, true);
        } catch (ExecutionException ee) {
            if (ee.getCause() instanceof AbortSignal.AbortedException aborted) {
                if (exec.parentClosePolicy == ParentClosePolicy.CANCEL_ON_PARENT_ABORT) {
                    stopTask(record.parentSessionId(), exec.principal, record.taskId(), "Parent aborted");
                }
                throw aborted;
            }
            return ToolResult.error("Subagent '" + record.subagentName() + "' failed: "
                    + DurableErrorSanitizer.toolFailureMessage(ee.getCause() != null ? ee.getCause() : ee));
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            if (exec.parentClosePolicy == ParentClosePolicy.CANCEL_ON_PARENT_ABORT) {
                stopTask(record.parentSessionId(), exec.principal, record.taskId(), "Parent interrupted");
            }
            throw new AbortSignal.AbortedException("Interrupted while waiting for subagent");
        } finally {
            try {
                abortHook.close();
            } catch (Exception ignored) {
                // Best-effort cleanup
            }
        }
    }

    private ToolResult buildRunningResult(BackgroundTaskRecord record, boolean transitionedToBackground) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("status", BackgroundTaskStatus.RUNNING.name());
        payload.put("taskId", record.taskId());
        payload.put("childSessionId", record.childSessionId());
        payload.put("subagentName", record.subagentName());
        payload.put("deliveryMode", record.deliveryMode().name());
        payload.put("parentClosePolicy", record.parentClosePolicy().name());
        payload.put("transitionedToBackground", transitionedToBackground);
        return ToolResult.okWithDetails(toJson(payload), payload);
    }

    private ToolResult buildSyncResult(BackgroundTaskRecord record, ChildOutcome outcome, boolean isFollowUp) {
        Map<String, Object> details = new LinkedHashMap<>(outcome.details);
        details.put("taskId", record.taskId());
        details.put("childSessionId", record.childSessionId());
        details.put("subagentName", record.subagentName());
        details.put("status", outcome.status.name());
        details.put("transitionedToBackground", false);
        if (isFollowUp) {
            details.put("resumed", true);
        }

        if (outcome.status == BackgroundTaskStatus.FAILED) {
            return ToolResult.error(outcome.errorMessage != null ? outcome.errorMessage : "Subagent failed", details);
        }
        if (outcome.status == BackgroundTaskStatus.CANCELLED) {
            return ToolResult.error(outcome.errorMessage != null ? outcome.errorMessage : "Subagent cancelled", details);
        }
        if (outcome.status == BackgroundTaskStatus.SUSPENDED_WAITING_APPROVAL) {
            Map<String, Object> suspendedPayload = new LinkedHashMap<>();
            suspendedPayload.put("status", BackgroundTaskStatus.SUSPENDED_WAITING_APPROVAL.name());
            suspendedPayload.put("taskId", record.taskId());
            suspendedPayload.put("childSessionId", record.childSessionId());
            if (outcome.approvalId != null) {
                suspendedPayload.put("approvalId", outcome.approvalId);
            }
            if (outcome.approvalToolName != null) {
                suspendedPayload.put("toolName", outcome.approvalToolName);
            }
            return ToolResult.okWithDetails(toJson(suspendedPayload), details);
        }
        String text = outcome.resultText != null ? outcome.resultText : "";
        String output = text.isBlank()
                ? "[taskId=" + record.taskId() + ", childSessionId=" + record.childSessionId() + "]"
                : text + "\n[taskId=" + record.taskId() + ", childSessionId=" + record.childSessionId() + "]";
        return ToolResult.okWithDetails(output, details);
    }

    private void enqueueNotification(String parentSessionId,
                                     Principal principal,
                                     CompletedNotification notification) {
        if (closed.get() || parentRuntime.isShuttingDown()) {
            return;
        }
        if (collectWindow.isZero() || collectWindow.isNegative()) {
            deliverNotificationBatch(parentSessionId, principal, List.of(notification));
            return;
        }
        collectLock.lock();
        try {
            PendingCollectBuffer buffer = collectBuffers.computeIfAbsent(
                    parentSessionId, ignored -> new PendingCollectBuffer(principal));
            buffer.notifications.add(notification);
            if (!buffer.flushScheduled) {
                buffer.flushScheduled = true;
                buffer.flushFuture = maintenanceScheduler.schedule(
                        () -> flushCollectBuffer(parentSessionId),
                        collectWindow.toMillis(),
                        TimeUnit.MILLISECONDS
                );
            }
        } finally {
            collectLock.unlock();
        }
    }

    private void flushCollectBuffer(String parentSessionId) {
        List<CompletedNotification> batch;
        Principal principal;
        collectLock.lock();
        try {
            PendingCollectBuffer buffer = collectBuffers.remove(parentSessionId);
            if (buffer == null || buffer.notifications.isEmpty()) {
                return;
            }
            batch = List.copyOf(buffer.notifications);
            principal = buffer.principal;
        } finally {
            collectLock.unlock();
        }
        deliverNotificationBatch(parentSessionId, principal, batch);
    }

    private void deliverNotificationBatch(String parentSessionId,
                                          Principal principal,
                                          List<CompletedNotification> batch) {
        if (batch.isEmpty() || closed.get() || parentRuntime.isShuttingDown()) {
            return;
        }
        StringBuilder sb = new StringBuilder();
        List<String> taskIds = new ArrayList<>(batch.size());
        for (int i = 0; i < batch.size(); i++) {
            CompletedNotification n = batch.get(i);
            taskIds.add(n.taskId);
            if (i > 0) {
                sb.append("\n\n");
            }
            sb.append(formatNotification(n));
        }

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("taskIds", List.copyOf(taskIds));
        metadata.put("subagentCount", batch.size());
        if (batch.size() == 1) {
            CompletedNotification single = batch.get(0);
            metadata.put("taskId", single.taskId);
            metadata.put("childSessionId", single.childSessionId);
            metadata.put("subagentName", single.subagentName);
            metadata.put("status", single.status.name());
            if (single.approvalId != null) {
                metadata.put("approvalId", single.approvalId);
            }
        }

        RunControlPlane.Command.Inject inject = new RunControlPlane.Command.Inject(
                UUID.randomUUID().toString(),
                parentSessionId,
                sb.toString(),
                SOURCE_SUBAGENT,
                metadata,
                false, // Durable report: never silently discarded on parent abort
                principal.id(),
                clock.instant()
        );
        try {
            boolean parentIsDurable = durableTurnRuntime != null
                    && durableTurnRuntime.turnStore().isDurableMode(parentSessionId);
            boolean wakeOnIdle = allowCompletionWakeups && !parentIsDurable;
            parentRuntime.deliverInject(parentSessionId, principal, inject, wakeOnIdle);
        } catch (RuntimeException ex) {
            LOG.warn("Failed to deliver subagent notification batch to parent session '{}': {}",
                    parentSessionId, ex.getMessage(), ex);
        }
    }

    private static String formatNotification(CompletedNotification n) {
        if (n.status == BackgroundTaskStatus.SUSPENDED_WAITING_APPROVAL) {
            return "<subagent-approval-required task_id=\"" + n.taskId
                    + "\" subagent=\"" + n.subagentName
                    + "\" child_session_id=\"" + n.childSessionId
                    + "\" approval_id=\"" + (n.approvalId != null ? n.approvalId : "")
                    + "\" tool_name=\"" + (n.approvalToolName != null ? n.approvalToolName : "")
                    + "\">\nBackground subagent '" + n.subagentName
                    + "' is suspended waiting for human approval on tool '"
                    + (n.approvalToolName != null ? n.approvalToolName : "unknown")
                    + "'.\n</subagent-approval-required>";
        }
        String body = n.status == BackgroundTaskStatus.COMPLETED
                ? (n.resultText != null ? n.resultText : "")
                : (n.errorMessage != null ? n.errorMessage : n.status.name());
        return "<subagent-result task_id=\"" + n.taskId
                + "\" subagent=\"" + n.subagentName
                + "\" child_session_id=\"" + n.childSessionId
                + "\" status=\"" + n.status.name()
                + "\">\n" + body + "\n</subagent-result>";
    }

    private void onParentRuntimeEvent(EventContext context, AgentEvent event) {
        if (event instanceof AgentEvent.RunFinished rf
                && rf.terminationReason() == RunTerminationReason.ABORTED) {
            cancelChildrenOnParentAbort(rf.sessionId(), context != null ? context.principal() : Principal.anonymous());
        }
    }

    private void cancelChildrenOnParentAbort(String parentSessionId, Principal principal) {
        if (parentSessionId == null || parentSessionId.isBlank()) {
            return;
        }
        List<BackgroundTaskRecord> tasks = taskStore.listByParentSession(parentSessionId);
        for (BackgroundTaskRecord task : tasks) {
            if (task.status() == BackgroundTaskStatus.RUNNING
                    && task.parentClosePolicy() == ParentClosePolicy.CANCEL_ON_PARENT_ABORT) {
                Principal effective = principal != null ? principal : reconstructPrincipal(task);
                stopTask(parentSessionId, effective, task.taskId(), "Parent run aborted");
            }
        }
    }

    private void safeHeartbeatAndReap() {
        if (closed.get()) {
            return;
        }
        try {
            Instant now = clock.instant();
            for (LocalExecution exec : localExecutions.values()) {
                taskStore.updateHeartbeat(exec.taskId, parentRuntime.instanceId(), now);
            }
            reapOrphansNow();
        } catch (Throwable t) {
            LOG.warn("BackgroundSubagentManager maintenance tick failed: {}", t.getMessage(), t);
        }
    }

    private void cancelMatchingTimers(String parentSessionId, String completedTaskId, Instant now) {
        if (scheduleStore == null) {
            return;
        }
        try {
            scheduleStore.cancelMatchingCondition(parentSessionId, completedTaskId, now);
        } catch (RuntimeException ex) {
            LOG.warn("Failed to cancel matching schedule timers for session '{}', task '{}': {}",
                    parentSessionId, completedTaskId, ex.getMessage(), ex);
        }
    }

    private void emitTaskUpdated(BackgroundTaskRecord record, Principal principal, String summary, Instant now) {
        parentRuntime.emitRuntimeEvent(record.parentSessionId(), principal, new AgentEvent.BackgroundTaskUpdated(
                record.parentSessionId(),
                record.taskId(),
                record.childSessionId(),
                record.subagentName(),
                record.status().name(),
                summary,
                now
        ));
    }

    private static Map<String, Object> buildRunDetails(BackgroundTaskRecord record, RunResult result) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("taskId", record.taskId());
        details.put("childSessionId", record.childSessionId());
        details.put("stepsExecuted", result.stepsExecuted());
        details.put("turnsExecuted", result.turnsExecuted());
        details.put("stopReason", result.stopReason().name());
        details.put("terminationReason", result.terminationReason().name());
        details.put("inputTokens", result.totalUsage().inputTokens());
        details.put("outputTokens", result.totalUsage().outputTokens());
        return details;
    }

    private static boolean isAuthorized(BackgroundTaskRecord record, String parentSessionId, Principal principal) {
        if (!Objects.equals(record.parentSessionId(), parentSessionId)) {
            return false;
        }
        if (!Objects.equals(record.tenantId(), principal.tenantId())) {
            return false;
        }
        return Objects.equals(record.principalId(), principal.id());
    }

    private static Principal reconstructPrincipal(BackgroundTaskRecord record) {
        String pid = record.principalId() != null ? record.principalId() : Principal.anonymous().id();
        String tid = record.tenantId() != null ? record.tenantId() : Principal.anonymous().tenantId();
        return new Principal(pid, tid, Map.of());
    }

    private static String truncate(String s, int maxLen) {
        if (s == null || s.length() <= maxLen) {
            return s == null ? "" : s;
        }
        return s.substring(0, maxLen) + "...";
    }

    private static String toJson(Object obj) {
        try {
            return MAPPER.writeValueAsString(obj);
        } catch (JsonProcessingException ex) {
            return String.valueOf(obj);
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        try {
            parentEventSubscription.close();
        } catch (Exception ignored) {
            // Best-effort cleanup
        }
        for (AutoCloseable sub : durableObserverSubscriptions) {
            try {
                sub.close();
            } catch (Exception ignored) {
                // Best-effort cleanup
            }
        }
        durableObserverSubscriptions.clear();
        observedDurableRuntimes.clear();
        collectLock.lock();
        try {
            for (PendingCollectBuffer buf : collectBuffers.values()) {
                if (buf.flushFuture != null) {
                    buf.flushFuture.cancel(false);
                }
            }
            collectBuffers.clear();
        } finally {
            collectLock.unlock();
        }
        for (LocalExecution exec : localExecutions.values()) {
            exec.externallyStopped.set(true);
            exec.controller.abort("BackgroundSubagentManager closed");
        }
        maintenanceScheduler.shutdownNow();
    }

    private static final class LocalExecution {
        final String taskId;
        final String parentSessionId;
        final String childSessionId;
        final String subagentName;
        final SubagentDeliveryMode deliveryMode;
        final ParentClosePolicy parentClosePolicy;
        final Principal principal;
        final AbortSignal.Controller controller;
        final CompletableFuture<ChildOutcome> outcomeFuture = new CompletableFuture<>();
        final AtomicBoolean asyncDeliveryEnabled;
        final AtomicBoolean notificationSent = new AtomicBoolean(false);
        final AtomicBoolean timedOut = new AtomicBoolean(false);
        final AtomicBoolean externallyStopped = new AtomicBoolean(false);
        volatile String durableTurnId;
        volatile ScheduledFuture<?> timeoutHandle;

        LocalExecution(String taskId,
                       String parentSessionId,
                       String childSessionId,
                       String subagentName,
                       SubagentDeliveryMode deliveryMode,
                       ParentClosePolicy parentClosePolicy,
                       Principal principal,
                       AbortSignal.Controller controller,
                       boolean initialAsyncDeliveryEnabled) {
            this.taskId = taskId;
            this.parentSessionId = parentSessionId;
            this.childSessionId = childSessionId;
            this.subagentName = subagentName;
            this.deliveryMode = deliveryMode;
            this.parentClosePolicy = parentClosePolicy;
            this.principal = principal;
            this.controller = controller;
            this.asyncDeliveryEnabled = new AtomicBoolean(initialAsyncDeliveryEnabled);
        }
    }

    private record ChildOutcome(
            BackgroundTaskStatus status,
            String resultText,
            String errorMessage,
            Map<String, Object> details,
            String approvalId,
            String approvalToolName,
            boolean shouldNotifyParent
    ) {}

    private record CompletedNotification(
            String taskId,
            String childSessionId,
            String subagentName,
            BackgroundTaskStatus status,
            String resultText,
            String errorMessage,
            String approvalId,
            String approvalToolName
    ) {}

    private static final class PendingCollectBuffer {
        final Principal principal;
        final List<CompletedNotification> notifications = new ArrayList<>();
        boolean flushScheduled;
        ScheduledFuture<?> flushFuture;

        PendingCollectBuffer(Principal principal) {
            this.principal = principal;
        }
    }

    public static final class Builder {
        private final AgentRuntime parentRuntime;
        private DurableTurnRuntime durableTurnRuntime;
        private BackgroundTaskStore taskStore;
        private ScheduleStore scheduleStore;
        private int maxConcurrentPerSession = 5;
        private int maxChildrenPerSession = 20;
        private int globalMaxConcurrent = 32;
        private int maxDelegationDepth = 3;
        private Duration childTimeout = Duration.ofMinutes(15);
        private boolean allowCompletionWakeups = true;
        private Duration collectWindow = Duration.ofMillis(200);
        private Duration heartbeatInterval = Duration.ofSeconds(10);
        private Duration orphanTimeout = Duration.ofSeconds(60);
        private Clock clock = Clock.systemUTC();
        private final Map<String, AgentRuntime> childRuntimes = new LinkedHashMap<>();
        private final Map<String, DurableTurnRuntime> childDurableRuntimes = new LinkedHashMap<>();

        private Builder(AgentRuntime parentRuntime) {
            this.parentRuntime = Objects.requireNonNull(parentRuntime, "parentRuntime");
        }

        /**
         * Configures a {@link DurableTurnRuntime} so background subagent tasks execute as durable
         * turns on {@code childSessionId}, surviving worker crashes while still delivering
         * completion {@code Command.Inject} notifications back to the parent session (RFC-028 §3.2).
         */
        public Builder durableTurnRuntime(DurableTurnRuntime durableTurnRuntime) {
            this.durableTurnRuntime = durableTurnRuntime;
            return this;
        }

        public Builder taskStore(BackgroundTaskStore taskStore) {
            this.taskStore = taskStore;
            return this;
        }

        public Builder scheduleStore(ScheduleStore scheduleStore) {
            this.scheduleStore = scheduleStore;
            return this;
        }

        public Builder maxConcurrentPerSession(int maxConcurrentPerSession) {
            if (maxConcurrentPerSession <= 0) {
                throw new IllegalArgumentException("maxConcurrentPerSession must be positive");
            }
            this.maxConcurrentPerSession = maxConcurrentPerSession;
            return this;
        }

        public Builder maxChildrenPerSession(int maxChildrenPerSession) {
            if (maxChildrenPerSession <= 0) {
                throw new IllegalArgumentException("maxChildrenPerSession must be positive");
            }
            this.maxChildrenPerSession = maxChildrenPerSession;
            return this;
        }

        public Builder globalMaxConcurrent(int globalMaxConcurrent) {
            if (globalMaxConcurrent <= 0) {
                throw new IllegalArgumentException("globalMaxConcurrent must be positive");
            }
            this.globalMaxConcurrent = globalMaxConcurrent;
            return this;
        }

        public Builder maxDelegationDepth(int maxDelegationDepth) {
            if (maxDelegationDepth < 1) {
                throw new IllegalArgumentException("maxDelegationDepth must be >= 1");
            }
            this.maxDelegationDepth = maxDelegationDepth;
            return this;
        }

        public Builder childTimeout(Duration childTimeout) {
            if (childTimeout != null && childTimeout.isNegative()) {
                throw new IllegalArgumentException("childTimeout must not be negative");
            }
            this.childTimeout = childTimeout;
            return this;
        }

        public Builder allowCompletionWakeups(boolean allowCompletionWakeups) {
            this.allowCompletionWakeups = allowCompletionWakeups;
            return this;
        }

        public Builder collectWindow(Duration collectWindow) {
            if (collectWindow != null && collectWindow.isNegative()) {
                throw new IllegalArgumentException("collectWindow must not be negative");
            }
            this.collectWindow = collectWindow;
            return this;
        }

        public Builder heartbeatInterval(Duration heartbeatInterval) {
            if (heartbeatInterval != null && (heartbeatInterval.isZero() || heartbeatInterval.isNegative())) {
                throw new IllegalArgumentException("heartbeatInterval must be positive");
            }
            this.heartbeatInterval = heartbeatInterval;
            return this;
        }

        public Builder orphanTimeout(Duration orphanTimeout) {
            if (orphanTimeout != null && (orphanTimeout.isZero() || orphanTimeout.isNegative())) {
                throw new IllegalArgumentException("orphanTimeout must be positive");
            }
            this.orphanTimeout = orphanTimeout;
            return this;
        }

        public Builder clock(Clock clock) {
            this.clock = Objects.requireNonNull(clock, "clock");
            return this;
        }

        public Builder registerSubagent(String name, AgentRuntime childRuntime) {
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("Subagent name must not be blank");
            }
            this.childRuntimes.put(name.trim(), Objects.requireNonNull(childRuntime, "childRuntime"));
            return this;
        }

        public Builder registerSubagent(String name,
                                        AgentRuntime childRuntime,
                                        DurableTurnRuntime childDurableRuntime) {
            registerSubagent(name, childRuntime);
            if (childDurableRuntime != null) {
                this.childDurableRuntimes.put(name.trim(), childDurableRuntime);
            }
            return this;
        }

        public BackgroundSubagentManager build() {
            return new BackgroundSubagentManager(this);
        }
    }
}
