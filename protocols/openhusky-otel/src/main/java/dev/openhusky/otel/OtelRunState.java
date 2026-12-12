package dev.openhusky.otel;

import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.event.EventContext;
import dev.openhusky.core.interceptor.StepInterceptor;
import dev.openhusky.core.interceptor.ToolInterceptor;
import dev.openhusky.core.runtime.CancelTiming;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.AttributesBuilder;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanBuilder;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.ContextKey;
import io.opentelemetry.context.Scope;

import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * Coordinates per-run {@code invoke_agent} spans across virtual-thread tool executions without
 * ever leaving a {@link Scope} open across event callbacks.
 */
final class OtelRunState {

    static final int MAX_CAPTURED_CHARS = OpenHuskyOtelConfig.DEFAULT_MAX_CAPTURED_CHARS;
    static final ContextKey<Boolean> STEP_METRICS_RECORDED =
            ContextKey.named("openhusky.otel.step_metrics_recorded");

    private static final AttributeKey<String> GEN_AI_AGENT_NAME = AttributeKey.stringKey("gen_ai.agent.name");
    private static final AttributeKey<String> GEN_AI_CONVERSATION_ID = AttributeKey.stringKey("gen_ai.conversation.id");
    private static final AttributeKey<String> GEN_AI_TOOL_NAME = AttributeKey.stringKey("gen_ai.tool.name");
    private static final AttributeKey<String> GEN_AI_TOOL_CALL_ID = AttributeKey.stringKey("gen_ai.tool.call.id");
    private static final AttributeKey<String> GEN_AI_TOOL_CALL_ARGUMENTS = AttributeKey.stringKey("gen_ai.tool.call.arguments");
    private static final AttributeKey<String> GEN_AI_TOOL_CALL_RESULT = AttributeKey.stringKey("gen_ai.tool.call.result");

    private static final AttributeKey<String> OPENHUSKY_SESSION_ID = AttributeKey.stringKey("openhusky.session.id");
    private static final AttributeKey<String> OPENHUSKY_RUN_ID = AttributeKey.stringKey("openhusky.run.id");
    private static final AttributeKey<Long> OPENHUSKY_STEP_INDEX = AttributeKey.longKey("openhusky.step.index");
    private static final AttributeKey<String> OPENHUSKY_PRINCIPAL_ID = AttributeKey.stringKey("openhusky.principal.id");
    private static final AttributeKey<String> OPENHUSKY_TENANT_ID = AttributeKey.stringKey("openhusky.tenant.id");
    private static final AttributeKey<String> OPENHUSKY_TERMINATION_REASON = AttributeKey.stringKey("openhusky.termination.reason");
    private static final AttributeKey<String> OPENHUSKY_RUN_TERMINATION_REASON = AttributeKey.stringKey("openhusky.run.termination_reason");
    private static final AttributeKey<Boolean> OPENHUSKY_RUN_SUSPENDED = AttributeKey.booleanKey("openhusky.run.suspended");
    private static final AttributeKey<String> OPENHUSKY_STOP_REASON = AttributeKey.stringKey("openhusky.stop.reason");
    private static final AttributeKey<Long> OPENHUSKY_RUN_DURATION_MS = AttributeKey.longKey("openhusky.run.duration_ms");
    private static final AttributeKey<Long> OPENHUSKY_CANCEL_STOP_LATENCY_MS = AttributeKey.longKey("openhusky.cancel.stop_latency_ms");
    private static final AttributeKey<Long> OPENHUSKY_CANCEL_CLEANUP_LATENCY_MS = AttributeKey.longKey("openhusky.cancel.cleanup_latency_ms");
    private static final AttributeKey<Long> OPENHUSKY_TOOL_APPROVAL_WAIT_MS = AttributeKey.longKey("openhusky.tool.approval_wait_ms");
    private static final AttributeKey<Long> OPENHUSKY_TOOL_EXECUTION_MS = AttributeKey.longKey("openhusky.tool.execution_ms");
    private static final AttributeKey<Boolean> OPENHUSKY_TOOL_EAGER = AttributeKey.booleanKey("openhusky.tool.eager");
    private static final AttributeKey<String> OPENHUSKY_TRAJECTORY_URI = AttributeKey.stringKey("openhusky.trajectory.uri");
    private static final AttributeKey<String> OPENHUSKY_TRAJECTORY_ID = AttributeKey.stringKey("openhusky.trajectory.id");
    private static final AttributeKey<String> OPENHUSKY_TURN_ID = OtelDurableTurnObserver.OPENHUSKY_TURN_ID;
    private static final AttributeKey<Long> OPENHUSKY_TURN_ATTEMPT = OtelDurableTurnObserver.OPENHUSKY_TURN_ATTEMPT;
    private static final AttributeKey<Boolean> OPENHUSKY_TURN_RECOVERED = OtelDurableTurnObserver.OPENHUSKY_TURN_RECOVERED;

    private record ActiveRun(
            Span span,
            Context context,
            EventContext eventContext,
            AtomicReference<String> activeAgentName
    ) {}

    private record PendingApproval(
            String approvalId,
            String runId,
            String toolCallId,
            String toolName,
            long requestedNanos,
            Attributes gaugeAttrs,
            AtomicBoolean released
    ) {}

    private static final class ActiveStep {
        final Span span;
        final ModelSpec model;
        final boolean recordFirstTokenEvent;
        final AtomicLong startNanos = new AtomicLong(System.nanoTime());
        final AtomicLong firstTokenNanos = new AtomicLong(0L);
        final AtomicBoolean firstTokenEmitted = new AtomicBoolean(false);

        ActiveStep(Span span, ModelSpec model, boolean recordFirstTokenEvent) {
            this.span = span;
            this.model = model;
            this.recordFirstTokenEvent = recordFirstTokenEvent;
        }

        void onFirstToken() {
            if (firstTokenNanos.compareAndSet(0L, System.nanoTime())
                    && recordFirstTokenEvent
                    && firstTokenEmitted.compareAndSet(false, true)) {
                span.addEvent(OtelLlmInterceptor.EVENT_FIRST_TOKEN);
            }
        }

        void onRetryScheduled() {
            startNanos.set(System.nanoTime());
            firstTokenNanos.set(0L);
            firstTokenEmitted.set(false);
        }
    }

    private final Tracer tracer;
    private final OtelMetrics metrics;
    private final OpenHuskyOtelConfig config;
    private final ConcurrentHashMap<String, ActiveRun> activeRuns = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ActiveStep> activeSteps = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, PendingApproval> pendingApprovals = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Set<String>> pendingApprovalsByRun = new ConcurrentHashMap<>();
    private final Set<String> locallyTimedToolCalls = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, Set<String>> locallyTimedByRun = new ConcurrentHashMap<>();

    OtelRunState(Tracer tracer, OpenHuskyOtelConfig config) {
        this(tracer, OtelMetrics.disabled(), config);
    }

    OtelRunState(Tracer tracer, OtelMetrics metrics, OpenHuskyOtelConfig config) {
        this.tracer = Objects.requireNonNull(tracer, "tracer");
        this.metrics = Objects.requireNonNull(metrics, "metrics");
        this.config = Objects.requireNonNull(config, "config");
    }

    Context contextOrCurrent(String runId) {
        if (runId != null) {
            ActiveRun active = activeRuns.get(runId);
            if (active != null) {
                return active.context();
            }
        }
        return Context.current();
    }

    void onEvent(EventContext eventContext, AgentEvent event) {
        if (event instanceof AgentEvent.RunStarted rs) {
            handleRunStarted(eventContext, rs);
        } else if (event instanceof AgentEvent.RunError re) {
            handleRunError(re);
        } else if (event instanceof AgentEvent.RunFinished rf) {
            handleRunFinished(rf);
        } else if (event instanceof AgentEvent.CompactionApplied e) {
            recordLifecycleEvent(e.runId(), "openhusky.compaction_applied",
                    Attributes.builder()
                            .put("messages_before", (long) e.messagesBefore())
                            .put("messages_after", (long) e.messagesAfter())
                            .build());
        } else if (event instanceof AgentEvent.SteeringApplied e) {
            AttributesBuilder attrs = Attributes.builder()
                    .put("skipped_tools_count", (long) e.skippedToolsCount());
            if (config.captureContent() && e.steeringText() != null) {
                attrs.put("steering_text", truncateContent(e.steeringText(), config.maxCapturedChars()).value());
            }
            recordLifecycleEvent(e.runId(), "openhusky.steering_applied", attrs.build());
        } else if (event instanceof AgentEvent.ApprovalRequested e) {
            trackApprovalRequested(e);
            recordLifecycleEvent(e.runId(), "openhusky.approval_requested",
                    Attributes.builder()
                            .put("approval_id", nonNull(e.approvalId()))
                            .put("tool_call_id", nonNull(e.toolCallId()))
                            .put("tool_name", nonNull(e.toolName()))
                            .build());
        } else if (event instanceof AgentEvent.ApprovalResolved e) {
            trackApprovalResolved(e);
            recordLifecycleEvent(e.runId(), "openhusky.approval_resolved",
                    Attributes.builder()
                            .put("approval_id", nonNull(e.approvalId()))
                            .put("tool_name", nonNull(e.toolName()))
                            .put("approved", e.approved())
                            .put("modified", e.modified())
                            .build());
        } else if (event instanceof AgentEvent.DoomLoopDetected e) {
            metrics.recordDoomLoop(e.toolName(), e.action());
            recordLifecycleEvent(e.runId(), "openhusky.doom_loop_detected",
                    Attributes.builder()
                            .put("tool_name", nonNull(e.toolName()))
                            .put("consecutive_count", (long) e.consecutiveCount())
                            .put("action", nonNull(e.action()))
                            .build());
        } else if (event instanceof AgentEvent.TextDelta td) {
            markStepFirstToken(td.runId());
        } else if (event instanceof AgentEvent.ThinkingDelta th) {
            markStepFirstToken(th.runId());
        } else if (event instanceof AgentEvent.ToolCallDelta tcd) {
            markStepFirstToken(tcd.runId());
        } else if (event instanceof AgentEvent.ModelRetryScheduled e) {
            if (e.runId() != null) {
                ActiveStep step = activeSteps.get(e.runId());
                if (step != null) {
                    step.onRetryScheduled();
                }
            }
            metrics.recordLlmRetry(resolveModelForRun(e.runId()), e.reason());
            recordLifecycleEvent(e.runId(), "openhusky.model_retry_scheduled",
                    Attributes.builder()
                            .put("attempt", (long) e.attempt())
                            .put("max_retries", (long) e.maxRetries())
                            .put("delay_ms", e.delayMs())
                            .put("reason", nonNull(e.reason()))
                            .build());
        } else if (event instanceof AgentEvent.GuardrailTriggered gt) {
            metrics.recordGuardrailTriggered(
                    gt.direction().name(), gt.action().name(), gt.guardrailName(), gt.code());
            // Low-cardinality metadata ONLY — never record raw user/output text or sensitive payloads.
            recordLifecycleEvent(gt.runId(), "openhusky.guardrail_triggered",
                    Attributes.builder()
                            .put("direction", gt.direction().name())
                            .put("guardrail_name", nonNull(gt.guardrailName()))
                            .put("code", nonNull(gt.code()))
                            .put("action", gt.action().name())
                            .put("retract_previous", gt.retractPrevious())
                            .build());
        } else if (event instanceof AgentEvent.QuotaExceeded qe) {
            metrics.recordQuotaExceeded(qe.quotaType());
            AttributesBuilder attrs = Attributes.builder()
                    .put("quota_type", nonNull(qe.quotaType()));
            if (qe.retryAfter() != null) {
                attrs.put("retry_after_ms", qe.retryAfter().toMillis());
            }
            recordLifecycleEvent(qe.runId(), "openhusky.quota_exceeded", attrs.build());
        } else if (event instanceof AgentEvent.AgentHandoff ah) {
            if (ah.runId() != null) {
                ActiveRun active = activeRuns.get(ah.runId());
                if (active != null) {
                    active.activeAgentName().set(
                            ah.toProfileId() != null ? ah.toProfileId() : config.agentName());
                }
            }
            metrics.recordAgentHandoff(ah.fromProfileId(), ah.toProfileId());
            AttributesBuilder attrs = Attributes.builder()
                    .put("from_profile", nonNull(ah.fromProfileId()))
                    .put("to_profile", nonNull(ah.toProfileId()))
                    .put("sticky", ah.sticky())
                    .put("handoff_count", (long) ah.handoffCount());
            if (config.captureContent() && ah.reason() != null) {
                attrs.put("reason", truncateContent(ah.reason(), config.maxCapturedChars()).value());
            }
            recordLifecycleEvent(ah.runId(), "openhusky.agent.handoff", attrs.build());
        } else if (event instanceof AgentEvent.TurnRecovered tr) {
            if (tr.runId() != null) {
                ActiveRun active = activeRuns.get(tr.runId());
                if (active != null) {
                    active.span().setAttribute(OPENHUSKY_TURN_ID, tr.runId());
                    active.span().setAttribute(OPENHUSKY_TURN_ATTEMPT, (long) tr.recoveryAttempt() + 1L);
                    active.span().setAttribute(OPENHUSKY_TURN_RECOVERED, true);
                }
            }
            recordLifecycleEvent(tr.runId(), "openhusky.turn.recovered",
                    Attributes.builder()
                            .put("execution_generation", tr.executionGeneration())
                            .put("recovery_attempt", (long) tr.recoveryAttempt())
                            .put("continuation_phase", nonNull(tr.continuationPhase()))
                            .build());
        } else if (event instanceof AgentEvent.TurnSuspendedUnknownEffect ue) {
            recordLifecycleEvent(ue.runId(), "openhusky.turn.suspended_unknown_effect",
                    Attributes.builder()
                            .put("tool_call_id", nonNull(ue.toolCallId()))
                            .put("tool_name", nonNull(ue.toolName()))
                            .build());
        } else {
            // Other intermediate markers require no run-span mutation.
        }
    }

    private void markStepFirstToken(String runId) {
        if (runId != null) {
            ActiveStep step = activeSteps.get(runId);
            if (step != null) {
                step.onFirstToken();
            }
        }
    }

    StepInterceptor stepInterceptor() {
        return (ctx, next) -> {
            Context parentCtx = contextOrCurrent(ctx.runId());
            ChatRequest request = ctx.request();
            ModelSpec model = request != null ? request.model() : null;
            Span span = OtelLlmInterceptor.startChatSpan(tracer, config, parentCtx, request)
                    .setAttribute(OPENHUSKY_SESSION_ID, ctx.sessionId())
                    .setAttribute(OPENHUSKY_RUN_ID, ctx.runId())
                    .setAttribute(OPENHUSKY_STEP_INDEX, (long) ctx.stepIndex());
            String currentAgentName = activeAgentNameForRun(ctx.runId());
            if (currentAgentName != null && !currentAgentName.isBlank()) {
                span.setAttribute(GEN_AI_AGENT_NAME, currentAgentName);
            }
            ActiveStep activeStep = new ActiveStep(span, model, config.recordLifecycleSpanEvents());
            if (ctx.runId() != null) {
                activeSteps.put(ctx.runId(), activeStep);
            }
            ChatResponse response = null;
            Throwable failure = null;
            Context stepCtx = Context.current().with(span).with(STEP_METRICS_RECORDED, Boolean.TRUE);
            try (Scope ignored = stepCtx.makeCurrent()) {
                response = next.proceed(ctx);
                OtelLlmInterceptor.recordChatResponse(span, config, request, response);
                return response;
            } catch (Throwable t) {
                failure = t;
                OtelLlmInterceptor.recordInferenceDetailsEventIfEnabled(span, config, request, null);
                OtelLlmInterceptor.recordFailure(span, t);
                throw t;
            } finally {
                if (ctx.runId() != null) {
                    activeSteps.remove(ctx.runId(), activeStep);
                }
                long endNanos = System.nanoTime();
                long attemptStart = activeStep.startNanos.get();
                long firstToken = activeStep.firstTokenNanos.get();
                OtelLlmInterceptor.recordLlmTimingFromNanos(span, attemptStart, firstToken, endNanos);
                metrics.recordLlmStep(model, response, failure, attemptStart, firstToken, endNanos);
                span.end();
            }
        };
    }

    ToolInterceptor toolInterceptor() {
        return (invocation, next) -> {
            ToolContext tc = invocation.context();
            String toolName = invocation.tool().spec().name();
            Context parentCtx = contextOrCurrent(tc.runId());
            long approvalWaitMs = tc.attribute(ToolContext.ATTR_APPROVAL_WAIT_MS, Number.class)
                    .map(Number::longValue)
                    .map(v -> Math.max(0L, v))
                    .orElse(0L);
            boolean eager = tc.attribute(ToolContext.ATTR_EAGER, Boolean.class).orElse(false);

            SpanBuilder sb = tracer.spanBuilder("execute_tool " + toolName)
                    .setSpanKind(SpanKind.INTERNAL)
                    .setParent(parentCtx)
                    .setAttribute(OtelLlmInterceptor.GEN_AI_OPERATION_NAME, "execute_tool")
                    .setAttribute(GEN_AI_TOOL_NAME, toolName)
                    .setAttribute(GEN_AI_TOOL_CALL_ID, tc.toolCallId())
                    .setAttribute(OPENHUSKY_SESSION_ID, tc.sessionId())
                    .setAttribute(OPENHUSKY_RUN_ID, tc.runId())
                    .setAttribute(OPENHUSKY_TENANT_ID, tc.principal().tenantId())
                    .setAttribute(OPENHUSKY_TOOL_APPROVAL_WAIT_MS, approvalWaitMs)
                    .setAttribute(OPENHUSKY_TOOL_EAGER, eager);
            String currentAgentName = activeAgentNameForRun(tc.runId());
            if (currentAgentName != null && !currentAgentName.isBlank()) {
                sb.setAttribute(GEN_AI_AGENT_NAME, currentAgentName);
            }
            if (config.captureContentOnSpans()) {
                OtelGenAiContentMapper.BoundedValue argsVal = truncateContent(
                        Objects.toString(invocation.arguments(), "{}"), config.maxCapturedChars());
                sb.setAttribute(GEN_AI_TOOL_CALL_ARGUMENTS, argsVal.value());
                if (argsVal.truncated()) {
                    sb.setAttribute(OtelLlmInterceptor.GEN_AI_TRUNCATED, true);
                }
            }
            Span span = sb.startSpan();
            long execStartNanos = System.nanoTime();
            ToolResult result = null;
            Throwable failure = null;
            try (Scope ignored = span.makeCurrent()) {
                result = next.proceed(invocation);
                if (result != null) {
                    String plain = result.plainText();
                    if (config.captureContentOnSpans()) {
                        OtelGenAiContentMapper.BoundedValue resVal = truncateContent(plain, config.maxCapturedChars());
                        span.setAttribute(GEN_AI_TOOL_CALL_RESULT, resVal.value());
                        if (resVal.truncated()) {
                            span.setAttribute(OtelLlmInterceptor.GEN_AI_TRUNCATED, true);
                        }
                    }
                    if (result.isError()) {
                        span.setAttribute(OtelLlmInterceptor.ERROR_TYPE, "tool_error");
                        span.setStatus(StatusCode.ERROR, plain.isBlank()
                                ? "Tool returned error"
                                : truncateContent(plain, config.maxCapturedChars()).value());
                    }
                }
                return result;
            } catch (Throwable t) {
                failure = t;
                OtelLlmInterceptor.recordFailure(span, t);
                throw t;
            } finally {
                long execNanos = Math.max(0L, System.nanoTime() - execStartNanos);
                long executionMs = TimeUnit.NANOSECONDS.toMillis(execNanos);
                span.setAttribute(OPENHUSKY_TOOL_EXECUTION_MS, executionMs);
                String outcome = failure != null
                        ? "exception"
                        : (result != null && result.isError() ? "tool_error" : "ok");
                metrics.recordToolExecution(toolName, outcome, eager, execNanos / 1_000_000_000.0);
                boolean locallyTimed = tc.toolCallId() != null && locallyTimedToolCalls.remove(tc.toolCallId());
                if (!locallyTimed && approvalWaitMs > 0L) {
                    metrics.recordApprovalWait(toolName, true, approvalWaitMs / 1000.0);
                }
                span.end();
            }
        };
    }

    private void handleRunStarted(EventContext eventContext, AgentEvent.RunStarted rs) {
        Context parentCtx = Context.current();
        String spanName = config.agentName() != null ? "invoke_agent " + config.agentName() : "invoke_agent";
        ModelSpec model = eventContext != null ? eventContext.model() : null;
        String principalId = eventContext != null && eventContext.principal() != null
                ? eventContext.principal().id()
                : "";
        String tenantId = eventContext != null && eventContext.principal() != null
                ? eventContext.principal().tenantId()
                : "";

        SpanBuilder sb = tracer.spanBuilder(spanName)
                .setSpanKind(SpanKind.INTERNAL)
                .setParent(parentCtx)
                .setAttribute(OtelLlmInterceptor.GEN_AI_OPERATION_NAME, "invoke_agent")
                .setAttribute(GEN_AI_CONVERSATION_ID, rs.sessionId())
                .setAttribute(OPENHUSKY_SESSION_ID, rs.sessionId())
                .setAttribute(OPENHUSKY_RUN_ID, rs.runId())
                .setAttribute(OPENHUSKY_PRINCIPAL_ID, principalId)
                .setAttribute(OPENHUSKY_TENANT_ID, tenantId);

        if (config.agentName() != null) {
            sb.setAttribute(GEN_AI_AGENT_NAME, config.agentName());
        }
        if (model != null) {
            if (model.provider() != null && !model.provider().isBlank()) {
                sb.setAttribute(OtelLlmInterceptor.GEN_AI_PROVIDER_NAME, model.provider());
                if (config.emitLegacyGenAiSystem()) {
                    sb.setAttribute(OtelLlmInterceptor.GEN_AI_SYSTEM, model.provider());
                }
            }
            if (model.id() != null && !model.id().isBlank()) {
                sb.setAttribute(OtelLlmInterceptor.GEN_AI_REQUEST_MODEL, model.id());
            }
        }

        Span runSpan = sb.startSpan();
        attachTrajectoryRef(runSpan, rs.runId());
        activeRuns.put(rs.runId(), new ActiveRun(
                runSpan, parentCtx.with(runSpan), eventContext, new AtomicReference<>(config.agentName())));
    }

    private String activeAgentNameForRun(String runId) {
        if (runId != null) {
            ActiveRun run = activeRuns.get(runId);
            if (run != null) {
                String current = run.activeAgentName().get();
                if (current != null && !current.isBlank()) {
                    return current;
                }
            }
        }
        return config.agentName();
    }

    private void handleRunError(AgentEvent.RunError re) {
        if (re.runId() == null) {
            return;
        }
        ActiveRun active = activeRuns.get(re.runId());
        if (active == null) {
            return;
        }
        Span span = active.span();
        if (re.cause() != null) {
            span.recordException(re.cause());
            span.setAttribute(OtelLlmInterceptor.ERROR_TYPE, re.cause().getClass().getName());
        }
        String msg = re.message() != null && !re.message().isBlank() ? re.message() : "Run error";
        span.setStatus(StatusCode.ERROR, msg);
    }

    private void handleRunFinished(AgentEvent.RunFinished rf) {
        if (rf.runId() == null) {
            return;
        }
        drainPendingApprovals(rf.runId());
        drainLocallyTimedToolCalls(rf.runId());
        String reasonName = rf.terminationReason() != null ? rf.terminationReason().name() : "UNKNOWN";
        metrics.recordRunCompleted(reasonName);

        ActiveRun active = activeRuns.remove(rf.runId());
        if (active == null) {
            return;
        }
        Span runSpan = active.span();
        attachTrajectoryRef(runSpan, rf.runId());
        OtelLlmInterceptor.recordUsage(runSpan, rf.totalUsage());
        runSpan.setAttribute(OPENHUSKY_RUN_DURATION_MS, rf.durationMs());
        if (rf.terminationReason() != null) {
            runSpan.setAttribute(OPENHUSKY_TERMINATION_REASON, reasonName);
            runSpan.setAttribute(OPENHUSKY_RUN_TERMINATION_REASON, reasonName);
            runSpan.setAttribute(OPENHUSKY_RUN_SUSPENDED,
                    rf.terminationReason() == RunTerminationReason.SUSPENDED_WAITING_APPROVAL);
            if (rf.terminationReason() == RunTerminationReason.ERROR) {
                runSpan.setStatus(StatusCode.ERROR, "Run terminated with ERROR");
            }
        }
        if (rf.stopReason() != null) {
            runSpan.setAttribute(OPENHUSKY_STOP_REASON, rf.stopReason().name());
        }
        CancelTiming cancelTiming = rf.cancelTiming();
        if (cancelTiming != null) {
            runSpan.setAttribute(OPENHUSKY_CANCEL_STOP_LATENCY_MS, cancelTiming.stopLatencyMs());
            runSpan.setAttribute(OPENHUSKY_CANCEL_CLEANUP_LATENCY_MS, cancelTiming.cleanupLatencyMs());
            if (config.recordLifecycleSpanEvents()) {
                runSpan.addEvent("openhusky.cancel_accepted", cancelTiming.cancelAcceptedAt());
                runSpan.addEvent("openhusky.output_stopped", cancelTiming.outputStoppedAt());
                runSpan.addEvent("openhusky.cleanup_completed", cancelTiming.cleanupCompletedAt());
            }
        }
        runSpan.end();
    }

    private void attachTrajectoryRef(Span span, String runId) {
        Function<String, String> resolver = config.trajectoryUriResolver();
        if (resolver == null || runId == null || runId.isBlank()) {
            return;
        }
        try {
            String uri = resolver.apply(runId);
            if (uri != null && !uri.isBlank()) {
                span.setAttribute(OPENHUSKY_TRAJECTORY_URI, uri.trim());
                span.setAttribute(OPENHUSKY_TRAJECTORY_ID, runId);
            }
        } catch (RuntimeException ignored) {
            // Never allow telemetry correlation lookup to disrupt agent execution.
        }
    }

    private void recordLifecycleEvent(String runId, String eventName, Attributes attributes) {
        if (!config.recordLifecycleSpanEvents() || runId == null) {
            return;
        }
        ActiveRun active = activeRuns.get(runId);
        if (active != null) {
            active.span().addEvent(eventName, attributes);
        }
    }

    static String truncateContent(String value) {
        return truncateContent(value, MAX_CAPTURED_CHARS).value();
    }

    static OtelGenAiContentMapper.BoundedValue truncateContent(String value, int maxChars) {
        return OtelGenAiContentMapper.truncate(value, maxChars);
    }

    private void trackApprovalRequested(AgentEvent.ApprovalRequested e) {
        if (!metrics.isEnabled() || e.approvalId() == null) {
            return;
        }
        Attributes gaugeAttrs = metrics.pendingApprovalAttributes(e.toolName());
        PendingApproval pending = new PendingApproval(
                e.approvalId(),
                e.runId(),
                e.toolCallId(),
                e.toolName(),
                System.nanoTime(),
                gaugeAttrs,
                new AtomicBoolean(false)
        );
        if (pendingApprovals.putIfAbsent(e.approvalId(), pending) == null) {
            if (e.runId() != null) {
                pendingApprovalsByRun.computeIfAbsent(e.runId(), ignored -> ConcurrentHashMap.newKeySet())
                        .add(e.approvalId());
            }
            metrics.incrementPendingApprovals(gaugeAttrs);
        }
    }

    private void trackApprovalResolved(AgentEvent.ApprovalResolved e) {
        if (!metrics.isEnabled() || e.approvalId() == null) {
            return;
        }
        PendingApproval pending = pendingApprovals.remove(e.approvalId());
        if (pending != null && pending.released().compareAndSet(false, true)) {
            if (pending.runId() != null) {
                Set<String> byRun = pendingApprovalsByRun.get(pending.runId());
                if (byRun != null) {
                    byRun.remove(e.approvalId());
                }
            }
            metrics.decrementPendingApprovals(pending.gaugeAttrs());
            double waitSeconds = Math.max(0.0, (System.nanoTime() - pending.requestedNanos()) / 1_000_000_000.0);
            metrics.recordApprovalWait(pending.toolName(), e.approved(), waitSeconds);
            if (e.approved() && pending.toolCallId() != null) {
                locallyTimedToolCalls.add(pending.toolCallId());
                if (pending.runId() != null) {
                    locallyTimedByRun.computeIfAbsent(pending.runId(), ignored -> ConcurrentHashMap.newKeySet())
                            .add(pending.toolCallId());
                }
            }
        }
    }

    private void drainPendingApprovals(String runId) {
        if (runId == null) {
            return;
        }
        Set<String> orphaned = pendingApprovalsByRun.remove(runId);
        if (orphaned == null || orphaned.isEmpty()) {
            return;
        }
        for (String approvalId : orphaned) {
            PendingApproval pending = pendingApprovals.remove(approvalId);
            if (pending != null && pending.released().compareAndSet(false, true)) {
                metrics.decrementPendingApprovals(pending.gaugeAttrs());
            }
        }
    }

    private void drainLocallyTimedToolCalls(String runId) {
        if (runId == null) {
            return;
        }
        Set<String> ids = locallyTimedByRun.remove(runId);
        if (ids != null && !ids.isEmpty()) {
            locallyTimedToolCalls.removeAll(ids);
        }
    }

    private ModelSpec resolveModelForRun(String runId) {
        if (runId == null) {
            return null;
        }
        ActiveStep step = activeSteps.get(runId);
        if (step != null && step.model != null) {
            return step.model;
        }
        ActiveRun run = activeRuns.get(runId);
        return run != null && run.eventContext() != null ? run.eventContext().model() : null;
    }

    private static String nonNull(String value) {
        return value != null ? value : "";
    }
}
