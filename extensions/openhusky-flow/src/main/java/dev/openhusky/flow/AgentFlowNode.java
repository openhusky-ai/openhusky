package dev.openhusky.flow;

import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.session.SessionHeader;
import dev.openhusky.session.SessionStore;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@link FlowNode} backed by an {@link AgentRuntime}.
 */
public final class AgentFlowNode implements FlowNode, DeclaredOutputKey {

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{\\s*([a-zA-Z0-9_.-]+)\\s*\\}\\}");

    private final String name;
    private final AgentRuntime runtime;
    private final String inputTemplate;
    private final boolean strictTemplate;
    private final Function<FlowContext, String> inputMapper;
    private final String outputKey;
    private final RunOptions runOptions;
    private final Function<FlowContext, RunOptions> runOptionsProvider;
    private final SessionIsolation sessionIsolation;
    private final boolean inheritParentHistory;

    private AgentFlowNode(Builder builder) {
        this.name = builder.name;
        this.runtime = builder.runtime;
        this.inputTemplate = builder.inputTemplate;
        this.strictTemplate = builder.strictTemplate;
        this.inputMapper = builder.inputMapper;
        this.outputKey = builder.outputKey;
        this.runOptions = builder.runOptions;
        this.runOptionsProvider = builder.runOptionsProvider;
        this.sessionIsolation = builder.sessionIsolation;
        this.inheritParentHistory = builder.inheritParentHistory;
    }

    public static Builder builder(String name, AgentRuntime runtime) {
        return new Builder(name, runtime);
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public String declaredOutputKey() {
        return outputKey;
    }

    @Override
    public FlowResult execute(FlowContext context) {
        Objects.requireNonNull(context, "context");
        long startNanos = System.nanoTime();
        int iter = context.loopIteration();
        context.notifyNodeStarted(name, "agent", iter);

        FlowResult result = null;
        try {
            if (context.abortSignal().isAborted()) {
                result = FlowResult.aborted(name, Map.of(), TokenUsage.ZERO, elapsedMs(startNanos),
                        null, new AbortSignal.AbortedException(context.abortSignal().reason()));
                return result;
            }

            String promptText = resolvePrompt(context);
            RunOptions effectiveRunOptions = resolveRunOptions(context);
            String effectiveSessionId = resolveEffectiveSessionId(context);
            String parentSessionId = context.parentSessionId() != null
                    ? context.parentSessionId()
                    : context.sessionId();

            if (inheritParentHistory && !Objects.equals(effectiveSessionId, parentSessionId)) {
                SessionStore store = runtime.sessionStore();
                if (store.getHeader(effectiveSessionId).isEmpty() && store.getHeader(parentSessionId).isPresent()) {
                    SessionHeader childHeader = SessionHeader.builder(effectiveSessionId)
                            .agentId(runtime.agentId())
                            .tenantId(context.principal().tenantId())
                            .principalId(context.principal().id())
                            .parentSessionId(parentSessionId)
                            .build();
                    store.fork(parentSessionId, null, childHeader);
                }
            }

            Map<String, Object> inheritedAttrs = new LinkedHashMap<>();
            inheritedAttrs.put(ToolContext.ATTR_INTERNAL_TRIGGER_SOURCE, "FLOW");
            if (sessionIsolation == SessionIsolation.ISOLATED || context.isBranch()) {
                inheritedAttrs.put(ToolContext.ATTR_INTERNAL_PARENT_SESSION_ID, parentSessionId);
            }

            AgentSession session = runtime.openSession(effectiveSessionId, context.principal());
            RunResult runResult = session.promptWithParentSignal(
                    Message.UserMessage.of(promptText),
                    effectiveRunOptions,
                    context.abortSignal(),
                    inheritedAttrs,
                    context.eventListener()
            );

            long durationMs = elapsedMs(startNanos);
            RunTerminationReason term = runResult.terminationReason();
            if (term == RunTerminationReason.COMPLETED) {
                String out = runResult.finalText();
                context.setLastOutput(out);
                Map<String, Object> outputs = new LinkedHashMap<>();
                if (outputKey != null) {
                    context.put(outputKey, out);
                    outputs.put(outputKey, out);
                }
                result = FlowResult.completed(name, out, outputs, runResult.totalUsage(), durationMs, runResult);
                return result;
            }
            if (term == RunTerminationReason.SUSPENDED_WAITING_APPROVAL) {
                result = FlowResult.suspended(
                        name, Map.of(), runResult.totalUsage(), durationMs,
                        runResult.pendingApproval().orElse(null),
                        effectiveSessionId, name, runResult);
                return result;
            }
            if (term == RunTerminationReason.ABORTED) {
                result = FlowResult.aborted(name, Map.of(), runResult.totalUsage(), durationMs, runResult, null);
                return result;
            }
            result = FlowResult.failed(
                    name, Map.of(), runResult.totalUsage(), durationMs, runResult,
                    new FlowExecutionException(name, term,
                            "Agent node '" + name + "' terminated with " + term));
            return result;
        } catch (AbortSignal.AbortedException aborted) {
            result = FlowResult.aborted(name, Map.of(), TokenUsage.ZERO, elapsedMs(startNanos), null, aborted);
            return result;
        } catch (RuntimeException ex) {
            result = FlowResult.failed(name, Map.of(), TokenUsage.ZERO, elapsedMs(startNanos), null, ex);
            return result;
        } finally {
            FlowResult finalRes = result != null
                    ? result
                    : FlowResult.failed(name, Map.of(), TokenUsage.ZERO, elapsedMs(startNanos), null,
                            new IllegalStateException("AgentFlowNode exited without result"));
            context.notifyNodeFinished(name, "agent", finalRes.status(), finalRes.durationMs(), finalRes.totalUsage());
        }
    }

    private String resolvePrompt(FlowContext context) {
        if (inputMapper != null) {
            String mapped = inputMapper.apply(context);
            return mapped != null ? mapped : "";
        }
        if (inputTemplate != null) {
            return renderTemplate(inputTemplate, context);
        }
        return context.lastOutput();
    }

    private String renderTemplate(String template, FlowContext context) {
        Matcher matcher = PLACEHOLDER.matcher(template);
        StringBuilder sb = new StringBuilder(template.length());
        while (matcher.find()) {
            String key = matcher.group(1);
            String value = resolveTemplateKey(key, context);
            matcher.appendReplacement(sb, Matcher.quoteReplacement(value));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

    private String resolveTemplateKey(String key, FlowContext context) {
        if ("input".equals(key)) {
            return context.input();
        }
        if ("lastOutput".equals(key)) {
            return context.lastOutput();
        }
        Object raw = context.get(key);
        if (raw == null) {
            if (strictTemplate) {
                throw new IllegalArgumentException(
                        "Missing template variable '" + key + "' for AgentFlowNode '" + name + "'");
            }
            return "";
        }
        return String.valueOf(raw);
    }

    private RunOptions resolveRunOptions(FlowContext context) {
        if (runOptionsProvider != null) {
            RunOptions provided = runOptionsProvider.apply(context);
            return provided != null ? provided : context.defaultRunOptions();
        }
        return runOptions != null ? runOptions : context.defaultRunOptions();
    }

    private String resolveEffectiveSessionId(FlowContext context) {
        if (sessionIsolation == SessionIsolation.ISOLATED) {
            return context.nextIsolatedChildSessionId(name);
        }
        return context.sessionId();
    }

    private static long elapsedMs(long startNanos) {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
    }

    public static final class Builder {
        private final String name;
        private final AgentRuntime runtime;
        private String inputTemplate;
        private boolean strictTemplate;
        private Function<FlowContext, String> inputMapper;
        private String outputKey;
        private RunOptions runOptions;
        private Function<FlowContext, RunOptions> runOptionsProvider;
        private SessionIsolation sessionIsolation = SessionIsolation.SHARED;
        private boolean inheritParentHistory;

        private Builder(String name, AgentRuntime runtime) {
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("AgentFlowNode name must not be blank");
            }
            this.name = name.trim();
            this.runtime = Objects.requireNonNull(runtime, "runtime");
        }

        public Builder inputTemplate(String inputTemplate) {
            if (this.inputMapper != null) {
                throw new IllegalStateException("inputTemplate and inputMapper are mutually exclusive");
            }
            this.inputTemplate = Objects.requireNonNull(inputTemplate, "inputTemplate");
            return this;
        }

        public Builder strictTemplate(boolean strictTemplate) {
            this.strictTemplate = strictTemplate;
            return this;
        }

        public Builder inputMapper(Function<FlowContext, String> inputMapper) {
            if (this.inputTemplate != null) {
                throw new IllegalStateException("inputTemplate and inputMapper are mutually exclusive");
            }
            this.inputMapper = Objects.requireNonNull(inputMapper, "inputMapper");
            return this;
        }

        public Builder outputKey(String outputKey) {
            this.outputKey = (outputKey == null || outputKey.isBlank()) ? null : outputKey.trim();
            return this;
        }

        public Builder runOptions(RunOptions runOptions) {
            this.runOptions = runOptions;
            return this;
        }

        public Builder runOptionsProvider(Function<FlowContext, RunOptions> runOptionsProvider) {
            this.runOptionsProvider = runOptionsProvider;
            return this;
        }

        public Builder sessionIsolation(SessionIsolation sessionIsolation) {
            this.sessionIsolation = sessionIsolation != null ? sessionIsolation : SessionIsolation.SHARED;
            return this;
        }

        public Builder inheritParentHistory(boolean inheritParentHistory) {
            this.inheritParentHistory = inheritParentHistory;
            return this;
        }

        public AgentFlowNode build() {
            return new AgentFlowNode(this);
        }
    }
}
