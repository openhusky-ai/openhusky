package dev.openhusky.core.durable;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.error.TransientLlmException;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ReasoningEffort;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.StreamEvent;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.cluster.InMemoryRunControlPlane;
import dev.openhusky.core.cluster.InMemorySessionLeaseManager;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.context.ContextPipeline;
import dev.openhusky.core.context.ContextStrategy;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.guardrail.InputGuardrail;
import dev.openhusky.core.handoff.AgentProfile;
import dev.openhusky.core.interceptor.ToolInterceptor;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.ApprovalMode;
import dev.openhusky.core.runtime.DurableExecutionBridge;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.runtime.SessionAccessDeniedException;
import dev.openhusky.core.runtime.SessionAccessPolicy;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.AnnotatedToolScanner;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.Tool;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolDiscoveryConfig;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive RFC-028 Step 2 fault-injection and contract test suite covering tool recovery
 * policies, universal step-scoped idempotency keys, unified {@code RunOptionsResolver},
 * session-mode isolation, unified inline approval recovery, all W0–W4 write-boundary crashes,
 * 11-phase continuation recovery, P0-3 approved-dispatch recovery, timeouts, privileged
 * reconciliation, cleanup protocol (§5.3), branch divergence quarantine, compaction, budgets,
 * and cooperative graceful shutdown.
 */
class DurableTurnEngineFaultInjectionTest {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();
    private static final ModelSpec MODEL = ModelSpec.custom("gpt-4o-mini", 128_000, 4_096);
    private static final Principal ALICE = Principal.of("alice", "tenant-a");
    private static final Principal BOB = Principal.of("bob", "tenant-b");
    private static final Principal OPERATOR = Principal.of("ops-admin", "tenant-a");

    // =========================================================================
    // 1. Tool Recovery Policy, @Tool Scanner & Unified RunOptionsResolver
    // =========================================================================

    static final class SampleAnnotatedTools {
        @Tool(description = "Default mutating tool")
        public String writeOrder(String id) { return "wrote:" + id; }

        @Tool(description = "Read-only lookup", readOnly = true)
        public String lookupOrder(String id) { return "found:" + id; }

        @Tool(description = "Idempotent mutating tool", readOnly = false, recoveryPolicy = ToolRecoveryPolicy.AUTO_RETRY)
        public String upsertRecord(String id) { return "upserted:" + id; }

        @Tool(description = "Low-risk tool", readOnly = false, recoveryPolicy = ToolRecoveryPolicy.FAIL_TO_MODEL)
        public String notifySlack(String msg) { return "sent:" + msg; }
    }

    static final class InvalidAnnotatedTool {
        @Tool(description = "Invalid multi policy",
                recoveryPolicy = {ToolRecoveryPolicy.AUTO_RETRY, ToolRecoveryPolicy.FAIL_TO_MODEL})
        public String broken() { return "x"; }
    }

    @Test
    void recoveryPolicyDefaultsFailClosedAndSupportsAnnotatedOverrides() {
        List<AgentTool> scanned = AnnotatedToolScanner.scan(new SampleAnnotatedTools());
        Map<String, AgentTool> byName = new java.util.LinkedHashMap<>();
        for (AgentTool t : scanned) {
            byName.put(t.spec().name(), t);
        }

        assertEquals(ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION, byName.get("write_order").recoveryPolicy());
        assertEquals(ToolRecoveryPolicy.AUTO_RETRY, byName.get("lookup_order").recoveryPolicy());
        assertEquals(ToolRecoveryPolicy.AUTO_RETRY, byName.get("upsert_record").recoveryPolicy());
        assertEquals(ToolRecoveryPolicy.FAIL_TO_MODEL, byName.get("notify_slack").recoveryPolicy());

        assertThrows(IllegalArgumentException.class, () -> AnnotatedToolScanner.scan(new InvalidAnnotatedTool()));
    }

    @Test
    void unifiedRunOptionsResolverRehydratesByokClientInDurableTurn() {
        DurableHarness h = new DurableHarness();
        LlmClient byokClient = LlmClient.of((req, sig, onEvent) ->
                new ChatResponse(Message.AssistantMessage.text("byok-ok"), StopReason.END_TURN,
                        new TokenUsage(10, 5, 0, 0), MODEL.id()));

        AgentRuntime runtime = AgentRuntime.builder()
                .instanceId("pod-byok")
                .sessionStore(h.sessionStore)
                .leaseManager(h.leaseManager)
                .controlPlane(h.controlPlane)
                .turnStore(h.turnStore)
                .toolExecutionJournal(h.journal)
                .approvalStore(h.approvalStore)
                .runOptionsResolver(ctx -> RunOptions.builder()
                        .model(MODEL)
                        .llmClient(byokClient)
                        .build())
                .build();

        try (runtime; DurableTurnRuntime durable = DurableTurnRuntime.builder(runtime)
                .autoStart(false)
                .clock(h.clock)
                .build()) {
            TurnRecord submitted = durable.submit(ALICE, TurnSubmission.text("s-byok", "hello byok"));
            assertTrue(durable.processNextTurnOnce());
            TurnRecord done = durable.getTurn(ALICE, submitted.turnId()).orElseThrow();
            assertEquals(TurnStatus.COMPLETED, done.status());
            assertEquals("byok-ok", done.finalOutputText());
            assertEquals("byok-ok", durable.getTurnView(ALICE, submitted.turnId()).orElseThrow().finalOutputText());
        }
    }

    @Test
    void admissionHygieneSanitizerAndPrincipalAuthorizationEnforced() {
        DurableHarness h = new DurableHarness();
        LlmProvider provider = (req, sig, onEvent) ->
                new ChatResponse(Message.AssistantMessage.text("echo:" + req.messages().get(0).plainText()),
                        StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());

        try (AgentRuntime runtime = h.newRuntime("pod-auth", provider, List.of(), PermissionPolicy.allowAll(),
                ApprovalMode.SUSPEND, b -> b.sessionAccessPolicy(SessionAccessPolicy.TENANT_ISOLATED));
             DurableTurnRuntime durable = DurableTurnRuntime.builder(runtime)
                     .autoStart(false)
                     .clock(h.clock)
                     .maxInputBytes(256)
                     .maxMetadataBytes(128)
                     .inputSanitizer((p, sid, blocks) -> List.of(new ContentBlock.TextBlock("SANITIZED")))
                     .build()) {

            // Reject promptStructured explicitly
            assertThrows(UnsupportedOperationException.class,
                    () -> durable.submitStructured(ALICE, TurnSubmission.text("s-auth", "hi"), String.class));

            // Reject turnId > 96
            assertThrows(IllegalArgumentException.class,
                    () -> TurnSubmission.builder("s-auth", "hi").turnId("t".repeat(97)).build());

            // Reject reserved metadata key
            assertThrows(IllegalArgumentException.class,
                    () -> TurnSubmission.builder("s-auth", "hi").metadata(Map.of("openhusky.durable.kind", "X")).build());

            // Reject oversized metadata
            assertThrows(IllegalArgumentException.class,
                    () -> durable.submit(ALICE, TurnSubmission.builder("s-auth", "hi")
                            .metadata(Map.of("big", "x".repeat(300))).build()));

            // Sanitizer runs BEFORE input_json persistence
            TurnRecord turn = durable.submit(ALICE, TurnSubmission.text("s-auth", "RAW-SECRET-INPUT"));
            assertFalse(turn.inputJson().contains("RAW-SECRET-INPUT"));
            assertTrue(turn.inputJson().contains("SANITIZED"));

            // Cross-tenant Principal rejected across all methods
            assertThrows(SessionAccessDeniedException.class, () -> durable.getTurn(BOB, turn.turnId()));
            assertThrows(SessionAccessDeniedException.class, () -> durable.getTurnView(BOB, turn.turnId()));
            assertThrows(SessionAccessDeniedException.class, () -> durable.listTurns(BOB, "s-auth", 10));
            assertThrows(SessionAccessDeniedException.class, () -> durable.cancelTurn(BOB, turn.turnId(), "x"));
            assertThrows(SessionAccessDeniedException.class, () -> durable.steerTurn(BOB, turn.turnId(), "x"));
            assertThrows(SessionAccessDeniedException.class,
                    () -> durable.injectTurn(BOB, turn.turnId(), "x", "EXT", Map.of(), false));

            assertTrue(durable.processNextTurnOnce());
            assertEquals("echo:SANITIZED", durable.getTurn(ALICE, turn.turnId()).orElseThrow().finalOutputText());
        }
    }

    // =========================================================================
    // 2. Multi-Step call_0 Collision + Inline EagerToolDispatcher Pre-Allocated ID
    // =========================================================================

    @Test
    void multiStepRepeatedCall0ProducesDistinctStepScopedIdempotencyKeys() {
        DurableHarness h = new DurableHarness();
        List<String> observedKeys = new CopyOnWriteArrayList<>();
        List<String> observedAsstIds = new CopyOnWriteArrayList<>();
        AtomicInteger llmStep = new AtomicInteger();

        LlmProvider provider = (req, sig, onEvent) -> {
            int s = llmStep.incrementAndGet();
            if (s <= 2) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("call_0", "step_tool", "{\"step\":" + s + "}")),
                                StopReason.TOOL_USE, new TokenUsage(10, 5, 0, 0), Map.of()),
                        StopReason.TOOL_USE, new TokenUsage(10, 5, 0, 0), MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("both-steps-done"),
                    StopReason.END_TURN, new TokenUsage(10, 5, 0, 0), MODEL.id());
        };

        AgentTool stepTool = tool("step_tool", ToolExecutionMode.SEQUENTIAL, false, ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION,
                (ctx, args) -> {
                    observedKeys.add(ctx.idempotencyKey());
                    observedAsstIds.add(ctx.assistantMessageEntryId());
                    return ToolResult.ok("ok-" + args.get("step"));
                });

        try (AgentRuntime runtime = h.newRuntime("pod-call0", provider, List.of(stepTool), PermissionPolicy.allowAll(),
                ApprovalMode.SUSPEND, null);
             DurableTurnRuntime durable = DurableTurnRuntime.builder(runtime).autoStart(false).clock(h.clock).build()) {

            TurnRecord submitted = durable.submit(ALICE, TurnSubmission.text("s-call0", "run 2 steps"));
            assertTrue(durable.processNextTurnOnce());

            TurnRecord done = durable.getTurn(ALICE, submitted.turnId()).orElseThrow();
            assertEquals(TurnStatus.COMPLETED, done.status());
            assertEquals(2, observedKeys.size());
            assertEquals(69, observedKeys.get(0).length());
            assertEquals(69, observedKeys.get(1).length());
            assertTrue(observedKeys.get(0).startsWith("ohv1:"));
            assertNotEquals(observedAsstIds.get(0), observedAsstIds.get(1));
            assertNotEquals(observedKeys.get(0), observedKeys.get(1),
                    "Repeated call_0 across steps MUST produce distinct idempotencyKey()");
            assertEquals(2, h.journal.listByTurn(submitted.turnId()).size());
        }
    }

    @Test
    void inlineEagerToolDispatcherSharesPreAllocatedAssistantMessageEntryId() {
        InMemorySessionStore store = new InMemorySessionStore();
        AtomicReference<String> eagerAsstId = new AtomicReference<>();
        AtomicReference<String> eagerIdemKey = new AtomicReference<>();
        AtomicReference<String> eagerRunId = new AtomicReference<>();
        AtomicInteger step = new AtomicInteger();

        LlmProvider provider = (req, sig, onEvent) -> {
            if (step.incrementAndGet() == 1) {
                ContentBlock.ToolCallBlock call = new ContentBlock.ToolCallBlock("call_0", "fast_read", "{}");
                onEvent.accept(new StreamEvent.ToolCallStart(0, call.id(), call.name()));
                onEvent.accept(new StreamEvent.ToolCallEnd(0, call));
                return new ChatResponse(
                        new Message.AssistantMessage(List.of(call), StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("eager-done"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AgentTool fastRead = tool("fast_read", ToolExecutionMode.PARALLEL_SAFE, true, ToolRecoveryPolicy.AUTO_RETRY,
                (ctx, args) -> {
                    eagerAsstId.set(ctx.assistantMessageEntryId());
                    eagerIdemKey.set(ctx.idempotencyKey());
                    eagerRunId.set(ctx.runId());
                    return ToolResult.ok("fast");
                });

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider).model(MODEL).sessionStore(store)
                .tools(fastRead).permissionPolicy(PermissionPolicy.allowAll())
                .eagerToolExecution(true).build()) {
            RunResult result = runtime.openSession("s-eager", ALICE).prompt("go");
            assertEquals("eager-done", result.finalText());

            SessionEntry.MessageEntry persistedAsst = store.getActiveBranch("s-eager").stream()
                    .filter(e -> e instanceof SessionEntry.MessageEntry me
                            && me.message() instanceof Message.AssistantMessage am && am.hasToolCalls())
                    .map(e -> (SessionEntry.MessageEntry) e)
                    .findFirst().orElseThrow();

            assertEquals(persistedAsst.id(), eagerAsstId.get(),
                    "Inline EagerToolDispatcher MUST share exact pre-allocated assistantMessageEntryId with persisted MessageEntry");
            assertEquals(
                    ToolInvocationId.computeIdempotencyKey("s-eager", eagerRunId.get(), persistedAsst.id(), "call_0"),
                    eagerIdemKey.get());
        }
    }

    // =========================================================================
    // 3. Session-Mode Isolation Guard, Adoption Gate & Unified Inline Approval Recovery
    // =========================================================================

    @Test
    void inlineSuspendedApprovalBlocksDurableAdoptionAndDurableModeBlocksAllInlineMutations() {
        DurableHarness h = new DurableHarness();
        AtomicInteger step = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            if (step.incrementAndGet() == 1) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("c1", "danger", "{}")),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };
        AgentTool danger = tool("danger", ToolExecutionMode.SEQUENTIAL, false, ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION,
                (ctx, args) -> ToolResult.ok("ran"));

        PermissionPolicy requireDanger = PermissionPolicy.failClosed().requireApproval("danger").build();
        try (AgentRuntime runtime = h.newRuntime("pod-iso", provider, List.of(danger), requireDanger,
                ApprovalMode.SUSPEND, null);
             DurableTurnRuntime durable = DurableTurnRuntime.builder(runtime).autoStart(false).clock(h.clock).build()) {

            // 1. Inline session suspends on pending approval
            AgentSession inlineSession = runtime.openSession("s-adopt", ALICE);
            RunResult suspended = inlineSession.prompt("do danger");
            assertEquals(RunTerminationReason.SUSPENDED_WAITING_APPROVAL, suspended.terminationReason());
            String approvalId = suspended.pendingApproval().orElseThrow().approvalId();

            // 2. Durable adoption MUST be rejected while inline pending approval exists!
            assertThrows(DurableSessionConflictException.class,
                    () -> durable.submit(ALICE, TurnSubmission.text("s-adopt", "adopt me")));

            // 3. Cancel inline approval -> now adoption succeeds!
            assertTrue(inlineSession.cancelPendingApproval(approvalId, "cleanup"));
            TurnRecord adopted = durable.submit(ALICE, TurnSubmission.text("s-adopt", "now durable"));
            assertEquals(TurnStatus.QUEUED, adopted.status());

            // 4. Once adopted into durable mode, ALL direct inline mutating calls MUST throw DurableSessionConflictException!
            assertThrows(DurableSessionConflictException.class, () -> inlineSession.prompt("inline prompt"));
            assertThrows(DurableSessionConflictException.class, () -> inlineSession.promptStructured("x", String.class));
            assertThrows(DurableSessionConflictException.class,
                    () -> inlineSession.resumeApproval("a1", ApprovalDecision.approveOnce()));
            assertThrows(DurableSessionConflictException.class, () -> inlineSession.cancelPendingApproval("a1", "r"));
            assertThrows(DurableSessionConflictException.class, () -> inlineSession.compactNow());
            assertThrows(DurableSessionConflictException.class, () -> inlineSession.rewindTo("e1"));
            assertThrows(DurableSessionConflictException.class, () -> inlineSession.setModel(MODEL));
            assertThrows(DurableSessionConflictException.class, () -> inlineSession.setReasoningEffort(ReasoningEffort.HIGH));
            assertThrows(DurableSessionConflictException.class, () -> inlineSession.setActiveProfile(null));
            assertThrows(DurableSessionConflictException.class,
                    () -> inlineSession.setPermissionPolicy(PermissionPolicy.allowAll()));
            assertThrows(DurableSessionConflictException.class, () -> runtime.deliverInject(
                    "s-adopt", ALICE,
                    new RunControlPlane.Command.Inject("inj-1", "s-adopt", "wake", "EXT", Map.of(), false, ALICE.id(), Instant.now()),
                    true));
        }
    }

    @Test
    void unifiedApprovalStoreEnablesIdempotentInlineApprovalCrashRecovery() {
        InMemorySessionStore store = new InMemorySessionStore();
        InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
        InMemoryRunControlPlane cp = new InMemoryRunControlPlane();
        InMemoryApprovalStore approvalStore = new InMemoryApprovalStore();

        AtomicInteger step = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            if (step.incrementAndGet() == 1) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("c1", "deploy", "{}")),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("deployed"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };
        AgentTool deploy = tool("deploy", ToolExecutionMode.SEQUENTIAL, false, ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION,
                (ctx, args) -> ToolResult.ok("deploy-ok"));

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider).model(MODEL).sessionStore(store).leaseManager(leases).controlPlane(cp)
                .approvalStore(approvalStore)
                .tools(deploy)
                .permissionPolicy(PermissionPolicy.failClosed().requireApproval("deploy").build())
                .approvalMode(ApprovalMode.SUSPEND)
                .build()) {

            AgentSession session = runtime.openSession("s-inline-appr", ALICE);
            RunResult susp = session.prompt("please deploy");
            String approvalId = susp.pendingApproval().orElseThrow().approvalId();

            // Simulate inline worker crash AFTER persisting openhusky_approvals(APPROVED)
            // and BEFORE appending PendingApprovalEntry(STATUS_RESOLVED)
            approvalStore.recordDecision(DurableApprovalRecord.fromDecision(
                    approvalId, "s-inline-appr", null, ApprovalDecision.approveOnce(), ALICE.id(), null, Instant.now()));

            // Conflicting decision MUST reject!
            assertThrows(DurableSessionConflictException.class,
                    () -> session.resumeApproval(approvalId, ApprovalDecision.reject("nope")));

            // Identical decision recovers idempotently without duplicate-claim failure!
            RunResult resumed = session.resumeApproval(approvalId, ApprovalDecision.approveOnce());
            assertEquals(RunTerminationReason.COMPLETED, resumed.terminationReason());
            assertEquals("deployed", resumed.finalText());
            assertNotNull(approvalStore.getDecision(approvalId).orElseThrow().appliedEntryId());
        }
    }

    // =========================================================================
    // 4. Write-Boundary Crash Recovery (W0, W1, W2, W3, W4)
    // =========================================================================

    @Test
    void crashRecoveryW0W1W3W4ResumesCleanlyWithZeroDuplicateWork() {
        DurableHarness h = new DurableHarness();
        AtomicInteger llmCalls = new AtomicInteger();
        AtomicInteger toolExecs = new AtomicInteger();

        LlmProvider provider = (req, sig, onEvent) -> {
            int n = llmCalls.incrementAndGet();
            if (n == 1) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("c1", "write_state", "{}")),
                                StopReason.TOOL_USE, new TokenUsage(20, 10, 0, 0), Map.of()),
                        StopReason.TOOL_USE, new TokenUsage(20, 10, 0, 0), MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("w-all-done"),
                    StopReason.END_TURN, new TokenUsage(15, 8, 0, 0), MODEL.id());
        };
        AgentTool writeState = tool("write_state", ToolExecutionMode.SEQUENTIAL, false,
                ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION,
                (ctx, args) -> {
                    toolExecs.incrementAndGet();
                    return ToolResult.okWithState("written", "app", Map.of("k", "v1"));
                });

        // Wrap TurnStore to inject transient crash AFTER each of W0, W1, W4 checkpoint boundaries!
        AtomicBoolean crashOnW0 = new AtomicBoolean(true);
        AtomicBoolean crashOnW1 = new AtomicBoolean(true);
        AtomicBoolean crashOnW4 = new AtomicBoolean(true);
        TurnStore crashingStore = new InterceptingTurnStore(h.turnStore) {
            @Override
            public TurnRecord updateCheckpoint(String turnId, DurableOwnership ownership,
                                               ContinuationCheckpoint cp, Instant nowOverride) {
                if (cp.phase() == ContinuationPhase.CALL_MODEL_PENDING && cp.stepInTurn() == 0
                        && crashOnW0.compareAndSet(true, false)) {
                    throw new DurableInfrastructureException("Injected W0 crash after INITIAL_USER append");
                }
                if (cp.phase() == ContinuationPhase.EXECUTE_TOOLS_PENDING && crashOnW1.compareAndSet(true, false)) {
                    throw new DurableInfrastructureException("Injected W1 crash after AssistantMessage append");
                }
                if (cp.phase() == ContinuationPhase.ROUTE_AFTER_TOOLS_PENDING && crashOnW4.compareAndSet(true, false)) {
                    throw new DurableInfrastructureException("Injected W4 crash after ToolMessage append");
                }
                return super.updateCheckpoint(turnId, ownership, cp, nowOverride);
            }
        };

        // Also inject W3 crash right AFTER tool recordFinishedAtomic commits (before ToolMessage)!
        AtomicBoolean crashOnW3 = new AtomicBoolean(true);
        ToolExecutionJournal crashingJournal = new InterceptingJournal(h.journal) {
            @Override
            public JournalCommitResult recordFinishedAtomic(String sessionId, DurableOwnership ownership,
                                                            ToolInvocationId invocationId, int stepIndex,
                                                            String toolName, String approvalId,
                                                            String effectiveArgumentsJson, String effectiveArgsDigest,
                                                            ToolRecoveryPolicy recoveryPolicySnapshot,
                                                            JournalEntryStatus terminalStatus,
                                                            JournalResultPayload resultPayload,
                                                            HandoffCommitSpec handoffSpec, Instant nowOverride) {
                JournalCommitResult res = super.recordFinishedAtomic(sessionId, ownership, invocationId, stepIndex,
                        toolName, approvalId, effectiveArgumentsJson, effectiveArgsDigest,
                        recoveryPolicySnapshot, terminalStatus, resultPayload, handoffSpec, nowOverride);
                if (crashOnW3.compareAndSet(true, false)) {
                    throw new DurableInfrastructureException("Injected W3 crash after recordFinishedAtomic commit");
                }
                return res;
            }
        };

        List<AgentEvent> events = new CopyOnWriteArrayList<>();
        try (AgentRuntime runtime = AgentRuntime.builder()
                .instanceId("pod-w")
                .provider(provider).model(MODEL)
                .tools(writeState).permissionPolicy(PermissionPolicy.allowAll())
                .sessionStore(h.sessionStore).leaseManager(h.leaseManager).controlPlane(h.controlPlane)
                .turnStore(crashingStore).toolExecutionJournal(crashingJournal).approvalStore(h.approvalStore)
                .build();
             DurableTurnRuntime durable = DurableTurnRuntime.builder(runtime)
                     .autoStart(false).clock(h.clock)
                     .baseRetryBackoff(Duration.ZERO)
                     .defaultMaxAttempts(10)
                     .eventListener(events::add)
                     .build()) {

            TurnRecord submitted = durable.submit(ALICE, TurnSubmission.builder("s-w", "go").maxAttempts(10).build());
            // Execute attempts until terminal (W0 crash -> W1 crash -> W3 crash -> W4 crash -> complete!)
            for (int i = 0; i < 6; i++) {
                durable.processNextTurnOnce();
            }

            TurnRecord done = durable.getTurn(ALICE, submitted.turnId()).orElseThrow();
            assertEquals(TurnStatus.COMPLETED, done.status());
            assertEquals("w-all-done", done.finalOutputText());
            assertEquals(2, llmCalls.get(), "W1 crash must NEVER re-call LLM");
            assertEquals(1, toolExecs.get(), "W3 crash must NEVER re-execute journal-committed tool");
            // Verify zero duplicate UserMessage, AssistantMessage, ToolMessage, or StatePatchEntry
            List<SessionEntry> branch = h.sessionStore.getActiveBranch("s-w");
            long userCount = branch.stream().filter(e -> e instanceof SessionEntry.MessageEntry me
                    && me.message() instanceof Message.UserMessage).count();
            long patchCount = branch.stream().filter(SessionEntry.StatePatchEntry.class::isInstance).count();
            assertEquals(1, userCount, "W0 crash must not duplicate INITIAL_USER");
            assertEquals(1, patchCount, "W3 crash must not duplicate StatePatchEntry");
            assertTrue(events.stream().anyMatch(AgentEvent.TurnRecovered.class::isInstance));
        }
    }

    @Test
    void crashRecoveryW2DispatchedMutatingToolSuspendsFailClosedWhileAutoRetryRetries() {
        DurableHarness h = new DurableHarness();
        AtomicInteger llmCalls = new AtomicInteger();
        AtomicInteger mutExecs = new AtomicInteger();
        AtomicInteger autoExecs = new AtomicInteger();
        List<String> autoKeys = new CopyOnWriteArrayList<>();

        LlmProvider provider = (req, sig, onEvent) -> {
            if (llmCalls.incrementAndGet() == 1) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(
                                        new ContentBlock.ToolCallBlock("c-auto", "idempotent_op", "{}"),
                                        new ContentBlock.ToolCallBlock("c-mut", "charge_card", "{\"amt\":50}")
                                ),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("reconciled-done"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AtomicBoolean crashAutoOnce = new AtomicBoolean(true);
        AgentTool idempotentOp = tool("idempotent_op", ToolExecutionMode.SEQUENTIAL, false,
                ToolRecoveryPolicy.AUTO_RETRY,
                (ctx, args) -> {
                    autoExecs.incrementAndGet();
                    autoKeys.add(ctx.idempotencyKey());
                    if (crashAutoOnce.compareAndSet(true, false)) {
                        throw new DurableInfrastructureException("Worker died mid-AUTO_RETRY tool");
                    }
                    return ToolResult.ok("idempotent-ok");
                });

        AtomicBoolean crashMutOnce = new AtomicBoolean(true);
        AgentTool chargeCard = tool("charge_card", ToolExecutionMode.SEQUENTIAL, false,
                ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION,
                (ctx, args) -> {
                    mutExecs.incrementAndGet();
                    if (crashMutOnce.compareAndSet(true, false)) {
                        throw new DurableInfrastructureException("Worker died after DISPATCHED charge_card");
                    }
                    return ToolResult.ok("charged");
                });

        try (AgentRuntime runtime = h.newRuntime("pod-w2", provider, List.of(idempotentOp, chargeCard),
                PermissionPolicy.allowAll(), ApprovalMode.SUSPEND, null);
             DurableTurnRuntime durable = DurableTurnRuntime.builder(runtime)
                     .autoStart(false).clock(h.clock)
                     .baseRetryBackoff(Duration.ZERO)
                     .reconciliationPolicy((op, t, u, r) -> OPERATOR.id().equals(op.id()))
                     .build()) {

            TurnRecord submitted = durable.submit(ALICE, TurnSubmission.builder("s-w2", "charge").maxAttempts(5).build());
            // Attempt 1: idempotent_op writes DISPATCHED then crashes -> requeued
            assertTrue(durable.processNextTurnOnce());
            // Attempt 2: idempotent_op AUTO_RETRY succeeds with identical idempotencyKey; charge_card writes DISPATCHED then crashes -> requeued
            assertTrue(durable.processNextTurnOnce());
            // Attempt 3: charge_card sees DISPATCHED + SUSPEND_FOR_RECONCILIATION -> suspends SUSPENDED_UNKNOWN_EFFECT!
            assertTrue(durable.processNextTurnOnce());

            assertEquals(2, autoExecs.get());
            assertEquals(autoKeys.get(0), autoKeys.get(1), "AUTO_RETRY MUST preserve exact idempotencyKey");
            assertEquals(1, mutExecs.get(), "SUSPEND_FOR_RECONCILIATION tool MUST NOT re-execute automatically");

            TurnRecord suspended = durable.getTurn(ALICE, submitted.turnId()).orElseThrow();
            assertEquals(TurnStatus.SUSPENDED_UNKNOWN_EFFECT, suspended.status());
            List<UnknownEffectInfo> unknowns = durable.listUnknownEffects(ALICE, submitted.turnId());
            assertEquals(1, unknowns.size());
            ToolInvocationId invId = unknowns.get(0).invocationId();

            // Non-operator denied by TurnReconciliationPolicy
            assertThrows(ReconciliationDeniedException.class, () -> durable.reconcileUnknownEffect(
                    ALICE, submitted.turnId(), invId, ReconciliationResolution.allowRetry("not ops")));

            // Operator authorizes ALLOW_RETRY -> atomic CAS RETRY_APPROVED -> DISPATCHED -> completes!
            ReconciliationOutcome outcome = durable.reconcileUnknownEffect(
                    OPERATOR, submitted.turnId(), invId, ReconciliationResolution.allowRetry("verified not charged"));
            assertTrue(outcome.turnResumed());
            assertTrue(durable.processNextTurnOnce());

            TurnRecord done = durable.getTurn(ALICE, submitted.turnId()).orElseThrow();
            assertEquals(TurnStatus.COMPLETED, done.status());
            assertEquals("reconciled-done", done.finalOutputText());
            assertEquals(2, mutExecs.get());
        }
    }

    // =========================================================================
    // 5. Guardrails (Redacted & Omitted), endsTurnOnSuccess(), Handoff Mid-Batch
    // =========================================================================

    @Test
    void guardrailRedactedCrashRecoveryAndOmittedHistory() {
        DurableHarness h = new DurableHarness();
        LlmProvider neverCalled = (req, sig, onEvent) -> {
            throw new AssertionError("LLM must not be called when input guardrail blocks");
        };

        InputGuardrail redactGuardrail = new InputGuardrail() {
            @Override public String name() { return "pii-redactor"; }
            @Override public Result evaluate(Context context) {
                if (context.message().plainText().contains("SSN")) {
                    return Result.block("PII_SSN", "Contains SSN", "Cannot process SSN",
                            HistoryPolicy.PERSIST_REDACTED);
                }
                if (context.message().plainText().contains("OMIT_ME")) {
                    return Result.block("SILENT_BLOCK", "Silent block", "", HistoryPolicy.OMIT);
                }
                return Result.allow();
            }
        };

        // Crash right after persisting guardrailDecision=BLOCK_REDACTED before refusal writes
        AtomicBoolean crashAfterDecision = new AtomicBoolean(true);
        TurnStore crashingStore = new InterceptingTurnStore(h.turnStore) {
            @Override
            public TurnRecord updateCheckpoint(String turnId, DurableOwnership ownership,
                                               ContinuationCheckpoint cp, Instant nowOverride) {
                TurnRecord saved = super.updateCheckpoint(turnId, ownership, cp, nowOverride);
                if (cp.guardrailDecision() == GuardrailDecision.BLOCK_REDACTED
                        && cp.phase() == ContinuationPhase.FINALIZATION_PENDING
                        && crashAfterDecision.compareAndSet(true, false)) {
                    throw new DurableInfrastructureException("Crash right after persisting BLOCK_REDACTED decision");
                }
                return saved;
            }
        };

        try (AgentRuntime runtime = AgentRuntime.builder()
                .instanceId("pod-gr").provider(neverCalled).model(MODEL)
                .inputGuardrail(redactGuardrail)
                .sessionStore(h.sessionStore).leaseManager(h.leaseManager).controlPlane(h.controlPlane)
                .turnStore(crashingStore).toolExecutionJournal(h.journal).approvalStore(h.approvalStore)
                .build();
             DurableTurnRuntime durable = DurableTurnRuntime.builder(runtime)
                     .autoStart(false).clock(h.clock).baseRetryBackoff(Duration.ZERO).build()) {

            TurnRecord tRedacted = durable.submit(ALICE, TurnSubmission.text("s-gr-red", "My SSN is 123"));
            durable.processNextTurnOnce(); // crashes right after persisting guardrailDecision
            assertFalse(crashAfterDecision.get());
            durable.processNextTurnOnce(); // recovers and writes redacted + refusal idempotently

            TurnRecord doneRed = durable.getTurn(ALICE, tRedacted.turnId()).orElseThrow();
            assertEquals(TurnStatus.COMPLETED, doneRed.status());
            assertEquals(RunTerminationReason.GUARDRAIL_BLOCKED, doneRed.terminationReason());
            assertEquals("Cannot process SSN", doneRed.finalOutputText());
            List<SessionEntry> redBranch = h.sessionStore.getActiveBranch("s-gr-red");
            assertEquals(2, redBranch.size());
            assertTrue(((SessionEntry.MessageEntry) redBranch.get(0)).message().plainText().contains("[REDACTED"));
            assertEquals("Cannot process SSN", ((SessionEntry.MessageEntry) redBranch.get(1)).message().plainText());

            TurnRecord tOmit = durable.submit(ALICE, TurnSubmission.text("s-gr-omit", "OMIT_ME"));
            durable.processNextTurnOnce();
            TurnRecord doneOmit = durable.getTurn(ALICE, tOmit.turnId()).orElseThrow();
            assertEquals(TurnStatus.COMPLETED, doneOmit.status());
            assertEquals(RunTerminationReason.GUARDRAIL_BLOCKED, doneOmit.terminationReason());
            assertTrue(h.sessionStore.getActiveBranch("s-gr-omit").isEmpty(),
                    "HistoryPolicy.OMIT must persist zero entries");
        }
    }

    @Test
    void endsTurnOnSuccessRecoversCleanlyWithoutExtraLlmCall() {
        DurableHarness h = new DurableHarness();
        AtomicInteger llmCalls = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            assertEquals(1, llmCalls.incrementAndGet(), "endsTurnOnSuccess must NOT trigger a 2nd LLM call");
            return new ChatResponse(
                    new Message.AssistantMessage(
                            List.of(new ContentBlock.ToolCallBlock("c1", "present_cards", "{}")),
                            StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                    StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
        };
        AgentTool presentCards = new AgentTool() {
            @Override public ToolSpec spec() { return new ToolSpec("present_cards", "present", emptySchema()); }
            @Override public boolean readOnly() { return true; }
            @Override public boolean endsTurnOnSuccess() { return true; }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) { return ToolResult.ok("shown"); }
        };

        AtomicBoolean crashBeforeToolRouting = new AtomicBoolean(true);
        TurnStore crashingStore = new InterceptingTurnStore(h.turnStore) {
            @Override
            public TurnRecord updateCheckpoint(String turnId, DurableOwnership ownership,
                                               ContinuationCheckpoint cp, Instant nowOverride) {
                TurnRecord saved = super.updateCheckpoint(turnId, ownership, cp, nowOverride);
                if (cp.phase() == ContinuationPhase.ROUTE_AFTER_TOOLS_PENDING && crashBeforeToolRouting.compareAndSet(true, false)) {
                    throw new DurableInfrastructureException("Crash at ROUTE_AFTER_TOOLS_PENDING before endsTurnOnSuccess eval");
                }
                return saved;
            }
        };

        try (AgentRuntime runtime = AgentRuntime.builder()
                .instanceId("pod-end").provider(provider).model(MODEL)
                .tools(presentCards).permissionPolicy(PermissionPolicy.allowAll())
                .sessionStore(h.sessionStore).leaseManager(h.leaseManager).controlPlane(h.controlPlane)
                .turnStore(crashingStore).toolExecutionJournal(h.journal).approvalStore(h.approvalStore)
                .build();
             DurableTurnRuntime durable = DurableTurnRuntime.builder(runtime)
                     .autoStart(false).clock(h.clock).baseRetryBackoff(Duration.ZERO).build()) {

            TurnRecord t = durable.submit(ALICE, TurnSubmission.text("s-end", "show products"));
            durable.processNextTurnOnce();
            durable.processNextTurnOnce();
            TurnRecord done = durable.getTurn(ALICE, t.turnId()).orElseThrow();
            assertEquals(TurnStatus.COMPLETED, done.status());
            assertEquals(1, llmCalls.get());
        }
    }

    @Test
    void crashAfterFirstSearchCommitRestoresActivationAndContinuesBatch() {
        DurableHarness h = new DurableHarness();
        AtomicInteger commits = new AtomicInteger();
        List<List<String>> declarations = new CopyOnWriteArrayList<>();
        LlmProvider provider = (request, signal, sink) -> {
            declarations.add(request.tools().stream().map(ToolSpec::name).toList());
            if (declarations.size() == 1) {
                return new ChatResponse(new Message.AssistantMessage(List.of(
                        new ContentBlock.ToolCallBlock("s1", "search_tools", "{\"names\":[\"orders\"]}"),
                        new ContentBlock.ToolCallBlock("s2", "search_tools", "{\"names\":[\"returns\"]}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()), StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("done"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };
        ToolExecutionJournal crashingJournal = new InterceptingJournal(h.journal) {
            @Override
            public JournalCommitResult recordFinishedAtomic(String sessionId, DurableOwnership ownership,
                                                            ToolInvocationId invocationId, int stepIndex,
                                                            String toolName, String approvalId,
                                                            String effectiveArgumentsJson, String effectiveArgsDigest,
                                                            ToolRecoveryPolicy recoveryPolicySnapshot,
                                                            JournalEntryStatus terminalStatus,
                                                            JournalResultPayload resultPayload,
                                                            HandoffCommitSpec handoffSpec, Instant nowOverride) {
                JournalCommitResult res = super.recordFinishedAtomic(sessionId, ownership, invocationId, stepIndex,
                        toolName, approvalId, effectiveArgumentsJson, effectiveArgsDigest,
                        recoveryPolicySnapshot, terminalStatus, resultPayload, handoffSpec, nowOverride);
                if (commits.incrementAndGet() == 1) {
                    throw new DurableInfrastructureException("Crash right after first search commit");
                }
                return res;
            }
        };

        var discovery = ToolDiscoveryConfig.builder()
                .classifier(t -> ToolDiscoveryConfig.Exposure.deferred("sales")).build();
        try (AgentRuntime runtime = AgentRuntime.builder().provider(provider).model(MODEL)
                .toolDiscovery(discovery).permissionPolicy(PermissionPolicy.allowAll())
                .tools(tool("orders", ToolExecutionMode.SEQUENTIAL, true, ToolRecoveryPolicy.AUTO_RETRY,
                                (ctx, args) -> fail("Search must not execute orders")),
                        tool("returns", ToolExecutionMode.SEQUENTIAL, true, ToolRecoveryPolicy.AUTO_RETRY,
                                (ctx, args) -> fail("Search must not execute returns")))
                .sessionStore(h.sessionStore).leaseManager(h.leaseManager).controlPlane(h.controlPlane)
                .turnStore(h.turnStore).toolExecutionJournal(crashingJournal).approvalStore(h.approvalStore)
                .build();
             DurableTurnRuntime worker = DurableTurnRuntime.builder(runtime)
                     .autoStart(false).clock(h.clock).baseRetryBackoff(Duration.ZERO).build()) {
            var turn = worker.submit(ALICE, TurnSubmission.text("search-crash", "go"));
            assertTrue(worker.processNextTurnOnce());
            assertEquals(1, commits.get());
            assertEquals(1, declarations.size());
            assertTrue(worker.processNextTurnOnce());
            assertEquals(TurnStatus.COMPLETED, worker.getTurn(ALICE, turn.turnId()).orElseThrow().status());
            assertEquals(2, commits.get());
            assertEquals(2, h.sessionStore.getActiveBranch("search-crash").stream()
                    .filter(SessionEntry.StatePatchEntry.class::isInstance).count());
            assertEquals(List.of(List.of("search_tools"), List.of("search_tools", "orders", "returns")), declarations);
        }
    }

    @Test
    void midBatchHandoffToolCommitsAtomicallyAndRecoversIntoTargetProfile() {
        DurableHarness h = new DurableHarness();
        AtomicInteger llmStep = new AtomicInteger();
        AtomicInteger skippedToolExecs = new AtomicInteger();
        AtomicReference<String> step2SystemPrompt = new AtomicReference<>();

        LlmProvider provider = (req, sig, onEvent) -> {
            int s = llmStep.incrementAndGet();
            if (s == 1) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(
                                        new ContentBlock.ToolCallBlock("h1", "transfer_to_billing", "{\"reason\":\"invoice\"}"),
                                        new ContentBlock.ToolCallBlock("s2", "never_run", "{}")
                                ),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            step2SystemPrompt.set(req.systemPrompt());
            return new ChatResponse(Message.AssistantMessage.text("billing-handled"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AgentTool neverRun = tool("never_run", ToolExecutionMode.SEQUENTIAL, true, ToolRecoveryPolicy.AUTO_RETRY,
                (ctx, args) -> {
                    skippedToolExecs.incrementAndGet();
                    return ToolResult.ok("should not run");
                });

        AgentProfile triage = AgentProfile.builder("triage")
                .displayName("Triage").description("Triage agent").systemPrompt("SYS:TRIAGE")
                .handoffTarget("billing").build();
        AgentProfile billing = AgentProfile.builder("billing")
                .displayName("Billing").description("Billing specialist").systemPrompt("SYS:BILLING").build();

        // Crash right after HandoffTool recordFinishedAtomic commits (before ToolMessage append)
        AtomicBoolean crashAfterHandoff = new AtomicBoolean(true);
        ToolExecutionJournal crashingJournal = new InterceptingJournal(h.journal) {
            @Override
            public JournalCommitResult recordFinishedAtomic(String sessionId, DurableOwnership ownership,
                                                            ToolInvocationId invocationId, int stepIndex,
                                                            String toolName, String approvalId,
                                                            String effectiveArgumentsJson, String effectiveArgsDigest,
                                                            ToolRecoveryPolicy recoveryPolicySnapshot,
                                                            JournalEntryStatus terminalStatus,
                                                            JournalResultPayload resultPayload,
                                                            HandoffCommitSpec handoffSpec, Instant nowOverride) {
                JournalCommitResult res = super.recordFinishedAtomic(sessionId, ownership, invocationId, stepIndex,
                        toolName, approvalId, effectiveArgumentsJson, effectiveArgsDigest,
                        recoveryPolicySnapshot, terminalStatus, resultPayload, handoffSpec, nowOverride);
                if (handoffSpec != null && crashAfterHandoff.compareAndSet(true, false)) {
                    throw new DurableInfrastructureException("Crash right after atomic HandoffTool commit");
                }
                return res;
            }
        };

        try (AgentRuntime runtime = AgentRuntime.builder()
                .instanceId("pod-ho").provider(provider).model(MODEL)
                .tools(neverRun).permissionPolicy(PermissionPolicy.allowAll())
                .profile(triage).profile(billing).defaultProfileId("triage")
                .sessionStore(h.sessionStore).leaseManager(h.leaseManager).controlPlane(h.controlPlane)
                .turnStore(h.turnStore).toolExecutionJournal(crashingJournal).approvalStore(h.approvalStore)
                .build();
             DurableTurnRuntime durable = DurableTurnRuntime.builder(runtime)
                     .autoStart(false).clock(h.clock).baseRetryBackoff(Duration.ZERO).build()) {

            TurnRecord t = durable.submit(ALICE, TurnSubmission.text("s-ho", "help with invoice"));
            durable.processNextTurnOnce(); // crashes right after HandoffTool atomic commit
            durable.processNextTurnOnce(); // recovers cleanly with remaining tool SKIPPED and runs billing profile

            TurnRecord done = durable.getTurn(ALICE, t.turnId()).orElseThrow();
            assertEquals(TurnStatus.COMPLETED, done.status());
            assertEquals("billing-handled", done.finalOutputText());
            assertEquals(0, skippedToolExecs.get(), "Remaining tool after HandoffTool must NEVER execute");
            assertEquals("SYS:BILLING", step2SystemPrompt.get());
            assertEquals("billing", done.checkpoint().activeProfileId());
        }
    }

    @Test
    void externalBridgeRetriesPremarkedLastStepAfterLostAckAndReplaysTerminalWithoutAnotherLease() {
        DurableHarness h = new DurableHarness();
        Instant now = h.clock.instant();
        String id = h.turnStore.submit(ALICE, TurnSubmission.text("external", "hello"), TurnQuotas.DEFAULT, now).turnId();
        List<TurnRecord> notifications = new ArrayList<>();
        List<AgentEvent> events = new ArrayList<>();
        List<String> prompts = new ArrayList<>();
        LlmProvider provider = (request, signal, sink) -> {
            prompts.add(request.messages().get(0).plainText());
            return new ChatResponse(Message.AssistantMessage.text("answer"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };
        TurnStore lostAck = new InterceptingTurnStore(h.turnStore) {
            @Override
            public TurnRecord updateCheckpoint(String key, DurableOwnership owner, ContinuationCheckpoint cp, Instant time) {
                super.updateCheckpoint(key, owner, cp, time);
                throw new DurableInfrastructureException("lost acknowledgement");
            }
        };
        try (var runtime = h.newRuntime("external", provider, List.of(), PermissionPolicy.allowAll(),
                     ApprovalMode.SUSPEND, b -> b.maxStepsPerTurn(1));
             var claim = h.turnStore.claimNextRunnable("caller", Duration.ofMinutes(1), now).orElseThrow()) {
            var bridge = DurableExecutionBridge.forRuntime(runtime);
            var retry = bridge.executeTurn(new DurableExecutionBridge.ExecutionRequest(claim.turn(), claim.ownership(),
                    ALICE, null, lostAck, h.journal, h.approvalStore, null, null, null, h.clock::instant,
                    events::add, notifications::add));
            assertEquals(DurableExecutionBridge.OutcomeKind.FAILED_TRANSIENT, retry.kind());
            assertEquals(h.turnStore.getTurn(id).orElseThrow().checkpoint(), retry.checkpoint());
            assertEquals(ContinuationPhase.CALL_MODEL_PENDING, retry.checkpoint().phase());
            assertEquals(0, retry.checkpoint().stepInTurn());
            assertEquals(h.sessionStore.getActiveBranch("external").get(0).id(), retry.checkpoint().lastCommittedEntryId());
            assertTrue(notifications.isEmpty());
            assertTrue(prompts.isEmpty());

            var marked = h.turnStore.updateCheckpoint(id, claim.ownership(),
                    retry.checkpoint().toBuilder().activeStepInProgress(true).build(), now);
            h.controlPlane.publish(new RunControlPlane.Command.Steer("stale", "external", "wrong turn", ALICE.id(),
                    now, id, "previous-incarnation"));
            var result = bridge.executeTurn(new DurableExecutionBridge.ExecutionRequest(marked, claim.ownership(),
                    ALICE, null, h.turnStore, h.journal, h.approvalStore, null, null, null, h.clock::instant,
                    events::add, notifications::add));
            assertEquals(DurableExecutionBridge.OutcomeKind.COMPLETED, result.kind());
            assertEquals(RunTerminationReason.COMPLETED, result.terminationReason());
            assertEquals("answer", result.finalOutputText());
            assertEquals(1, result.checkpoint().stepInTurn());
            assertEquals(1, result.checkpoint().totalSteps());
            assertFalse(result.checkpoint().activeStepInProgress());
            assertEquals(List.of(h.turnStore.getTurn(id).orElseThrow()), notifications);
            assertEquals(ContinuationPhase.FINALIZATION_PENDING, notifications.get(0).continuationPhase());
            assertEquals(TurnStatus.RUNNING, notifications.get(0).status());
            assertEquals(claim.ownership().leaseFencingToken(), notifications.get(0).leaseFencingToken());
            assertEquals(1, h.controlPlane.claimSteerInFlight("external", id, "previous-incarnation", 1).size());

            var terminal = h.turnStore.markTerminal(id, claim.ownership(), TurnStatus.COMPLETED, result.checkpoint(),
                    result.terminationReason(), result.finalOutputText(), null, null, now);
            var replay = bridge.executeTurn(new DurableExecutionBridge.ExecutionRequest(terminal, claim.ownership(),
                    ALICE, null, h.turnStore, h.journal, h.approvalStore, null, null, null, h.clock::instant,
                    events::add, notifications::add));
            assertEquals(result, replay);
            assertEquals(1, events.stream().filter(AgentEvent.RunFinished.class::isInstance).count());
            assertEquals(1, notifications.size());
            assertEquals(List.of("hello"), prompts);
            assertEquals(2, h.sessionStore.getActiveBranch("external").size());
            assertTrue(h.turnStore.findActiveTurn("external").isEmpty());
        }
    }

    @Test
    void approvalFromAnotherTurnCannotAuthorizePendingToolOnBridgeRecovery() {
        DurableHarness h = new DurableHarness();
        Instant now = h.clock.instant();
        String id = h.turnStore.submit(ALICE, TurnSubmission.text("approve", "edit"), TurnQuotas.DEFAULT, now).turnId();
        AtomicInteger calls = new AtomicInteger();
        AgentTool edit = tool("edit", ToolExecutionMode.SEQUENTIAL, false, ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION,
                (ctx, args) -> ToolResult.ok("edit " + calls.incrementAndGet()));
        LlmProvider provider = (req, signal, sink) -> {
            var message = new Message.AssistantMessage(List.of(new ContentBlock.ToolCallBlock("c", "edit", "{}")),
                    StopReason.TOOL_USE, TokenUsage.ZERO, Map.of());
            return new ChatResponse(message, StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
        };
        try (var runtime = h.newRuntime("bridge", provider, List.of(edit),
                     PermissionPolicy.failClosed().requireApproval("edit").build(), ApprovalMode.SUSPEND,
                     b -> b.maxStepsPerTurn(1));
             var claim = h.turnStore.claimNextRunnable("caller", Duration.ofMinutes(1), now).orElseThrow()) {
            var bridge = DurableExecutionBridge.forRuntime(runtime);
            Function<TurnRecord, DurableExecutionBridge.ExecutionOutcome> execute = turn -> bridge.executeTurn(
                    new DurableExecutionBridge.ExecutionRequest(turn, claim.ownership(), ALICE, null, h.turnStore,
                            h.journal, h.approvalStore, null, null, null, h.clock::instant, null, null));
            var paused = execute.apply(claim.turn());
            assertEquals(DurableExecutionBridge.OutcomeKind.SUSPENDED_WAITING_APPROVAL, paused.kind());
            String approvalId = paused.pendingApproval().approvalId();
            var pending = h.turnStore.updateCheckpoint(id, claim.ownership(), paused.checkpoint(), now);
            h.approvalStore.recordDecision(DurableApprovalRecord.fromDecision(approvalId, "approve", "other-turn",
                    ApprovalDecision.approveOnce(), ALICE.id(), null, now));
            var recovered = execute.apply(pending);
            assertEquals(DurableExecutionBridge.OutcomeKind.SUSPENDED_WAITING_APPROVAL, recovered.kind());
            assertEquals(paused.checkpoint(), recovered.checkpoint());
            assertEquals(0, calls.get());
            assertTrue(h.journal.listByTurn(id).isEmpty());
            assertEquals(3, h.sessionStore.getActiveBranch("approve").size());
        }
    }

    @ParameterizedTest
    @EnumSource(ContinuationPhase.class)
    void bridgeResumesEachSavedPhaseWithoutRepeatingCommittedWork(ContinuationPhase phase) {
        DurableHarness h = new DurableHarness();
        Instant now = h.clock.instant();
        String session = "resume";
        String id = h.turnStore.submit(ALICE, TurnSubmission.text(session, "run"), TurnQuotas.DEFAULT, now).turnId();
        AtomicInteger models = new AtomicInteger();
        AtomicInteger tools = new AtomicInteger();
        boolean approval = phase == ContinuationPhase.APPROVAL_PENDING || phase == ContinuationPhase.APPROVAL_DECISION_READY;
        boolean cleanup = phase == ContinuationPhase.CANCEL_CLEANUP_PENDING || phase == ContinuationPhase.FAILURE_CLEANUP_PENDING;
        PermissionPolicy policy = approval ? PermissionPolicy.failClosed().requireApproval("edit").build()
                : PermissionPolicy.allowAll();
        AgentTool edit = tool("edit", ToolExecutionMode.SEQUENTIAL, false, ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION,
                (ctx, args) -> {
                    tools.incrementAndGet();
                    if (phase == ContinuationPhase.UNKNOWN_EFFECT_PENDING) {
                        throw new DurableInfrastructureException("lost after dispatch");
                    }
                    return ToolResult.ok("done");
                });
        LlmProvider provider = (request, signal, events) -> {
            if (models.incrementAndGet() == 1) {
                var call = new ContentBlock.ToolCallBlock("call", "edit", "{}");
                var msg = new Message.AssistantMessage(List.of(call), StopReason.TOOL_USE, TokenUsage.ZERO, Map.of());
                return new ChatResponse(msg, StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("answer"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };
        try (var runtime = h.newRuntime("bridge", provider, List.of(edit), policy, ApprovalMode.SUSPEND, null);
             var claim = h.turnStore.claimNextRunnable("caller", Duration.ofMinutes(1), now).orElseThrow()) {
            var bridge = DurableExecutionBridge.forRuntime(runtime);
            var owner = claim.ownership();
            var stopAt = cleanup ? ContinuationPhase.EXECUTE_TOOLS_PENDING : phase;
            TurnRecord saved = claim.turn();
            if (phase != ContinuationPhase.PROCESS_INPUT_PENDING) {
                var first = bridge.executeTurn(new DurableExecutionBridge.ExecutionRequest(saved, owner, ALICE, null,
                        h.turnStore, h.journal, h.approvalStore, null, null, null, h.clock::instant, null, record -> {
                            if (record.continuationPhase() == stopAt) {
                                throw new DurableInfrastructureException("interrupted after checkpoint");
                            }
                        }));
                if (approval) {
                    assertEquals(DurableExecutionBridge.OutcomeKind.SUSPENDED_WAITING_APPROVAL, first.kind());
                    String approvalId = first.pendingApproval().approvalId();
                    h.approvalStore.recordDecision(DurableApprovalRecord.fromDecision(approvalId, session, id,
                            ApprovalDecision.approveOnce(), ALICE.id(), null, now));
                    saved = h.turnStore.updateCheckpoint(id, owner, first.checkpoint().toBuilder().phase(phase).build(), now);
                } else if (phase == ContinuationPhase.TERMINAL) {
                    assertEquals(DurableExecutionBridge.OutcomeKind.COMPLETED, first.kind());
                    saved = h.turnStore.markTerminal(id, owner, TurnStatus.COMPLETED, first.checkpoint(),
                            first.terminationReason(), first.finalOutputText(), null, null, now);
                } else {
                    assertEquals(DurableExecutionBridge.OutcomeKind.FAILED_TRANSIENT, first.kind());
                    saved = h.turnStore.getTurn(id).orElseThrow();
                    assertEquals(saved.checkpoint(), first.checkpoint());
                    if (cleanup) {
                        saved = h.turnStore.updateCheckpoint(id, owner, first.checkpoint().toBuilder().phase(phase).build(), now);
                    } else if (phase == ContinuationPhase.UNKNOWN_EFFECT_PENDING) {
                        var pause = bridge.executeTurn(new DurableExecutionBridge.ExecutionRequest(saved, owner, ALICE,
                                null, h.turnStore, h.journal, h.approvalStore, null, null, null, h.clock::instant, null, null));
                        assertEquals(DurableExecutionBridge.OutcomeKind.SUSPENDED_UNKNOWN_EFFECT, pause.kind());
                        saved = h.turnStore.updateCheckpoint(id, owner, pause.checkpoint(), now);
                    }
                }
            }
            assertEquals(phase, saved.continuationPhase());
            var resumed = bridge.executeTurn(new DurableExecutionBridge.ExecutionRequest(saved, owner, ALICE, null,
                    h.turnStore, h.journal, h.approvalStore, null, null, null, h.clock::instant, null, null));
            var history = h.sessionStore.getActiveBranch(session);
            var rows = h.journal.listByTurn(id);
            assertEquals(cleanup ? 0 : 1, tools.get());
            assertEquals(cleanup ? 0 : 1, rows.size());
            if (phase == ContinuationPhase.UNKNOWN_EFFECT_PENDING) {
                assertEquals(DurableExecutionBridge.OutcomeKind.SUSPENDED_UNKNOWN_EFFECT, resumed.kind());
                assertEquals(saved.checkpoint(), resumed.checkpoint());
                assertEquals(JournalEntryStatus.UNKNOWN, rows.get(0).status());
                assertEquals(1, models.get());
                assertEquals(2, history.size());
                assertEquals(owner, h.turnStore.getTurn(id).orElseThrow().ownership().orElseThrow());
                return;
            }
            assertEquals(ContinuationPhase.TERMINAL, resumed.checkpoint().phase());
            assertEquals(cleanup ? 1 : 2, models.get());
            assertEquals(models.get(), resumed.checkpoint().totalSteps());
            assertEquals(history.get(history.size() - 1).id(), resumed.checkpoint().lastCommittedEntryId());
            assertEquals(1, history.stream().filter(e -> e instanceof SessionEntry.MessageEntry m
                    && m.message() instanceof Message.ToolMessage).count());
            if (cleanup) {
                assertEquals(phase == ContinuationPhase.CANCEL_CLEANUP_PENDING
                        ? DurableExecutionBridge.OutcomeKind.CANCELLED : DurableExecutionBridge.OutcomeKind.FAILED_PERMANENT,
                        resumed.kind());
                assertEquals("CLEANUP_TOOL_BATCH", ((SessionEntry.MessageEntry) history.get(2)).message()
                        .metadata().get("openhusky.durable.kind"));
            } else {
                assertEquals(DurableExecutionBridge.OutcomeKind.COMPLETED, resumed.kind());
                assertEquals("answer", resumed.finalOutputText());
                assertEquals(JournalEntryStatus.COMPLETED, rows.get(0).status());
            }
        }
    }

    @Test
    void committedCheckpointsCoverEveryPhaseAndPreserveWriteOrder() {
        DurableHarness h = new DurableHarness();
        List<ContinuationCheckpoint> saved = new ArrayList<>();
        List<String> order = new CopyOnWriteArrayList<>();
        TurnStore recording = new InterceptingTurnStore(h.turnStore) {
            @Override
            public TurnRecord updateCheckpoint(String id, DurableOwnership owner, ContinuationCheckpoint cp, Instant now) {
                TurnRecord committed = super.updateCheckpoint(id, owner, cp, now);
                saved.add(committed.checkpoint());
                order.add(committed.continuationPhase().name());
                return committed;
            }
        };
        AgentTool edit = tool("edit", ToolExecutionMode.SEQUENTIAL, false,
                ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION, (ctx, args) -> {
                    var row = h.journal.listByTurn(ctx.runId()).get(0);
                    order.add(row.status().name());
                    return ToolResult.okWithState("edited", "app", Collections.singletonMap("old", null));
                });
        AgentTool uncertain = tool("uncertain", ToolExecutionMode.SEQUENTIAL, false,
                ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION, (ctx, args) -> {
                    throw new DurableInfrastructureException("lost after dispatch");
                });
        LlmProvider provider = (req, signal, events) -> {
            if (req.messages().size() > 1) {
                return new ChatResponse(Message.AssistantMessage.text("done"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
            }
            String name = req.messages().get(0).plainText();
            if (name.equals("failure")) throw new IllegalArgumentException("permanent failure");
            var calls = List.<ContentBlock>of(new ContentBlock.ToolCallBlock("id", name, "{}"));
            return new ChatResponse(new Message.AssistantMessage(calls, StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                    StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
        };
        var policy = PermissionPolicy.failClosed().requireApproval("edit").allow("uncertain").build();
        try (var runtime = h.newRuntime("snapshots", provider, List.of(edit, uncertain), policy, ApprovalMode.SUSPEND,
                b -> b.turnStore(recording));
             var worker = DurableTurnRuntime.builder(runtime).clock(h.clock).autoStart(false)
                     .baseRetryBackoff(Duration.ZERO).build()) {
            TurnRecord initial = worker.submit(ALICE, TurnSubmission.text("edit", "edit"));
            saved.add(initial.checkpoint());
            assertEquals("PROCESS_INPUT_PENDING", initial.continuationPhase().name());
            assertTrue(worker.processNextTurnOnce());
            var pending = h.turnStore.getTurn(initial.turnId()).orElseThrow().checkpoint();
            saved.add(pending);
            assertEquals(ContinuationPhase.APPROVAL_PENDING, pending.phase());
            var ready = worker.resumeApproval(ALICE, initial.turnId(), pending.activeApprovalId(),
                    ApprovalDecision.approveOnceWithModifiedArgs(Map.of("value", 1)));
            saved.add(ready.checkpoint());
            assertEquals(ContinuationPhase.APPROVAL_DECISION_READY, ready.continuationPhase());
            assertTrue(worker.processNextTurnOnce());
            var completed = h.turnStore.getTurn(initial.turnId()).orElseThrow();
            saved.add(completed.checkpoint());
            assertEquals(TurnStatus.COMPLETED, completed.status());
            assertEquals(List.of("CALL_MODEL_PENDING", "EXECUTE_TOOLS_PENDING", "DISPATCHED", "EXECUTE_TOOLS_PENDING",
                    "ROUTE_AFTER_TOOLS_PENDING", "CALL_MODEL_PENDING", "FINALIZATION_PENDING"), order);
            var decision = h.approvalStore.getDecision("edit", pending.activeApprovalId()).orElseThrow();
            assertEquals("{\"value\":1}", decision.modifiedArgumentsJson());
            assertNotNull(decision.appliedEntryId());
            var row = h.journal.listByTurn(initial.turnId()).get(0);
            assertEquals(JournalEntryStatus.COMPLETED, row.status());
            var payload = DurableJsonCodec.decodeJournalResult(DurableJsonCodec.encodeJournalResult(row.resultPayload()));
            assertEquals(Collections.singletonMap("old", null), payload.stateDelta());
            var branch = h.sessionStore.getActiveBranch("edit");
            var post = saved.stream().filter(cp -> cp.phase() == ContinuationPhase.ROUTE_AFTER_TOOLS_PENDING).findFirst().orElseThrow();
            var batch = branch.stream().filter(e -> e.id().equals(post.lastCommittedEntryId())).findFirst().orElseThrow();
            assertEquals("TOOL_BATCH", assertInstanceOf(SessionEntry.MessageEntry.class, batch).message()
                    .metadata().get("openhusky.durable.kind"));

            String lost = worker.submit(ALICE, TurnSubmission.text("lost", "uncertain")).turnId();
            assertTrue(worker.processNextTurnOnce());
            assertTrue(worker.processNextTurnOnce());
            saved.add(h.turnStore.getTurn(lost).orElseThrow().checkpoint());
            assertEquals(JournalEntryStatus.UNKNOWN, h.journal.listByTurn(lost).get(0).status());
            saved.add(worker.cancelTurn(ALICE, lost, "cancel").checkpoint());
            assertTrue(worker.processNextTurnOnce());
            assertEquals(TurnStatus.CANCELLED, h.turnStore.getTurn(lost).orElseThrow().status());

            String failed = worker.submit(ALICE, TurnSubmission.text("failed", "failure")).turnId();
            assertTrue(worker.processNextTurnOnce());
            assertEquals(TurnStatus.FAILED, h.turnStore.getTurn(failed).orElseThrow().status());
            assertEquals(EnumSet.allOf(ContinuationPhase.class),
                    EnumSet.copyOf(saved.stream().map(ContinuationCheckpoint::phase).toList()));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void crashAfterHandoffToolBatchAppendRecoversProfileBeforeToolRoutingCheckpoint(boolean stripToolDetails) {
        DurableHarness h = new DurableHarness();
        List<ContinuationCheckpoint> routingCheckpoints = new ArrayList<>();
        TurnStore store = new InterceptingTurnStore(h.turnStore) {
            @Override
            public TurnRecord updateCheckpoint(String id, DurableOwnership owner, ContinuationCheckpoint cp, Instant now) {
                if (cp.phase() == ContinuationPhase.ROUTE_AFTER_TOOLS_PENDING) {
                    routingCheckpoints.add(cp);
                    if (routingCheckpoints.size() == 1) {
                        throw new DurableInfrastructureException("W4 after handoff TOOL_BATCH append");
                    }
                }
                return super.updateCheckpoint(id, owner, cp, now);
            }
        };
        List<String> prompts = new ArrayList<>();
        LlmProvider provider = (request, signal, events) -> {
            prompts.add(request.systemPrompt());
            if (prompts.size() == 1) {
                var call = new ContentBlock.ToolCallBlock("h", "transfer_to_billing", "{}");
                var message = new Message.AssistantMessage(List.of(call), StopReason.TOOL_USE, TokenUsage.ZERO, Map.of());
                return new ChatResponse(message, StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("done"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };
        try (AgentRuntime runtime = h.newRuntime("pod-w4", provider, List.of(), PermissionPolicy.allowAll(),
                ApprovalMode.SUSPEND, b -> {
                    b.turnStore(store)
                            .profile(AgentProfile.builder("triage").description("agent").systemPrompt("TRIAGE").handoffTarget("billing").build())
                            .profile(AgentProfile.builder("billing").description("agent").systemPrompt("BILLING").build())
                            .defaultProfileId("triage");
                    if (stripToolDetails) {
                        b.toolInterceptor((invocation, chain) -> {
                            ToolResult res = chain.proceed(invocation);
                            return new ToolResult(res.content(), res.isError(), res.stateNamespace(), res.stateDelta(), Map.of());
                        });
                    }
                    return b;
                });
             DurableTurnRuntime durable = DurableTurnRuntime.builder(runtime)
                     .autoStart(false).clock(h.clock).baseRetryBackoff(Duration.ZERO).build()) {
            String id = durable.submit(ALICE, TurnSubmission.text("s-w4", "invoice")).turnId();
            assertTrue(durable.processNextTurnOnce());
            TurnRecord retry = durable.getTurn(ALICE, id).orElseThrow();
            assertEquals(TurnStatus.QUEUED, retry.status());
            assertEquals(ContinuationPhase.EXECUTE_TOOLS_PENDING, retry.checkpoint().phase());
            assertEquals(1, retry.checkpoint().totalSteps());
            assertEquals(0, retry.checkpoint().handoffCount());
            assertEquals(retry.checkpoint().activeAssistantEntryId(), retry.checkpoint().lastCommittedEntryId());
            List<SessionEntry> before = h.sessionStore.getActiveBranch("s-w4");
            var batch = assertInstanceOf(SessionEntry.MessageEntry.class, before.get(before.size() - 1));
            assertEquals("TOOL_BATCH", assertInstanceOf(Message.ToolMessage.class, batch.message()).metadata()
                    .get("openhusky.durable.kind"));
            assertEquals(1, before.stream().filter(SessionEntry.ProfileChangeEntry.class::isInstance).count());
            var rows = h.journal.listByTurn(id);
            assertEquals(1, rows.size());
            assertEquals(JournalEntryStatus.COMPLETED, rows.get(0).status());

            assertTrue(durable.processNextTurnOnce());
            TurnRecord done = durable.getTurn(ALICE, id).orElseThrow();
            assertEquals(2, routingCheckpoints.size());
            assertEquals(batch.id(), routingCheckpoints.get(1).lastCommittedEntryId());
            assertEquals("billing", routingCheckpoints.get(1).activeHandoffTargetProfileId());
            assertEquals("billing", routingCheckpoints.get(1).activeProfileId());
            assertEquals(1, routingCheckpoints.get(1).handoffCount());
            assertEquals(List.of("TRIAGE", "BILLING"), prompts);
            assertEquals(TurnStatus.COMPLETED, done.status());
            assertEquals(ContinuationPhase.TERMINAL, done.checkpoint().phase());
            assertEquals(2, done.checkpoint().totalSteps());
            assertEquals(1, done.checkpoint().handoffCount());
            assertEquals("billing", done.checkpoint().activeProfileId());
            assertEquals(rows, h.journal.listByTurn(id));
            List<SessionEntry> after = h.sessionStore.getActiveBranch("s-w4");
            assertEquals(before.size() + 1, after.size());
            assertEquals(before, after.subList(0, before.size()));
            assertTrue(done.executionGeneration() > retry.executionGeneration());
            assertNull(done.ownerInstanceId());
            assertTrue(h.turnStore.findActiveTurn("s-w4").isEmpty());
        }
    }

    @Test
    void innermostToolInterceptorWriteAheadCapturesTransformedArgsAndInfraExceptionEscapesUnwrapped() {
        DurableHarness h = new DurableHarness();
        AtomicInteger llmStep = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            if (llmStep.incrementAndGet() == 1) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(
                                        new ContentBlock.ToolCallBlock("p1", "par_tool_a", "{\"x\":1}"),
                                        new ContentBlock.ToolCallBlock("p2", "par_tool_b", "{\"x\":2}")
                                ),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("interceptor-ok"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        // ToolInterceptor rewrites arguments before terminal delegate
        ToolInterceptor rewriter = (inv, next) -> {
            Map<String, Object> modified = new java.util.LinkedHashMap<>(inv.arguments());
            modified.put("injectedByInterceptor", "yes");
            return next.proceed(inv.withArguments(modified));
        };

        AgentTool parA = tool("par_tool_a", ToolExecutionMode.PARALLEL_SAFE, false, ToolRecoveryPolicy.AUTO_RETRY,
                (ctx, args) -> ToolResult.ok("a:" + args.get("injectedByInterceptor")));
        AgentTool parB = tool("par_tool_b", ToolExecutionMode.PARALLEL_SAFE, false, ToolRecoveryPolicy.AUTO_RETRY,
                (ctx, args) -> ToolResult.ok("b:" + args.get("injectedByInterceptor")));

        // Inject DurableInfrastructureException on first recordDispatched in parallel batch -> MUST escape unwrapped!
        AtomicBoolean failDispatchedOnce = new AtomicBoolean(true);
        ToolExecutionJournal flakyJournal = new InterceptingJournal(h.journal) {
            @Override
            public JournalEntry recordDispatched(String sessionId, DurableOwnership ownership,
                                                 ToolInvocationId invocationId, int stepIndex, String toolName,
                                                 String approvalId, String effectiveArgumentsJson,
                                                 String effectiveArgsDigest, ToolRecoveryPolicy recoveryPolicySnapshot,
                                                 Instant nowOverride) {
                if (failDispatchedOnce.compareAndSet(true, false)) {
                    throw new DurableInfrastructureException("Transient DB error during parallel DISPATCHED");
                }
                return super.recordDispatched(sessionId, ownership, invocationId, stepIndex, toolName, approvalId,
                        effectiveArgumentsJson, effectiveArgsDigest, recoveryPolicySnapshot, nowOverride);
            }
        };

        try (AgentRuntime runtime = AgentRuntime.builder()
                .instanceId("pod-int").provider(provider).model(MODEL)
                .tools(parA, parB).toolInterceptor(rewriter).permissionPolicy(PermissionPolicy.allowAll())
                .sessionStore(h.sessionStore).leaseManager(h.leaseManager).controlPlane(h.controlPlane)
                .turnStore(h.turnStore).toolExecutionJournal(flakyJournal).approvalStore(h.approvalStore)
                .build();
             DurableTurnRuntime durable = DurableTurnRuntime.builder(runtime)
                     .autoStart(false).clock(h.clock).baseRetryBackoff(Duration.ZERO).build()) {

            TurnRecord t = durable.submit(ALICE, TurnSubmission.text("s-int", "run parallel"));
            durable.processNextTurnOnce(); // DurableInfrastructureException escapes -> turn requeued (NOT model error!)
            assertEquals(TurnStatus.QUEUED, durable.getTurn(ALICE, t.turnId()).orElseThrow().status());

            durable.processNextTurnOnce(); // Retry succeeds!
            TurnRecord done = durable.getTurn(ALICE, t.turnId()).orElseThrow();
            assertEquals(TurnStatus.COMPLETED, done.status());
            assertEquals("interceptor-ok", done.finalOutputText());

            // Verify journal persisted post-interceptor transformed arguments
            List<JournalEntry> entries = h.journal.listByTurn(t.turnId());
            assertEquals(2, entries.size());
            assertTrue(entries.stream().allMatch(e -> e.effectiveArgumentsJson().contains("injectedByInterceptor")));
        }
    }

    // =========================================================================
    // 6. Chained 2nd Approval, Approval-vs-Cancel Race & P0-3 Crash After Approved DISPATCHED
    // =========================================================================

    @Test
    void chainedSecondApprovalInSameBatchAndApprovalVsCancelRace() {
        DurableHarness h = new DurableHarness();
        AtomicInteger llmStep = new AtomicInteger();
        List<String> executed = new CopyOnWriteArrayList<>();

        LlmProvider provider = (req, sig, onEvent) -> {
            if (llmStep.incrementAndGet() == 1) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(
                                        new ContentBlock.ToolCallBlock("a1", "op_one", "{}"),
                                        new ContentBlock.ToolCallBlock("a2", "op_two", "{}")
                                ),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("both-approved"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };
        AgentTool op1 = tool("op_one", ToolExecutionMode.SEQUENTIAL, false, ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION,
                (ctx, args) -> { executed.add("op_one"); return ToolResult.ok("r1"); });
        AgentTool op2 = tool("op_two", ToolExecutionMode.SEQUENTIAL, false, ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION,
                (ctx, args) -> { executed.add("op_two"); return ToolResult.ok("r2"); });

        PermissionPolicy policy = PermissionPolicy.failClosed()
                .requireApproval("op_one")
                .requireApproval("op_two")
                .build();

        try (AgentRuntime runtime = h.newRuntime("pod-chain", provider, List.of(op1, op2), policy,
                ApprovalMode.SUSPEND, null);
             DurableTurnRuntime durable = DurableTurnRuntime.builder(runtime).autoStart(false).clock(h.clock).build()) {

            TurnRecord t = durable.submit(ALICE, TurnSubmission.text("s-chain", "do both"));
            durable.processNextTurnOnce(); // Suspends on approval 1
            TurnRecord susp1 = durable.getTurn(ALICE, t.turnId()).orElseThrow();
            assertEquals(TurnStatus.SUSPENDED_WAITING_APPROVAL, susp1.status());
            String appr1 = susp1.checkpoint().activeApprovalId();
            assertNotNull(appr1);

            durable.resumeApproval(ALICE, t.turnId(), appr1, ApprovalDecision.approveOnce());
            durable.processNextTurnOnce(); // Runs op_one, then suspends on approval 2!

            TurnRecord susp2 = durable.getTurn(ALICE, t.turnId()).orElseThrow();
            assertEquals(TurnStatus.SUSPENDED_WAITING_APPROVAL, susp2.status());
            String appr2 = susp2.checkpoint().activeApprovalId();
            assertNotNull(appr2);
            assertNotEquals(appr1, appr2);
            assertEquals(List.of("op_one"), executed);

            durable.resumeApproval(ALICE, t.turnId(), appr2, ApprovalDecision.approveOnce());
            durable.processNextTurnOnce(); // Runs op_two and completes!

            TurnRecord done = durable.getTurn(ALICE, t.turnId()).orElseThrow();
            assertEquals(TurnStatus.COMPLETED, done.status());
            assertEquals("both-approved", done.finalOutputText());
            assertEquals(List.of("op_one", "op_two"), executed);

            // Approval-vs-cancel race on second turn: cancel wins -> resumeApproval rejected with conflict!
            llmStep.set(0);
            TurnRecord t2 = durable.submit(ALICE, TurnSubmission.text("s-race", "do both"));
            durable.processNextTurnOnce();
            String raceAppr = durable.getTurn(ALICE, t2.turnId()).orElseThrow().checkpoint().activeApprovalId();

            durable.cancelTurn(ALICE, t2.turnId(), "user changed mind");
            assertThrows(DurableSessionConflictException.class,
                    () -> durable.resumeApproval(ALICE, t2.turnId(), raceAppr, ApprovalDecision.approveOnce()));
            durable.processNextTurnOnce();
            assertEquals(TurnStatus.CANCELLED, durable.getTurn(ALICE, t2.turnId()).orElseThrow().status());
        }
    }

    @Test
    void recoveringDispatchedControlledCallCannotRecreateSessionGrant() {
        DurableHarness h = new DurableHarness();
        Instant now = h.clock.instant();
        String session = "controlled-recovery";
        String id = h.turnStore.submit(ALICE, TurnSubmission.text(session, "edit"), TurnQuotas.DEFAULT, now).turnId();
        var policy = PermissionPolicy.failClosed().allow("edit")
                .argumentPolicy("edit", "edit-v1", r -> PermissionPolicy.Decision.REQUIRE_APPROVAL).build();
        var edit = tool("edit", ToolExecutionMode.SEQUENTIAL, false, ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION,
                (ctx, args) -> fail("already dispatched"));
        LlmProvider provider = (req, signal, events) -> {
            var call = new ContentBlock.ToolCallBlock("call", "edit", "{}");
            var msg = new Message.AssistantMessage(List.of(call), StopReason.TOOL_USE, TokenUsage.ZERO, Map.of());
            return new ChatResponse(msg, StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
        };
        try (var runtime = h.newRuntime("bridge", provider, List.of(edit), policy, ApprovalMode.SUSPEND, null);
             var claim = h.turnStore.claimNextRunnable("caller", Duration.ofMinutes(1), now).orElseThrow()) {
            var bridge = DurableExecutionBridge.forRuntime(runtime);
            var owner = claim.ownership();
            var first = bridge.executeTurn(new DurableExecutionBridge.ExecutionRequest(claim.turn(), owner, ALICE,
                    null, h.turnStore, h.journal, h.approvalStore, null, null, null, h.clock::instant, null, null));
            var approvalId = first.pendingApproval().approvalId();
            h.approvalStore.recordDecision(DurableApprovalRecord.fromDecision(approvalId, session, id,
                    ApprovalDecision.approveForSession(), ALICE.id(), policy.fingerprint(), now));
            var saved = h.turnStore.updateCheckpoint(id, owner, first.checkpoint().toBuilder()
                    .phase(ContinuationPhase.APPROVAL_DECISION_READY).build(), now);
            var invocation = new ToolInvocationId(id, saved.checkpoint().activeAssistantEntryId(), "call");
            h.journal.recordDispatched(session, owner, invocation, 1, "edit", approvalId, "{}",
                    ToolInvocationId.sha256LowerHex("{}"), ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION, now);
            var resumed = bridge.executeTurn(new DurableExecutionBridge.ExecutionRequest(saved, owner, ALICE,
                    null, h.turnStore, h.journal, h.approvalStore, null, null, null, h.clock::instant, null, null));
            assertEquals(DurableExecutionBridge.OutcomeKind.SUSPENDED_UNKNOWN_EFFECT, resumed.kind());
            assertTrue(h.sessionStore.getActiveBranch(session).stream().noneMatch(SessionEntry.ApprovalGrantEntry.class::isInstance));
        }
    }

    @Test
    void crashAfterApprovedMutatingToolDispatchedInApprovalDecisionReadyNeverReDispatches() {
        DurableHarness h = new DurableHarness();
        AtomicInteger llmStep = new AtomicInteger();
        AtomicInteger wireTransferExecs = new AtomicInteger();

        LlmProvider provider = (req, sig, onEvent) -> {
            if (llmStep.incrementAndGet() == 1) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("tx-1", "wire_transfer", "{\"amount\":1000}")),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("transfer-confirmed"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AtomicBoolean crashMidApprovedDispatch = new AtomicBoolean(true);
        AgentTool wireTransfer = tool("wire_transfer", ToolExecutionMode.SEQUENTIAL, false,
                ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION,
                (ctx, args) -> {
                    wireTransferExecs.incrementAndGet();
                    if (crashMidApprovedDispatch.compareAndSet(true, false)) {
                        // Crash right after DISPATCHED was written inside APPROVAL_DECISION_READY!
                        throw new DurableInfrastructureException("Pod crashed after wire_transfer left JVM");
                    }
                    return ToolResult.ok("transferred");
                });

        PermissionPolicy policy = PermissionPolicy.failClosed().requireApproval("wire_transfer").build();
        try (AgentRuntime runtime = h.newRuntime("pod-p03", provider, List.of(wireTransfer), policy,
                ApprovalMode.SUSPEND, null);
             DurableTurnRuntime durable = DurableTurnRuntime.builder(runtime)
                     .autoStart(false).clock(h.clock)
                     .baseRetryBackoff(Duration.ZERO)
                     .reconciliationPolicy((op, t, u, r) -> OPERATOR.id().equals(op.id()))
                     .build()) {

            TurnRecord t = durable.submit(ALICE, TurnSubmission.builder("s-p03", "wire $1000").maxAttempts(5).build());
            durable.processNextTurnOnce(); // Suspends waiting for approval
            String approvalId = durable.getTurn(ALICE, t.turnId()).orElseThrow().checkpoint().activeApprovalId();

            durable.resumeApproval(ALICE, t.turnId(), approvalId, ApprovalDecision.approveOnce());
            // Attempt 1 of APPROVAL_DECISION_READY: persists DISPATCHED, calls wire_transfer, crashes!
            durable.processNextTurnOnce();
            assertEquals(1, wireTransferExecs.get());

            // Attempt 2 (recovery): MUST inspect ToolExecutionJournal BEFORE dispatch -> sees DISPATCHED ->
            // suspends into SUSPENDED_UNKNOWN_EFFECT instead of blindly re-executing wire_transfer!
            durable.processNextTurnOnce();
            assertEquals(1, wireTransferExecs.get(),
                    "P0-3: Approved mutating tool in DISPATCHED MUST NEVER be blindly re-dispatched on recovery");
            TurnRecord suspendedUnknown = durable.getTurn(ALICE, t.turnId()).orElseThrow();
            assertEquals(TurnStatus.SUSPENDED_UNKNOWN_EFFECT, suspendedUnknown.status());

            // Operator verifies bank statement and supplies result with stateDelta
            UnknownEffectInfo uei = durable.listUnknownEffects(ALICE, t.turnId()).get(0);
            JournalResultPayload supplied = new JournalResultPayload(
                    1, List.of(new ContentBlock.TextBlock("wire_ok_ref_999")), false,
                    "ledger", Map.of("lastWireRef", "999"), Map.of(), null, null);
            ReconciliationOutcome recon = durable.reconcileUnknownEffect(
                    OPERATOR, t.turnId(), uei.invocationId(),
                    ReconciliationResolution.supplyResult(supplied, "Verified wire_ok_ref_999 in bank ledger"));
            assertTrue(recon.turnResumed());

            // Worker resumes, flushes stateDelta under lease with provenance, and completes!
            durable.processNextTurnOnce();
            TurnRecord done = durable.getTurn(ALICE, t.turnId()).orElseThrow();
            assertEquals(TurnStatus.COMPLETED, done.status());
            assertEquals("transfer-confirmed", done.finalOutputText());
            assertEquals(1, wireTransferExecs.get());

            SessionEntry.StatePatchEntry patch = h.sessionStore.getActiveBranch("s-p03").stream()
                    .filter(SessionEntry.StatePatchEntry.class::isInstance)
                    .map(SessionEntry.StatePatchEntry.class::cast)
                    .findFirst().orElseThrow();
            assertEquals("999", patch.patch().get("lastWireRef"));
            assertEquals(t.turnId(), patch.turnId());
            assertEquals(uei.invocationId().canonicalKey(), patch.invocationId());
        }
    }

    // =========================================================================
    // 7. Tool Timeout -> SUSPENDED_UNKNOWN_EFFECT & Cleanup Protocol Edge Cases
    // =========================================================================

    @Test
    void toolTimeoutOnDispatchedMutatingToolSuspendsForReconciliation() {
        DurableHarness h = new DurableHarness();
        AtomicInteger llmStep = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            if (llmStep.incrementAndGet() == 1) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("slow-1", "slow_mutate", "{}")),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("after-timeout-recon"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };
        AgentTool slowMutate = new AgentTool() {
            @Override public ToolSpec spec() { return new ToolSpec("slow_mutate", "slow", emptySchema()); }
            @Override public Duration timeout() { return Duration.ofMillis(60); }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                try {
                    Thread.sleep(2_000);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                return ToolResult.ok("late");
            }
        };

        List<AgentEvent> events = new CopyOnWriteArrayList<>();
        try (AgentRuntime runtime = h.newRuntime("pod-to", provider, List.of(slowMutate), PermissionPolicy.allowAll(),
                ApprovalMode.SUSPEND, null);
             DurableTurnRuntime durable = DurableTurnRuntime.builder(runtime)
                     .autoStart(false).clock(h.clock)
                     .reconciliationPolicy(TurnReconciliationPolicy.allowAll())
                     .eventListener(events::add)
                     .build()) {

            TurnRecord t = durable.submit(ALICE, TurnSubmission.text("s-to", "run slow"));
            durable.processNextTurnOnce();

            TurnRecord susp = durable.getTurn(ALICE, t.turnId()).orElseThrow();
            assertEquals(TurnStatus.SUSPENDED_UNKNOWN_EFFECT, susp.status());
            assertTrue(events.stream().anyMatch(AgentEvent.TurnSuspendedUnknownEffect.class::isInstance));

            UnknownEffectInfo uei = durable.listUnknownEffects(ALICE, t.turnId()).get(0);
            assertEquals(JournalEntryStatus.UNKNOWN, uei.status());

            durable.reconcileUnknownEffect(OPERATOR, t.turnId(), uei.invocationId(),
                    ReconciliationResolution.supplyResult(JournalResultPayload.okText("confirmed"), "checked"));
            durable.processNextTurnOnce();
            assertEquals(TurnStatus.COMPLETED, durable.getTurn(ALICE, t.turnId()).orElseThrow().status());
        }
    }

    @Test
    void crashAfterAssistantToolCallsBeforeCheckpointFollowedByCancelClosesDanglingBatch() {
        DurableHarness h = new DurableHarness();
        LlmProvider provider = (req, sig, onEvent) -> new ChatResponse(
                new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("c1", "noop_tool", "{}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
        AgentTool noop = tool("noop_tool", ToolExecutionMode.SEQUENTIAL, true, ToolRecoveryPolicy.AUTO_RETRY,
                (ctx, args) -> ToolResult.ok("ok"));

        // Crash right after AssistantMessage commits BEFORE active_assistant_entry_id is persisted in openhusky_turns!
        AtomicBoolean crashBeforeAsstCp = new AtomicBoolean(true);
        TurnStore crashingStore = new InterceptingTurnStore(h.turnStore) {
            @Override
            public TurnRecord updateCheckpoint(String turnId, DurableOwnership ownership,
                                               ContinuationCheckpoint cp, Instant nowOverride) {
                if (cp.phase() == ContinuationPhase.EXECUTE_TOOLS_PENDING
                        && crashBeforeAsstCp.compareAndSet(true, false)) {
                    throw new DurableInfrastructureException("Crash before active_assistant_entry_id checkpoint");
                }
                return super.updateCheckpoint(turnId, ownership, cp, nowOverride);
            }
        };

        try (AgentRuntime runtime = AgentRuntime.builder()
                .instanceId("pod-cancel-dangling").provider(provider).model(MODEL)
                .tools(noop).permissionPolicy(PermissionPolicy.allowAll())
                .sessionStore(h.sessionStore).leaseManager(h.leaseManager).controlPlane(h.controlPlane)
                .turnStore(crashingStore).toolExecutionJournal(h.journal).approvalStore(h.approvalStore)
                .build();
             DurableTurnRuntime durable = DurableTurnRuntime.builder(runtime)
                     .autoStart(false).clock(h.clock).baseRetryBackoff(Duration.ZERO).build()) {

            TurnRecord t = durable.submit(ALICE, TurnSubmission.text("s-dangling", "trigger tool"));
            durable.processNextTurnOnce(); // appends AssistantMessage(tool_calls), crashes BEFORE activeAssistantEntryId checkpoint

            TurnRecord afterCrash = durable.getTurn(ALICE, t.turnId()).orElseThrow();
            assertNull(afterCrash.checkpoint().activeAssistantEntryId());

            // Now cancel the turn!
            durable.cancelTurn(ALICE, t.turnId(), "abort now");
            durable.processNextTurnOnce(); // Runs CANCEL_CLEANUP_PENDING scanning SessionStore active branch!

            TurnRecord cancelled = durable.getTurn(ALICE, t.turnId()).orElseThrow();
            assertEquals(TurnStatus.CANCELLED, cancelled.status());

            // Verify SessionStore ends with CLEANUP_TOOL_BATCH closing c1!
            List<SessionEntry> branch = h.sessionStore.getActiveBranch("s-dangling");
            SessionEntry last = branch.get(branch.size() - 1);
            assertInstanceOf(SessionEntry.MessageEntry.class, last);
            Message lastMsg = ((SessionEntry.MessageEntry) last).message();
            assertInstanceOf(Message.ToolMessage.class, lastMsg);
            Message.ToolMessage tm = (Message.ToolMessage) lastMsg;
            assertEquals("CLEANUP_TOOL_BATCH", tm.metadata().get("openhusky.durable.kind"));
            assertEquals(1, tm.toolResults().size());
            assertEquals("c1", tm.toolResults().get(0).toolCallId());
            assertTrue(tm.toolResults().get(0).isError());
        }
    }

    @Test
    void crashDuringFinalAllowedModelStepDoesNotDoubleChargeMaxStepsPerTurn() {
        DurableHarness h = new DurableHarness();
        AtomicInteger llmAttempts = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            if (llmAttempts.incrementAndGet() == 1) {
                throw new TransientLlmException("openai", MODEL.id(), 503, "503 during final allowed model step", null);
            }
            return new ChatResponse(Message.AssistantMessage.text("step-1-success"),
                    StopReason.END_TURN, new TokenUsage(10, 5, 0, 0), MODEL.id());
        };

        try (AgentRuntime runtime = h.newRuntime("pod-maxstep", provider, List.of(), PermissionPolicy.allowAll(),
                ApprovalMode.SUSPEND, b -> b.maxStepsPerTurn(1));
             DurableTurnRuntime durable = DurableTurnRuntime.builder(runtime)
                     .autoStart(false).clock(h.clock).baseRetryBackoff(Duration.ZERO).build()) {

            TurnRecord t = durable.submit(ALICE, TurnSubmission.text("s-maxstep", "one shot"));
            durable.processNextTurnOnce(); // fails transiently during step 1 (before AssistantMessage commits)
            assertEquals(0, durable.getTurn(ALICE, t.turnId()).orElseThrow().checkpoint().stepInTurn(),
                    "step_in_turn MUST NOT increment before AssistantMessage commits");

            durable.processNextTurnOnce(); // retries step 1 cleanly without hitting MAX_STEPS!
            TurnRecord done = durable.getTurn(ALICE, t.turnId()).orElseThrow();
            assertEquals(TurnStatus.COMPLETED, done.status());
            assertEquals(RunTerminationReason.COMPLETED, done.terminationReason());
            assertEquals("step-1-success", done.finalOutputText());
            assertEquals(1, done.checkpoint().stepInTurn());
        }
    }

    @Test
    void partialMultiUnknownReconciliationFollowedByCancelFlushesStatePatchAndSupersedesRetryApproved() {
        DurableHarness h = new DurableHarness();
        AtomicInteger exec2 = new AtomicInteger();

        LlmProvider provider = (req, sig, onEvent) -> new ChatResponse(
                new Message.AssistantMessage(
                        List.of(
                                new ContentBlock.ToolCallBlock("u1", "mut_a", "{}"),
                                new ContentBlock.ToolCallBlock("u2", "mut_b", "{}")
                        ),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());

        AgentTool mutA = new AgentTool() {
            @Override public ToolSpec spec() { return new ToolSpec("mut_a", "a", emptySchema()); }
            @Override public ToolExecutionMode executionMode() { return ToolExecutionMode.PARALLEL_SAFE; }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                return ToolResult.ok("a");
            }
        };
        AgentTool mutB = new AgentTool() {
            @Override public ToolSpec spec() { return new ToolSpec("mut_b", "b", emptySchema()); }
            @Override public ToolExecutionMode executionMode() { return ToolExecutionMode.PARALLEL_SAFE; }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                exec2.incrementAndGet();
                return ToolResult.ok("b");
            }
        };

        // Pre-seed two DISPATCHED mutating tools on an active turn and suspend for reconciliation
        try (AgentRuntime runtime = h.newRuntime("pod-multi-unk", provider, List.of(mutA, mutB),
                PermissionPolicy.allowAll(), ApprovalMode.SUSPEND, null);
             DurableTurnRuntime durable = DurableTurnRuntime.builder(runtime)
                     .autoStart(false).clock(h.clock)
                     .reconciliationPolicy(TurnReconciliationPolicy.allowAll())
                     .build()) {

            TurnRecord submitted = durable.submit(ALICE, TurnSubmission.text("s-multi-unk", "do 2 mutations"));
            // Claim manually to simulate crash after BOTH u1 and u2 reached DISPATCHED
            ClaimedTurn claimed = h.turnStore.claimNextRunnable("pod-crashed", Duration.ofSeconds(30), h.clock.instant()).orElseThrow();
            String asstId = "asst-multi-1";
            h.sessionStore.create(dev.openhusky.session.SessionHeader.builder("s-multi-unk")
                    .tenantId(ALICE.tenantId()).principalId(ALICE.id()).build());
            h.sessionStore.appendToLeafFenced("s-multi-unk", claimed.ownership().leaseFencingToken(),
                    p -> new SessionEntry.MessageEntry("u-entry", p, h.clock.instant(),
                            Message.UserMessage.of("do 2 mutations", Map.of("openhusky.durable.turnId", submitted.turnId(),
                                    "openhusky.durable.kind", "INITIAL_USER"))));
            h.sessionStore.appendToLeafFenced("s-multi-unk", claimed.ownership().leaseFencingToken(),
                    p -> new SessionEntry.MessageEntry(asstId, p, h.clock.instant(),
                            new Message.AssistantMessage(
                                    List.of(
                                            new ContentBlock.ToolCallBlock("u1", "mut_a", "{}"),
                                            new ContentBlock.ToolCallBlock("u2", "mut_b", "{}")
                                    ), StopReason.TOOL_USE, TokenUsage.ZERO,
                                    Map.of("openhusky.durable.turnId", submitted.turnId(),
                                            "openhusky.durable.kind", "ASSISTANT", "openhusky.durable.step", 1))));

            ToolInvocationId inv1 = new ToolInvocationId(submitted.turnId(), asstId, "u1");
            ToolInvocationId inv2 = new ToolInvocationId(submitted.turnId(), asstId, "u2");
            h.journal.recordDispatched("s-multi-unk", claimed.ownership(), inv1, 1, "mut_a", null, "{}",
                    ToolInvocationId.sha256LowerHex("{}"), ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION, h.clock.instant());
            h.journal.recordDispatched("s-multi-unk", claimed.ownership(), inv2, 1, "mut_b", null, "{}",
                    ToolInvocationId.sha256LowerHex("{}"), ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION, h.clock.instant());

            ContinuationCheckpoint cp = claimed.turn().checkpoint().toBuilder()
                    .phase(ContinuationPhase.UNKNOWN_EFFECT_PENDING)
                    .stepInTurn(1).totalSteps(1).activeStepInProgress(true)
                    .lastCommittedEntryId(asstId).activeAssistantEntryId(asstId).unknownToolCallId("u1").build();
            h.turnStore.suspend(submitted.turnId(), claimed.ownership(), TurnStatus.SUSPENDED_UNKNOWN_EFFECT, cp, h.clock.instant());

            // Partial reconciliation: u1 gets SUPPLY_RESULT with stateDelta, u2 gets ALLOW_RETRY (RETRY_APPROVED)
            JournalResultPayload supplied1 = new JournalResultPayload(
                    1, List.of(new ContentBlock.TextBlock("u1-reconciled")), false,
                    "billing", Map.of("paid", true), Map.of(), null, null);
            ReconciliationOutcome r1 = durable.reconcileUnknownEffect(
                    OPERATOR, submitted.turnId(), inv1,
                    ReconciliationResolution.supplyResult(supplied1, "u1 confirmed"));
            assertFalse(r1.turnResumed(), "u2 still blocking -> turn stays suspended");

            ReconciliationOutcome r2 = durable.reconcileUnknownEffect(
                    OPERATOR, submitted.turnId(), inv2,
                    ReconciliationResolution.allowRetry("u2 retry ok"));
            assertTrue(r2.turnResumed());

            // BEFORE worker runs, user cancels the turn!
            durable.cancelTurn(ALICE, submitted.turnId(), "cancel after partial recon");
            durable.processNextTurnOnce(); // Runs CANCEL_CLEANUP_PENDING!

            TurnRecord done = durable.getTurn(ALICE, submitted.turnId()).orElseThrow();
            assertEquals(TurnStatus.CANCELLED, done.status());
            assertEquals(0, exec2.get(), "RETRY_APPROVED u2 MUST NOT execute during cancel cleanup!");
            assertEquals(JournalEntryStatus.UNKNOWN, h.journal.get(inv2).orElseThrow().status(),
                    "RETRY_APPROVED u2 MUST transition to UNKNOWN on cancel cleanup");

            // u1's reconciled stateDelta MUST have been flushed atomically under lease!
            assertEquals(Boolean.TRUE, h.sessionStore.loadHead("s-multi-unk").orElseThrow()
                    .snapshot().state().get("billing").get("paid"));

            // Closing CLEANUP_TOOL_BATCH preserves u1 result and marks u2 with openhusky.uncertainEffect = true
            List<SessionEntry> branch = h.sessionStore.getActiveBranch("s-multi-unk");
            Message.ToolMessage cleanupMsg = (Message.ToolMessage) ((SessionEntry.MessageEntry) branch.get(branch.size() - 1)).message();
            assertEquals("u1-reconciled", cleanupMsg.toolResults().get(0).plainText());
            assertFalse(cleanupMsg.toolResults().get(0).isError());
            assertTrue(cleanupMsg.toolResults().get(1).isError());
            @SuppressWarnings("unchecked")
            Map<String, Map<String, Object>> details = (Map<String, Map<String, Object>>) cleanupMsg.metadata().get("toolDetails");
            assertEquals(Boolean.TRUE, details.get("u2").get("openhusky.uncertainEffect"));
        }
    }

    // =========================================================================
    // 8. Branch Divergence Quarantine, Compaction, Budget/Deadline & Graceful Yield
    // =========================================================================

    @Test
    void branchDivergenceQuarantinesSessionFailClosed() {
        DurableHarness h = new DurableHarness();
        AtomicInteger llmStep = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            if (llmStep.incrementAndGet() == 1) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("c1", "t1", "{}")),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("done"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };
        AgentTool t1 = tool("t1", ToolExecutionMode.SEQUENTIAL, true, ToolRecoveryPolicy.AUTO_RETRY,
                (ctx, args) -> {
                    throw new DurableInfrastructureException("pause mid-turn");
                });

        try (AgentRuntime runtime = h.newRuntime("pod-div", provider, List.of(t1), PermissionPolicy.allowAll(),
                ApprovalMode.SUSPEND, null);
             DurableTurnRuntime durable = DurableTurnRuntime.builder(runtime)
                     .autoStart(false).clock(h.clock).baseRetryBackoff(Duration.ZERO).build()) {

            TurnRecord t = durable.submit(ALICE, TurnSubmission.text("s-div", "go"));
            durable.processNextTurnOnce(); // commits INITIAL_USER + AssistantMessage, then fails transiently in tool

            // Corrupt/diverge active branch by rewinding leaf to root entry BEFORE lastCommittedEntryId!
            List<SessionEntry> branch = h.sessionStore.getActiveBranch("s-div");
            h.sessionStore.setLeaf("s-div", branch.get(0).id());

            durable.processNextTurnOnce(); // Detects branch divergence -> QUARANTINES session!
            TurnRecord failed = durable.getTurn(ALICE, t.turnId()).orElseThrow();
            assertEquals(TurnStatus.FAILED, failed.status());
            assertEquals("SESSION_BRANCH_DIVERGED", failed.errorCode());
            assertTrue(h.turnStore.isQuarantined("s-div"));
            assertThrows(SessionQuarantinedException.class,
                    () -> durable.submit(ALICE, TurnSubmission.text("s-div", "next")));
        }
    }

    @Test
    void midTurnCompactionAndBudgetDeadlinePreservedAcrossRecovery() {
        DurableHarness h = new DurableHarness();
        AtomicInteger llmStep = new AtomicInteger();
        AtomicBoolean compactedOnce = new AtomicBoolean(false);

        ContextStrategy compactingStrategy = req -> {
            List<Message> msgs = req.projection().messages();
            if (req.activeBranch().size() >= 2 && compactedOnce.compareAndSet(false, true)) {
                String firstKept = req.activeBranch().get(req.activeBranch().size() - 1).id();
                return new ContextPipeline.PreparedContext(
                        msgs, true, "compacted summary", firstKept, msgs.size(), 1, 100);
            }
            return new ContextPipeline.PreparedContext(msgs, false, null, null, msgs.size(), msgs.size(), 100);
        };

        LlmProvider provider = (req, sig, onEvent) -> {
            int s = llmStep.incrementAndGet();
            if (s <= 2) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("c" + s, "step_op", "{}")),
                                StopReason.TOOL_USE, new TokenUsage(30, 20, 0, 0), Map.of()),
                        StopReason.TOOL_USE, new TokenUsage(30, 20, 0, 0), MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("should-hit-budget"),
                    StopReason.END_TURN, new TokenUsage(10, 10, 0, 0), MODEL.id());
        };

        AgentTool stepOp = tool("step_op", ToolExecutionMode.SEQUENTIAL, true, ToolRecoveryPolicy.AUTO_RETRY,
                (ctx, args) -> ToolResult.ok("step-done"));

        // Crash after step 2's compaction + tool batch so recovery verifies compacted ancestry fallback AND token budget (100 >= 100)!
        AtomicBoolean crashAfterStep2 = new AtomicBoolean(true);
        TurnStore crashingStore = new InterceptingTurnStore(h.turnStore) {
            @Override
            public TurnRecord updateCheckpoint(String turnId, DurableOwnership ownership,
                                               ContinuationCheckpoint cp, Instant nowOverride) {
                TurnRecord saved = super.updateCheckpoint(turnId, ownership, cp, nowOverride);
                if (cp.phase() == ContinuationPhase.CALL_MODEL_PENDING && cp.stepInTurn() == 2
                        && crashAfterStep2.compareAndSet(true, false)) {
                    throw new DurableInfrastructureException("Crash before step 3 budget check");
                }
                return saved;
            }
        };

        try (AgentRuntime runtime = AgentRuntime.builder()
                .instanceId("pod-bud").provider(provider).model(MODEL)
                .tools(stepOp).permissionPolicy(PermissionPolicy.allowAll())
                .contextStrategy(compactingStrategy)
                .maxTotalTokensPerRun(100)
                .maxRunDuration(Duration.ofSeconds(60))
                .sessionStore(h.sessionStore).leaseManager(h.leaseManager).controlPlane(h.controlPlane)
                .turnStore(crashingStore).toolExecutionJournal(h.journal).approvalStore(h.approvalStore)
                .build();
             DurableTurnRuntime durable = DurableTurnRuntime.builder(runtime)
                     .autoStart(false).clock(h.clock).baseRetryBackoff(Duration.ZERO).build()) {

            TurnRecord t = durable.submit(ALICE, TurnSubmission.text("s-bud", "check budget"));
            durable.processNextTurnOnce(); // Step 1 (50 tokens) + Step 2 (compacts + 50 tokens = 100), crashes before step 3
            TurnRecord mid = durable.getTurn(ALICE, t.turnId()).orElseThrow();
            assertEquals(100L, mid.checkpoint().totalTokens());
            assertNotNull(mid.checkpoint().deadlineAt());
            assertTrue(compactedOnce.get(), "Mid-turn compaction should have triggered on step 2");

            durable.processNextTurnOnce(); // Recovery passes compacted branch-integrity check & hits TOKEN_BUDGET_EXHAUSTED!
            TurnRecord done = durable.getTurn(ALICE, t.turnId()).orElseThrow();
            assertEquals(TurnStatus.COMPLETED, done.status());
            assertEquals(RunTerminationReason.TOKEN_BUDGET_EXHAUSTED, done.terminationReason());
            assertEquals(2, llmStep.get(), "Preserved token budget must prevent step 3 LLM call");
        }
    }

    @Test
    void cooperativeGracefulShutdownYieldsAtStepBoundaryAndSecondPodResumes() throws Exception {
        DurableHarness h = new DurableHarness();
        CountDownLatch step1InTool = new CountDownLatch(1);
        CountDownLatch releaseStep1Tool = new CountDownLatch(1);
        AtomicInteger llmStep = new AtomicInteger();

        LlmProvider provider = (req, sig, onEvent) -> {
            if (llmStep.incrementAndGet() == 1) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("c1", "slow_step1", "{}")),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("resumed-on-pod-b"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };
        AgentTool slowStep1 = tool("slow_step1", ToolExecutionMode.SEQUENTIAL, true, ToolRecoveryPolicy.AUTO_RETRY,
                (ctx, args) -> {
                    step1InTool.countDown();
                    try {
                        releaseStep1Tool.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                    return ToolResult.ok("step1-finished");
                });

        List<AgentEvent> podBEvents = new CopyOnWriteArrayList<>();
        try (AgentRuntime rtA = h.newRuntime("pod-a", provider, List.of(slowStep1), PermissionPolicy.allowAll(),
                ApprovalMode.SUSPEND, null);
             AgentRuntime rtB = h.newRuntime("pod-b", provider, List.of(slowStep1), PermissionPolicy.allowAll(),
                     ApprovalMode.SUSPEND, null);
             DurableTurnRuntime podA = DurableTurnRuntime.builder(rtA)
                     .pollInterval(Duration.ofMillis(10)).clock(h.clock).build();
             DurableTurnRuntime podB = DurableTurnRuntime.builder(rtB)
                     .autoStart(false).clock(h.clock).eventListener(podBEvents::add).build()) {

            TurnRecord submitted = podA.submit(ALICE, TurnSubmission.text("s-yield", "start on A"));
            assertTrue(step1InTool.await(5, TimeUnit.SECONDS));

            // Trigger graceful shutdown on Pod A while tool is running; release tool so Pod A yields cleanly at boundary!
            Thread shutdownThread = new Thread(() -> {
                assertTrue(podA.shutdownGracefully(Duration.ofSeconds(5)));
            });
            shutdownThread.start();
            Thread.sleep(30);
            releaseStep1Tool.countDown();
            shutdownThread.join(5_000);

            TurnRecord yielded = podB.getTurn(ALICE, submitted.turnId()).orElseThrow();
            assertEquals(TurnStatus.QUEUED, yielded.status());
            assertEquals(1, yielded.yieldCount());
            assertEquals(0, yielded.recoveryAttempts(), "Cooperative yield must NOT consume crash recoveryAttempts");

            // Pod B picks up cleanly and finishes!
            assertTrue(podB.processNextTurnOnce());
            TurnRecord done = podB.getTurn(ALICE, submitted.turnId()).orElseThrow();
            assertEquals(TurnStatus.COMPLETED, done.status());
            assertEquals("resumed-on-pod-b", done.finalOutputText());
            assertTrue(podBEvents.stream().anyMatch(AgentEvent.TurnRecovered.class::isInstance));
        }
    }

    // =========================================================================
    // Test Harness & Fault-Injection Helpers
    // =========================================================================

    private static final class DurableHarness {
        final MutableClock clock = new MutableClock(Instant.parse("2026-12-12T12:00:00Z"));
        final InMemorySessionStore sessionStore = new InMemorySessionStore();
        final InMemorySessionLeaseManager leaseManager = new InMemorySessionLeaseManager(clock);
        final InMemoryRunControlPlane controlPlane = new InMemoryRunControlPlane();
        final InMemoryApprovalStore approvalStore = new InMemoryApprovalStore(clock);
        final InMemoryTurnStore turnStore = new InMemoryTurnStore(leaseManager, sessionStore, approvalStore, clock);
        final InMemoryToolExecutionJournal journal = new InMemoryToolExecutionJournal(turnStore, sessionStore, clock);

        AgentRuntime newRuntime(String instanceId,
                                LlmProvider provider,
                                List<AgentTool> tools,
                                PermissionPolicy policy,
                                ApprovalMode approvalMode,
                                Function<AgentRuntime.Builder, AgentRuntime.Builder> customizer) {
            AgentRuntime.Builder b = AgentRuntime.builder()
                    .instanceId(instanceId)
                    .provider(provider)
                    .model(MODEL)
                    .tools(tools)
                    .permissionPolicy(policy)
                    .approvalMode(approvalMode)
                    .sessionStore(sessionStore)
                    .leaseManager(leaseManager)
                    .controlPlane(controlPlane)
                    .turnStore(turnStore)
                    .toolExecutionJournal(journal)
                    .approvalStore(approvalStore);
            if (customizer != null) {
                b = customizer.apply(b);
            }
            return b.build();
        }
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void advance(Duration delta) {
            current.updateAndGet(t -> t.plus(delta));
        }

        @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
        @Override public Instant instant() { return current.get(); }
    }

    private static AgentTool tool(String name,
                                  ToolExecutionMode mode,
                                  boolean readOnly,
                                  ToolRecoveryPolicy recoveryPolicy,
                                  BiFunction<ToolContext, Map<String, Object>, ToolResult> fn) {
        return new AgentTool() {
            @Override public ToolSpec spec() { return new ToolSpec(name, name, emptySchema()); }
            @Override public ToolExecutionMode executionMode() { return mode; }
            @Override public boolean readOnly() { return readOnly; }
            @Override public ToolRecoveryPolicy recoveryPolicy() { return recoveryPolicy; }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) { return fn.apply(ctx, args); }
        };
    }

    private static ObjectNode emptySchema() {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("type", "object");
        node.putObject("properties");
        return node;
    }

    private static class InterceptingTurnStore implements TurnStore {
        private final TurnStore delegate;
        InterceptingTurnStore(TurnStore delegate) { this.delegate = delegate; }

        @Override public TurnRecord submit(Principal p, SessionAccessPolicy ap, TurnSubmission s, TurnQuotas q, Instant n) { return delegate.submit(p, ap, s, q, n); }
        @Override public TurnRecord submit(Principal p, TurnSubmission s, TurnQuotas q, Instant n) { return delegate.submit(p, s, q, n); }
        @Override public Optional<TurnRecord> getTurn(String turnId) { return delegate.getTurn(turnId); }
        @Override public List<TurnRecord> listTurnsBySession(String sessionId, int limit) { return delegate.listTurnsBySession(sessionId, limit); }
        @Override public Optional<TurnRecord> findActiveTurn(String sessionId) { return delegate.findActiveTurn(sessionId); }
        @Override public Optional<Principal> getSessionOwner(String sessionId) { return delegate.getSessionOwner(sessionId); }
        @Override public Optional<ClaimedTurn> claimNextRunnable(String owner, Duration ttl, Instant n) { return delegate.claimNextRunnable(owner, ttl, n); }
        @Override public boolean renewHeartbeat(String turnId, DurableOwnership o, Duration ttl, Instant n) { return delegate.renewHeartbeat(turnId, o, ttl, n); }
        @Override public TurnRecord updateCheckpoint(String turnId, DurableOwnership o, ContinuationCheckpoint cp, Instant n) { return delegate.updateCheckpoint(turnId, o, cp, n); }
        @Override public TurnRecord suspend(String turnId, DurableOwnership o, TurnStatus s, ContinuationCheckpoint cp, Instant n) { return delegate.suspend(turnId, o, s, cp, n); }
        @Override public TurnRecord yieldForShutdown(String turnId, DurableOwnership o, ContinuationCheckpoint cp, Duration d, Instant n) { return delegate.yieldForShutdown(turnId, o, cp, d, n); }
        @Override public TurnRecord requeueForRetry(String turnId, DurableOwnership o, ContinuationCheckpoint cp, Duration d, String ec, String em, Instant n) { return delegate.requeueForRetry(turnId, o, cp, d, ec, em, n); }
        @Override public TurnRecord markTerminal(String turnId, DurableOwnership o, TurnStatus s, ContinuationCheckpoint cp, RunTerminationReason r, String fo, String ec, String em, Instant n) { return delegate.markTerminal(turnId, o, s, cp, r, fo, ec, em, n); }
        @Override public TurnRecord quarantineSessionAndFailTurn(String turnId, DurableOwnership o, String qr, String ec, String em, Instant n) { return delegate.quarantineSessionAndFailTurn(turnId, o, qr, ec, em, n); }
        @Override public List<TurnRecord> reclaimStaleRunning(int maxBatch, Duration backoff, Instant n) { return delegate.reclaimStaleRunning(maxBatch, backoff, n); }
        @Override public TurnRecord requestCancel(String turnId, String incarnation, String actor, String reason, Instant n) { return delegate.requestCancel(turnId, incarnation, actor, reason, n); }
        @Override public TurnRecord recordApprovalAndResume(String turnId, String incarnation, String apprId, ApprovalDecision dec, String actor, String fp, Instant n) { return delegate.recordApprovalAndResume(turnId, incarnation, apprId, dec, actor, fp, n); }
        @Override public boolean isDurableMode(String sessionId) { return delegate.isDurableMode(sessionId); }
        @Override public boolean isQuarantined(String sessionId) { return delegate.isQuarantined(sessionId); }
        @Override public Optional<String> getQuarantineReason(String sessionId) { return delegate.getQuarantineReason(sessionId); }
        @Override public List<PurgedTurn> purgeTerminalTurns(Instant cutoff, int maxBatchSize) { return delegate.purgeTerminalTurns(cutoff, maxBatchSize); }
    }

    private static class InterceptingJournal implements ToolExecutionJournal {
        private final ToolExecutionJournal delegate;
        InterceptingJournal(ToolExecutionJournal delegate) { this.delegate = delegate; }

        @Override public JournalEntry recordDispatched(String s, DurableOwnership o, ToolInvocationId id, int step, String tn, String a, String args, String dig, ToolRecoveryPolicy p, Instant n) { return delegate.recordDispatched(s, o, id, step, tn, a, args, dig, p, n); }
        @Override public JournalCommitResult recordFinishedAtomic(String s, DurableOwnership o, ToolInvocationId id, int step, String tn, String a, String args, String dig, ToolRecoveryPolicy p, JournalEntryStatus st, JournalResultPayload pay, HandoffCommitSpec ho, Instant n) { return delegate.recordFinishedAtomic(s, o, id, step, tn, a, args, dig, p, st, pay, ho, n); }
        @Override public boolean casRetryApprovedToDispatched(String s, DurableOwnership o, ToolInvocationId id, String tn, String dig, Instant n) { return delegate.casRetryApprovedToDispatched(s, o, id, tn, dig, n); }
        @Override public boolean recordOrMarkUnknown(DurableOwnership o, UnknownEffectInfo info, Instant n) {
            return delegate.recordOrMarkUnknown(o, info, n);
        }
        @Override public boolean markUnknown(String s, DurableOwnership o, ToolInvocationId id, Instant n) { return delegate.markUnknown(s, o, id, n); }
        @Override public List<SessionEntry.StatePatchEntry> flushPendingReconciledStatePatches(String s, DurableOwnership o, String tid, String aid, Instant n) { return delegate.flushPendingReconciledStatePatches(s, o, tid, aid, n); }
        @Override public ReconciliationOutcome reconcile(String tid, ToolInvocationId id, ReconciliationResolution res, String op, Instant n) { return delegate.reconcile(tid, id, res, op, n); }
        @Override public ReconciliationOutcome reconcile(String tid, String incarnation, ToolInvocationId id, ReconciliationResolution res, String op, Instant n) { return delegate.reconcile(tid, incarnation, id, res, op, n); }
        @Override public Optional<JournalEntry> get(ToolInvocationId id) { return delegate.get(id); }
        @Override public List<JournalEntry> listByAssistantEntry(String tid, String aid) { return delegate.listByAssistantEntry(tid, aid); }
        @Override public List<JournalEntry> listByTurn(String tid) { return delegate.listByTurn(tid); }
        @Override public List<ReconciliationAuditEntry> listAuditByTurn(String tid) { return delegate.listAuditByTurn(tid); }
        @Override public int deleteByTurnIds(java.util.Collection<String> turnIds) { return delegate.deleteByTurnIds(turnIds); }
    }
}
