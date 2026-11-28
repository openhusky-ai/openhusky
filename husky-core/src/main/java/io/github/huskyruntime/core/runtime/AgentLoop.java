package io.github.huskyruntime.core.runtime;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.huskyruntime.ai.model.ChatRequest;
import io.github.huskyruntime.ai.model.ChatResponse;
import io.github.huskyruntime.ai.model.ContentBlock;
import io.github.huskyruntime.ai.model.Message;
import io.github.huskyruntime.ai.model.ModelSpec;
import io.github.huskyruntime.ai.model.StopReason;
import io.github.huskyruntime.ai.model.StreamEvent;
import io.github.huskyruntime.ai.model.TokenUsage;
import io.github.huskyruntime.ai.model.ToolSpec;
import io.github.huskyruntime.ai.provider.AbortSignal;
import io.github.huskyruntime.ai.provider.ContextOverflowException;
import io.github.huskyruntime.ai.provider.LlmClient;
import io.github.huskyruntime.core.context.ContextPipeline;
import io.github.huskyruntime.core.event.AgentEvent;
import io.github.huskyruntime.core.interceptor.StepInterceptor;
import io.github.huskyruntime.core.interceptor.ToolInterceptor;
import io.github.huskyruntime.core.policy.ApprovalDecision;
import io.github.huskyruntime.core.policy.PermissionPolicy;
import io.github.huskyruntime.core.tool.AgentTool;
import io.github.huskyruntime.core.tool.Principal;
import io.github.huskyruntime.core.tool.ToolContext;
import io.github.huskyruntime.core.tool.ToolExecutionMode;
import io.github.huskyruntime.core.tool.ToolResult;
import io.github.huskyruntime.session.SessionEntry;
import io.github.huskyruntime.session.SessionProjector;
import io.github.huskyruntime.session.SessionStore;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * Pure Java 21 Virtual-Thread Agent Loop.
 *
 * <p>Combines pi-agent-core's Steering &amp; Follow-up queues with dsh's append-only session log
 * and typed waterfall interceptors — with zero graph-engine or reactive-streams boilerplate.</p>
 */
final class AgentLoop {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final AgentRuntime runtime;
    private final String sessionId;
    private final Principal principal;
    private final Set<String> sessionApprovedTools = ConcurrentHashMap.newKeySet();

    AgentLoop(AgentRuntime runtime, String sessionId, Principal principal) {
        this.runtime = runtime;
        this.sessionId = sessionId;
        this.principal = principal;
    }

    RunResult run(String initialPrompt,
                  Queue<String> steeringQueue,
                  Queue<String> followUpQueue,
                  AbortSignal signal,
                  Consumer<AgentEvent> emitter) {
        String runId = UUID.randomUUID().toString();
        emit(emitter, new AgentEvent.RunStarted(sessionId, runId, Instant.now()));

        TokenUsage totalUsage = TokenUsage.ZERO;
        Message.AssistantMessage lastAssistant = null;
        StopReason finalStopReason = StopReason.END_TURN;
        int turnsExecuted = 0;
        int totalSteps = 0;

        String nextTurnPrompt = initialPrompt;
        try {
            while (nextTurnPrompt != null) {
                signal.throwIfAborted();
                turnsExecuted++;
                int turnIndex = turnsExecuted;
                emit(emitter, new AgentEvent.TurnStarted(sessionId, runId, turnIndex, nextTurnPrompt, Instant.now()));
                appendMessage(Message.UserMessage.of(nextTurnPrompt));

                TokenUsage turnUsage = TokenUsage.ZERO;
                int stepInTurn = 0;

                while (true) {
                    signal.throwIfAborted();
                    stepInTurn++;
                    totalSteps++;
                    if (stepInTurn > runtime.maxStepsPerTurn()) {
                        finalStopReason = StopReason.MAX_TOKENS;
                        break;
                    }

                    emit(emitter, new AgentEvent.StepStarted(sessionId, runId, totalSteps, Instant.now()));

                    ChatResponse response = executeModelStep(runId, totalSteps, signal, emitter);
                    lastAssistant = response.message();
                    turnUsage = turnUsage.plus(response.usage());
                    totalUsage = totalUsage.plus(response.usage());
                    finalStopReason = response.stopReason();
                    appendMessage(lastAssistant);

                    List<ContentBlock.ToolCallBlock> toolCalls = lastAssistant.toolCalls();
                    if (toolCalls.isEmpty()) {
                        // Drain any steering message that arrived during final streaming
                        String lateSteering = drainQueueMerged(steeringQueue);
                        if (lateSteering != null) {
                            emit(emitter, new AgentEvent.SteeringApplied(sessionId, runId, lateSteering, 0, Instant.now()));
                            appendMessage(Message.UserMessage.of(lateSteering, Map.of("steering", true)));
                            continue;
                        }
                        break;
                    }

                    ToolBatchOutcome batchOutcome = executeToolBatch(runId, toolCalls, steeringQueue, signal, emitter);
                    appendMessage(Message.ToolMessage.of(batchOutcome.results()));

                    if (batchOutcome.steeringText() != null) {
                        emit(emitter, new AgentEvent.SteeringApplied(
                                sessionId, runId, batchOutcome.steeringText(), batchOutcome.skippedCount(), Instant.now()));
                        appendMessage(Message.UserMessage.of(batchOutcome.steeringText(), Map.of("steering", true)));
                    }
                }

                emit(emitter, new AgentEvent.TurnFinished(sessionId, runId, turnIndex, lastAssistant, turnUsage, Instant.now()));
                nextTurnPrompt = followUpQueue.poll();
            }

            emit(emitter, new AgentEvent.RunFinished(sessionId, runId, finalStopReason, totalUsage, Instant.now()));
            return new RunResult(sessionId, runId, lastAssistant, finalStopReason, totalUsage, turnsExecuted, totalSteps);
        } catch (AbortSignal.AbortedException aborted) {
            emit(emitter, new AgentEvent.RunFinished(sessionId, runId, StopReason.ABORTED, totalUsage, Instant.now()));
            return new RunResult(sessionId, runId, lastAssistant, StopReason.ABORTED, totalUsage, turnsExecuted, totalSteps);
        } catch (Exception ex) {
            emit(emitter, new AgentEvent.RunError(sessionId, runId, ex.getMessage(), ex, Instant.now()));
            emit(emitter, new AgentEvent.RunFinished(sessionId, runId, StopReason.ERROR, totalUsage, Instant.now()));
            throw ex;
        }
    }

    private ChatResponse executeModelStep(String runId, int stepIndex, AbortSignal signal, Consumer<AgentEvent> emitter) {
        ModelSpec model = runtime.modelSpec();
        SessionStore store = runtime.sessionStore();
        List<Message> projected = SessionProjector.deriveMessages(store.getActiveBranch(sessionId));

        ContextPipeline.PreparedContext prepared = runtime.contextPipeline().prepare(projected, model, false);
        recordCompactionIfApplied(runId, prepared, emitter);

        ChatRequest request = buildChatRequest(model, prepared.messages());
        try {
            return invokeStepChain(runId, stepIndex, request, signal, emitter);
        } catch (ContextOverflowException overflow) {
            // Emergency auto-compaction & single retry on provider context overflow
            ContextPipeline.PreparedContext emergency = runtime.contextPipeline().prepare(projected, model, true);
            if (!emergency.compacted()) {
                throw overflow;
            }
            recordCompactionIfApplied(runId, emergency, emitter);
            ChatRequest retriedRequest = buildChatRequest(model, emergency.messages());
            return invokeStepChain(runId, stepIndex, retriedRequest, signal, emitter);
        }
    }

    private ChatRequest buildChatRequest(ModelSpec model, List<Message> messages) {
        List<ToolSpec> visibleTools = runtime.tools().values().stream()
                .filter(tool -> runtime.permissionPolicy().evaluate(tool.spec().name()) != PermissionPolicy.Decision.DENY)
                .map(AgentTool::spec)
                .toList();
        return ChatRequest.builder(model)
                .systemPrompt(runtime.systemPrompt())
                .messages(messages)
                .tools(visibleTools)
                .temperature(runtime.temperature())
                .maxOutputTokens(runtime.maxOutputTokens())
                .build();
    }

    private ChatResponse invokeStepChain(String runId, int stepIndex, ChatRequest request,
                                         AbortSignal signal, Consumer<AgentEvent> emitter) {
        LlmClient llmClient = runtime.llmClient();
        StepInterceptor.Chain terminal = ctx -> llmClient.stream(ctx.request(), signal, streamEvent -> {
            if (streamEvent instanceof StreamEvent.TextDelta td) {
                emit(emitter, new AgentEvent.TextDelta(sessionId, runId, td.delta(), Instant.now()));
            } else if (streamEvent instanceof StreamEvent.ThinkingDelta th) {
                emit(emitter, new AgentEvent.ThinkingDelta(sessionId, runId, th.delta(), Instant.now()));
            }
        });

        List<StepInterceptor> interceptors = runtime.stepInterceptors();
        StepInterceptor.Chain chain = terminal;
        for (int i = interceptors.size() - 1; i >= 0; i--) {
            StepInterceptor interceptor = interceptors.get(i);
            StepInterceptor.Chain next = chain;
            chain = ctx -> interceptor.intercept(ctx, next);
        }
        return chain.proceed(new StepInterceptor.Context(sessionId, runId, stepIndex, request));
    }

    private ToolBatchOutcome executeToolBatch(String runId,
                                              List<ContentBlock.ToolCallBlock> calls,
                                              Queue<String> steeringQueue,
                                              AbortSignal signal,
                                              Consumer<AgentEvent> emitter) {
        List<ContentBlock.ToolResultBlock> results = new ArrayList<>(calls.size());

        // Partition: execute leading parallel-safe calls concurrently on virtual threads if no steering is queued.
        List<ContentBlock.ToolCallBlock> parallelSafe = new ArrayList<>();
        List<ContentBlock.ToolCallBlock> sequential = new ArrayList<>();
        for (ContentBlock.ToolCallBlock call : calls) {
            AgentTool tool = runtime.tools().get(call.name());
            PermissionPolicy.Decision perm = runtime.permissionPolicy().evaluate(call.name());
            if (tool != null
                    && tool.executionMode() == ToolExecutionMode.PARALLEL_SAFE
                    && perm == PermissionPolicy.Decision.ALLOW) {
                parallelSafe.add(call);
            } else {
                sequential.add(call);
            }
        }

        if (!parallelSafe.isEmpty()) {
            try (ExecutorService vthreads = Executors.newVirtualThreadPerTaskExecutor()) {
                List<CompletableFuture<ContentBlock.ToolResultBlock>> futures = parallelSafe.stream()
                        .map(call -> CompletableFuture.supplyAsync(
                                () -> executeSingleTool(runId, call, signal, emitter), vthreads))
                        .toList();
                for (CompletableFuture<ContentBlock.ToolResultBlock> future : futures) {
                    results.add(future.join());
                }
            }
        }

        // Check steering right after parallel batch before starting sequential/sensitive tools!
        String steering = drainQueueMerged(steeringQueue);
        int skipped = 0;
        if (steering != null && !sequential.isEmpty()) {
            for (ContentBlock.ToolCallBlock call : sequential) {
                results.add(skippedResult(call));
                skipped++;
            }
            return new ToolBatchOutcome(results, steering, skipped);
        }

        for (int i = 0; i < sequential.size(); i++) {
            signal.throwIfAborted();
            if (i > 0) {
                String midSteering = drainQueueMerged(steeringQueue);
                if (midSteering != null) {
                    for (int j = i; j < sequential.size(); j++) {
                        results.add(skippedResult(sequential.get(j)));
                        skipped++;
                    }
                    return new ToolBatchOutcome(results, midSteering, skipped);
                }
            }
            results.add(executeSingleTool(runId, sequential.get(i), signal, emitter));
        }

        // Also check if steering arrived during the final tool call
        if (steering == null) {
            steering = drainQueueMerged(steeringQueue);
        }
        return new ToolBatchOutcome(results, steering, skipped);
    }

    private ContentBlock.ToolResultBlock executeSingleTool(String runId,
                                                           ContentBlock.ToolCallBlock call,
                                                           AbortSignal signal,
                                                           Consumer<AgentEvent> emitter) {
        long startNanos = System.nanoTime();
        String toolName = call.name();
        emit(emitter, new AgentEvent.ToolCallStarted(sessionId, runId, call.id(), toolName, call.argumentsJson(), Instant.now()));

        AgentTool tool = runtime.tools().get(toolName);
        if (tool == null) {
            return finishTool(runId, call, ToolResult.error("Unknown tool: " + toolName), startNanos, emitter);
        }

        PermissionPolicy.Decision decision = runtime.permissionPolicy().evaluate(toolName);
        if (decision == PermissionPolicy.Decision.DENY) {
            return finishTool(runId, call, ToolResult.error("Permission denied for tool: " + toolName), startNanos, emitter);
        }

        Map<String, Object> parsedArgs = parseArgs(call.argumentsJson());

        if (decision == PermissionPolicy.Decision.REQUIRE_APPROVAL && !sessionApprovedTools.contains(toolName)) {
            ApprovalDecision.Handler handler = runtime.approvalHandler();
            if (handler == null) {
                return finishTool(runId, call,
                        ToolResult.error("Tool '" + toolName + "' requires approval, but no ApprovalHandler is configured."),
                        startNanos, emitter);
            }
            String approvalId = UUID.randomUUID().toString();
            String reason = "Tool '" + toolName + "' requires user confirmation";
            emit(emitter, new AgentEvent.ApprovalRequested(
                    sessionId, runId, approvalId, call.id(), toolName, call.argumentsJson(), reason, Instant.now()));

            ApprovalDecision approval = handler.requestApproval(new ApprovalDecision.Request(
                    approvalId, sessionId, runId, call.id(), toolName, parsedArgs, reason));
            boolean approved = approval != null && approval.isApproved();
            if (approval != null && approval.kind() == ApprovalDecision.Kind.APPROVE_SESSION) {
                sessionApprovedTools.add(toolName);
            }
            emit(emitter, new AgentEvent.ApprovalResolved(
                    sessionId, runId, approvalId, toolName, approved,
                    approval != null ? approval.reason() : null, Instant.now()));

            if (!approved) {
                String rejectMsg = approval != null && approval.reason() != null ? approval.reason() : "Rejected by user";
                return finishTool(runId, call, ToolResult.error("Approval rejected: " + rejectMsg), startNanos, emitter);
            }
        }

        ToolContext toolContext = new ToolContext(
                sessionId,
                runId,
                call.id(),
                principal,
                signal,
                msg -> emit(emitter, new AgentEvent.ToolCallProgress(sessionId, runId, call.id(), toolName, msg, Instant.now())),
                Map.of()
        );

        try {
            ToolResult result = invokeToolChain(new ToolInterceptor.Invocation(tool, toolContext, parsedArgs));
            if (result == null) {
                result = ToolResult.ok("");
            }
            if (result.hasStateDelta()) {
                String ns = result.stateNamespace() != null ? result.stateNamespace() : "default";
                appendStatePatch(ns, result.stateDelta());
                emit(emitter, new AgentEvent.StateDelta(sessionId, runId, ns, result.stateDelta(), Instant.now()));
            }
            return finishTool(runId, call, result, startNanos, emitter);
        } catch (AbortSignal.AbortedException aborted) {
            throw aborted;
        } catch (Exception ex) {
            return finishTool(runId, call, ToolResult.error("Tool execution failed: " + ex.getMessage()), startNanos, emitter);
        }
    }

    private ToolResult invokeToolChain(ToolInterceptor.Invocation invocation) {
        ToolInterceptor.Chain terminal = inv -> inv.tool().execute(inv.context(), inv.arguments());
        List<ToolInterceptor> interceptors = runtime.toolInterceptors();
        ToolInterceptor.Chain chain = terminal;
        for (int i = interceptors.size() - 1; i >= 0; i--) {
            ToolInterceptor interceptor = interceptors.get(i);
            ToolInterceptor.Chain next = chain;
            chain = inv -> interceptor.intercept(inv, next);
        }
        return chain.proceed(invocation);
    }

    private ContentBlock.ToolResultBlock finishTool(String runId,
                                                    ContentBlock.ToolCallBlock call,
                                                    ToolResult result,
                                                    long startNanos,
                                                    Consumer<AgentEvent> emitter) {
        long durationMs = (System.nanoTime() - startNanos) / 1_000_000L;
        String preview = truncate(result.plainText(), 240);
        emit(emitter, new AgentEvent.ToolCallFinished(
                sessionId, runId, call.id(), call.name(), preview, result.isError(), durationMs, Instant.now()));
        return new ContentBlock.ToolResultBlock(call.id(), call.name(), result.content(), result.isError());
    }

    private ContentBlock.ToolResultBlock skippedResult(ContentBlock.ToolCallBlock call) {
        return ContentBlock.ToolResultBlock.text(
                call.id(),
                call.name(),
                "Skipped because user sent a steering instruction mid-turn.",
                true
        );
    }

    private void recordCompactionIfApplied(String runId, ContextPipeline.PreparedContext prepared, Consumer<AgentEvent> emitter) {
        if (!prepared.compacted()) {
            return;
        }
        SessionStore store = runtime.sessionStore();
        String parentId = store.currentLeafId(sessionId).orElse(null);
        store.append(sessionId, new SessionEntry.CompactionEntry(
                UUID.randomUUID().toString(),
                parentId,
                Instant.now(),
                prepared.compactionSummary() != null ? prepared.compactionSummary() : "",
                null,
                prepared.messagesBefore(),
                Map.of("messagesAfter", prepared.messagesAfter())
        ));
        emit(emitter, new AgentEvent.CompactionApplied(
                sessionId, runId, prepared.messagesBefore(), prepared.messagesAfter(), Instant.now()));
    }

    private void appendMessage(Message message) {
        SessionStore store = runtime.sessionStore();
        String parentId = store.currentLeafId(sessionId).orElse(null);
        store.append(sessionId, new SessionEntry.MessageEntry(
                UUID.randomUUID().toString(), parentId, Instant.now(), message));
    }

    private void appendStatePatch(String namespace, Map<String, Object> patch) {
        SessionStore store = runtime.sessionStore();
        String parentId = store.currentLeafId(sessionId).orElse(null);
        store.append(sessionId, new SessionEntry.StatePatchEntry(
                UUID.randomUUID().toString(), parentId, Instant.now(), namespace, patch));
    }

    private static String drainQueueMerged(Queue<String> queue) {
        List<String> items = new ArrayList<>();
        String item;
        while ((item = queue.poll()) != null) {
            if (!item.isBlank()) {
                items.add(item);
            }
        }
        return items.isEmpty() ? null : String.join("\n", items);
    }

    private static Map<String, Object> parseArgs(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return MAPPER.readValue(json, MAP_TYPE);
        } catch (Exception e) {
            return Map.of();
        }
    }

    private static String truncate(String s, int max) {
        if (s == null || s.length() <= max) {
            return s == null ? "" : s;
        }
        return s.substring(0, max) + "...";
    }

    private static void emit(Consumer<AgentEvent> emitter, AgentEvent event) {
        if (emitter != null) {
            emitter.accept(event);
        }
    }

    private record ToolBatchOutcome(List<ContentBlock.ToolResultBlock> results, String steeringText, int skippedCount) {}
}
