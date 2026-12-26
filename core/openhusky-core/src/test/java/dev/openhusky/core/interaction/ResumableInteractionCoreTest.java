package dev.openhusky.core.interaction;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.cluster.InMemorySessionLeaseManager;
import dev.openhusky.core.durable.*;
import dev.openhusky.core.guardrail.InputGuardrail;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.policy.ToolArgumentPolicyObserver.Stage;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolProvider;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.SessionEntry;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ResumableInteractionCoreTest {

    private static final ModelSpec MODEL = new ModelSpec(
            "test-model", "test", ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
            8192, 4096, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO);
    private static final Principal ALICE = Principal.of("alice", "tenant-a");
    private static final Principal BOB = Principal.of("bob", "tenant-a");
    private static final Principal ALICE_OTHER_TENANT = Principal.of("alice", "tenant-b");
    private static final Principal SERVICE = Principal.of("pickup-svc", "tenant-a");

    static final class MutableClock extends Clock {
        private final AtomicReference<Instant> now;
        MutableClock(Instant initial) { this.now = new AtomicReference<>(initial); }
        void advance(Duration d) { now.updateAndGet(t -> t.plus(d)); }
        @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
        @Override public Instant instant() { return now.get(); }
    }

    private static ExternalJobAdapter noOpAdapter() {
        return (req, sig) -> ExternalJobAdapter.DispatchOutcome.accepted();
    }

    private static InteractionTool pickupTool(String adapterId) {
        return new InteractionTool() {
            final ToolSpec spec = new ToolSpec("book_pickup", "Book pickup",
                    ProviderConfig.sharedObjectMapper().createObjectNode().put("type", "object"));
            @Override public ToolSpec spec() { return spec; }
            @Override public InteractionKind kind() { return InteractionKind.EXTERNAL; }
            @Override public String adapterId() { return adapterId; }
            @Override public InteractionPlan prepare(ToolContext ctx, Map<String, Object> args) {
                ObjectNode payload = JsonNodeFactory.instance.objectNode();
                payload.put("orderId", String.valueOf(args.getOrDefault("orderId", "ord-1")));
                return new InteractionPlan.ExternalJob(adapterId, payload, Duration.ofHours(1));
            }
        };
    }

    private static AgentTool simpleTool(String name, boolean readOnly, AtomicInteger calls, String reply) {
        return new AgentTool() {
            final ToolSpec spec = new ToolSpec(name, name,
                    ProviderConfig.sharedObjectMapper().createObjectNode().put("type", "object"));
            @Override public ToolSpec spec() { return spec; }
            @Override public boolean readOnly() { return readOnly; }
            @Override public ToolExecutionMode executionMode() {
                return readOnly ? ToolExecutionMode.PARALLEL_SAFE : ToolExecutionMode.SEQUENTIAL;
            }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                calls.incrementAndGet();
                return ToolResult.ok(reply);
            }
        };
    }

    private static ChatResponse assistantToolCalls(ContentBlock.ToolCallBlock... calls) {
        List<ContentBlock> blocks = Arrays.asList(calls);
        TokenUsage u = new TokenUsage(10, 5, 0, 0);
        return new ChatResponse(
                new Message.AssistantMessage(blocks, StopReason.TOOL_USE, u, Map.of()),
                StopReason.TOOL_USE, u, MODEL.id());
    }

    private static ChatResponse assistantText(String text) {
        TokenUsage u = new TokenUsage(10, 5, 0, 0);
        return new ChatResponse(
                new Message.AssistantMessage(List.of(new ContentBlock.TextBlock(text)), StopReason.END_TURN, u, Map.of()),
                StopReason.END_TURN, u, MODEL.id());
    }

    @Test
    void validationRejectsIllegalDeclarationsAndMissingBindings() {
        assertThrows(IllegalArgumentException.class, () -> InteractionConfig.builder().maxDispatchAttempts(4));
        InteractionTool badExtReadOnly = new InteractionTool() {
            @Override public ToolSpec spec() { return new ToolSpec("bad_ro", "bad", JsonNodeFactory.instance.objectNode()); }
            @Override public InteractionKind kind() { return InteractionKind.EXTERNAL; }
            @Override public String adapterId() { return "pickup"; }
            @Override public boolean readOnly() { return true; }
            @Override public InteractionPlan prepare(ToolContext ctx, Map<String, Object> args) { return null; }
        };
        assertThrows(IllegalArgumentException.class, () -> AgentRuntime.builder().tool(badExtReadOnly).build());

        InteractionTool badParallel = new InteractionTool() {
            @Override public ToolSpec spec() { return new ToolSpec("bad_par", "bad", JsonNodeFactory.instance.objectNode()); }
            @Override public InteractionKind kind() { return InteractionKind.USER; }
            @Override public ToolExecutionMode executionMode() { return ToolExecutionMode.PARALLEL_SAFE; }
            @Override public InteractionPlan prepare(ToolContext ctx, Map<String, Object> args) { return null; }
        };
        assertThrows(IllegalArgumentException.class, () -> AgentRuntime.builder().tool(badParallel).build());

        // Duplicate registration rejected even when disabled
        assertThrows(IllegalStateException.class, () ->
                AgentRuntime.builder().tool(new AskUserTool()).tool(new AskUserTool()).build());

        // Disabled mode allows pre-registering external tool without adapter or callbackPolicy
        assertDoesNotThrow(() -> AgentRuntime.builder().tool(pickupTool("pickup")).build());

        // Enabled mode fails fast without adapter
        assertThrows(IllegalStateException.class, () -> AgentRuntime.builder()
                .tool(pickupTool("pickup"))
                .interactionConfig(InteractionConfig.builder().enabled(true)
                        .callbackPolicy((s, r) -> true).build())
                .build());

        // Enabled mode fails fast without explicit callbackPolicy
        assertThrows(IllegalStateException.class, () -> AgentRuntime.builder()
                .tool(pickupTool("pickup"))
                .interactionConfig(InteractionConfig.builder().enabled(true)
                        .adapter("pickup", noOpAdapter()).build())
                .build());
    }

    private static LlmClient clientOf(java.util.function.Function<ChatRequest, ChatResponse> fn) {
        return LlmClient.of((LlmProvider) (req, sig, onEvent) -> fn.apply(req));
    }

    @Test
    void directAndAnonymousExcludeInteractionToolsAndRejectGuessedCall() {
        List<String> seenToolNames = new ArrayList<>();
        AtomicInteger step = new AtomicInteger();
        LlmClient client = clientOf(req -> {
            req.tools().forEach(t -> seenToolNames.add(t.name()));
            if (step.getAndIncrement() == 0) {
                return assistantToolCalls(new ContentBlock.ToolCallBlock("c1", "ask_user",
                        "{\"prompt\":\"hi\",\"fields\":[{\"id\":\"r\",\"type\":\"text\",\"label\":\"Reason\"}]}"));
            }
            return assistantText("done");
        });

        AgentRuntime runtime = AgentRuntime.builder()
                .model(MODEL)
                .llmClient(client)
                .permissionPolicy(PermissionPolicy.failClosed().allow("*").build())
                .interactionConfig(InteractionConfig.builder().enabled(true).build())
                .tool(new AskUserTool())
                .build();

        AgentSession session = runtime.openSession("direct-s1", ALICE);
        var result = session.prompt("hello");
        assertEquals(RunTerminationReason.COMPLETED, result.terminationReason());
        assertTrue(seenToolNames.isEmpty(), "ask_user must be excluded in Direct mode");
        String toolError = runtime.sessionStore().loadActiveWindow("direct-s1").orElseThrow().entries().stream()
                .filter(e -> e instanceof SessionEntry.MessageEntry me && me.message() instanceof Message.ToolMessage)
                .map(e -> ((Message.ToolMessage) ((SessionEntry.MessageEntry) e).message()).toolResults().get(0).content())
                .map(Object::toString).findFirst().orElse("");
        assertTrue(toolError.contains(InteractionErrorCodes.UNSUPPORTED) || toolError.contains("Unknown tool"));

        // Anonymous durable turn also excludes ask_user
        seenToolNames.clear();
        InMemoryTurnStore ts = new InMemoryTurnStore(new InMemorySessionLeaseManager(), runtime.sessionStore(),
                new InMemoryApprovalStore(), Clock.systemUTC());
        InMemoryToolExecutionJournal journal = new InMemoryToolExecutionJournal(ts, runtime.sessionStore());
        try (DurableTurnRuntime dtr = DurableTurnRuntime.builder(runtime)
                .turnStore(ts).toolExecutionJournal(journal).approvalStore(ts.approvalStore())
                .workerEnabled(false).build()) {
            TurnRecord t = dtr.submit(Principal.anonymous(), TurnSubmission.builder("anon-s1", "hi").build());
            dtr.processNextTurnOnce();
            assertEquals(TurnStatus.COMPLETED, dtr.turnStore().getTurn(t.turnId()).orElseThrow().status());
            assertTrue(seenToolNames.isEmpty(), "ask_user must be excluded for anonymous durable turns");
        }
    }

    @Test
    void formValidationSanitizationDigestAndGuardrailTripwire() {
        InteractionPlan.Question q = new InteractionPlan.Question(
                "Pick order",
                List.of(
                        InteractionPlan.Field.single("order", "Order", true, List.of(
                                new InteractionPlan.Option("o1", "Headset"),
                                new InteractionPlan.Option("o2", "Cable"))),
                        InteractionPlan.Field.multi("tags", "Tags", false, List.of(
                                new InteractionPlan.Option("t1", "Damaged"),
                                new InteractionPlan.Option("t2", "Wrong"))),
                        InteractionPlan.Field.text("reason", "Reason", true)
                )
        );

        // Duplicate JSON keys rejected
        assertThrows(DurableException.class, () -> InteractionCodec.validateAndSanitizeAnswer(
                q, "{\"order\":\"o1\",\"order\":\"o2\",\"reason\":\"x\"}",
                ALICE, "s", "t", 1, null, List.of(), Map.of()));
        // Invalid option rejected
        assertThrows(DurableException.class, () -> InteractionCodec.validateAndSanitizeAnswer(
                q, "{\"order\":\"forged\",\"reason\":\"x\"}",
                ALICE, "s", "t", 1, null, List.of(), Map.of()));
        // Duplicate multi value rejected
        assertThrows(DurableException.class, () -> InteractionCodec.validateAndSanitizeAnswer(
                q, "{\"order\":\"o1\",\"tags\":[\"t1\",\"t1\"],\"reason\":\"x\"}",
                ALICE, "s", "t", 1, null, List.of(), Map.of()));
        // Blank required text rejected
        assertThrows(DurableException.class, () -> InteractionCodec.validateAndSanitizeAnswer(
                q, "{\"order\":\"o1\",\"reason\":\"   \"}",
                ALICE, "s", "t", 1, null, List.of(), Map.of()));

        // PARALLEL_TRIPWIRE Modify is rejected fail-closed
        InputGuardrail badTripwire = new InputGuardrail() {
            @Override public ExecutionMode executionMode() { return ExecutionMode.PARALLEL_TRIPWIRE; }
            @Override public Result evaluate(Context ctx) {
                return Result.modify(Message.UserMessage.of("mod"), "MOD", "bad");
            }
        };
        assertThrows(DurableException.class, () -> InteractionCodec.validateAndSanitizeAnswer(
                q, "{\"order\":\"o1\",\"reason\":\"hello\"}",
                ALICE, "s", "t", 1, null, List.of(badTripwire), Map.of()));

        // Valid answer: digest is key-order insensitive (computed pre-sanitization)
        List<InputGuardrail.Source> seenSources = new ArrayList<>();
        InputGuardrail recorder = ctx -> {
            seenSources.add(ctx.source());
            return InputGuardrail.Result.modify(
                    Message.UserMessage.of(ctx.plainText().replace("SECRET", "[REDACTED]")),
                    "REDACT", "redacted");
        };
        var r1 = InteractionCodec.validateAndSanitizeAnswer(
                q, "{\"order\":\"o2\",\"reason\":\"bought SECRET\",\"tags\":[\"t2\",\"t1\"]}",
                ALICE, "s", "t", 1, null, List.of(recorder), Map.of());
        var r2 = InteractionCodec.validateAndSanitizeAnswer(
                q, "{\"tags\":[\"t2\",\"t1\"],\"reason\":\"bought SECRET\",\"order\":\"o2\"}",
                ALICE, "s", "t", 1, null, List.of(recorder), Map.of());
        var r3 = InteractionCodec.validateAndSanitizeAnswer(
                q, "{\"tags\":[\"t1\",\"t2\"],\"reason\":\"bought SECRET\",\"order\":\"o2\"}",
                ALICE, "s", "t", 1, null, List.of(recorder), Map.of());
        assertEquals(r1.canonicalPayloadDigest(), r2.canonicalPayloadDigest(), "Object key order must not change digest");
        assertNotEquals(r1.canonicalPayloadDigest(), r3.canonicalPayloadDigest(), "Array order must change digest");
        assertTrue(r1.sanitizedCompactJson().contains("[REDACTED]"));
        assertEquals(InputGuardrail.Source.INTERACTION_ANSWER, seenSources.get(0));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void sameBatchBarrierApprovalModifyResumeAndIdempotentAnswer(boolean controlled) {
        var stages = new java.util.concurrent.CopyOnWriteArrayList<Stage>();
        var policy = PermissionPolicy.failClosed().allow("tool_a", "tool_c").requireApproval("ask_user");
        if (controlled) {
            policy.argumentPolicy("ask_user", "question-v1", request -> PermissionPolicy.Decision.ALLOW);
        }
        MutableClock clock = new MutableClock(Instant.parse("2026-12-27T00:00:00Z"));
        var available = new java.util.concurrent.atomic.AtomicBoolean(true);
        AtomicInteger aCalls = new AtomicInteger();
        AtomicInteger cCalls = new AtomicInteger();
        AtomicInteger sanitizerCalls = new AtomicInteger();
        AtomicInteger llmCalls = new AtomicInteger();

        LlmClient client = clientOf(req -> {
            int step = llmCalls.incrementAndGet();
            if (step == 1) {
                return assistantToolCalls(
                        new ContentBlock.ToolCallBlock("c-a", "tool_a", "{}"),
                        new ContentBlock.ToolCallBlock("c-b", "ask_user",
                                "{\"prompt\":\"Choose\",\"fields\":[{\"id\":\"order\",\"type\":\"single\",\"label\":\"Order\",\"options\":[{\"value\":\"o1\",\"label\":\"One\"},{\"value\":\"o2\",\"label\":\"Two\"}]}]}"),
                        new ContentBlock.ToolCallBlock("c-c", "tool_c", "{}"));
            }
            return assistantText("Completed all!");
        });

        InMemorySessionStore ss = new InMemorySessionStore();
        InMemorySessionLeaseManager lm = new InMemorySessionLeaseManager(clock);
        InMemoryApprovalStore as = new InMemoryApprovalStore(clock);
        InMemoryTurnStore ts = new InMemoryTurnStore(lm, ss, as, clock);
        InMemoryToolExecutionJournal journal = new InMemoryToolExecutionJournal(ts, ss, clock);

        AgentRuntime runtime = AgentRuntime.builder()
                .model(MODEL)
                .llmClient(client)
                .sessionStore(ss)
                .leaseManager(lm)
                .approvalStore(as)
                .turnStore(ts)
                .toolExecutionJournal(journal)
                .permissionPolicy(policy.build())
                .argumentPolicyObserver(obs -> stages.add(obs.stage()))
                .approvalMode(dev.openhusky.core.runtime.ApprovalMode.SUSPEND)
                .interactionConfig(InteractionConfig.builder()
                        .enabled(true)
                        .answerSanitizer((p, s, blocks) -> { sanitizerCalls.incrementAndGet(); return blocks; })
                        .build())
                .tool(simpleTool("tool_a", true, aCalls, "res-a"))
                .toolProvider(ctx -> available.get() ? List.of(new AskUserTool()) : List.of())
                .tool(simpleTool("tool_c", false, cCalls, "res-c"))
                .build();

        List<String> resolved = new java.util.ArrayList<>();
        DurableTurnObserver observer = new DurableTurnObserver() {
            @Override public void onInteractionResolved(TurnRecord turn, DurableOwnership ownership,
                                                         String id, String kind, String outcome) {
                resolved.add(id);
            }
        };
        try (DurableTurnRuntime dtr = DurableTurnRuntime.builder(runtime)
                .turnStore(ts).toolExecutionJournal(journal).approvalStore(as)
                .observer(observer).clock(clock).workerEnabled(false).build()) {
            TurnRecord turn = dtr.submit(ALICE, TurnSubmission.builder("batch-s1", "refund").build());
            assertTrue(dtr.processNextTurnOnce());

            // 1. tool_a executed once, ask_user suspended for APPROVAL, tool_c NOT executed
            TurnRecord waitApp = ts.getTurn(turn.turnId()).orElseThrow();
            assertEquals(TurnStatus.SUSPENDED_WAITING_APPROVAL, waitApp.status());
            assertEquals(1, aCalls.get());
            assertEquals(0, cCalls.get());

            // 2. Approve WITH modified arguments -> ask_user prepares & parks in SUSPENDED_WAITING_INTERACTION
            String modifiedJson = "{\"prompt\":\"Choose revised\",\"fields\":[{\"id\":\"notes\",\"type\":\"text\",\"label\":\"Notes\"},{\"id\":\"order\",\"type\":\"single\",\"label\":\"Order\",\"options\":[{\"value\":\"o1\",\"label\":\"One\"},{\"value\":\"o2\",\"label\":\"Two\"}]}]}";
            dtr.resumeApproval(ALICE, turn.turnId(), waitApp.checkpoint().activeApprovalId(),
                    ApprovalDecision.approveOnceWithModifiedArgs(modifiedJson));
            assertTrue(dtr.processNextTurnOnce());

            TurnRecord waitInter = ts.getTurn(turn.turnId()).orElseThrow();
            assertEquals(TurnStatus.SUSPENDED_WAITING_INTERACTION, waitInter.status());
            assertTrue(waitInter.status().isSuspended());
            assertFalse(lm.isLeased("batch-s1"), "Physical lease MUST be released while suspended");
            assertEquals(1, aCalls.get());
            assertEquals(0, cCalls.get());

            // TurnStoreMetrics separates interactions from approvals
            TurnStoreMetrics metrics = ts.queryMetrics(clock.instant());
            assertEquals(1, metrics.suspendedInteractionCount());
            assertEquals(0, metrics.suspendedApprovalCount());

            // Unauthorized / cross-user / cross-tenant / anonymous cannot read
            assertThrows(DurableException.class, () -> dtr.pendingInteraction(Principal.anonymous(), turn.turnId()));
            assertThrows(DurableException.class, () -> dtr.pendingInteraction(BOB, turn.turnId()));
            assertThrows(DurableException.class, () -> dtr.pendingInteraction(ALICE_OTHER_TENANT, turn.turnId()));

            PendingInteraction pending = dtr.pendingInteraction(ALICE, turn.turnId()).orElseThrow();
            assertEquals("Choose revised", pending.question().prompt());

            available.set(false);
            assertEquals(InteractionErrorCodes.NOT_FOUND, assertThrows(DurableException.class,
                    () -> dtr.pendingInteraction(ALICE, turn.turnId())).errorCode());
            assertEquals(InteractionErrorCodes.NOT_FOUND, assertThrows(DurableException.class,
                    () -> dtr.answer(ALICE, turn.turnId(), pending.interactionId(), "req-1", "{\"notes\":\"text\",\"order\":\"o2\"}")).errorCode());
            available.set(true);

            // 3. Answer + idempotent replay (sanitizer runs ONCE!)
            InteractionReceipt r1 = dtr.answer(ALICE, turn.turnId(), pending.interactionId(), "req-1", "{\"notes\":\"text\",\"order\":\"o2\"}");
            InteractionReceipt r2 = dtr.answer(ALICE, turn.turnId(), pending.interactionId(), "req-1", "{\"notes\":\"text\",\"order\":\"o2\"}");
            assertEquals(r1, r2);
            assertEquals(1, sanitizerCalls.get());
            // Conflicting payload fails 409
            DurableException conflict = assertThrows(DurableException.class, () ->
                    dtr.answer(ALICE, turn.turnId(), pending.interactionId(), "req-1", "{\"notes\":\"text\",\"order\":\"o1\"}"));
            assertEquals(InteractionErrorCodes.CONFLICT, conflict.errorCode());

            // 4. Resume on new generation -> tool_a NOT re-executed, tool_b completes with modified-args note, tool_c runs ONCE!
            assertTrue(dtr.processNextTurnOnce());
            TurnRecord done = ts.getTurn(turn.turnId()).orElseThrow();
            assertEquals(TurnStatus.COMPLETED, done.status());
            assertEquals("Completed all!", done.finalOutputText());
            assertEquals(List.of(pending.interactionId()), resolved);
            assertEquals(1, aCalls.get());
            assertEquals(1, cCalls.get());
            assertEquals(2, llmCalls.get());

            Message.ToolMessage toolMsg = ss.loadActiveWindow("batch-s1").orElseThrow().entries().stream()
                    .filter(e -> e instanceof SessionEntry.MessageEntry me && me.message() instanceof Message.ToolMessage)
                    .map(e -> (Message.ToolMessage) ((SessionEntry.MessageEntry) e).message())
                    .findFirst().orElseThrow();
            assertEquals(List.of("c-a", "c-b", "c-c"),
                    toolMsg.toolResults().stream().map(ContentBlock.ToolResultBlock::toolCallId).toList());
            assertTrue(toolMsg.toolResults().get(1).content().get(0).toString().contains("user-modified arguments"));
            if (controlled) {
                assertTrue(stages.containsAll(List.of(Stage.INTERACTION_READ, Stage.INTERACTION_ANSWER,
                        Stage.INTERACTION_DISCLOSURE)), stages.toString());
                assertFalse(stages.contains(Stage.INTERACTION_DISPATCH));
            } else {
                assertTrue(stages.isEmpty());
            }
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"false,false","true,false","false,true","true,true"})
    void deniedCallbackErrorNeverReachesHistory(boolean cancel, boolean missing) throws Exception {
        var ss = new InMemorySessionStore();
        var lm = new InMemorySessionLeaseManager();
        var as = new InMemoryApprovalStore();
        var ts = new InMemoryTurnStore(lm, ss, as, Clock.systemUTC());
        var journal = new InMemoryToolExecutionJournal(ts, ss);
        AtomicInteger step = new AtomicInteger();
        var runtime = AgentRuntime.builder().model(MODEL)
                .llmClient(clientOf(req -> step.getAndIncrement() == 0
                        ? assistantToolCalls(new ContentBlock.ToolCallBlock("cb", "book_pickup", "{}"))
                        : assistantText("done")))
                .sessionStore(ss).leaseManager(lm).approvalStore(as).turnStore(ts).toolExecutionJournal(journal)
                .permissionPolicy(PermissionPolicy.failClosed().allow("book_pickup").build())
                .interactionConfig(InteractionConfig.builder().enabled(true)
                        .adapter("pickup", (request, signal) -> ExternalJobAdapter.DispatchOutcome.accepted())
                        .resultDisclosurePolicy((actor, context) -> InteractionResultDisclosurePolicy.DisclosureDecision.deny("blocked"))
                        .callbackPolicy((actor, request) -> SERVICE.equals(actor)).build())
                .tool(pickupTool("pickup")).build();
        try (var dtr = DurableTurnRuntime.builder(runtime).workerEnabled(false).build()) {
            var turn = dtr.submit(ALICE, TurnSubmission.builder("private", "book").build());
            assertTrue(dtr.processNextTurnOnce());
            var row = ts.findOpenInteraction(turn.turnId(), turn.executionIncarnation()).orElseThrow();
            ts.claimInteractionDispatch(row.interactionId(), 3, Duration.ofSeconds(30), null);
            dtr.completeExternal(SERVICE, turn.turnId(), row.interactionId(), "response",
                    ExternalJobResult.error("sensitive failure text"));
            if (missing) {
                var rows = InMemoryTurnStore.class.getDeclaredField("interactionsById");
                rows.setAccessible(true);
                ((Map<?, ?>) rows.get(ts)).clear();
            }
            if (cancel) dtr.cancelTurn(ALICE, turn.turnId(), "cancel");
            assertTrue(dtr.processNextTurnOnce());
            var history = ss.loadActiveWindow("private").orElseThrow().entries().toString();
            assertFalse(history.contains("sensitive failure text"));
            if (missing) {
                assertTrue(ts.isQuarantined("private"));
            } else {
                assertTrue(history.contains(InteractionErrorCodes.DISCLOSURE_DENIED));
            }
        }
    }

    @Test
    void externalDispatchEarlyCallbackUncertaintyAndFairness() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-27T00:00:00Z"));
        AtomicReference<ExternalJobAdapter.DispatchOutcome> nextOutcome =
                new AtomicReference<>(ExternalJobAdapter.DispatchOutcome.uncertain("NET_RESET", "timeout"));

        ExternalJobAdapter adapter = (req, sig) -> {
            return nextOutcome.get();
        };

        AtomicInteger extStep = new AtomicInteger();
        LlmClient client = clientOf(req -> {
            if (extStep.getAndIncrement() == 0) {
                return assistantToolCalls(new ContentBlock.ToolCallBlock("c-ext", "book_pickup", "{\"orderId\":\"o2\"}"));
            }
            return assistantText("Pickup confirmed!");
        });

        InMemorySessionStore ss = new InMemorySessionStore();
        InMemorySessionLeaseManager lm = new InMemorySessionLeaseManager(clock);
        InMemoryApprovalStore as = new InMemoryApprovalStore(clock);
        InMemoryTurnStore ts = new InMemoryTurnStore(lm, ss, as, clock);
        InMemoryToolExecutionJournal journal = new InMemoryToolExecutionJournal(ts, ss, clock);

        AgentRuntime runtime = AgentRuntime.builder()
                .model(MODEL)
                .llmClient(client)
                .sessionStore(ss)
                .leaseManager(lm)
                .approvalStore(as)
                .turnStore(ts)
                .toolExecutionJournal(journal)
                .permissionPolicy(PermissionPolicy.failClosed().allow("book_pickup").build())
                .interactionConfig(InteractionConfig.builder()
                        .enabled(true)
                        .adapter("pickup", adapter)
                        .callbackPolicy((svc, req) -> SERVICE.id().equals(svc.id())
                                && "tenant-a".equals(svc.tenantId())
                                && "pickup".equals(req.adapterId()))
                        .build())
                .tool(pickupTool("pickup"))
                .build();

        try (DurableTurnRuntime dtr = DurableTurnRuntime.builder(runtime)
                .turnStore(ts).toolExecutionJournal(journal).approvalStore(as)
                .clock(clock).workerEnabled(false).build()) {

            // Callback BEFORE dispatch (OPEN / READY) MUST be rejected!
            TurnRecord preTurn = ts.submit(ALICE,
                    TurnSubmission.builder("ext-ready-only", "book").build(), TurnQuotas.unlimited(), clock.instant());
            ClaimedTurn preClaim = ts.claimNextRunnable("w-pre", Duration.ofSeconds(30), clock.instant()).orElseThrow();
            ToolInvocationId preInv = new ToolInvocationId(preTurn.turnId(), "asst-pre", "call-pre");
            ts.parkInteraction(preTurn.turnId(), preClaim.ownership(), preTurn.checkpoint(),
                    new InteractionParkSpec("int-pre-ready", preInv, 1, "book_pickup", null, "{}", "dig",
                            ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION, InteractionKind.EXTERNAL,
                            "{\"orderId\":\"o0\"}", "pickup",
                            runtime.permissionPolicy().fingerprint(), null, clock.instant().plus(Duration.ofHours(1))),
                    clock.instant());
            DurableException premature = assertThrows(DurableException.class, () ->
                    dtr.completeExternal(SERVICE, preTurn.turnId(), "int-pre-ready", "cb-0",
                            ExternalJobResult.ok("A123")));
            assertEquals(InteractionErrorCodes.CONFLICT, premature.errorCode());

            // Now test full runtime flow with early callback while SENDING
            nextOutcome.set(ExternalJobAdapter.DispatchOutcome.accepted());
            // Park via runtime using a clean deterministic session on manual claim
            TurnRecord turn = dtr.submit(ALICE, TurnSubmission.builder("ext-s1", "book").build());
            assertTrue(dtr.processNextTurnOnce());
            InteractionRecord parked = ts.findOpenInteraction(turn.turnId(), turn.executionIncarnation()).orElseThrow();

            // Wait briefly for immediate best-effort dispatch (or claim if not yet claimed)
            var maybeClaim = ts.claimInteractionDispatch(parked.interactionId(), 3, Duration.ofSeconds(30), clock.instant());
            // Wrong service rejected (404)
            DurableException wrongSvc = assertThrows(DurableException.class, () ->
                    dtr.completeExternal(Principal.of("evil", "tenant-a"), turn.turnId(),
                            parked.interactionId(), "cb-evil", ExternalJobResult.ok("fake")));
            assertEquals(InteractionErrorCodes.NOT_FOUND, wrongSvc.errorCode());

            // Legitimate callback succeeds whether SENDING (early) or ACCEPTED!
            InteractionReceipt cb1 = dtr.completeExternal(SERVICE, turn.turnId(),
                    parked.interactionId(), "cb-1", ExternalJobResult.ok("预约号 A123"));
            InteractionReceipt cb2 = dtr.completeExternal(SERVICE, turn.turnId(),
                    parked.interactionId(), "cb-1", ExternalJobResult.ok("预约号 A123"));
            assertEquals(cb1, cb2);
            // Late dispatcher outcome CANNOT overwrite answered state
            if (maybeClaim.isPresent()) {
                assertFalse(ts.recordDispatchAccepted(parked.interactionId(), maybeClaim.get().claimToken(), clock.instant()));
            }

            assertTrue(dtr.processNextTurnOnce());
            assertEquals(TurnStatus.COMPLETED, ts.getTurn(turn.turnId()).orElseThrow().status());

            // --- Part 2: UNCERTAIN expiry -> SUSPENDED_UNKNOWN_EFFECT -> ALLOW_RETRY forbidden -> SUPPLY_RESULT ---
            nextOutcome.set(ExternalJobAdapter.DispatchOutcome.uncertain("NET_RESET", "timeout"));
            TurnRecord turn2 = ts.submit(ALICE,
                    TurnSubmission.builder("ext-s2", "book2").build(), TurnQuotas.unlimited(), clock.instant());
            ClaimedTurn c2Init = ts.claimNextRunnable("w-u", Duration.ofSeconds(30), clock.instant()).orElseThrow();
            ToolInvocationId invId = new ToolInvocationId(turn2.turnId(), "asst-u", "call-u");
            ts.parkInteraction(turn2.turnId(), c2Init.ownership(), turn2.checkpoint(),
                    new InteractionParkSpec("int-u2", invId, 1, "book_pickup", null, "{}", "dig",
                            ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION, InteractionKind.EXTERNAL,
                            "{\"orderId\":\"o2\"}", "pickup",
                            runtime.permissionPolicy().fingerprint(), null, clock.instant().plus(Duration.ofHours(1))),
                    clock.instant());
            InteractionRecord parked2 = ts.findOpenInteraction(turn2.turnId(), turn2.executionIncarnation()).orElseThrow();
            // Exhaust all 3 dispatch claims -> final attempt clears next_dispatch_at
            for (int attempt = 1; attempt <= 3; attempt++) {
                var c = ts.claimInteractionDispatch(parked2.interactionId(), 3, Duration.ofSeconds(30), clock.instant()).orElseThrow();
                assertEquals(attempt, c.attemptNumber());
                if (attempt == 3) {
                    assertTrue(c.finalAttempt());
                    assertNull(ts.getInteraction(parked2.interactionId()).orElseThrow().nextDispatchAt());
                } else {
                    ts.recordDispatchUncertain(parked2.interactionId(), c.claimToken(), "TIMEOUT", Duration.ofSeconds(1), clock.instant());
                    clock.advance(Duration.ofSeconds(2));
                }
            }
            // Advance past expiry (1 hour) -> UNCERTAIN -> UNKNOWN -> SUSPENDED_UNKNOWN_EFFECT
            clock.advance(Duration.ofHours(2));
            var maint = dtr.runInteractionMaintenanceOnce();
            assertTrue(maint.uncertainCount() >= 1);
            assertEquals(InteractionState.UNCERTAIN, ts.getInteraction("int-u2").orElseThrow().state());
            ClaimedTurn c2Unk = null;
            for (int i = 0; i < 5; i++) {
                var next = ts.claimNextRunnable("w-u2", Duration.ofSeconds(30), clock.instant()).orElseThrow();
                if (turn2.turnId().equals(next.turn().turnId())) {
                    c2Unk = next;
                    break;
                }
                ts.markTerminal(next.turn().turnId(), next.ownership(), TurnStatus.CANCELLED,
                        next.turn().checkpoint().toBuilder().phase(ContinuationPhase.TERMINAL).build(),
                        RunTerminationReason.ABORTED, null, null, null, clock.instant());
            }
            assertNotNull(c2Unk);
            assertTrue(journal.markWaitingUnknown("ext-s2", c2Unk.ownership(), invId, clock.instant()));
            ts.suspend(turn2.turnId(), c2Unk.ownership(), TurnStatus.SUSPENDED_UNKNOWN_EFFECT,
                    c2Unk.turn().checkpoint().toBuilder()
                            .phase(ContinuationPhase.UNKNOWN_EFFECT_PENDING)
                            .unknownToolCallId("call-u").build(), clock.instant());
            TurnRecord unkTurn = ts.getTurn(turn2.turnId()).orElseThrow();
            assertEquals(TurnStatus.SUSPENDED_UNKNOWN_EFFECT, unkTurn.status());

            DurableException denyRetry = assertThrows(DurableException.class, () ->
                    journal.reconcile(turn2.turnId(), invId,
                            ReconciliationResolution.allowRetry("retry"), "op-1", clock.instant()));
            assertEquals(InteractionErrorCodes.CONFLICT, denyRetry.errorCode());

            // SUPPLY_RESULT resumes cleanly!
            ReconciliationOutcome reconciled = journal.reconcile(turn2.turnId(), invId,
                    ReconciliationResolution.supplyResult(JournalResultPayload.okText("verified-A999"), "checked portal"),
                    "op-1", clock.instant());
            assertTrue(reconciled.turnResumed());
            ClaimedTurn c2Done = ts.claimNextRunnable("w-u3", Duration.ofSeconds(30), clock.instant()).orElseThrow();
            ts.markTerminal(turn2.turnId(), c2Done.ownership(), TurnStatus.COMPLETED,
                    c2Done.turn().checkpoint().toBuilder().phase(ContinuationPhase.TERMINAL).build(),
                    RunTerminationReason.COMPLETED, "done", null, null, clock.instant());
            assertEquals(TurnStatus.COMPLETED, ts.getTurn(turn2.turnId()).orElseThrow().status());
        }
    }

    @Test
    void dispatchFairnessExhaustedSendingRowsDoNotStarveReadyRow() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-27T00:00:00Z"));
        InMemorySessionStore ss = new InMemorySessionStore();
        InMemorySessionLeaseManager lm = new InMemorySessionLeaseManager(clock);
        InMemoryApprovalStore as = new InMemoryApprovalStore(clock);
        InMemoryTurnStore ts = new InMemoryTurnStore(lm, ss, as, clock);
        new InMemoryToolExecutionJournal(ts, ss, clock);

        // Create 35 exhausted SENDING interactions
        for (int i = 0; i < 35; i++) {
            TurnRecord t = ts.submit(ALICE, TurnSubmission.builder("fair-s-" + i, "go").build(),
                    TurnQuotas.unlimited(), clock.instant());
            ClaimedTurn claimed = ts.claimNextRunnable("w1", Duration.ofSeconds(30), clock.instant()).orElseThrow();
            ToolInvocationId inv = new ToolInvocationId(t.turnId(), "asst-" + i, "call-" + i);
            InteractionParkSpec spec = new InteractionParkSpec(
                    "int-" + i, inv, 1, "book_pickup", null, "{}", "dig",
                    ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION, InteractionKind.EXTERNAL,
                    "{}", "pickup", "fp", null, clock.instant().plus(Duration.ofHours(2)));
            ts.parkInteraction(t.turnId(), claimed.ownership(), t.checkpoint(), spec, clock.instant());
            for (int a = 0; a < 3; a++) {
                var c = ts.claimInteractionDispatch("int-" + i, 3, Duration.ofSeconds(10), clock.instant()).orElseThrow();
                if (a < 2) {
                    ts.recordDispatchUncertain("int-" + i, c.claimToken(), "ERR", Duration.ofSeconds(1), clock.instant());
                    clock.advance(Duration.ofSeconds(2));
                }
            }
            assertNull(ts.getInteraction("int-" + i).orElseThrow().nextDispatchAt());
        }

        // Create 1 fresh READY interaction -> MUST appear in limit=32!
        TurnRecord fresh = ts.submit(ALICE, TurnSubmission.builder("fair-ready", "go").build(),
                TurnQuotas.unlimited(), clock.instant());
        ClaimedTurn fc = ts.claimNextRunnable("w1", Duration.ofSeconds(30), clock.instant()).orElseThrow();
        ts.parkInteraction(fresh.turnId(), fc.ownership(), fresh.checkpoint(),
                new InteractionParkSpec("int-fresh", new ToolInvocationId(fresh.turnId(), "asst-f", "call-f"),
                        1, "book_pickup", null, "{}", "dig", ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION,
                        InteractionKind.EXTERNAL, "{}", "pickup", "fp", null, clock.instant().plus(Duration.ofHours(2))),
                clock.instant());

        List<String> due = ts.listDueDispatchCandidateIds(32, 3, clock.instant());
        assertEquals(List.of("int-fresh"), due);
    }

    @Test
    void thirdPartyTurnStoreCompatibilityAndTurnStoreMetricsBackwardCompat() {
        // Legacy 4-arg constructor defaults suspendedInteractionCount to 0
        TurnStoreMetrics legacy = new TurnStoreMetrics(1, 2, 3, 4000);
        assertEquals(0L, legacy.suspendedInteractionCount());

        // Legacy TurnStore defaults supportsInteractions() == false and fails fast when enabled
        TurnStore legacyStore = new InMemoryTurnStore();
        assertTrue(legacyStore.supportsInteractions());
        TurnStore wrapper = new TurnStore() {
            @Override public TurnRecord submit(Principal p, dev.openhusky.core.runtime.SessionAccessPolicy a, TurnSubmission s, TurnQuotas q, Instant n) { return null; }
            @Override public Optional<TurnRecord> getTurn(String id) { return Optional.empty(); }
            @Override public List<TurnRecord> listTurnsBySession(String s, int l) { return List.of(); }
            @Override public Optional<TurnRecord> findActiveTurn(String s) { return Optional.empty(); }
            @Override public Optional<ClaimedTurn> claimNextRunnable(String o, Duration l, Instant n) { return Optional.empty(); }
            @Override public boolean renewHeartbeat(String t, DurableOwnership o, Duration l, Instant n) { return false; }
            @Override public TurnRecord updateCheckpoint(String t, DurableOwnership o, ContinuationCheckpoint c, Instant n) { return null; }
            @Override public TurnRecord suspend(String t, DurableOwnership o, TurnStatus s, ContinuationCheckpoint c, Instant n) { return null; }
            @Override public TurnRecord yieldForShutdown(String t, DurableOwnership o, ContinuationCheckpoint c, Duration d, Instant n) { return null; }
            @Override public TurnRecord requeueForRetry(String t, DurableOwnership o, ContinuationCheckpoint c, Duration b, String e, String m, Instant n) { return null; }
            @Override public TurnRecord markTerminal(String t, DurableOwnership o, TurnStatus s, ContinuationCheckpoint c, RunTerminationReason r, String f, String e, String m, Instant n) { return null; }
            @Override public TurnRecord quarantineSessionAndFailTurn(String t, DurableOwnership o, String q, String e, String m, Instant n) { return null; }
            @Override public List<TurnRecord> reclaimStaleRunning(int m, Duration r, Instant n) { return List.of(); }
            @Override public TurnRecord requestCancel(String t, String e, String a, String r, Instant n) { return null; }
            @Override public TurnRecord recordApprovalAndResume(String t, String e, String a, ApprovalDecision d, String p, String f, Instant n) { return null; }
            @Override public boolean isDurableMode(String s) { return false; }
            @Override public boolean isQuarantined(String s) { return false; }
            @Override public Optional<String> getQuarantineReason(String s) { return Optional.empty(); }
            @Override public List<PurgedTurn> purgeTerminalTurns(Instant c, int m) { return List.of(); }
        };
        assertFalse(wrapper.supportsInteractions());

        AgentRuntime runtime = AgentRuntime.builder()
                .model(MODEL)
                .interactionConfig(InteractionConfig.builder().enabled(true).build())
                .build();
        assertThrows(IllegalStateException.class, () -> DurableTurnRuntime.builder(runtime)
                .turnStore(wrapper)
                .toolExecutionJournal(new InMemoryToolExecutionJournal(new InMemoryTurnStore(), runtime.sessionStore()))
                .approvalStore(new InMemoryApprovalStore())
                .build());
    }
}
