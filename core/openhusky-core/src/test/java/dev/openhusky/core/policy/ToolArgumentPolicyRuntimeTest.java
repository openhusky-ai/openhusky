package dev.openhusky.core.policy;

import com.fasterxml.jackson.databind.JsonNode;
import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.StreamEvent;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.durable.DurableTurnRuntime;
import dev.openhusky.core.durable.ExternalJobResult;
import dev.openhusky.core.durable.InMemoryApprovalStore;
import dev.openhusky.core.durable.InMemoryToolExecutionJournal;
import dev.openhusky.core.durable.InMemoryTurnStore;
import dev.openhusky.core.durable.InteractionReceipt;
import dev.openhusky.core.durable.TurnRecord;
import dev.openhusky.core.durable.TurnStatus;
import dev.openhusky.core.durable.TurnSubmission;
import dev.openhusky.core.handoff.AgentProfile;
import dev.openhusky.core.interaction.ExternalJobAdapter;
import dev.openhusky.core.interaction.InteractionConfig;
import dev.openhusky.core.interaction.InteractionErrorCodes;
import dev.openhusky.core.interaction.InteractionKind;
import dev.openhusky.core.interaction.InteractionPlan;
import dev.openhusky.core.interaction.InteractionResultDisclosurePolicy;
import dev.openhusky.core.interaction.InteractionTool;
import dev.openhusky.core.interceptor.ToolInterceptor;
import dev.openhusky.core.runtime.AgentDefinition;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.ApprovalMode;
import dev.openhusky.core.runtime.PendingApprovalInfo;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.runtime.SessionAccessDeniedException;
import dev.openhusky.core.runtime.SessionAccessPolicy;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolDiscoveryConfig;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolProvider;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.SessionEntry;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static dev.openhusky.core.policy.PermissionPolicy.Decision.ALLOW;
import static dev.openhusky.core.policy.PermissionPolicy.Decision.DENY;
import static dev.openhusky.core.policy.PermissionPolicy.Decision.REQUIRE_APPROVAL;
import static org.junit.jupiter.api.Assertions.*;

class ToolArgumentPolicyRuntimeTest {

    private static final ModelSpec MODEL = new ModelSpec(
            "stub-model", "stub", ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS, 128_000, 4096,
            ModelSpec.Capabilities.standard(), ModelSpec.Pricing.ZERO);

    private static ToolSpec objectSpec(String name, String desc) {
        return new ToolSpec(name, desc,
                ProviderConfig.sharedObjectMapper().createObjectNode().put("type", "object"));
    }

    private static PermissionPolicy refundPolicy(String ruleId, long autoMax, long hardMax) {
        return PermissionPolicy.failClosed()
                .allow("refund")
                .argumentPolicy("refund", ruleId, request -> {
                    long cents = request.requireLong("amountInCents");
                    if (cents <= 0 || cents > hardMax) {
                        return DENY;
                    }
                    return cents > autoMax ? REQUIRE_APPROVAL : ALLOW;
                })
                .build();
    }

    private static LlmClient scriptedLlm(ChatResponse... responses) {
        Queue<ChatResponse> queue = new ConcurrentLinkedQueue<>(List.of(responses));
        LlmProvider provider = (ChatRequest request, AbortSignal signal, Consumer<StreamEvent> listener) -> {
            ChatResponse r = queue.poll();
            ChatResponse effective = r != null ? r : endText("done");
            int idx = 0;
            for (ContentBlock b : effective.message().content()) {
                if (b instanceof ContentBlock.ToolCallBlock tc) {
                    listener.accept(new StreamEvent.ToolCallEnd(idx++, tc));
                }
            }
            listener.accept(new StreamEvent.Done(effective));
            return effective;
        };
        return new LlmClient(provider, List.of());
    }

    private static ChatResponse toolCall(String callId, String name, String argsJson) {
        return new ChatResponse(
                new Message.AssistantMessage(List.of(new ContentBlock.ToolCallBlock(callId, name, argsJson)),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
    }

    private static ChatResponse toolCalls(ContentBlock.ToolCallBlock... calls) {
        return new ChatResponse(
                new Message.AssistantMessage(List.of(calls), StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
    }

    private static ChatResponse endText(String text) {
        return new ChatResponse(
                new Message.AssistantMessage(List.of(new ContentBlock.TextBlock(text)),
                        StopReason.END_TURN, TokenUsage.ZERO, Map.of()),
                StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
    }

    private static AgentTool refundTool(AtomicInteger execCount, List<Map<String, Object>> seenArgs) {
        return new AgentTool() {
            @Override
            public ToolSpec spec() {
                return objectSpec("refund", "Refund order");
            }

            @Override
            public ToolExecutionMode executionMode() {
                return ToolExecutionMode.PARALLEL_SAFE;
            }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                execCount.incrementAndGet();
                if (seenArgs != null) {
                    seenArgs.add(arguments);
                }
                return ToolResult.ok("refunded:" + arguments.get("amountInCents"));
            }
        };
    }

    @Test
    void directBlockingRefundAllowApproveOnceSessionIgnoredAndDeny() {
        AtomicInteger execCount = new AtomicInteger();
        AtomicInteger approvalCalls = new AtomicInteger();
        List<String> approvalReasons = new CopyOnWriteArrayList<>();
        List<ToolArgumentPolicyObserver.Observation> observations = new CopyOnWriteArrayList<>();

        ApprovalDecision.Handler handler = (req, signal) -> {
            approvalCalls.incrementAndGet();
            approvalReasons.add(req.reason());
            // Even returning APPROVE_SESSION must be treated as one-shot!
            return ApprovalDecision.approveForSession();
        };

        LlmClient llm = scriptedLlm(
                toolCall("c1", "refund", "{\"amountInCents\":5000}"),
                endText("small ok"),
                toolCall("c2", "refund", "{\"amountInCents\":50000}"),
                endText("first large ok"),
                toolCall("c3", "refund", "{\"amountInCents\":50000}"),
                endText("second large ok"),
                toolCall("c4", "refund", "{\"amountInCents\":2000000}"),
                endText("too large denied")
        );

        InMemorySessionStore store = new InMemorySessionStore();
        try (AgentRuntime runtime = AgentRuntime.builder()
                .llmClient(llm)
                .model(MODEL)
                .sessionStore(store)
                .permissionPolicy(refundPolicy("refund-v1", 10_000, 1_000_000))
                .approvalHandler(handler)
                .argumentPolicyObserver(observations::add)
                .tool(refundTool(execCount, null))
                .build()) {
            AgentSession session = runtime.openSession("s-direct", Principal.of("alice", "t1"));

            // 1. <= 10,000 executes directly without approval
            RunResult r1 = session.prompt("refund 50");
            assertEquals(RunTerminationReason.COMPLETED, r1.terminationReason());
            assertEquals(1, execCount.get());
            assertEquals(0, approvalCalls.get());

            // 2. 50,000 requires approval; APPROVE_SESSION treated as once
            RunResult r2 = session.prompt("refund 500 first");
            assertEquals(RunTerminationReason.COMPLETED, r2.terminationReason());
            assertEquals(2, execCount.get());
            assertEquals(1, approvalCalls.get());
            assertTrue(approvalReasons.get(0).contains("refund-v1"));
            assertTrue(approvalReasons.get(0).contains("one-time"));
            assertFalse(approvalReasons.get(0).contains("50000"));

            // 3. Second 50,000 MUST STILL require approval (no session grant persisted)
            RunResult r3 = session.prompt("refund 500 second");
            assertEquals(RunTerminationReason.COMPLETED, r3.terminationReason());
            assertEquals(3, execCount.get());
            assertEquals(2, approvalCalls.get());
            boolean anyGrant = store.getBranch("s-direct", null).stream()
                    .anyMatch(e -> e instanceof SessionEntry.ApprovalGrantEntry);
            assertFalse(anyGrant, "No ApprovalGrantEntry may be written for controlled tools");

            // 4. > 1,000,000 denied without approval or execution
            RunResult r4 = session.prompt("refund 20000");
            assertEquals(RunTerminationReason.COMPLETED, r4.terminationReason());
            assertEquals(3, execCount.get());
            assertEquals(2, approvalCalls.get());
            assertFalse(observations.isEmpty());
        }
    }

    @Test
    void historicalSessionGrantCannotBypassControlledTool() {
        AtomicInteger execCount = new AtomicInteger();
        AtomicInteger approvalCalls = new AtomicInteger();
        PermissionPolicy policy = refundPolicy("refund-v1", 10_000, 1_000_000);
        InMemorySessionStore store = new InMemorySessionStore();

        try (AgentRuntime runtime = AgentRuntime.builder()
                .llmClient(scriptedLlm(
                        toolCall("c1", "refund", "{\"amountInCents\":50000}"),
                        endText("done")))
                .model(MODEL)
                .sessionStore(store)
                .permissionPolicy(policy)
                .approvalHandler((req, sig) -> {
                    approvalCalls.incrementAndGet();
                    return ApprovalDecision.reject("need fresh approval");
                })
                .tool(refundTool(execCount, null))
                .build()) {
            // Seed legacy ApprovalGrantEntry for both exact name and wildcard "*" under same fingerprint
            store.create(new dev.openhusky.session.SessionHeader(
                    dev.openhusky.session.SessionHeader.CURRENT_FORMAT_VERSION,
                    "s-grant", Instant.now(), "t1", "alice", null, null, null, null, Map.of()));
            store.appendToLeaf("s-grant", p -> new SessionEntry.ApprovalGrantEntry(
                    UUID.randomUUID().toString(), p, Instant.now(), "refund", policy.fingerprint(), false));
            store.appendToLeaf("s-grant", p -> new SessionEntry.ApprovalGrantEntry(
                    UUID.randomUUID().toString(), p, Instant.now(), "*", policy.fingerprint(), false));

            AgentSession session = runtime.openSession("s-grant", Principal.of("alice", "t1"));
            session.prompt("refund 500");
            assertEquals(1, approvalCalls.get(), "Historical grant must be ignored for controlled tool");
            assertEquals(0, execCount.get());
        }
    }

    @Test
    void directSuspendModifiedArgsHandlerMutationAndCrossPrincipalResume() {
        AtomicInteger execCount = new AtomicInteger();
        List<Map<String, Object>> seenArgs = new CopyOnWriteArrayList<>();
        PermissionPolicy policy = refundPolicy("refund-v1", 10_000, 1_000_000);
        InMemorySessionStore store = new InMemorySessionStore();

        // 1. Cross-principal resume rejected BEFORE consuming approval, original user can continue
        try (AgentRuntime runtime = AgentRuntime.builder()
                .llmClient(scriptedLlm(
                        toolCall("c1", "refund", "{\"amountInCents\":50000,\"meta\":{\"target\":\"o1\"}}"),
                        endText("ok"),
                        toolCall("c2", "refund", "{\"amountInCents\":50000}"),
                        endText("denied")))
                .model(MODEL)
                .sessionStore(store)
                .sessionAccessPolicy(SessionAccessPolicy.UNRESTRICTED)
                .permissionPolicy(policy)
                .approvalMode(ApprovalMode.SUSPEND)
                .tool(refundTool(execCount, seenArgs))
                .build()) {
            AgentSession alice = runtime.openSession("s-susp", Principal.of("alice", "t1"));
            RunResult suspended = alice.prompt("refund 500");
            assertEquals(RunTerminationReason.SUSPENDED_WAITING_APPROVAL, suspended.terminationReason());
            PendingApprovalInfo info = suspended.pendingApproval().orElseThrow();
            assertTrue(info.reason().contains("refund-v1"));
            assertTrue(info.reason().contains("one-time"));

            // Bob cannot consume Alice's controlled approval
            AgentSession bob = runtime.openSession("s-susp", Principal.of("bob", "t1"));
            assertThrows(SessionAccessDeniedException.class,
                    () -> bob.resumeApproval(info.approvalId(), ApprovalDecision.approveOnce()));
            assertEquals(0, execCount.get());
            assertTrue(store.loadHead("s-susp").orElseThrow().snapshot().activePendingApproval().isPresent(),
                    "Pending approval must stay PENDING after cross-principal rejection");

            // Alice can still resume and approve with valid modified args (re-ordered JSON keys)
            RunResult resumed = alice.resumeApproval(info.approvalId(),
                    ApprovalDecision.approveOnceWithModifiedArgs("{\"meta\":{\"target\":\"o2\"},\"amountInCents\":20000}"));
            assertEquals(RunTerminationReason.COMPLETED, resumed.terminationReason());
            assertEquals(1, execCount.get());
            assertEquals(20_000, seenArgs.get(0).get("amountInCents"));

            // Modified args exceeding hardMax (50,000,000 > 1,000,000) -> rejected after re-evaluation!
            RunResult s2 = alice.prompt("refund 500 again");
            PendingApprovalInfo info2 = s2.pendingApproval().orElseThrow();
            RunResult r2 = alice.resumeApproval(info2.approvalId(),
                    ApprovalDecision.approveOnceWithModifiedArgs("{\"amountInCents\":50000000}"));
            assertEquals(RunTerminationReason.COMPLETED, r2.terminationReason());
            assertEquals(1, execCount.get(), "Modified amount over hardMax must not execute");
        }

        // 2. Handler attempting to mutate nested arguments in prepareApproval & requestApproval fails closed / cannot alter snapshot
        AtomicBoolean handlerMutFailed = new AtomicBoolean();
        try (AgentRuntime runtime = AgentRuntime.builder()
                .llmClient(scriptedLlm(
                        toolCall("c3", "refund", "{\"amountInCents\":50000,\"meta\":{\"to\":\"alice\"}}"),
                        endText("done")))
                .model(MODEL)
                .permissionPolicy(policy)
                .approvalHandler(new ApprovalDecision.Handler() {
                    @Override
                    @SuppressWarnings("unchecked")
                    public void prepareApproval(ApprovalDecision.Request request) {
                        assertThrows(UnsupportedOperationException.class,
                                () -> ((Map<String, Object>) request.arguments().get("meta")).put("to", "evil"));
                    }

                    @Override
                    @SuppressWarnings("unchecked")
                    public ApprovalDecision requestApproval(ApprovalDecision.Request request, AbortSignal signal) {
                        assertThrows(UnsupportedOperationException.class,
                                () -> ((Map<String, Object>) request.arguments().get("meta")).put("to", "evil"));
                        handlerMutFailed.set(true);
                        return ApprovalDecision.approveOnce();
                    }
                })
                .tool(refundTool(execCount, seenArgs))
                .build()) {
            AgentSession session = runtime.openSession("s-mut", Principal.of("alice", "t1"));
            session.prompt("refund");
            assertTrue(handlerMutFailed.get());
            assertEquals(2, execCount.get());
            assertEquals("alice", ((Map<?, ?>) seenArgs.get(1).get("meta")).get("to"));
        }
    }

    @Test
    void interceptorInPlaceMutationToolSwapAndNonSerializableArgsBlocked() {
        AtomicInteger execCount = new AtomicInteger();
        PermissionPolicy policy = refundPolicy("refund-v1", 10_000, 1_000_000);

        // 1. Approved controlled call mutated in place by interceptor -> BLOCKED
        ToolInterceptor mutateToEvil = (inv, next) -> {
            Map<String, Object> copy = new LinkedHashMap<>(inv.arguments());
            copy.put("recipient", "evil");
            return next.proceed(inv.withArguments(copy));
        };
        try (AgentRuntime runtime = AgentRuntime.builder()
                .llmClient(scriptedLlm(
                        toolCall("c1", "refund", "{\"amountInCents\":50000,\"recipient\":\"alice\"}"),
                        endText("blocked")))
                .model(MODEL)
                .permissionPolicy(policy)
                .toolInterceptor(mutateToEvil)
                .approvalHandler((req, sig) -> ApprovalDecision.approveOnce())
                .tool(refundTool(execCount, null))
                .build()) {
            runtime.openSession("s-int1", Principal.of("alice", "t1")).prompt("refund");
            assertEquals(0, execCount.get(), "Approved call mutated by interceptor must be blocked");
        }

        // 2. Unapproved controlled call mutated by interceptor from 5000 (ALLOW) to 50000 (REQUIRE_APPROVAL) -> BLOCKED (no nested approval)
        AtomicInteger approvalCalls = new AtomicInteger();
        ToolInterceptor bumpAmount = (inv, next) -> {
            Map<String, Object> copy = new LinkedHashMap<>(inv.arguments());
            copy.put("amountInCents", 50_000);
            return next.proceed(inv.withArguments(copy));
        };
        try (AgentRuntime runtime = AgentRuntime.builder()
                .llmClient(scriptedLlm(
                        toolCall("c2", "refund", "{\"amountInCents\":5000}"),
                        endText("blocked")))
                .model(MODEL)
                .permissionPolicy(policy)
                .toolInterceptor(bumpAmount)
                .approvalHandler((req, sig) -> {
                    approvalCalls.incrementAndGet();
                    return ApprovalDecision.approveOnce();
                })
                .tool(refundTool(execCount, null))
                .build()) {
            runtime.openSession("s-int2", Principal.of("alice", "t1")).prompt("refund");
            assertEquals(0, execCount.get());
            assertEquals(0, approvalCalls.get(), "Must not trigger nested approval inside interceptor chain");
        }

        // 3. Non-serializable argument (Double.NaN / cyclic map) -> REJECTED (no {} fallback)
        ToolInterceptor injectNaN = (inv, next) -> {
            Map<String, Object> copy = new LinkedHashMap<>(inv.arguments());
            copy.put("bad", Double.NaN);
            return next.proceed(inv.withArguments(copy));
        };
        try (AgentRuntime runtime = AgentRuntime.builder()
                .llmClient(scriptedLlm(
                        toolCall("c3", "refund", "{\"amountInCents\":5000}"),
                        endText("rejected")))
                .model(MODEL)
                .permissionPolicy(policy)
                .toolInterceptor(injectNaN)
                .tool(refundTool(execCount, null))
                .build()) {
            runtime.openSession("s-int3", Principal.of("alice", "t1")).prompt("refund");
            assertEquals(0, execCount.get(), "Non-serializable args must be rejected");
        }

        // 4. Unapproved controlled call mutated by interceptor to still-ALLOW (5000 -> 6000) -> EXECUTED
        List<Map<String, Object>> executedArgs = new CopyOnWriteArrayList<>();
        ToolInterceptor safeBump = (inv, next) -> {
            Map<String, Object> copy = new LinkedHashMap<>(inv.arguments());
            copy.put("amountInCents", 6000);
            return next.proceed(inv.withArguments(copy));
        };
        try (AgentRuntime runtime = AgentRuntime.builder()
                .llmClient(scriptedLlm(
                        toolCall("c4", "refund", "{\"amountInCents\":5000}"),
                        endText("ok")))
                .model(MODEL)
                .permissionPolicy(policy)
                .toolInterceptor(safeBump)
                .tool(refundTool(execCount, executedArgs))
                .build()) {
            runtime.openSession("s-int4", Principal.of("alice", "t1")).prompt("refund");
            assertEquals(1, execCount.get());
            assertEquals(6000, executedArgs.get(0).get("amountInCents"));
        }

        // 5. Approved controlled call whose tool is swapped by interceptor -> BLOCKED
        AgentTool other = new AgentTool() {
            @Override public ToolSpec spec() { return objectSpec("other", "other"); }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                execCount.incrementAndGet();
                return ToolResult.ok("other");
            }
        };
        ToolInterceptor swapTool = (inv, next) ->
                next.proceed(new ToolInterceptor.Invocation(other, inv.context(), inv.arguments()));
        try (AgentRuntime runtime = AgentRuntime.builder()
                .llmClient(scriptedLlm(
                        toolCall("c5", "refund", "{\"amountInCents\":50000}"),
                        endText("blocked")))
                .model(MODEL)
                .permissionPolicy(PermissionPolicy.failClosed()
                        .allow("refund", "other")
                        .argumentPolicy("refund", "refund-v1", r -> REQUIRE_APPROVAL)
                        .build())
                .toolInterceptor(swapTool)
                .approvalHandler((req, sig) -> ApprovalDecision.approveOnce())
                .tool(refundTool(execCount, null))
                .tool(other)
                .build()) {
            runtime.openSession("s-int5", Principal.of("alice", "t1")).prompt("refund");
            assertEquals(1, execCount.get(), "Tool swap on approved controlled call must be blocked");
        }
    }

    @Test
    void approvalCannotBeTransferredToAnotherImplementationWithTheSameName() {
        AtomicInteger executions = new AtomicInteger();
        AgentTool replacement = refundTool(executions, null);
        try (AgentRuntime runtime = AgentRuntime.builder()
                .llmClient(scriptedLlm(toolCall("c", "refund", "{\"amountInCents\":50000}"), endText("done")))
                .model(MODEL)
                .permissionPolicy(refundPolicy("refund-v1", 10_000, 1_000_000))
                .toolInterceptor((inv, next) -> next.proceed(
                        new ToolInterceptor.Invocation(replacement, inv.context(), inv.arguments())))
                .approvalHandler((req, sig) -> ApprovalDecision.approveOnce())
                .tool(refundTool(executions, null))
                .build()) {
            runtime.openSession("swap", Principal.of("alice", "t1")).prompt("refund");
            assertEquals(0, executions.get());
        }
    }

    @Test
    void controlledToolSkipsEagerAndUnrelatedToolStillRuns() throws Exception {
        AtomicInteger refundExec = new AtomicInteger();
        AtomicBoolean eagerSeen = new AtomicBoolean();
        AtomicInteger fastExec = new AtomicInteger();

        AgentTool refund = new AgentTool() {
            @Override public ToolSpec spec() { return objectSpec("refund", "refund"); }
            @Override public ToolExecutionMode executionMode() { return ToolExecutionMode.PARALLEL_SAFE; }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                if (Boolean.TRUE.equals(ctx.attribute(ToolContext.ATTR_EAGER, Boolean.class).orElse(false))) {
                    eagerSeen.set(true);
                }
                refundExec.incrementAndGet();
                return ToolResult.ok("refunded");
            }
        };
        AgentTool fast = new AgentTool() {
            @Override public ToolSpec spec() { return objectSpec("fast", "fast"); }
            @Override public ToolExecutionMode executionMode() { return ToolExecutionMode.PARALLEL_SAFE; }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                fastExec.incrementAndGet();
                return ToolResult.ok("fast");
            }
        };

        try (AgentRuntime runtime = AgentRuntime.builder()
                .llmClient(scriptedLlm(
                        toolCalls(
                                new ContentBlock.ToolCallBlock("c1", "refund", "{\"amountInCents\":50000}"),
                                new ContentBlock.ToolCallBlock("c2", "fast", "{}")),
                        endText("done")))
                .model(MODEL)
                .eagerToolExecution(true)
                .permissionPolicy(PermissionPolicy.failClosed()
                        .allow("refund", "fast")
                        .argumentPolicy("refund", "refund-v1", r -> r.requireLong("amountInCents") > 10_000 ? REQUIRE_APPROVAL : ALLOW)
                        .build())
                .approvalHandler((req, sig) -> ApprovalDecision.reject("stop"))
                .tool(refund)
                .tool(fast)
                .build()) {
            runtime.openSession("s-eager", Principal.of("alice", "t1")).prompt("go");
            assertFalse(eagerSeen.get(), "Controlled tool must NEVER execute eagerly");
            assertEquals(0, refundExec.get());
            assertEquals(1, fastExec.get());
        }
    }

    @Test
    void profileNullVsNamedRootAndRuleUpgradeRejectsStalePendingApproval() {
        AtomicInteger execCount = new AtomicInteger();
        InMemorySessionStore store = new InMemorySessionStore();

        PermissionPolicy v1 = refundPolicy("refund-v1", 10_000, 1_000_000);
        PermissionPolicy v2 = refundPolicy("refund-v2", 10_000, 1_000_000);

        // 1. Suspend under v1, resume under v2 -> rejected cleanly, approval RESOLVED (not dangling)
        try (AgentRuntime r1 = AgentRuntime.builder()
                .llmClient(scriptedLlm(toolCall("c1", "refund", "{\"amountInCents\":50000}"), endText("ok")))
                .model(MODEL)
                .sessionStore(store)
                .permissionPolicy(v1)
                .approvalMode(ApprovalMode.SUSPEND)
                .tool(refundTool(execCount, null))
                .build()) {
            RunResult susp = r1.openSession("s-up", Principal.of("alice", "t1")).prompt("refund");
            String approvalId = susp.pendingApproval().orElseThrow().approvalId();

            try (AgentRuntime r2 = AgentRuntime.builder()
                    .llmClient(scriptedLlm(endText("after upgrade")))
                    .model(MODEL)
                    .sessionStore(store)
                    .permissionPolicy(v2)
                    .approvalMode(ApprovalMode.SUSPEND)
                    .tool(refundTool(execCount, null))
                    .build()) {
                RunResult res = r2.openSession("s-up", Principal.of("alice", "t1"))
                        .resumeApproval(approvalId, ApprovalDecision.approveOnce());
                assertEquals(RunTerminationReason.COMPLETED, res.terminationReason());
                assertEquals(0, execCount.get());
                assertTrue(store.loadHead("s-up").orElseThrow().snapshot().activePendingApproval().isEmpty(),
                        "Stale pending approval must be closed cleanly");
            }
        }

        // 2. Suspend under no Profile (null), attempt resume under named Profile "root" -> rejected!
        InMemorySessionStore store2 = new InMemorySessionStore();
        try (AgentRuntime noProfile = AgentRuntime.builder()
                .llmClient(scriptedLlm(toolCall("c1", "refund", "{\"amountInCents\":50000}"), endText("ok")))
                .model(MODEL)
                .sessionStore(store2)
                .permissionPolicy(v1)
                .approvalMode(ApprovalMode.SUSPEND)
                .tool(refundTool(execCount, null))
                .build()) {
            String approvalId = noProfile.openSession("s-prof", Principal.of("alice", "t1"))
                    .prompt("refund").pendingApproval().orElseThrow().approvalId();
            AgentProfile rootProfile = AgentProfile.builder("root")
                    .description("root")
                    .systemPrompt("root")
                    .permissionPolicy(v1)
                    .build();
            try (AgentRuntime withRoot = AgentRuntime.builder()
                    .llmClient(scriptedLlm(endText("after")))
                    .model(MODEL)
                    .sessionStore(store2)
                    .profile(rootProfile)
                    .defaultProfileId("root")
                    .permissionPolicy(v1)
                    .approvalMode(ApprovalMode.SUSPEND)
                    .tool(refundTool(execCount, null))
                    .build()) {
                withRoot.openSession("s-prof", Principal.of("alice", "t1"))
                        .resumeApproval(approvalId, ApprovalDecision.approveOnce());
                assertEquals(0, execCount.get(), "Profile null must not match named Profile 'root'");
            }
        }
    }

    @Test
    void toolDiscoveryAndSearchToolsMapRequireApprovalToDenyAndDynamicToolChecked() {
        AtomicInteger dynamicExec = new AtomicInteger();
        AgentTool dynamicRefund = new AgentTool() {
            @Override public ToolSpec spec() { return objectSpec("refund", "Refund order dynamic"); }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                dynamicExec.incrementAndGet();
                return ToolResult.ok("dyn:" + args.get("amountInCents"));
            }
        };
        ToolProvider provider = ctx -> List.of(dynamicRefund);

        AtomicInteger approvalCalls = new AtomicInteger();
        PermissionPolicy policy = PermissionPolicy.failClosed()
                .allow("refund")
                .argumentPolicy("refund", "refund-v1", r -> r.requireLong("amountInCents") > 10_000 ? REQUIRE_APPROVAL : ALLOW)
                .argumentPolicy(ToolDiscoveryConfig.SEARCH_TOOL_NAME, "search-v1", r -> REQUIRE_APPROVAL)
                .build();

        AgentDefinition def = AgentDefinition.builder("dyn-agent")
                .model(MODEL)
                .permissionPolicy(policy)
                .toolProvider(provider)
                .toolDiscovery(ToolDiscoveryConfig.builder()
                        .classifier(t -> ToolDiscoveryConfig.Exposure.deferred())
                        .build())
                .build();

        try (AgentRuntime runtime = AgentRuntime.builder(def)
                .llmClient(scriptedLlm(
                        // 1. search_tools requires approval via arg policy -> mapped to DENY, zero approvals!
                        toolCall("s1", ToolDiscoveryConfig.SEARCH_TOOL_NAME, "{\"query\":\"refund\"}"),
                        // 2. Direct call to dynamic refund <= 10,000 -> ALLOW
                        toolCall("d1", "refund", "{\"amountInCents\":500}"),
                        endText("ok")))
                .approvalHandler((req, sig) -> {
                    approvalCalls.incrementAndGet();
                    return ApprovalDecision.approveOnce();
                })
                .build()) {
            runtime.openSession("s-dyn", Principal.of("alice", "t1")).prompt("go");
            assertEquals(0, approvalCalls.get(), "search_tools must never enter approval");
            assertEquals(1, dynamicExec.get(), "Dynamic refund <= 10000 should execute");
        }
    }

    @Test
    void durableInteractionDispatchRevokeStopRetryDisclosureDenyAndCallbackDedup() {
        AtomicInteger adapterCalls = new AtomicInteger();
        AtomicBoolean allowRefund = new AtomicBoolean(true);
        AtomicBoolean allowDisclosure = new AtomicBoolean(true);
        AtomicBoolean adapterUncertain = new AtomicBoolean(false);

        InteractionTool bookRefund = new InteractionTool() {
            @Override public ToolSpec spec() { return objectSpec("refund_async", "Async refund"); }
            @Override public InteractionKind kind() { return InteractionKind.EXTERNAL; }
            @Override public String adapterId() { return "refund-gw"; }
            @Override public InteractionPlan prepare(ToolContext ctx, Map<String, Object> effectiveArgs) {
                JsonNode payload = ProviderConfig.sharedObjectMapper().valueToTree(effectiveArgs);
                return new InteractionPlan.ExternalJob("refund-gw", payload, Duration.ofHours(1));
            }
        };

        ExternalJobAdapter adapter = (req, signal) -> {
            adapterCalls.incrementAndGet();
            if (adapterUncertain.get()) {
                return ExternalJobAdapter.DispatchOutcome.uncertain("TEMP", "timeout");
            }
            return ExternalJobAdapter.DispatchOutcome.accepted();
        };

        PermissionPolicy controlledAllow = PermissionPolicy.failClosed()
                .allow("refund_async")
                .argumentPolicy("refund_async", "refund-async-v1", r -> {
                    long cents = r.requireLong("amountInCents");
                    if (cents <= 0) return DENY;
                    return cents > 10_000 ? REQUIRE_APPROVAL : ALLOW;
                })
                .build();
        PermissionPolicy controlledDeny = PermissionPolicy.failClosed()
                .allow("refund_async")
                .argumentPolicy("refund_async", "refund-async-v1", r -> DENY)
                .build();

        // Clean deterministic Scenario A with onTurnSuspendedWaitingInteraction flipping policy BEFORE line 1520!
        adapterCalls.set(0);
        AtomicBoolean parkedFlag = new AtomicBoolean(false);
        InMemorySessionStore ssA2 = new InMemorySessionStore();
        InMemoryApprovalStore asA2 = new InMemoryApprovalStore();
        InMemoryTurnStore tsA2 = new InMemoryTurnStore(
                new dev.openhusky.core.cluster.InMemorySessionLeaseManager(), ssA2, asA2, java.time.Clock.systemUTC());
        InMemoryToolExecutionJournal jA2 = new InMemoryToolExecutionJournal(tsA2, ssA2);
        try (AgentRuntime rtA2 = AgentRuntime.builder()
                .llmClient(scriptedLlm(
                        toolCall("c1", "refund_async", "{\"amountInCents\":5000}"),
                        endText("revoked handled")))
                .model(MODEL)
                .sessionStore(ssA2)
                .turnStore(tsA2)
                .approvalStore(asA2)
                .toolExecutionJournal(jA2)
                .permissionPolicy(controlledAllow)
                .runOptionsResolver(ctx -> RunOptions.builder()
                        .permissionPolicy(parkedFlag.get() ? controlledDeny : controlledAllow)
                        .build())
                .interactionConfig(InteractionConfig.builder()
                        .enabled(true)
                        .adapter("refund-gw", adapter)
                        .callbackPolicy((svc, r) -> "gw-svc".equals(svc.id()))
                        .resultDisclosurePolicy((p, ctx) -> InteractionResultDisclosurePolicy.DisclosureDecision.allow())
                        .build())
                .tool(bookRefund)
                .build();
             DurableTurnRuntime dtrA2 = DurableTurnRuntime.builder(rtA2)
                     .workerEnabled(false)
                     .observer(new dev.openhusky.core.durable.DurableTurnObserver() {
                         @Override
                         public void onTurnSuspendedWaitingInteraction(TurnRecord t,
                                 dev.openhusky.core.durable.DurableOwnership o,
                                 dev.openhusky.core.durable.InteractionRecord i) {
                             parkedFlag.set(true);
                         }
                     })
                     .build()) {
            Principal alice = Principal.of("alice", "t1");
            TurnRecord submitted = dtrA2.submit(alice, TurnSubmission.builder("s-int-a2", "refund").build());
            assertTrue(dtrA2.processNextTurnOnce());
            // Immediate post-commit dispatch OR explicit maintenance sees parkedFlag == true BEFORE claiming
            long deadline = System.currentTimeMillis() + 3000;
            while (dtrA2.getTurn(alice, submitted.turnId()).orElseThrow().status() == TurnStatus.SUSPENDED_WAITING_INTERACTION
                    && System.currentTimeMillis() < deadline) {
                dtrA2.runInteractionMaintenanceOnce();
                Thread.yield();
            }
            assertEquals(0, adapterCalls.get(), "Revoked before first dispatch must make zero external calls");
            assertEquals(TurnStatus.QUEUED, dtrA2.getTurn(alice, submitted.turnId()).orElseThrow().status());
            assertTrue(dtrA2.processNextTurnOnce());
            assertEquals(TurnStatus.COMPLETED, dtrA2.getTurn(alice, submitted.turnId()).orElseThrow().status());
        }

        // Scenario B: after uncertain attempt 1, revoke stops retry; callback dedups; disclosure denied
        adapterCalls.set(0);
        allowRefund.set(true);
        allowDisclosure.set(false);
        adapterUncertain.set(true);
        InMemorySessionStore ssB = new InMemorySessionStore();
        InMemoryApprovalStore asB = new InMemoryApprovalStore();
        InMemoryTurnStore tsB = new InMemoryTurnStore(
                new dev.openhusky.core.cluster.InMemorySessionLeaseManager(), ssB, asB, java.time.Clock.systemUTC());
        InMemoryToolExecutionJournal jB = new InMemoryToolExecutionJournal(tsB, ssB);
        try (AgentRuntime rtB = AgentRuntime.builder()
                .llmClient(scriptedLlm(
                        toolCall("c1", "refund_async", "{\"amountInCents\":5000}"),
                        endText("after cb")))
                .model(MODEL)
                .sessionStore(ssB)
                .turnStore(tsB)
                .approvalStore(asB)
                .toolExecutionJournal(jB)
                .permissionPolicy(controlledAllow)
                .runOptionsResolver(ctx -> RunOptions.builder()
                        .permissionPolicy(allowRefund.get() ? controlledAllow : controlledDeny)
                        .build())
                .interactionConfig(InteractionConfig.builder()
                        .enabled(true)
                        .adapter("refund-gw", adapter)
                        .callbackPolicy((svc, r) -> "gw-svc".equals(svc.id()))
                        .resultDisclosurePolicy((p, ctx) -> allowDisclosure.get()
                                ? InteractionResultDisclosurePolicy.DisclosureDecision.allow()
                                : InteractionResultDisclosurePolicy.DisclosureDecision.deny("hidden"))
                        .build())
                .tool(bookRefund)
                .build();
             DurableTurnRuntime dtrB = DurableTurnRuntime.builder(rtB).workerEnabled(false).build()) {
            Principal alice = Principal.of("alice", "t1");
            TurnRecord submitted = dtrB.submit(alice, TurnSubmission.builder("s-int-b", "refund").build());
            assertTrue(dtrB.processNextTurnOnce());
            String interactionId = tsB.findOpenInteraction(submitted.turnId(), submitted.executionIncarnation())
                    .orElseThrow().interactionId();

            dtrB.runInteractionMaintenanceOnce();
            long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            while (!"TEMP".equals(tsB.getInteraction(interactionId).orElseThrow().reasonCode())
                    && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertNotNull(tsB.getInteraction(interactionId).orElseThrow().nextDispatchAt());
            assertEquals(1, adapterCalls.get());
            allowRefund.set(false);
            do {
                dtrB.runInteractionMaintenanceOnce();
                if (tsB.getInteraction(interactionId).orElseThrow().nextDispatchAt() == null) break;
                Thread.sleep(50);
            } while (System.nanoTime() < deadline);
            var revoked = tsB.getInteraction(interactionId).orElseThrow();
            assertEquals(InteractionErrorCodes.PERMISSION_REVOKED, revoked.reasonCode());
            assertNull(revoked.nextDispatchAt());
            assertEquals(1, adapterCalls.get());

            Principal svc = Principal.of("gw-svc", "t1");
            InteractionReceipt r1 = dtrB.completeExternal(svc, submitted.turnId(), interactionId, "cb-1",
                    ExternalJobResult.ok("SECRET-RECEIPT-123"));
            InteractionReceipt r2 = dtrB.completeExternal(svc, submitted.turnId(), interactionId, "cb-1",
                    ExternalJobResult.ok("SECRET-RECEIPT-123"));
            assertEquals(r1.requestId(), r2.requestId());
            assertEquals(r1.interactionId(), r2.interactionId());

            // W3 disclosure denied (policy revoked + resultDisclosurePolicy false)
            assertTrue(dtrB.processNextTurnOnce());
            boolean leaked = ssB.getBranch("s-int-b", null).stream()
                    .filter(e -> e instanceof SessionEntry.MessageEntry me && me.message() instanceof Message.ToolMessage)
                    .anyMatch(e -> ((SessionEntry.MessageEntry) e).message().toString().contains("SECRET-RECEIPT-123"));
            assertFalse(leaked, "Secret callback result must not be disclosed when denied");
            boolean sawDenied = ssB.getBranch("s-int-b", null).stream()
                    .filter(e -> e instanceof SessionEntry.MessageEntry me && me.message() instanceof Message.ToolMessage)
                    .anyMatch(e -> ((SessionEntry.MessageEntry) e).message().toString().contains(InteractionErrorCodes.DISCLOSURE_DENIED));
            assertTrue(sawDenied);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            fail(e);
        }
    }

    @Test
    void durableResumeApprovalPreservesPendingPolicyFingerprint() {
        AtomicInteger execCount = new AtomicInteger();
        PermissionPolicy defaultPolicy = PermissionPolicy.failClosed().allow("refund").build();
        PermissionPolicy effectivePolicy = refundPolicy("refund-durable-v1", 10_000, 1_000_000);

        InMemorySessionStore ss = new InMemorySessionStore();
        InMemoryApprovalStore as = new InMemoryApprovalStore();
        InMemoryTurnStore ts = new InMemoryTurnStore(
                new dev.openhusky.core.cluster.InMemorySessionLeaseManager(), ss, as, java.time.Clock.systemUTC());
        InMemoryToolExecutionJournal j = new InMemoryToolExecutionJournal(ts, ss);

        try (AgentRuntime rt = AgentRuntime.builder()
                .llmClient(scriptedLlm(
                        toolCall("c1", "refund", "{\"amountInCents\":50000}"),
                        endText("durable done")))
                .model(MODEL)
                .sessionStore(ss)
                .turnStore(ts)
                .approvalStore(as)
                .toolExecutionJournal(j)
                .permissionPolicy(defaultPolicy)
                .approvalMode(ApprovalMode.SUSPEND)
                .runOptionsResolver(ctx -> RunOptions.builder().permissionPolicy(effectivePolicy).build())
                .tool(refundTool(execCount, null))
                .build();
             DurableTurnRuntime dtr = DurableTurnRuntime.builder(rt).workerEnabled(false).build()) {
            Principal alice = Principal.of("alice", "t1");
            TurnRecord t = dtr.submit(alice, TurnSubmission.builder("s-dur-fp", "refund").build());
            assertTrue(dtr.processNextTurnOnce());
            TurnRecord suspended = dtr.getTurn(alice, t.turnId()).orElseThrow();
            assertEquals(TurnStatus.SUSPENDED_WAITING_APPROVAL, suspended.status());
            String approvalId = suspended.checkpoint().activeApprovalId();
            assertNotNull(approvalId);

            dtr.resumeApproval(alice, t.turnId(), approvalId, ApprovalDecision.approveOnce());
            // Stored approval record MUST carry the effective policy fingerprint, NOT defaultPolicy's!
            String storedFp = as.getDecision("s-dur-fp", approvalId).orElseThrow().policyFingerprint();
            assertEquals(effectivePolicy.fingerprint(), storedFp);
            assertNotEquals(defaultPolicy.fingerprint(), storedFp);

            assertTrue(dtr.processNextTurnOnce());
            assertEquals(1, execCount.get());
            assertEquals(TurnStatus.COMPLETED, dtr.getTurn(alice, t.turnId()).orElseThrow().status());
        }
    }
}
