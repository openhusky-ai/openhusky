package dev.openhusky.otel;

import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.event.EventContext;
import dev.openhusky.core.interceptor.StepInterceptor;
import dev.openhusky.core.interceptor.ToolInterceptor;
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
import io.opentelemetry.context.Scope;

import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Coordinates per-run {@code invoke_agent} spans across virtual-thread tool executions without
 * ever leaving a {@link Scope} open across event callbacks.
 */
final class OtelRunState {

    static final int MAX_CAPTURED_CHARS = 4096;
    private static final String TRUNCATION_SUFFIX = "...[truncated]";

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

    private record ActiveRun(Span span, Context context, EventContext eventContext) {}

    private final Tracer tracer;
    private final OpenHuskyOtelConfig config;
    private final ConcurrentHashMap<String, ActiveRun> activeRuns = new ConcurrentHashMap<>();

    OtelRunState(Tracer tracer, OpenHuskyOtelConfig config) {
        this.tracer = Objects.requireNonNull(tracer, "tracer");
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
                attrs.put("steering_text", truncateContent(e.steeringText()));
            }
            recordLifecycleEvent(e.runId(), "openhusky.steering_applied", attrs.build());
        } else if (event instanceof AgentEvent.ApprovalRequested e) {
            recordLifecycleEvent(e.runId(), "openhusky.approval_requested",
                    Attributes.builder()
                            .put("approval_id", nonNull(e.approvalId()))
                            .put("tool_call_id", nonNull(e.toolCallId()))
                            .put("tool_name", nonNull(e.toolName()))
                            .build());
        } else if (event instanceof AgentEvent.ApprovalResolved e) {
            recordLifecycleEvent(e.runId(), "openhusky.approval_resolved",
                    Attributes.builder()
                            .put("approval_id", nonNull(e.approvalId()))
                            .put("tool_name", nonNull(e.toolName()))
                            .put("approved", e.approved())
                            .put("modified", e.modified())
                            .build());
        } else if (event instanceof AgentEvent.DoomLoopDetected e) {
            recordLifecycleEvent(e.runId(), "openhusky.doom_loop_detected",
                    Attributes.builder()
                            .put("tool_name", nonNull(e.toolName()))
                            .put("consecutive_count", (long) e.consecutiveCount())
                            .put("action", nonNull(e.action()))
                            .build());
        } else if (event instanceof AgentEvent.ModelRetryScheduled e) {
            recordLifecycleEvent(e.runId(), "openhusky.model_retry_scheduled",
                    Attributes.builder()
                            .put("attempt", (long) e.attempt())
                            .put("max_retries", (long) e.maxRetries())
                            .put("delay_ms", e.delayMs())
                            .put("reason", nonNull(e.reason()))
                            .build());
        } else {
            // High-frequency deltas and intermediate markers require no run-span mutation.
        }
    }

    StepInterceptor stepInterceptor() {
        return (ctx, next) -> {
            Context parentCtx = contextOrCurrent(ctx.runId());
            ChatRequest request = ctx.request();
            Span span = OtelLlmInterceptor.startChatSpan(tracer, config, parentCtx, request)
                    .setAttribute(OPENHUSKY_SESSION_ID, ctx.sessionId())
                    .setAttribute(OPENHUSKY_RUN_ID, ctx.runId())
                    .setAttribute(OPENHUSKY_STEP_INDEX, (long) ctx.stepIndex());
            try (Scope ignored = span.makeCurrent()) {
                ChatResponse response = next.proceed(ctx);
                OtelLlmInterceptor.recordChatResponse(span, request, response);
                return response;
            } catch (Throwable t) {
                OtelLlmInterceptor.recordFailure(span, t);
                throw t;
            } finally {
                span.end();
            }
        };
    }

    ToolInterceptor toolInterceptor() {
        return (invocation, next) -> {
            ToolContext tc = invocation.context();
            String toolName = invocation.tool().spec().name();
            Context parentCtx = contextOrCurrent(tc.runId());
            SpanBuilder sb = tracer.spanBuilder("execute_tool " + toolName)
                    .setSpanKind(SpanKind.INTERNAL)
                    .setParent(parentCtx)
                    .setAttribute(OtelLlmInterceptor.GEN_AI_OPERATION_NAME, "execute_tool")
                    .setAttribute(GEN_AI_TOOL_NAME, toolName)
                    .setAttribute(GEN_AI_TOOL_CALL_ID, tc.toolCallId())
                    .setAttribute(OPENHUSKY_SESSION_ID, tc.sessionId())
                    .setAttribute(OPENHUSKY_RUN_ID, tc.runId())
                    .setAttribute(OPENHUSKY_TENANT_ID, tc.principal().tenantId());
            if (config.captureContent()) {
                sb.setAttribute(GEN_AI_TOOL_CALL_ARGUMENTS,
                        truncateContent(Objects.toString(invocation.arguments(), "{}")));
            }
            Span span = sb.startSpan();
            try (Scope ignored = span.makeCurrent()) {
                ToolResult result = next.proceed(invocation);
                if (result != null) {
                    String plain = result.plainText();
                    if (config.captureContent()) {
                        span.setAttribute(GEN_AI_TOOL_CALL_RESULT, truncateContent(plain));
                    }
                    if (result.isError()) {
                        span.setAttribute(OtelLlmInterceptor.ERROR_TYPE, "tool_error");
                        span.setStatus(StatusCode.ERROR, plain.isBlank() ? "Tool returned error" : truncateContent(plain));
                    }
                }
                return result;
            } catch (Throwable t) {
                OtelLlmInterceptor.recordFailure(span, t);
                throw t;
            } finally {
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
        activeRuns.put(rs.runId(), new ActiveRun(runSpan, parentCtx.with(runSpan), eventContext));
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
        ActiveRun active = activeRuns.remove(rf.runId());
        if (active == null) {
            return;
        }
        Span runSpan = active.span();
        OtelLlmInterceptor.recordUsage(runSpan, rf.totalUsage());
        if (rf.terminationReason() != null) {
            String reasonName = rf.terminationReason().name();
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
        runSpan.end();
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
        if (value == null) {
            return "";
        }
        if (value.length() <= MAX_CAPTURED_CHARS) {
            return value;
        }
        return value.substring(0, MAX_CAPTURED_CHARS - TRUNCATION_SUFFIX.length()) + TRUNCATION_SUFFIX;
    }

    private static String nonNull(String value) {
        return value != null ? value : "";
    }
}
