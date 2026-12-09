package dev.openhusky.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.model.ChatRequest;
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
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.handoff.AgentProfile;
import dev.openhusky.core.handoff.HandoffTool;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionStore;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class AgentProfileHandoffTest {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();
    private static final ModelSpec MODEL_A = ModelSpec.custom("model-a", 64_000, 4_096);
    private static final ModelSpec MODEL_B = new ModelSpec(
            "claude-specialist", "anthropic", ModelSpec.Protocol.ANTHROPIC_MESSAGES,
            128_000, 4_096, ModelSpec.Capabilities.full(), ModelSpec.Pricing.ZERO);

    @Test
    void builderEnforcesFailFastProfileValidations() {
        assertThrows(IllegalArgumentException.class, () -> AgentProfile.builder(null));
        assertThrows(IllegalArgumentException.class, () -> AgentProfile.builder("bad id with spaces"));
        assertThrows(IllegalArgumentException.class, () -> AgentProfile.builder("triage").description(" ").build());

        AgentProfile selfRef = null;
        assertThrows(IllegalArgumentException.class, () ->
                AgentProfile.builder("triage")
                        .description("Triage")
                        .handoffTarget("triage"));
        assertNull(selfRef);

        LlmProvider noop = (req, sig, onEvent) -> new ChatResponse(
                Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, MODEL_A.id());

        AgentProfile triage = AgentProfile.builder("triage")
                .description("Triage")
                .handoffTarget("missing_target")
                .build();

        assertThrows(IllegalStateException.class, () -> AgentRuntime.builder()
                .provider(noop)
                .model(MODEL_A)
                .profile(triage)
                .build());

        AgentProfile validTriage = AgentProfile.builder("triage")
                .description("Triage")
                .handoffTarget("billing")
                .build();
        AgentProfile billing = AgentProfile.builder("billing")
                .description("Billing")
                .build();

        // Unknown defaultProfileId
        assertThrows(IllegalStateException.class, () -> AgentRuntime.builder()
                .provider(noop)
                .model(MODEL_A)
                .profile(validTriage)
                .profile(billing)
                .defaultProfileId("does_not_exist")
                .build());

        // maxHandoffsPerRun <= 0
        assertThrows(IllegalArgumentException.class, () -> AgentRuntime.builder()
                .provider(noop)
                .model(MODEL_A)
                .maxHandoffsPerRun(0));

        // Tool name collision with transfer_to_<id> on profile
        AgentProfile collidingProfile = AgentProfile.builder("triage")
                .description("Triage")
                .tool(simpleTool("transfer_to_billing", ToolExecutionMode.SEQUENTIAL, true, (c, a) -> ToolResult.ok("x")))
                .handoffTarget("billing")
                .build();
        assertThrows(IllegalStateException.class, () -> AgentRuntime.builder()
                .provider(noop)
                .model(MODEL_A)
                .profile(collidingProfile)
                .profile(billing)
                .build());

        // Tool name collision on runtime
        assertThrows(IllegalStateException.class, () -> AgentRuntime.builder()
                .provider(noop)
                .model(MODEL_A)
                .tool(simpleTool("transfer_to_billing", ToolExecutionMode.SEQUENTIAL, true, (c, a) -> ToolResult.ok("x")))
                .profile(validTriage)
                .profile(billing)
                .build());

        // Cross-provider profile model without LlmClient or ModelBindingResolver
        AgentProfile crossProvider = AgentProfile.builder("billing")
                .description("Billing")
                .model(MODEL_B)
                .build();
        assertThrows(IllegalStateException.class, () -> AgentRuntime.builder()
                .provider(noop)
                .model(MODEL_A)
                .profile(crossProvider)
                .build());
    }

    @Test
    void sameTurnZeroReNarrationHandoffSwitchesPersonaToolsModelPolicyAndReadOnlyHistoryFilter() {
        List<ChatRequest> primaryRequests = new CopyOnWriteArrayList<>();
        List<ChatRequest> specialistRequests = new CopyOnWriteArrayList<>();
        AtomicInteger primaryStep = new AtomicInteger();

        LlmProvider primaryProvider = (req, sig, onEvent) -> {
            primaryRequests.add(req);
            int idx = primaryStep.incrementAndGet();
            if (idx == 1) {
                ContentBlock.ToolCallBlock lookup = new ContentBlock.ToolCallBlock("tc-1", "lookup_faq", "{}");
                return new ChatResponse(
                        new Message.AssistantMessage(List.of(lookup), StopReason.TOOL_USE, new TokenUsage(10, 5, 0, 0), Map.of()),
                        StopReason.TOOL_USE, new TokenUsage(10, 5, 0, 0), MODEL_A.id());
            }
            ContentBlock.ToolCallBlock transfer = new ContentBlock.ToolCallBlock(
                    "tc-2", "transfer_to_billing", "{\"reason\":\"Customer wants refund\"}");
            return new ChatResponse(
                    new Message.AssistantMessage(List.of(transfer), StopReason.TOOL_USE, new TokenUsage(10, 5, 0, 0), Map.of()),
                    StopReason.TOOL_USE, new TokenUsage(10, 5, 0, 0), MODEL_A.id());
        };

        LlmProvider specialistProvider = (req, sig, onEvent) -> {
            specialistRequests.add(req);
            if (specialistRequests.size() == 1) {
                ContentBlock.ToolCallBlock refund = new ContentBlock.ToolCallBlock("tc-3", "issue_refund", "{\"amount\":42}");
                return new ChatResponse(
                        new Message.AssistantMessage(List.of(refund), StopReason.TOOL_USE, new TokenUsage(15, 6, 0, 0), Map.of()),
                        StopReason.TOOL_USE, new TokenUsage(15, 6, 0, 0), MODEL_B.id());
            }
            return new ChatResponse(
                    Message.AssistantMessage.text("Refund of $42 processed directly by Billing."),
                    StopReason.END_TURN, new TokenUsage(20, 8, 0, 0), MODEL_B.id());
        };

        AgentTool sharedTool = simpleTool("shared_audit", ToolExecutionMode.PARALLEL_SAFE, true,
                (ctx, args) -> ToolResult.ok("audit-ok"));
        AgentTool faqTool = simpleTool("lookup_faq", ToolExecutionMode.PARALLEL_SAFE, true,
                (ctx, args) -> ToolResult.ok("faq-ok"));
        AgentTool refundTool = simpleTool("issue_refund", ToolExecutionMode.SEQUENTIAL, false,
                (ctx, args) -> ToolResult.ok("refunded:" + args.get("amount")));

        AgentProfile triage = AgentProfile.builder("triage")
                .displayName("Triage Desk")
                .description("Routes incoming requests")
                .systemPrompt("TRIAGE_PROMPT")
                .tool(faqTool)
                .handoffTarget("billing")
                .permissionPolicy(PermissionPolicy.readOnly())
                .build();

        // History filter intentionally drops the ToolMessage for tc-1 to verify ToolPairSanitizer repairs it
        // AND SessionStore remains completely intact!
        AgentProfile billing = AgentProfile.builder("billing")
                .displayName("Billing Specialist")
                .description("Handles refunds and invoices")
                .systemPrompt("BILLING_PROMPT")
                .tool(refundTool)
                .model(MODEL_B, LlmClient.of(specialistProvider), ReasoningEffort.HIGH)
                .permissionPolicy(PermissionPolicy.failClosed().allow("issue_refund").build())
                .historyFilter(msgs -> {
                    List<Message> filtered = new ArrayList<>();
                    for (Message m : msgs) {
                        if (m instanceof Message.ToolMessage tm
                                && tm.toolResults().stream().anyMatch(r -> "tc-1".equals(r.toolCallId()))) {
                            continue;
                        }
                        filtered.add(m);
                    }
                    return filtered;
                })
                .build();

        SessionStore store = new InMemorySessionStore();
        List<AgentEvent> events = new CopyOnWriteArrayList<>();

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(primaryProvider)
                .model(MODEL_A)
                .tool(sharedTool)
                .permissionPolicy(PermissionPolicy.allowAll())
                .sessionStore(store)
                .profile(triage)
                .profile(billing)
                .defaultProfileId("triage")
                .eventListener(ev -> events.add(ev))
                .build()) {

            AgentSession session = runtime.openSession("sess-handoff-1", Principal.anonymous());
            assertEquals("triage", session.activeProfileId().orElseThrow());

            RunResult result = session.prompt("Please refund my $42 invoice.");
            assertEquals(RunTerminationReason.COMPLETED, result.terminationReason());
            assertEquals("Refund of $42 processed directly by Billing.", result.finalText());
            assertEquals(1, result.turnsExecuted());
            assertEquals("billing", session.activeProfileId().orElseThrow());

            // Triage saw ONLY lookup_faq + transfer_to_billing (inheritRuntimeTools=false excludes shared_audit!)
            assertEquals(2, primaryRequests.size());
            assertEquals("TRIAGE_PROMPT", primaryRequests.get(0).systemPrompt());
            List<String> triageToolNames = primaryRequests.get(0).tools().stream().map(ToolSpec::name).toList();
            assertEquals(List.of("lookup_faq", "transfer_to_billing"), triageToolNames);

            // Billing immediately answered in the same turn with BILLING_PROMPT, MODEL_B, HIGH effort, and ONLY issue_refund
            assertEquals(2, specialistRequests.size());
            assertEquals("BILLING_PROMPT", specialistRequests.get(0).systemPrompt());
            assertEquals(MODEL_B, specialistRequests.get(0).model());
            assertEquals(ReasoningEffort.HIGH, specialistRequests.get(0).reasoningEffort());
            List<String> billingToolNames = specialistRequests.get(0).tools().stream().map(ToolSpec::name).toList();
            assertEquals(List.of("issue_refund"), billingToolNames);

            // ToolPairSanitizer repaired the broken historyFilter output by synthesizing missing tc-1 ToolResult
            List<Message> seenBySpecialist = specialistRequests.get(0).messages();
            boolean hasSynthesizedTc1Result = seenBySpecialist.stream()
                    .filter(Message.ToolMessage.class::isInstance)
                    .map(Message.ToolMessage.class::cast)
                    .flatMap(tm -> tm.toolResults().stream())
                    .anyMatch(tr -> "tc-1".equals(tr.toolCallId()) && tr.isError());
            assertTrue(hasSynthesizedTc1Result, "Second ToolPairSanitizer pass must repair broken historyFilter output");

            // SessionStore still retains original intact tc-1 ("faq-ok") ToolMessage (historyFilter is strictly read-only)
            boolean storeHasOriginalTc1 = session.history().stream()
                    .filter(SessionEntry.MessageEntry.class::isInstance)
                    .map(SessionEntry.MessageEntry.class::cast)
                    .map(SessionEntry.MessageEntry::message)
                    .filter(Message.ToolMessage.class::isInstance)
                    .map(Message.ToolMessage.class::cast)
                    .flatMap(tm -> tm.toolResults().stream())
                    .anyMatch(tr -> "tc-1".equals(tr.toolCallId()) && "faq-ok".equals(tr.plainText()));
            assertTrue(storeHasOriginalTc1);

            // Single RunStarted / TurnStarted / TurnFinished / RunFinished + AgentHandoff
            assertEquals(1, events.stream().filter(AgentEvent.RunStarted.class::isInstance).count());
            assertEquals(1, events.stream().filter(AgentEvent.TurnStarted.class::isInstance).count());
            assertEquals(1, events.stream().filter(AgentEvent.TurnFinished.class::isInstance).count());
            assertEquals(1, events.stream().filter(AgentEvent.RunFinished.class::isInstance).count());
            AgentEvent.AgentHandoff ah = events.stream()
                    .filter(AgentEvent.AgentHandoff.class::isInstance)
                    .map(AgentEvent.AgentHandoff.class::cast)
                    .findFirst()
                    .orElseThrow();
            assertEquals("triage", ah.fromProfileId());
            assertEquals("billing", ah.toProfileId());
            assertEquals("Customer wants refund", ah.reason());
            assertTrue(ah.sticky());
            assertEquals(1, ah.handoffCount());
        }
    }

    @Test
    void handoffBarrierOrdersPrefixAndSkipsTrailingToolsEvenWithEagerToolExecution() throws Exception {
        for (boolean eager : List.of(false, true)) {
            List<String> executedOrder = new CopyOnWriteArrayList<>();
            AtomicBoolean trailingExecuted = new AtomicBoolean(false);
            CountDownLatch prefixEagerStarted = new CountDownLatch(1);
            CountDownLatch releasePrefix = new CountDownLatch(1);

            AgentTool prefixTool = simpleTool("tool_x", ToolExecutionMode.PARALLEL_SAFE, true, (ctx, args) -> {
                prefixEagerStarted.countDown();
                try {
                    assertTrue(releasePrefix.await(2, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(e);
                }
                executedOrder.add("tool_x");
                return ToolResult.ok("x-done");
            });
            AgentTool trailingTool = simpleTool("tool_y", ToolExecutionMode.PARALLEL_SAFE, true, (ctx, args) -> {
                trailingExecuted.set(true);
                executedOrder.add("tool_y");
                return ToolResult.ok("y-done");
            });

            AtomicInteger step = new AtomicInteger();
            LlmProvider provider = (req, sig, onEvent) -> {
                if (step.incrementAndGet() == 1) {
                    ContentBlock.ToolCallBlock tcX = new ContentBlock.ToolCallBlock("c1", "tool_x", "{}");
                    ContentBlock.ToolCallBlock tcH = new ContentBlock.ToolCallBlock("c2", "transfer_to_billing", "{\"reason\":\"go\"}");
                    ContentBlock.ToolCallBlock tcY = new ContentBlock.ToolCallBlock("c3", "tool_y", "{}");
                    onEvent.accept(new StreamEvent.ToolCallEnd(0, tcX));
                    if (eager) {
                        try {
                            assertTrue(prefixEagerStarted.await(2, TimeUnit.SECONDS));
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            fail(e);
                        }
                    }
                    onEvent.accept(new StreamEvent.ToolCallEnd(1, tcH));
                    onEvent.accept(new StreamEvent.ToolCallEnd(2, tcY));
                    releasePrefix.countDown();
                    return new ChatResponse(
                            new Message.AssistantMessage(List.of(tcX, tcH, tcY), StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                            StopReason.TOOL_USE, TokenUsage.ZERO, MODEL_A.id());
                }
                return new ChatResponse(Message.AssistantMessage.text("Billing done"), StopReason.END_TURN, TokenUsage.ZERO, MODEL_A.id());
            };

            AgentProfile triage = AgentProfile.builder("triage")
                    .description("Triage")
                    .tool(prefixTool)
                    .tool(trailingTool)
                    .handoffTarget("billing")
                    .build();
            AgentProfile billing = AgentProfile.builder("billing")
                    .description("Billing")
                    .build();

            try (AgentRuntime runtime = AgentRuntime.builder()
                    .provider(provider)
                    .model(MODEL_A)
                    .permissionPolicy(PermissionPolicy.readOnly())
                    .eagerToolExecution(eager)
                    .profile(triage)
                    .profile(billing)
                    .defaultProfileId("triage")
                    .build()) {

                AgentSession session = runtime.openSession("sess-barrier-" + eager, Principal.anonymous());
                RunResult res = session.prompt("go");
                assertEquals(RunTerminationReason.COMPLETED, res.terminationReason());
                assertEquals("Billing done", res.finalText());
                assertFalse(trailingExecuted.get(), "Trailing tool_y must NOT execute after handoff (eager=" + eager + ")");
                assertEquals(List.of("tool_x"), executedOrder);

                Message.ToolMessage toolMsg = session.history().stream()
                        .filter(SessionEntry.MessageEntry.class::isInstance)
                        .map(SessionEntry.MessageEntry.class::cast)
                        .map(SessionEntry.MessageEntry::message)
                        .filter(Message.ToolMessage.class::isInstance)
                        .map(Message.ToolMessage.class::cast)
                        .findFirst()
                        .orElseThrow();
                assertEquals(3, toolMsg.toolResults().size());
                assertEquals("c1", toolMsg.toolResults().get(0).toolCallId());
                assertEquals("x-done", toolMsg.toolResults().get(0).plainText());
                assertEquals("c2", toolMsg.toolResults().get(1).toolCallId());
                assertFalse(toolMsg.toolResults().get(1).isError());
                assertEquals("c3", toolMsg.toolResults().get(2).toolCallId());
                assertFalse(toolMsg.toolResults().get(2).isError());
                assertEquals("Skipped because conversation was handed off to 'billing'.",
                        toolMsg.toolResults().get(2).plainText());
            }
        }
    }

    @Test
    void maxHandoffsPerRunReturnsGracefulErrorAndStopsPingPong() {
        AtomicInteger step = new AtomicInteger();
        LlmProvider pingPongProvider = (req, sig, onEvent) -> {
            int s = step.incrementAndGet();
            if (s == 1) {
                return toolUseResp("c1", "transfer_to_b", "{\"reason\":\"1\"}");
            } else if (s == 2) {
                return toolUseResp("c2", "transfer_to_a", "{\"reason\":\"2\"}");
            } else if (s == 3) {
                return toolUseResp("c3", "transfer_to_b", "{\"reason\":\"3\"}");
            }
            return new ChatResponse(Message.AssistantMessage.text("Handled locally in A"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL_A.id());
        };

        AgentProfile a = AgentProfile.builder("a").description("A").handoffTarget("b").build();
        AgentProfile b = AgentProfile.builder("b").description("B").handoffTarget("a").build();

        List<AgentEvent.AgentHandoff> handoffs = new CopyOnWriteArrayList<>();
        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(pingPongProvider)
                .model(MODEL_A)
                .profile(a)
                .profile(b)
                .defaultProfileId("a")
                .maxHandoffsPerRun(2)
                .eventListener(ev -> {
                    if (ev instanceof AgentEvent.AgentHandoff ah) {
                        handoffs.add(ah);
                    }
                })
                .build()) {

            AgentSession session = runtime.openSession("sess-pingpong", Principal.anonymous());
            RunResult result = session.prompt("start");
            assertEquals("Handled locally in A", result.finalText());
            assertEquals("a", session.activeProfileId().orElseThrow());
            assertEquals(2, handoffs.size());

            List<Message.ToolMessage> toolMsgs = session.history().stream()
                    .filter(SessionEntry.MessageEntry.class::isInstance)
                    .map(SessionEntry.MessageEntry.class::cast)
                    .map(SessionEntry.MessageEntry::message)
                    .filter(Message.ToolMessage.class::isInstance)
                    .map(Message.ToolMessage.class::cast)
                    .toList();
            assertEquals(3, toolMsgs.size());
            assertTrue(toolMsgs.get(2).toolResults().get(0).isError());
            assertTrue(toolMsgs.get(2).toolResults().get(0).plainText().contains("Handoff limit reached (2"));
        }
    }

    @Test
    void stickyTruePersistsAcrossTurnsWhileStickyFalseAutoResetsWithPersistedEntry() {
        AtomicInteger turn = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            int t = turn.incrementAndGet();
            if (t == 1) {
                return toolUseResp("c1", "transfer_to_temp", "{\"reason\":\"temp help\"}");
            } else if (t == 2) {
                return new ChatResponse(Message.AssistantMessage.text("temp reply: " + req.systemPrompt()),
                        StopReason.END_TURN, TokenUsage.ZERO, MODEL_A.id());
            } else if (t == 3) {
                // Injected message must NOT reset non-sticky profile
                return new ChatResponse(Message.AssistantMessage.text("inject reply: " + req.systemPrompt()),
                        StopReason.END_TURN, TokenUsage.ZERO, MODEL_A.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("turn2 reply: " + req.systemPrompt()),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL_A.id());
        };

        AgentProfile rootProfile = AgentProfile.builder("triage")
                .description("Triage")
                .systemPrompt("ROOT_SYS")
                .handoffTarget("temp")
                .handoffTarget("sticky_spec")
                .build();
        AgentProfile tempProfile = AgentProfile.builder("temp")
                .description("Temporary specialist")
                .systemPrompt("TEMP_SYS")
                .sticky(false)
                .build();
        AgentProfile stickyProfile = AgentProfile.builder("sticky_spec")
                .description("Sticky specialist")
                .systemPrompt("STICKY_SYS")
                .sticky(true)
                .build();

        List<AgentEvent.AgentHandoff> handoffs = new CopyOnWriteArrayList<>();
        turn.set(0);
        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider((req, sig, onEvent) -> {
                    int t = turn.incrementAndGet();
                    if (t == 1) {
                        return toolUseResp("c1", "transfer_to_temp", "{\"reason\":\"temp help\"}");
                    } else if (t == 2) {
                        return new ChatResponse(Message.AssistantMessage.text("t1:" + req.systemPrompt()),
                                StopReason.END_TURN, TokenUsage.ZERO, MODEL_A.id());
                    } else if (t == 3) {
                        return new ChatResponse(Message.AssistantMessage.text("t2:" + req.systemPrompt()),
                                StopReason.END_TURN, TokenUsage.ZERO, MODEL_A.id());
                    } else if (t == 4) {
                        return toolUseResp("c2", "transfer_to_sticky_spec", "{\"reason\":\"sticky\"}");
                    }
                    return new ChatResponse(Message.AssistantMessage.text("sticky:" + req.systemPrompt()),
                            StopReason.END_TURN, TokenUsage.ZERO, MODEL_A.id());
                })
                .model(MODEL_A)
                .profile(rootProfile)
                .profile(tempProfile)
                .profile(stickyProfile)
                .defaultProfileId("triage")
                .eventListener(ev -> {
                    if (ev instanceof AgentEvent.AgentHandoff ah) {
                        handoffs.add(ah);
                    }
                })
                .build()) {

            AgentSession session = runtime.openSession("sess-nonsticky", Principal.anonymous());
            assertEquals("t1:TEMP_SYS", session.prompt("help").finalText());
            assertEquals("temp", session.activeProfileId().orElseThrow());

            // Turn 2 auto-resets sticky=false back to defaultProfileId ("triage")
            assertEquals("t2:ROOT_SYS", session.prompt("next user turn").finalText());
            assertEquals("triage", session.activeProfileId().orElseThrow());
            assertEquals(2, handoffs.size());
            assertEquals("non_sticky_turn_reset", handoffs.get(1).reason());
            assertEquals(0, handoffs.get(1).handoffCount());
            assertEquals("temp", handoffs.get(1).fromProfileId());
            assertEquals("triage", handoffs.get(1).toProfileId());

            // Turn 3 transfers to sticky=true profile, Turn 4 stays on sticky_spec
            assertEquals("sticky:STICKY_SYS", session.prompt("go sticky").finalText());
            assertEquals("sticky_spec", session.activeProfileId().orElseThrow());
            assertEquals("sticky:STICKY_SYS", session.prompt("follow up").finalText());
            assertEquals("sticky_spec", session.activeProfileId().orElseThrow());

            List<SessionEntry.ProfileChangeEntry> profileEntries = session.history().stream()
                    .filter(SessionEntry.ProfileChangeEntry.class::isInstance)
                    .map(SessionEntry.ProfileChangeEntry.class::cast)
                    .toList();
            assertEquals(3, profileEntries.size());
            assertEquals("non_sticky_turn_reset", profileEntries.get(1).reason());
            assertEquals("sticky_spec", profileEntries.get(2).profileId());
            assertTrue(profileEntries.get(2).sticky());
        }
    }

    @Test
    void multiPodSuspendResumeHandlesPostHandoffAndSuspendedHandoffToolAndRollingRemoval() {
        SessionStore sharedStore = new InMemorySessionStore();

        // Case A + Case B:
        // Pod A suspends on transfer_to_billing (which has requireApproval) with trailing tool_y in the same batch.
        // Pod B resumes transfer_to_billing -> switches to billing, skips tool_y, preserves handoffCount=1,
        // and then billing calls issue_refund which also suspends -> Pod B resumes issue_refund under billing!
        AtomicBoolean trailingExecuted = new AtomicBoolean(false);
        AgentTool trailingTool = simpleTool("tool_y", ToolExecutionMode.SEQUENTIAL, true, (ctx, args) -> {
            trailingExecuted.set(true);
            return ToolResult.ok("should-not-run");
        });
        AgentTool refundTool = simpleTool("issue_refund", ToolExecutionMode.SEQUENTIAL, false,
                (ctx, args) -> ToolResult.ok("refund-ok:" + args.get("id")));

        AtomicInteger step = new AtomicInteger();
        LlmProvider sharedProvider = (req, sig, onEvent) -> {
            int s = step.incrementAndGet();
            if (s == 1) {
                ContentBlock.ToolCallBlock tcH = new ContentBlock.ToolCallBlock(
                        "call-h", "transfer_to_billing", "{\"reason\":\"needs billing\"}");
                ContentBlock.ToolCallBlock tcY = new ContentBlock.ToolCallBlock("call-y", "tool_y", "{}");
                return new ChatResponse(
                        new Message.AssistantMessage(List.of(tcH, tcY), StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL_A.id());
            } else if (s == 2) {
                // Must be running under billing profile now!
                assertEquals("BILLING_SYS", req.systemPrompt());
                return toolUseResp("call-r", "issue_refund", "{\"id\":101}");
            }
            return new ChatResponse(Message.AssistantMessage.text("All done under billing"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL_A.id());
        };

        AgentProfile triage = AgentProfile.builder("triage")
                .description("Triage")
                .systemPrompt("TRIAGE_SYS")
                .tool(trailingTool)
                .handoffTarget("billing")
                .permissionPolicy(PermissionPolicy.failClosed()
                        .allowReadOnlyTools()
                        .requireApproval("transfer_to_billing")
                        .build())
                .build();
        AgentProfile billing = AgentProfile.builder("billing")
                .description("Billing")
                .systemPrompt("BILLING_SYS")
                .tool(refundTool)
                .permissionPolicy(PermissionPolicy.failClosed().requireApproval("issue_refund").build())
                .build();

        String sid = "sess-multipod-suspend";
        final String approval1Id;
        try (AgentRuntime podA = AgentRuntime.builder()
                .provider(sharedProvider)
                .model(MODEL_A)
                .sessionStore(sharedStore)
                .approvalMode(AgentRuntime.builder().build().approvalMode()) // overridden below
                .approvalMode(dev.openhusky.core.runtime.ApprovalMode.SUSPEND)
                .profile(triage)
                .profile(billing)
                .defaultProfileId("triage")
                .maxHandoffsPerRun(2)
                .build()) {

            RunResult r1 = podA.openSession(sid, Principal.anonymous()).prompt("refund 101");
            assertEquals(RunTerminationReason.SUSPENDED_WAITING_APPROVAL, r1.terminationReason());
            assertEquals("transfer_to_billing", r1.pendingApproval().orElseThrow().toolName());
            approval1Id = r1.pendingApproval().orElseThrow().approvalId();
        }

        // Pod B resumes transfer_to_billing
        final String approval2Id;
        try (AgentRuntime podB = AgentRuntime.builder()
                .provider(sharedProvider)
                .model(MODEL_A)
                .sessionStore(sharedStore)
                .approvalMode(dev.openhusky.core.runtime.ApprovalMode.SUSPEND)
                .profile(triage)
                .profile(billing)
                .defaultProfileId("triage")
                .maxHandoffsPerRun(2)
                .build()) {

            AgentSession sessionB = podB.openSession(sid, Principal.anonymous());
            assertEquals("triage", sessionB.activeProfileId().orElseThrow());

            RunResult r2 = sessionB.resumeApproval(approval1Id, ApprovalDecision.approveOnce());
            assertFalse(trailingExecuted.get(), "tool_y in remainingToolCalls must be skipped after handoff approval");
            assertEquals("billing", sessionB.activeProfileId().orElseThrow());
            assertEquals(RunTerminationReason.SUSPENDED_WAITING_APPROVAL, r2.terminationReason());
            assertEquals("issue_refund", r2.pendingApproval().orElseThrow().toolName());
            approval2Id = r2.pendingApproval().orElseThrow().approvalId();

            // Verify handoffCount=1 was carried into PendingApprovalEntry.metadata
            SessionEntry.PendingApprovalEntry pa2 = sharedStore.loadHead(sid).orElseThrow()
                    .snapshot().activePendingApproval().orElseThrow();
            assertEquals(1, pa2.metadata().get("handoffCount"));
        }

        // Pod C resumes issue_refund under billing
        try (AgentRuntime podC = AgentRuntime.builder()
                .provider(sharedProvider)
                .model(MODEL_A)
                .sessionStore(sharedStore)
                .approvalMode(dev.openhusky.core.runtime.ApprovalMode.SUSPEND)
                .profile(triage)
                .profile(billing)
                .defaultProfileId("triage")
                .maxHandoffsPerRun(2)
                .build()) {

            AgentSession sessionC = podC.openSession(sid, Principal.anonymous());
            assertEquals("billing", sessionC.activeProfileId().orElseThrow());
            RunResult r3 = sessionC.resumeApproval(approval2Id, ApprovalDecision.approveOnce());
            assertEquals(RunTerminationReason.COMPLETED, r3.terminationReason());
            assertEquals("All done under billing", r3.finalText());
        }

        // Case C: Rolling deploy removes "billing" profile; opening session falls back cleanly to defaultProfileId
        try (AgentRuntime podD = AgentRuntime.builder()
                .provider(sharedStore == null ? null : sharedProvider)
                .model(MODEL_A)
                .sessionStore(sharedStore)
                .profile(AgentProfile.builder("triage").description("Triage").systemPrompt("TRIAGE_SYS").build())
                .defaultProfileId("triage")
                .build()) {
            AgentSession sessionD = podD.openSession(sid, Principal.anonymous());
            assertEquals("triage", sessionD.activeProfileId().orElseThrow());
        }
    }

    @Test
    void permissionPolicyStrictestPreventsPrivilegeEscalationAcrossProfileAndRunOptions() {
        PermissionPolicy profilePolicy = PermissionPolicy.failClosed()
                .allow("read_invoice", "issue_refund")
                .requireApproval("transfer_to_escalation")
                .build();
        PermissionPolicy runOptionsPolicy = PermissionPolicy.failClosed()
                .allow("read_invoice", "delete_account")
                .deny("issue_refund")
                .build();

        PermissionPolicy composed = PermissionPolicy.strictest(profilePolicy, runOptionsPolicy);
        assertEquals(PermissionPolicy.Decision.ALLOW, composed.evaluate("read_invoice"));
        assertEquals(PermissionPolicy.Decision.DENY, composed.evaluate("issue_refund"));
        assertEquals(PermissionPolicy.Decision.DENY, composed.evaluate("delete_account"));
        assertEquals(PermissionPolicy.Decision.REQUIRE_APPROVAL,
                composed.evaluateExplicitRule("transfer_to_escalation").orElseThrow());
        assertTrue(composed.evaluateExplicitRule("transfer_to_other").isEmpty());

        // End-to-end check: RunOptions readOnly() + profile allow("issue_refund") denies issue_refund!
        AgentTool refundTool = simpleTool("issue_refund", ToolExecutionMode.SEQUENTIAL, false,
                (ctx, args) -> ToolResult.ok("should-never-run"));
        AtomicReference<List<String>> visibleToModel = new AtomicReference<>();
        LlmProvider provider = (req, sig, onEvent) -> {
            visibleToModel.set(req.tools().stream().map(ToolSpec::name).toList());
            return new ChatResponse(Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, MODEL_A.id());
        };
        AgentProfile billing = AgentProfile.builder("billing")
                .description("Billing")
                .tool(refundTool)
                .permissionPolicy(PermissionPolicy.failClosed().allow("issue_refund").build())
                .handoffTarget("triage")
                .build();
        AgentProfile triage = AgentProfile.builder("triage").description("Triage").build();

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL_A)
                .profile(billing)
                .profile(triage)
                .defaultProfileId("billing")
                .build()) {

            AgentSession session = runtime.openSession("sess-strictest", Principal.anonymous());
            session.prompt("check", RunOptions.builder()
                    .permissionPolicy(PermissionPolicy.readOnly())
                    .build(), null);
            // issue_refund is denied by RunOptions readOnly(), while transfer_to_triage remains allowed!
            assertEquals(List.of("transfer_to_triage"), visibleToModel.get());
        }
    }

    private static ChatResponse toolUseResp(String callId, String toolName, String argsJson) {
        ContentBlock.ToolCallBlock tc = new ContentBlock.ToolCallBlock(callId, toolName, argsJson);
        return new ChatResponse(
                new Message.AssistantMessage(List.of(tc), StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                StopReason.TOOL_USE, TokenUsage.ZERO, MODEL_A.id());
    }

    private static AgentTool simpleTool(String name,
                                        ToolExecutionMode mode,
                                        boolean readOnly,
                                        java.util.function.BiFunction<ToolContext, Map<String, Object>, ToolResult> fn) {
        ObjectNode schema = MAPPER.createObjectNode();
        schema.put("type", "object");
        ToolSpec spec = new ToolSpec(name, name, schema);
        return new AgentTool() {
            @Override
            public ToolSpec spec() { return spec; }

            @Override
            public ToolExecutionMode executionMode() { return mode; }

            @Override
            public boolean readOnly() { return readOnly; }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                return fn.apply(context, arguments);
            }
        };
    }
}
