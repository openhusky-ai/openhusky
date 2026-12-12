package dev.openhusky.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ReasoningEffort;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.cluster.InMemoryRunControlPlane;
import dev.openhusky.core.cluster.InMemorySessionLeaseManager;
import dev.openhusky.core.cluster.SessionBusyException;
import dev.openhusky.core.cluster.SessionLease;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.ApprovalMode;
import dev.openhusky.core.runtime.ConcurrentRunPolicy;
import dev.openhusky.core.runtime.PendingApprovalConflictException;
import dev.openhusky.core.runtime.PendingApprovalInfo;
import dev.openhusky.core.runtime.PendingApprovalPolicy;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.runtime.RuntimeShuttingDownException;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionJsonCodec;
import dev.openhusky.session.SessionProjection;
import dev.openhusky.session.SessionProjector;
import dev.openhusky.session.StaleSessionWriteException;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Dual-Runtime Simulated Multi-Pod Verification Suite for RFC-014 Stage 1.
 *
 * <p>Exercises two or more independent {@link AgentRuntime} instances ({@code podA}, {@code podB},
 * {@code podC}) sharing a single {@link InMemorySessionStore}, {@link InMemorySessionLeaseManager},
 * and {@link InMemoryRunControlPlane} across all 9 distributed stateless runtime cases.</p>
 */
class DistributedStatelessRuntimeTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ModelSpec MODEL_A = ModelSpec.custom("model-a", 32_000, 4_096);
    private static final ModelSpec MODEL_B = ModelSpec.custom("model-b", 64_000, 8_192);

    private static AgentTool tool(String name,
                                  ToolExecutionMode mode,
                                  boolean readOnly,
                                  BiFunction<ToolContext, Map<String, Object>, ToolResult> fn) {
        ToolSpec spec = new ToolSpec(name, "Tool " + name, MAPPER.createObjectNode().put("type", "object"));
        return new AgentTool() {
            @Override public ToolSpec spec() { return spec; }
            @Override public ToolExecutionMode executionMode() { return mode; }
            @Override public boolean readOnly() { return readOnly; }
            @Override public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                return fn.apply(context, arguments);
            }
        };
    }

    // =========================================================================
    // Case 1: Turn 1 on Pod A -> Turn 2 on Pod B + APPROVE_SESSION + ModelBindingResolver
    // =========================================================================
    @Test
    void case1_crossPodTurnHandoffPersistsSessionApprovalAndRehydratesModelBinding() {
        InMemorySessionStore store = new InMemorySessionStore();
        InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
        InMemoryRunControlPlane controlPlane = new InMemoryRunControlPlane();

        AtomicInteger approvalPromptsPodA = new AtomicInteger();
        AtomicInteger approvalPromptsPodB = new AtomicInteger();
        AtomicInteger approvalPromptsPodC = new AtomicInteger();
        AtomicInteger writeExecs = new AtomicInteger();
        List<String> modelsUsed = new CopyOnWriteArrayList<>();

        LlmProvider provider = (req, sig, onEvent) -> {
            modelsUsed.add(req.model().id() + ":" + req.reasoningEffort().name());
            Message last = req.messages().get(req.messages().size() - 1);
            if (last instanceof Message.ToolMessage) {
                return new ChatResponse(Message.AssistantMessage.text("done-" + writeExecs.get()),
                        StopReason.END_TURN, TokenUsage.ZERO, req.model().id());
            }
            return new ChatResponse(
                    new Message.AssistantMessage(
                            List.of(new ContentBlock.ToolCallBlock("c-" + modelsUsed.size(), "write_doc", "{}")),
                            StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                    StopReason.TOOL_USE, TokenUsage.ZERO, req.model().id());
        };
        LlmClient sharedClient = LlmClient.of(provider);

        AgentTool writeDoc = tool("write_doc", ToolExecutionMode.SEQUENTIAL, false, (ctx, args) -> {
            writeExecs.incrementAndGet();
            return ToolResult.ok("written");
        });

        PermissionPolicy policyPodA = PermissionPolicy.requireApprovalForWrites();
        PermissionPolicy policyPodB = PermissionPolicy.requireApprovalForWrites();
        PermissionPolicy policyPodC = PermissionPolicy.failClosed().requireApproval("write_doc").build();
        assertEquals(policyPodA.fingerprint(), policyPodB.fingerprint(), "Identical policies must hash identically across pods");
        assertNotEquals(policyPodA.fingerprint(), policyPodC.fingerprint(), "Distinct policies must have distinct fingerprints");

        try (AgentRuntime podA = AgentRuntime.builder()
                .instanceId("pod-a")
                .llmClient(sharedClient)
                .model(MODEL_A)
                .tool(writeDoc)
                .permissionPolicy(policyPodA)
                .approvalHandler((req, sig) -> {
                    approvalPromptsPodA.incrementAndGet();
                    return ApprovalDecision.approveForSession();
                })
                .sessionStore(store)
                .leaseManager(leases)
                .controlPlane(controlPlane)
                .build();
             AgentRuntime podB = AgentRuntime.builder()
                .instanceId("pod-b")
                .llmClient(sharedClient)
                .model(MODEL_A)
                .tool(writeDoc)
                .permissionPolicy(policyPodB)
                .approvalHandler((req, sig) -> {
                    approvalPromptsPodB.incrementAndGet();
                    return ApprovalDecision.approveOnce();
                })
                .modelBindingResolver((providerId, modelId, effort, principal) -> {
                    if (MODEL_B.id().equals(modelId)) {
                        return Optional.of(new AgentSession.ModelBinding(MODEL_B, sharedClient, effort));
                    }
                    return Optional.empty();
                })
                .sessionStore(store)
                .leaseManager(leases)
                .controlPlane(controlPlane)
                .build();
             AgentRuntime podC = AgentRuntime.builder()
                .instanceId("pod-c")
                .llmClient(sharedClient)
                .model(MODEL_A)
                .tool(writeDoc)
                .permissionPolicy(policyPodC)
                .approvalHandler((req, sig) -> {
                    approvalPromptsPodC.incrementAndGet();
                    return ApprovalDecision.approveOnce();
                })
                .sessionStore(store)
                .leaseManager(leases)
                .controlPlane(controlPlane)
                .build()) {

            Principal user = Principal.of("u1", "acme");

            // Turn 1 on Pod A: switch model to MODEL_B (HIGH), approve write_doc for session
            AgentSession sessionA = podA.openSession("case1-sess", user);
            sessionA.setModel(MODEL_B, sharedClient, ReasoningEffort.HIGH);
            RunResult r1 = sessionA.prompt("write 1");
            assertEquals("done-1", r1.finalText());
            assertEquals(1, approvalPromptsPodA.get());
            assertEquals(1, writeExecs.get());

            // Turn 2 on Pod B: auto-rehydrates MODEL_B (HIGH) & reuses persisted APPROVE_SESSION without re-prompting
            AgentSession sessionB = podB.openSession("case1-sess", user);
            assertEquals(MODEL_B.id(), sessionB.activeModel().id());
            assertEquals(ReasoningEffort.HIGH, sessionB.activeReasoningEffort());
            RunResult r2 = sessionB.prompt("write 2");
            assertEquals("done-2", r2.finalText());
            assertEquals(0, approvalPromptsPodB.get(), "Pod B must honor persisted APPROVE_SESSION for matching policy fingerprint");
            assertEquals(2, writeExecs.get());
            assertTrue(modelsUsed.stream().allMatch(m -> m.equals("model-b:HIGH")),
                    "All steps across Pod A and Pod B must use rehydrated model-b:HIGH, saw: " + modelsUsed);

            // Turn 3 on Pod C with distinct PermissionPolicy fingerprint MUST NOT inherit Pod A's grant
            AgentSession sessionC = podC.openSession("case1-sess", user);
            RunResult r3 = sessionC.prompt("write 3");
            assertEquals("done-3", r3.finalText());
            assertEquals(1, approvalPromptsPodC.get(), "Distinct policy fingerprint must NOT inherit grants");

            // Clearing policy on Pod B appends cleared=true ApprovalGrantEntry -> Pod B prompts again
            sessionB.setPermissionPolicy(PermissionPolicy.requireApprovalForWrites());
            RunResult r4 = sessionB.prompt("write 4");
            assertEquals("done-4", r4.finalText());
            assertEquals(1, approvalPromptsPodB.get(), "setPermissionPolicy must invalidate persisted grants");
        }
    }

    // =========================================================================
    // Case 2: Cross-pod /steer, /follow-up, /abort, ConcurrentRunPolicy & Follow-Up Exit Race
    // =========================================================================
    @Test
    void case2_crossPodControlPlaneSteerFollowUpAbortAndConcurrentPolicies() throws Exception {
        ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor();
        try {
            // Subcase 2a: Cross-pod Steer + FollowUp + REJECT + STEER + FOLLOW_UP ConcurrentRunPolicies
            {
                InMemorySessionStore store = new InMemorySessionStore();
                InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
                InMemoryRunControlPlane controlPlane = new InMemoryRunControlPlane();

                CountDownLatch inTool1 = new CountDownLatch(1);
                CountDownLatch releaseTool1 = new CountDownLatch(1);
                AtomicInteger tool2Execs = new AtomicInteger();
                List<String> promptsSeen = new CopyOnWriteArrayList<>();
                AtomicInteger callCount = new AtomicInteger();

                LlmProvider provider = (req, sig, onEvent) -> {
                    int n = callCount.incrementAndGet();
                    Message last = req.messages().get(req.messages().size() - 1);
                    promptsSeen.add(last.plainText());
                    if (n == 1) {
                        return new ChatResponse(
                                new Message.AssistantMessage(
                                        List.of(
                                                new ContentBlock.ToolCallBlock("tc-1", "tool_one", "{}"),
                                                new ContentBlock.ToolCallBlock("tc-2", "tool_two", "{}")),
                                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                                StopReason.TOOL_USE, TokenUsage.ZERO, MODEL_A.id());
                    }
                    return new ChatResponse(Message.AssistantMessage.text("reply-" + n),
                            StopReason.END_TURN, TokenUsage.ZERO, MODEL_A.id());
                };

                AgentTool t1 = tool("tool_one", ToolExecutionMode.SEQUENTIAL, true, (ctx, args) -> {
                    inTool1.countDown();
                    try {
                        assertTrue(releaseTool1.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return ToolResult.ok("t1-ok");
                });
                AgentTool t2 = tool("tool_two", ToolExecutionMode.SEQUENTIAL, true, (ctx, args) -> {
                    tool2Execs.incrementAndGet();
                    return ToolResult.ok("t2-ok");
                });

                try (AgentRuntime podA = AgentRuntime.builder()
                        .instanceId("pod-a")
                        .provider(provider).model(MODEL_A)
                        .tools(t1, t2).permissionPolicy(PermissionPolicy.allowAll())
                        .sessionStore(store).leaseManager(leases).controlPlane(controlPlane)
                        .build();
                     AgentRuntime podB = AgentRuntime.builder()
                        .instanceId("pod-b")
                        .provider(provider).model(MODEL_A)
                        .tools(t1, t2).permissionPolicy(PermissionPolicy.allowAll())
                        .sessionStore(store).leaseManager(leases).controlPlane(controlPlane)
                        .build()) {

                    AgentSession sessA = podA.openSession("case2-ctrl", Principal.of("u1"));
                    AgentSession sessB = podB.openSession("case2-ctrl", Principal.of("u1"));

                    Future<RunResult> runA = exec.submit(() -> sessA.prompt("initial"));
                    assertTrue(inTool1.await(3, TimeUnit.SECONDS));

                    // Default ConcurrentRunPolicy.REJECT rejects on Pod B
                    assertThrows(SessionBusyException.class, () -> sessB.prompt("rejected"));

                    // ConcurrentRunPolicy.STEER on Pod B queues steer and returns QUEUED
                    RunResult steerRes = sessB.prompt("steer-from-podB",
                            RunOptions.builder().concurrentRunPolicy(ConcurrentRunPolicy.STEER).build(), null);
                    assertEquals(RunTerminationReason.QUEUED, steerRes.terminationReason());

                    // ConcurrentRunPolicy.FOLLOW_UP on Pod B queues follow-up and returns QUEUED
                    RunResult fuRes = sessB.prompt("followup-from-podB",
                            RunOptions.builder().concurrentRunPolicy(ConcurrentRunPolicy.FOLLOW_UP).build(), null);
                    assertEquals(RunTerminationReason.QUEUED, fuRes.terminationReason());

                    releaseTool1.countDown();
                    RunResult finalA = runA.get(5, TimeUnit.SECONDS);

                    assertEquals(RunTerminationReason.COMPLETED, finalA.terminationReason());
                    assertEquals(2, finalA.turnsExecuted(), "Pod A must execute initial turn + queued follow-up turn");
                    assertEquals(0, tool2Execs.get(), "tool_two must be skipped due to cross-pod Steer");
                    assertTrue(promptsSeen.contains("steer-from-podB"), "Expected steer text in LLM history: " + promptsSeen);
                    assertTrue(promptsSeen.contains("followup-from-podB"), "Expected follow-up text in LLM history: " + promptsSeen);
                }
            }

            // Subcase 2b: Cross-pod /abort + ConcurrentRunPolicy.INTERRUPT
            {
                InMemorySessionStore store = new InMemorySessionStore();
                InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
                InMemoryRunControlPlane controlPlane = new InMemoryRunControlPlane();

                CountDownLatch inSlowModel = new CountDownLatch(1);
                AtomicInteger modelCalls = new AtomicInteger();

                LlmProvider provider = (req, sig, onEvent) -> {
                    int n = modelCalls.incrementAndGet();
                    if (n == 1) {
                        inSlowModel.countDown();
                        while (!sig.isAborted()) {
                            try {
                                Thread.sleep(10);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                break;
                            }
                        }
                        sig.throwIfAborted();
                    }
                    return new ChatResponse(Message.AssistantMessage.text("after-interrupt"),
                            StopReason.END_TURN, TokenUsage.ZERO, MODEL_A.id());
                };

                try (AgentRuntime podA = AgentRuntime.builder()
                        .instanceId("pod-a").provider(provider).model(MODEL_A)
                        .sessionStore(store).leaseManager(leases).controlPlane(controlPlane).build();
                     AgentRuntime podB = AgentRuntime.builder()
                        .instanceId("pod-b").provider(provider).model(MODEL_A)
                        .concurrentRunPolicy(ConcurrentRunPolicy.INTERRUPT)
                        .interruptGracePeriod(Duration.ofSeconds(3))
                        .sessionStore(store).leaseManager(leases).controlPlane(controlPlane).build()) {

                    AgentSession sessA = podA.openSession("case2-int", Principal.of("u1"));
                    AgentSession sessB = podB.openSession("case2-int", Principal.of("u1"));

                    Future<RunResult> runA = exec.submit(() -> sessA.prompt("slow turn"));
                    assertTrue(inSlowModel.await(3, TimeUnit.SECONDS));

                    // Pod B interrupts Pod A across pods and takes over cleanly
                    RunResult resB = sessB.prompt("urgent override");
                    RunResult resA = runA.get(3, TimeUnit.SECONDS);

                    assertEquals(StopReason.ABORTED, resA.stopReason());
                    assertEquals(RunTerminationReason.ABORTED, resA.terminationReason());
                    assertEquals(RunTerminationReason.COMPLETED, resB.terminationReason());
                    assertEquals("after-interrupt", resB.finalText());
                }
            }

            // Subcase 2c: Follow-Up Evaporation Race stress test (zero lost follow-ups across exit boundary)
            {
                InMemorySessionStore store = new InMemorySessionStore();
                InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
                InMemoryRunControlPlane controlPlane = new InMemoryRunControlPlane();

                List<String> executedPrompts = new CopyOnWriteArrayList<>();
                LlmProvider fastProvider = (req, sig, onEvent) -> {
                    Message last = req.messages().get(req.messages().size() - 1);
                    executedPrompts.add(last.plainText());
                    return new ChatResponse(Message.AssistantMessage.text("ok:" + last.plainText()),
                            StopReason.END_TURN, TokenUsage.ZERO, MODEL_A.id());
                };

                try (AgentRuntime podA = AgentRuntime.builder()
                        .instanceId("pod-a").provider(fastProvider).model(MODEL_A)
                        .concurrentRunPolicy(ConcurrentRunPolicy.FOLLOW_UP)
                        .sessionStore(store).leaseManager(leases).controlPlane(controlPlane).build();
                     AgentRuntime podB = AgentRuntime.builder()
                        .instanceId("pod-b").provider(fastProvider).model(MODEL_A)
                        .concurrentRunPolicy(ConcurrentRunPolicy.FOLLOW_UP)
                        .sessionStore(store).leaseManager(leases).controlPlane(controlPlane).build()) {

                    int rounds = 30;
                    for (int i = 0; i < rounds; i++) {
                        String sid = "case2-race-" + i;
                        String p1 = "turn1-" + i;
                        String p2 = "followup-" + i;
                        CountDownLatch go = new CountDownLatch(1);
                        AgentSession sessA = podA.openSession(sid, Principal.of("u1"));
                        AgentSession sessB = podB.openSession(sid, Principal.of("u1"));

                        Future<RunResult> fA = exec.submit(() -> {
                            go.await();
                            return sessA.prompt(p1);
                        });
                        Future<RunResult> fB = exec.submit(() -> {
                            go.await();
                            return sessB.prompt(p2);
                        });
                        go.countDown();
                        fA.get(5, TimeUnit.SECONDS);
                        fB.get(5, TimeUnit.SECONDS);

                        long countP1 = executedPrompts.stream().filter(p1::equals).count();
                        long countP2 = executedPrompts.stream().filter(p2::equals).count();
                        assertEquals(1L, countP1, "Turn 1 must execute once for round " + i);
                        assertEquals(1L, countP2, "Follow-up must NEVER evaporate for round " + i);
                    }
                }
            }
        } finally {
            HuskyExecutors.close(exec);
        }
    }

    // =========================================================================
    // Case 3: Mixed-Batch Suspend on Pod A -> Resume on Pod B (modified args, reject, chained approval)
    // =========================================================================
    @Test
    void case3_mixedBatchSuspendOnPodAResumeOnPodBModifiedRejectAndChained() {
        InMemorySessionStore store = new InMemorySessionStore();
        InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
        InMemoryRunControlPlane controlPlane = new InMemoryRunControlPlane();

        AtomicInteger readExecs = new AtomicInteger();
        AtomicInteger refundExecs = new AtomicInteger();
        AtomicInteger emailExecs = new AtomicInteger();
        AtomicInteger deleteExecs = new AtomicInteger();
        AtomicReference<Map<String, Object>> capturedRefundArgs = new AtomicReference<>();

        AgentTool readOrder = tool("read_order", ToolExecutionMode.SEQUENTIAL, true, (ctx, args) -> {
            readExecs.incrementAndGet();
            return ToolResult.ok("order=O-1,total=100");
        });
        AgentTool refundOrder = tool("refund_order", ToolExecutionMode.SEQUENTIAL, false, (ctx, args) -> {
            refundExecs.incrementAndGet();
            capturedRefundArgs.set(args);
            return ToolResult.ok("refunded:" + args.get("amount"));
        });
        AgentTool sendEmail = tool("send_email", ToolExecutionMode.SEQUENTIAL, true, (ctx, args) -> {
            emailExecs.incrementAndGet();
            return ToolResult.ok("emailed");
        });
        AgentTool deleteAccount = tool("delete_account", ToolExecutionMode.SEQUENTIAL, false, (ctx, args) -> {
            deleteExecs.incrementAndGet();
            return ToolResult.ok("deleted");
        });

        // Subcase 3a: Mixed batch [read_order, refund_order, send_email] with user-modified args on Pod B
        {
            AtomicInteger step = new AtomicInteger();
            LlmProvider provider = (req, sig, onEvent) -> {
                if (step.incrementAndGet() == 1) {
                    return new ChatResponse(
                            new Message.AssistantMessage(
                                    List.of(
                                            new ContentBlock.ToolCallBlock("c1", "read_order", "{\"orderId\":\"O-1\"}"),
                                            new ContentBlock.ToolCallBlock("c2", "refund_order", "{\"orderId\":\"O-1\",\"amount\":100}"),
                                            new ContentBlock.ToolCallBlock("c3", "send_email", "{\"to\":\"u@test\"}")),
                                    StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                            StopReason.TOOL_USE, TokenUsage.ZERO, MODEL_A.id());
                }
                return new ChatResponse(Message.AssistantMessage.text("all-complete"),
                        StopReason.END_TURN, TokenUsage.ZERO, MODEL_A.id());
            };

            try (AgentRuntime podA = AgentRuntime.builder()
                    .instanceId("pod-a").provider(provider).model(MODEL_A)
                    .tools(readOrder, refundOrder, sendEmail)
                    .permissionPolicy(PermissionPolicy.requireApprovalForWrites())
                    .approvalMode(ApprovalMode.SUSPEND)
                    .sessionStore(store).leaseManager(leases).controlPlane(controlPlane).build();
                 AgentRuntime podB = AgentRuntime.builder()
                    .instanceId("pod-b").provider(provider).model(MODEL_A)
                    .tools(readOrder, refundOrder, sendEmail)
                    .permissionPolicy(PermissionPolicy.requireApprovalForWrites())
                    .approvalMode(ApprovalMode.SUSPEND)
                    .sessionStore(store).leaseManager(leases).controlPlane(controlPlane).build()) {

                List<AgentEvent> podAEvents = new CopyOnWriteArrayList<>();
                AgentSession sessA = podA.openSession("case3-mod", Principal.of("u1"));
                RunResult suspended = sessA.prompt("process refund", podAEvents::add);

                assertEquals(StopReason.TOOL_USE, suspended.stopReason());
                assertEquals(RunTerminationReason.SUSPENDED_WAITING_APPROVAL, suspended.terminationReason());
                assertTrue(suspended.pendingApproval().isPresent());
                PendingApprovalInfo info = suspended.pendingApproval().get();
                assertEquals("c2", info.toolCallId());
                assertEquals("refund_order", info.toolName());
                assertFalse(leases.isLeased("case3-mod"), "Lease must be released immediately on suspension");
                assertEquals(1, readExecs.get());
                assertEquals(0, refundExecs.get());
                assertEquals(0, emailExecs.get());
                assertTrue(podAEvents.stream().anyMatch(AgentEvent.ApprovalRequested.class::isInstance));

                // Resume on Pod B with modified amount=25
                List<AgentEvent> podBEvents = new CopyOnWriteArrayList<>();
                AgentSession sessB = podB.openSession("case3-mod", Principal.of("u1"));
                RunResult resumed = sessB.resumeApproval(
                        info.approvalId(),
                        ApprovalDecision.approveOnceWithModifiedArgs("{\"orderId\":\"O-1\",\"amount\":25}"),
                        podBEvents::add);

                assertEquals(RunTerminationReason.COMPLETED, resumed.terminationReason());
                assertEquals("all-complete", resumed.finalText());
                assertEquals(1, readExecs.get(), "read_order must NOT re-execute on resume");
                assertEquals(1, refundExecs.get());
                assertEquals(1, emailExecs.get());
                assertEquals(25, ((Number) capturedRefundArgs.get().get("amount")).intValue());
                assertTrue(podBEvents.stream().anyMatch(e -> e instanceof AgentEvent.ApprovalResolved ar && ar.approved() && ar.modified()));

                // Verify single complete ToolMessage in exact original call order [c1, c2, c3]
                List<Message.ToolMessage> toolMessages = SessionProjector.deriveMessages(sessB.history()).stream()
                        .filter(Message.ToolMessage.class::isInstance)
                        .map(Message.ToolMessage.class::cast)
                        .toList();
                assertEquals(1, toolMessages.size());
                List<ContentBlock.ToolResultBlock> results = toolMessages.get(0).toolResults();
                assertEquals(List.of("c1", "c2", "c3"), results.stream().map(ContentBlock.ToolResultBlock::toolCallId).toList());
                assertTrue(results.get(1).plainText().contains("[Approved with user-modified arguments:"));
                assertTrue(results.get(1).plainText().contains("refunded:25"));
                assertEquals("emailed", results.get(2).plainText());
                assertTrue(SessionProjector.project(sessB.history()).activePendingApproval().isEmpty());
            }
        }

        // Subcase 3b: Reject on Pod B
        {
            refundExecs.set(0);
            AtomicInteger step = new AtomicInteger();
            LlmProvider provider = (req, sig, onEvent) -> {
                if (step.incrementAndGet() == 1) {
                    return new ChatResponse(
                            new Message.AssistantMessage(
                                    List.of(new ContentBlock.ToolCallBlock("r1", "refund_order", "{\"amount\":999}")),
                                    StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                            StopReason.TOOL_USE, TokenUsage.ZERO, MODEL_A.id());
                }
                return new ChatResponse(Message.AssistantMessage.text("understood-rejected"),
                        StopReason.END_TURN, TokenUsage.ZERO, MODEL_A.id());
            };

            try (AgentRuntime podA = AgentRuntime.builder()
                    .instanceId("pod-a").provider(provider).model(MODEL_A)
                    .tools(refundOrder).permissionPolicy(PermissionPolicy.requireApprovalForWrites())
                    .approvalMode(ApprovalMode.SUSPEND)
                    .sessionStore(store).leaseManager(leases).controlPlane(controlPlane).build();
                 AgentRuntime podB = AgentRuntime.builder()
                    .instanceId("pod-b").provider(provider).model(MODEL_A)
                    .tools(refundOrder).permissionPolicy(PermissionPolicy.requireApprovalForWrites())
                    .approvalMode(ApprovalMode.SUSPEND)
                    .sessionStore(store).leaseManager(leases).controlPlane(controlPlane).build()) {

                RunResult suspended = podA.openSession("case3-rej", Principal.of("u1")).prompt("big refund");
                String approvalId = suspended.pendingApproval().orElseThrow().approvalId();

                RunResult resumed = podB.openSession("case3-rej", Principal.of("u1"))
                        .resumeApproval(approvalId, ApprovalDecision.reject("Too high"));
                assertEquals(RunTerminationReason.COMPLETED, resumed.terminationReason());
                assertEquals("understood-rejected", resumed.finalText());
                assertEquals(0, refundExecs.get(), "Rejected tool must NOT execute");

                Message.ToolMessage tm = SessionProjector.deriveMessages(store.getActiveBranch("case3-rej")).stream()
                        .filter(Message.ToolMessage.class::isInstance)
                        .map(Message.ToolMessage.class::cast)
                        .findFirst().orElseThrow();
                assertTrue(tm.toolResults().get(0).isError());
                assertTrue(tm.toolResults().get(0).plainText().contains("Too high"));
            }
        }

        // Subcase 3c: Chained second approval inside the same batch
        {
            readExecs.set(0);
            refundExecs.set(0);
            deleteExecs.set(0);
            AtomicInteger step = new AtomicInteger();
            LlmProvider provider = (req, sig, onEvent) -> {
                if (step.incrementAndGet() == 1) {
                    return new ChatResponse(
                            new Message.AssistantMessage(
                                    List.of(
                                            new ContentBlock.ToolCallBlock("ch1", "read_order", "{}"),
                                            new ContentBlock.ToolCallBlock("ch2", "refund_order", "{\"amount\":10}"),
                                            new ContentBlock.ToolCallBlock("ch3", "delete_account", "{}")),
                                    StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                            StopReason.TOOL_USE, TokenUsage.ZERO, MODEL_A.id());
                }
                return new ChatResponse(Message.AssistantMessage.text("chained-done"),
                        StopReason.END_TURN, TokenUsage.ZERO, MODEL_A.id());
            };

            try (AgentRuntime podA = AgentRuntime.builder()
                    .instanceId("pod-a").provider(provider).model(MODEL_A)
                    .tools(readOrder, refundOrder, deleteAccount)
                    .permissionPolicy(PermissionPolicy.requireApprovalForWrites())
                    .approvalMode(ApprovalMode.SUSPEND)
                    .sessionStore(store).leaseManager(leases).controlPlane(controlPlane).build();
                 AgentRuntime podB = AgentRuntime.builder()
                    .instanceId("pod-b").provider(provider).model(MODEL_A)
                    .tools(readOrder, refundOrder, deleteAccount)
                    .permissionPolicy(PermissionPolicy.requireApprovalForWrites())
                    .approvalMode(ApprovalMode.SUSPEND)
                    .sessionStore(store).leaseManager(leases).controlPlane(controlPlane).build()) {

                RunResult susp1 = podA.openSession("case3-chain", Principal.of("u1")).prompt("refund and delete");
                assertEquals(RunTerminationReason.SUSPENDED_WAITING_APPROVAL, susp1.terminationReason());
                assertEquals("refund_order", susp1.pendingApproval().orElseThrow().toolName());

                // Pod B approves refund_order -> suspends AGAIN at delete_account!
                RunResult susp2 = podB.openSession("case3-chain", Principal.of("u1"))
                        .resumeApproval(susp1.pendingApproval().get().approvalId(), ApprovalDecision.approveOnce());
                assertEquals(RunTerminationReason.SUSPENDED_WAITING_APPROVAL, susp2.terminationReason());
                assertEquals("delete_account", susp2.pendingApproval().orElseThrow().toolName());
                assertEquals(1, readExecs.get());
                assertEquals(1, refundExecs.get());
                assertEquals(0, deleteExecs.get());

                // Pod A approves delete_account -> finishes batch + LLM call!
                RunResult done = podA.openSession("case3-chain", Principal.of("u1"))
                        .resumeApproval(susp2.pendingApproval().get().approvalId(), ApprovalDecision.approveOnce());
                assertEquals(RunTerminationReason.COMPLETED, done.terminationReason());
                assertEquals("chained-done", done.finalText());
                assertEquals(1, readExecs.get());
                assertEquals(1, refundExecs.get());
                assertEquals(1, deleteExecs.get());

                Message.ToolMessage tm = SessionProjector.deriveMessages(store.getActiveBranch("case3-chain")).stream()
                        .filter(Message.ToolMessage.class::isInstance)
                        .map(Message.ToolMessage.class::cast)
                        .findFirst().orElseThrow();
                assertEquals(List.of("ch1", "ch2", "ch3"),
                        tm.toolResults().stream().map(ContentBlock.ToolResultBlock::toolCallId).toList());
            }
        }
    }

    // =========================================================================
    // Case 4: Dangling Approval + New User Message (REJECT_UNTIL_RESOLVED & SUPERSEDE_AND_CONTINUE)
    // =========================================================================
    @Test
    void case4_danglingApprovalRejectUntilResolvedAndSupersedeAndContinue() {
        InMemorySessionStore store = new InMemorySessionStore();
        InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
        InMemoryRunControlPlane controlPlane = new InMemoryRunControlPlane();

        AtomicInteger step = new AtomicInteger();
        List<List<Message>> seenRequests = new CopyOnWriteArrayList<>();

        LlmProvider provider = (req, sig, onEvent) -> {
            seenRequests.add(List.copyOf(req.messages()));
            if (step.incrementAndGet() == 1) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(
                                        new ContentBlock.ToolCallBlock("d1", "read_info", "{}"),
                                        new ContentBlock.ToolCallBlock("d2", "refund_order", "{}")),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL_A.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("moved-on"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL_A.id());
        };

        AgentTool readInfo = tool("read_info", ToolExecutionMode.SEQUENTIAL, true, (ctx, args) -> ToolResult.ok("info-ok"));
        AgentTool refund = tool("refund_order", ToolExecutionMode.SEQUENTIAL, false, (ctx, args) -> ToolResult.ok("refunded"));

        try (AgentRuntime podA = AgentRuntime.builder()
                .instanceId("pod-a").provider(provider).model(MODEL_A)
                .tools(readInfo, refund)
                .permissionPolicy(PermissionPolicy.requireApprovalForWrites())
                .approvalMode(ApprovalMode.SUSPEND)
                .sessionStore(store).leaseManager(leases).controlPlane(controlPlane).build();
             AgentRuntime podBReject = AgentRuntime.builder()
                .instanceId("pod-b-rej").provider(provider).model(MODEL_A)
                .tools(readInfo, refund)
                .permissionPolicy(PermissionPolicy.requireApprovalForWrites())
                .approvalMode(ApprovalMode.SUSPEND)
                .pendingApprovalPolicy(PendingApprovalPolicy.REJECT_UNTIL_RESOLVED)
                .sessionStore(store).leaseManager(leases).controlPlane(controlPlane).build();
             AgentRuntime podBSupersede = AgentRuntime.builder()
                .instanceId("pod-b-sup").provider(provider).model(MODEL_A)
                .tools(readInfo, refund)
                .permissionPolicy(PermissionPolicy.requireApprovalForWrites())
                .approvalMode(ApprovalMode.SUSPEND)
                .pendingApprovalPolicy(PendingApprovalPolicy.SUPERSEDE_AND_CONTINUE)
                .sessionStore(store).leaseManager(leases).controlPlane(controlPlane).build()) {

            RunResult suspended = podA.openSession("case4-sess", Principal.of("u1")).prompt("do refund");
            assertEquals(RunTerminationReason.SUSPENDED_WAITING_APPROVAL, suspended.terminationReason());
            String approvalId = suspended.pendingApproval().orElseThrow().approvalId();

            // REJECT_UNTIL_RESOLVED throws PendingApprovalConflictException
            PendingApprovalConflictException conflict = assertThrows(PendingApprovalConflictException.class,
                    () -> podBReject.openSession("case4-sess", Principal.of("u1")).prompt("ignore approval"));
            assertEquals("case4-sess", conflict.sessionId());
            assertEquals(approvalId, conflict.approvalId());

            // SUPERSEDE_AND_CONTINUE closes dangling ToolMessage and proceeds cleanly
            RunResult continued = podBSupersede.openSession("case4-sess", Principal.of("u1")).prompt("actually tell me a joke");
            assertEquals(RunTerminationReason.COMPLETED, continued.terminationReason());
            assertEquals("moved-on", continued.finalText());

            SessionProjection proj = SessionProjector.project(store.getActiveBranch("case4-sess"));
            assertTrue(proj.activePendingApproval().isEmpty(), "Pending approval must be cleared after superseding");

            // Verify LLM step 2 received [User, Assistant(d1,d2), ToolMessage(d1=ok, d2=superseded), User("actually...")]
            List<Message> step2Msgs = seenRequests.get(1);
            assertEquals(4, step2Msgs.size());
            assertInstanceOf(Message.ToolMessage.class, step2Msgs.get(2));
            Message.ToolMessage closedTm = (Message.ToolMessage) step2Msgs.get(2);
            assertEquals(2, closedTm.toolResults().size());
            assertFalse(closedTm.toolResults().get(0).isError());
            assertEquals("info-ok", closedTm.toolResults().get(0).plainText());
            assertTrue(closedTm.toolResults().get(1).isError());
            assertTrue(closedTm.toolResults().get(1).plainText().contains("Superseded"));
        }
    }

    // =========================================================================
    // Case 5: Duplicate resumeApproval on Pod B & Pod C executes strictly once
    // =========================================================================
    @Test
    void case5_duplicateConcurrentResumeApprovalExecutesStrictlyOnce() throws Exception {
        InMemorySessionStore store = new InMemorySessionStore();
        InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
        InMemoryRunControlPlane controlPlane = new InMemoryRunControlPlane();

        AtomicInteger refundExecs = new AtomicInteger();
        AtomicInteger step = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            if (step.incrementAndGet() == 1) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("dup-1", "refund_order", "{}")),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL_A.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("paid-once"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL_A.id());
        };
        AgentTool refund = tool("refund_order", ToolExecutionMode.SEQUENTIAL, false, (ctx, args) -> {
            refundExecs.incrementAndGet();
            try {
                Thread.sleep(40);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return ToolResult.ok("refunded");
        });

        ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor();
        try (AgentRuntime podA = AgentRuntime.builder()
                .instanceId("pod-a").provider(provider).model(MODEL_A)
                .tools(refund).permissionPolicy(PermissionPolicy.requireApprovalForWrites())
                .approvalMode(ApprovalMode.SUSPEND)
                .sessionStore(store).leaseManager(leases).controlPlane(controlPlane).build();
             AgentRuntime podB = AgentRuntime.builder()
                .instanceId("pod-b").provider(provider).model(MODEL_A)
                .tools(refund).permissionPolicy(PermissionPolicy.requireApprovalForWrites())
                .approvalMode(ApprovalMode.SUSPEND)
                .sessionStore(store).leaseManager(leases).controlPlane(controlPlane).build();
             AgentRuntime podC = AgentRuntime.builder()
                .instanceId("pod-c").provider(provider).model(MODEL_A)
                .tools(refund).permissionPolicy(PermissionPolicy.requireApprovalForWrites())
                .approvalMode(ApprovalMode.SUSPEND)
                .sessionStore(store).leaseManager(leases).controlPlane(controlPlane).build()) {

            RunResult suspended = podA.openSession("case5-dup", Principal.of("u1")).prompt("refund");
            String approvalId = suspended.pendingApproval().orElseThrow().approvalId();

            CountDownLatch startGate = new CountDownLatch(1);
            AtomicInteger successes = new AtomicInteger();
            AtomicInteger rejections = new AtomicInteger();

            Runnable resumeTaskB = () -> {
                try {
                    startGate.await();
                    RunResult r = podB.openSession("case5-dup", Principal.of("u1"))
                            .resumeApproval(approvalId, ApprovalDecision.approveOnce());
                    if (r.terminationReason() == RunTerminationReason.COMPLETED) {
                        successes.incrementAndGet();
                    }
                } catch (IllegalStateException expected) {
                    rejections.incrementAndGet();
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            };
            Runnable resumeTaskC = () -> {
                try {
                    startGate.await();
                    RunResult r = podC.openSession("case5-dup", Principal.of("u1"))
                            .resumeApproval(approvalId, ApprovalDecision.approveOnce());
                    if (r.terminationReason() == RunTerminationReason.COMPLETED) {
                        successes.incrementAndGet();
                    }
                } catch (IllegalStateException expected) {
                    rejections.incrementAndGet();
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            };

            Future<?> fB = exec.submit(resumeTaskB);
            Future<?> fC = exec.submit(resumeTaskC);
            startGate.countDown();
            fB.get(5, TimeUnit.SECONDS);
            fC.get(5, TimeUnit.SECONDS);

            assertEquals(1, successes.get(), "Exactly one pod must win approval claim");
            assertEquals(1, rejections.get(), "Duplicate concurrent pod must be rejected");
            assertEquals(1, refundExecs.get(), "Side-effecting tool must execute strictly once");

            // Sequential replay after completion must ALSO fail
            assertThrows(IllegalStateException.class, () ->
                    podC.openSession("case5-dup", Principal.of("u1"))
                            .resumeApproval(approvalId, ApprovalDecision.approveOnce()));
            assertEquals(1, refundExecs.get());
        } finally {
            HuskyExecutors.close(exec);
        }
    }

    // =========================================================================
    // Case 6: Stale Lease Fencing & Heartbeat Lease Loss Protection
    // =========================================================================
    @Test
    void case6_staleLeaseFencingBlocksZombiePodAndHeartbeatAbortsLostLease() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-04T12:00:00Z"));
        InMemorySessionStore store = new InMemorySessionStore();
        InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager(clock);
        InMemoryRunControlPlane controlPlane = new InMemoryRunControlPlane();

        CountDownLatch podAInModel = new CountDownLatch(1);
        CountDownLatch podABlocked = new CountDownLatch(1);
        AtomicReference<String> abortReasonObserved = new AtomicReference<>();

        LlmProvider podAProvider = (req, sig, onEvent) -> {
            podAInModel.countDown();
            while (!sig.isAborted()) {
                try {
                    if (podABlocked.await(15, TimeUnit.MILLISECONDS)) {
                        break;
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if (sig.isAborted()) {
                abortReasonObserved.set(sig.reason());
                sig.throwIfAborted();
            }
            return new ChatResponse(Message.AssistantMessage.text("zombie-response"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL_A.id());
        };

        LlmProvider podBProvider = (req, sig, onEvent) -> new ChatResponse(
                Message.AssistantMessage.text("healthy-podB-response"),
                StopReason.END_TURN, TokenUsage.ZERO, MODEL_A.id());

        ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor();
        try (AgentRuntime podA = AgentRuntime.builder()
                .instanceId("pod-a").provider(podAProvider).model(MODEL_A)
                .leaseTtl(Duration.ofMillis(90))
                .sessionStore(store).leaseManager(leases).controlPlane(controlPlane).build();
             AgentRuntime podB = AgentRuntime.builder()
                .instanceId("pod-b").provider(podBProvider).model(MODEL_A)
                .leaseTtl(Duration.ofSeconds(30))
                .sessionStore(store).leaseManager(leases).controlPlane(controlPlane).build()) {

            Future<RunResult> runA = exec.submit(() -> podA.openSession("case6-fence", Principal.of("u1")).prompt("start on A"));
            assertTrue(podAInModel.await(3, TimeUnit.SECONDS));

            // Simulate long GC pause on Pod A: advance clock past Pod A's lease TTL
            clock.advance(Duration.ofSeconds(5));

            // Pod B legitimately takes over the expired lease (token=2) and completes a turn (fencing epoch=2)
            RunResult resB = podB.openSession("case6-fence", Principal.of("u1")).prompt("takeover on B");
            assertEquals("healthy-podB-response", resB.finalText());

            // Verify Pod A's heartbeat detects lease loss and immediately aborts Pod A
            RunResult resA = runA.get(3, TimeUnit.SECONDS);
            assertEquals(StopReason.ABORTED, resA.stopReason());
            assertEquals("Session lease lost", abortReasonObserved.get());

            // Also verify direct fenced write with stale token 1 is strictly rejected by SessionStore
            assertThrows(StaleSessionWriteException.class, () ->
                    store.appendToLeafFenced("case6-fence", 1L, parentId ->
                            new SessionEntry.MessageEntry("zombie-entry", parentId, Instant.now(),
                                    Message.AssistantMessage.text("corrupted"))));

            // SessionStore contains Pod B's clean message and zero zombie writes
            List<Message> msgs = SessionProjector.deriveMessages(store.getActiveBranch("case6-fence"));
            assertTrue(msgs.stream().anyMatch(m -> "healthy-podB-response".equals(m.plainText())));
            assertTrue(msgs.stream().noneMatch(m -> "zombie-response".equals(m.plainText()) || "corrupted".equals(m.plainText())));
        } finally {
            podABlocked.countDown();
            HuskyExecutors.close(exec);
        }
    }

    // =========================================================================
    // Case 7: Graceful Shutdown (SIGTERM drain at step boundary + straggler force abort)
    // =========================================================================
    @Test
    void case7_shutdownGracefullyDrainsAtStepBoundaryAndRejectsNewRuns() throws Exception {
        ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor();
        try {
            // Subcase 7a: Clean drain at next step boundary
            {
                InMemorySessionStore store = new InMemorySessionStore();
                InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
                InMemoryRunControlPlane controlPlane = new InMemoryRunControlPlane();

                CountDownLatch inStep1 = new CountDownLatch(1);
                CountDownLatch releaseStep1 = new CountDownLatch(1);
                AtomicInteger llmCalls = new AtomicInteger();

                LlmProvider provider = (req, sig, onEvent) -> {
                    int n = llmCalls.incrementAndGet();
                    if (n == 1) {
                        inStep1.countDown();
                        try {
                            assertTrue(releaseStep1.await(5, TimeUnit.SECONDS));
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return new ChatResponse(
                                new Message.AssistantMessage(
                                        List.of(new ContentBlock.ToolCallBlock("s1", "noop", "{}")),
                                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                                StopReason.TOOL_USE, TokenUsage.ZERO, MODEL_A.id());
                    }
                    return new ChatResponse(Message.AssistantMessage.text("step-2-on-podB"),
                            StopReason.END_TURN, TokenUsage.ZERO, MODEL_A.id());
                };
                AgentTool noop = tool("noop", ToolExecutionMode.SEQUENTIAL, true, (ctx, args) -> ToolResult.ok("noop-ok"));

                try (AgentRuntime podA = AgentRuntime.builder()
                        .instanceId("pod-a").provider(provider).model(MODEL_A)
                        .tools(noop).permissionPolicy(PermissionPolicy.allowAll())
                        .sessionStore(store).leaseManager(leases).controlPlane(controlPlane).build();
                     AgentRuntime podB = AgentRuntime.builder()
                        .instanceId("pod-b").provider(provider).model(MODEL_A)
                        .tools(noop).permissionPolicy(PermissionPolicy.allowAll())
                        .sessionStore(store).leaseManager(leases).controlPlane(controlPlane).build()) {

                    Future<RunResult> runA = exec.submit(() -> podA.openSession("case7-drain", Principal.of("u1")).prompt("go"));
                    assertTrue(inStep1.await(3, TimeUnit.SECONDS));

                    Future<Boolean> shutdownFuture = exec.submit(() -> podA.shutdownGracefully(Duration.ofSeconds(5)));

                    // Wait until shuttingDown is visible, then verify new runs are rejected with RuntimeShuttingDownException
                    long waitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                    while (!podA.isShuttingDown() && System.nanoTime() < waitDeadline) {
                        Thread.sleep(5);
                    }
                    assertTrue(podA.isShuttingDown());
                    assertThrows(RuntimeShuttingDownException.class,
                            () -> podA.openSession("case7-new", Principal.of("u1")).prompt("blocked"));

                    releaseStep1.countDown();
                    boolean drainedCleanly = shutdownFuture.get(5, TimeUnit.SECONDS);
                    RunResult resA = runA.get(5, TimeUnit.SECONDS);

                    assertTrue(drainedCleanly, "Step 1 should drain cleanly before step 2");
                    assertEquals(1, resA.stepsExecuted(), "Must stop cleanly after step 1 without calling step 2");
                    assertFalse(leases.isLeased("case7-drain"), "Lease must be released after graceful drain");

                    // Pod B can immediately continue the session cleanly
                    RunResult resB = podB.openSession("case7-drain", Principal.of("u1")).prompt("continue");
                    assertEquals("step-2-on-podB", resB.finalText());
                }
            }

            // Subcase 7b: Force-abort straggler when gracePeriod expires
            {
                InMemorySessionStore store = new InMemorySessionStore();
                InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
                CountDownLatch stuck = new CountDownLatch(1);

                LlmProvider hungProvider = (req, sig, onEvent) -> {
                    stuck.countDown();
                    while (!sig.isAborted()) {
                        try {
                            Thread.sleep(10);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                    sig.throwIfAborted();
                    return new ChatResponse(Message.AssistantMessage.text("never"),
                            StopReason.END_TURN, TokenUsage.ZERO, MODEL_A.id());
                };

                try (AgentRuntime podA = AgentRuntime.builder()
                        .instanceId("pod-a-hung").provider(hungProvider).model(MODEL_A)
                        .sessionStore(store).leaseManager(leases).build()) {

                    Future<RunResult> runA = exec.submit(() -> podA.openSession("case7-hung", Principal.of("u1")).prompt("hang"));
                    assertTrue(stuck.await(3, TimeUnit.SECONDS));

                    boolean drained = podA.shutdownGracefully(Duration.ofMillis(80));
                    assertFalse(drained, "Hung straggler should require force-abort");
                    RunResult resA = runA.get(3, TimeUnit.SECONDS);
                    assertEquals(StopReason.ABORTED, resA.stopReason());
                    assertFalse(leases.isLeased("case7-hung"), "Leases owned by podA must be released");
                }
            }
        } finally {
            HuskyExecutors.close(exec);
        }
    }

    // =========================================================================
    // Case 8: Worker Crash Self-Healing + ToolContext.idempotencyKey()
    // =========================================================================
    @Test
    void case8_workerCrashSelfHealsUnclosedToolCallsAndExposesIdempotencyKey() {
        InMemorySessionStore store = new InMemorySessionStore();
        InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
        InMemoryRunControlPlane controlPlane = new InMemoryRunControlPlane();

        // Simulate Pod A OOM crash right after persisting AssistantMessage(tool_calls=[crash-1, crash-2])
        store.append("case8-crash", new SessionEntry.MessageEntry(
                "e1", null, Instant.now(), Message.UserMessage.of("trigger tools")));
        store.append("case8-crash", new SessionEntry.MessageEntry(
                "e2", "e1", Instant.now(),
                new Message.AssistantMessage(
                        List.of(
                                new ContentBlock.ToolCallBlock("crash-1", "charge_card", "{\"amt\":10}"),
                                new ContentBlock.ToolCallBlock("crash-2", "send_receipt", "{}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of())));

        List<List<Message>> requestsSeen = new CopyOnWriteArrayList<>();
        AtomicReference<String> observedIdempotencyKey = new AtomicReference<>();
        AtomicReference<String> observedRunId = new AtomicReference<>();
        AtomicReference<String> observedAssistantEntryId = new AtomicReference<>();
        AtomicInteger step = new AtomicInteger();

        LlmProvider provider = (req, sig, onEvent) -> {
            requestsSeen.add(List.copyOf(req.messages()));
            if (step.incrementAndGet() == 1) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("fresh-call-99", "charge_card", "{\"amt\":10}")),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL_A.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("healed-and-charged"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL_A.id());
        };

        AgentTool chargeCard = tool("charge_card", ToolExecutionMode.SEQUENTIAL, true, (ctx, args) -> {
            observedIdempotencyKey.set(ctx.idempotencyKey());
            observedRunId.set(ctx.runId());
            observedAssistantEntryId.set(ctx.assistantMessageEntryId());
            return ToolResult.ok("charged");
        });

        try (AgentRuntime podB = AgentRuntime.builder()
                .instanceId("pod-b").provider(provider).model(MODEL_A)
                .tools(chargeCard).permissionPolicy(PermissionPolicy.allowAll())
                .sessionStore(store).leaseManager(leases).controlPlane(controlPlane).build()) {

            RunResult res = podB.openSession("case8-crash", Principal.of("u1")).prompt("retry please");
            assertEquals(RunTerminationReason.COMPLETED, res.terminationReason());
            assertEquals("healed-and-charged", res.finalText());

            // Verify recovery ToolMessage was auto-appended before new UserMessage
            List<Message> firstReq = requestsSeen.get(0);
            assertEquals(4, firstReq.size());
            assertInstanceOf(Message.ToolMessage.class, firstReq.get(2));
            Message.ToolMessage healed = (Message.ToolMessage) firstReq.get(2);
            assertEquals(List.of("crash-1", "crash-2"),
                    healed.toolResults().stream().map(ContentBlock.ToolResultBlock::toolCallId).toList());
            assertTrue(healed.toolResults().stream().allMatch(ContentBlock.ToolResultBlock::isError));
            assertTrue(healed.toolResults().get(0).plainText().contains("worker failure"));

            // Verify deterministic bounded 69-char canonical ToolContext.idempotencyKey() (RFC-028 §1, §3.1)
            assertNotNull(observedAssistantEntryId.get());
            String expectedKey = dev.openhusky.core.durable.ToolInvocationId.computeIdempotencyKey(
                    "case8-crash", observedRunId.get(), observedAssistantEntryId.get(), "fresh-call-99");
            assertEquals(69, expectedKey.length());
            assertTrue(expectedKey.startsWith("ohv1:"));
            assertEquals(expectedKey, observedIdempotencyKey.get());
        }
    }

    // =========================================================================
    // Case 9: Multi-Tenant BYOK (RunOptions) Secret Safety Across Pod A -> Pod B Approval Resume
    // =========================================================================
    @Test
    void case9_byokRunOptionsPersistZeroSecretsAndRevalidatePolicyOnPodBResume() {
        InMemorySessionStore store = new InMemorySessionStore();
        InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
        InMemoryRunControlPlane controlPlane = new InMemoryRunControlPlane();

        final String secretToken = "sk-tenant-super-secret-xyz-987654321";
        AtomicInteger deployExecs = new AtomicInteger();
        AtomicInteger podBClientCalls = new AtomicInteger();

        LlmClient byokClientPodA = LlmClient.of((req, sig, onEvent) -> {
            // Simulate using tenant BYOK credential in memory only
            assertNotNull(secretToken);
            return new ChatResponse(
                    new Message.AssistantMessage(
                            List.of(new ContentBlock.ToolCallBlock("byok-c1", "deploy_prod", "{\"env\":\"prod\"}")),
                            StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                    StopReason.TOOL_USE, TokenUsage.ZERO, MODEL_A.id());
        });

        LlmClient byokClientPodB = LlmClient.of((req, sig, onEvent) -> {
            podBClientCalls.incrementAndGet();
            return new ChatResponse(Message.AssistantMessage.text("resumed-with-podB-byok"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL_B.id());
        });

        AgentTool deploy = tool("deploy_prod", ToolExecutionMode.SEQUENTIAL, false, (ctx, args) -> {
            deployExecs.incrementAndGet();
            return ToolResult.ok("deployed");
        });

        // Neither Pod A nor Pod B has default LlmClient or ModelSpec (pure BYOK)
        try (AgentRuntime podA = AgentRuntime.builder()
                .instanceId("pod-a-byok").tools(deploy)
                .approvalMode(ApprovalMode.SUSPEND)
                .sessionStore(store).leaseManager(leases).controlPlane(controlPlane).build();
             AgentRuntime podB = AgentRuntime.builder()
                .instanceId("pod-b-byok").tools(deploy)
                .approvalMode(ApprovalMode.SUSPEND)
                .sessionStore(store).leaseManager(leases).controlPlane(controlPlane).build()) {

            Principal tenantPrincipal = Principal.of("alice", "tenant-byok");
            RunOptions podAOpts = RunOptions.builder()
                    .llmClient(byokClientPodA)
                    .model(MODEL_A)
                    .permissionPolicy(PermissionPolicy.requireApprovalForWrites())
                    .build();

            // Subcase 9a: Pod A suspends -> inspect every persisted entry JSON for zero secrets ->
            // Pod B tightens policy to readOnly -> fail-closed!
            RunResult susp1 = podA.openSession("case9-deny", tenantPrincipal).prompt("deploy now", podAOpts, null);
            assertEquals(RunTerminationReason.SUSPENDED_WAITING_APPROVAL, susp1.terminationReason());
            String approvalId1 = susp1.pendingApproval().orElseThrow().approvalId();

            for (SessionEntry entry : store.getAllEntries("case9-deny")) {
                String rawJson = SessionJsonCodec.encodeEntry(entry);
                assertFalse(rawJson.contains(secretToken), "Persisted entry must NEVER contain BYOK secrets");
                assertFalse(rawJson.toLowerCase().contains("apikey"), "Persisted entry must NEVER contain apiKey fields");
                assertFalse(rawJson.toLowerCase().contains("bearer"), "Persisted entry must NEVER contain bearer tokens");
            }

            RunOptions tightenedPodBOpts = RunOptions.builder()
                    .llmClient(byokClientPodB)
                    .model(MODEL_B)
                    .permissionPolicy(PermissionPolicy.readOnly())
                    .build();
            RunResult deniedResume = podB.openSession("case9-deny", tenantPrincipal)
                    .resumeApproval(approvalId1, ApprovalDecision.approveOnce(), tightenedPodBOpts, null);
            assertEquals(RunTerminationReason.COMPLETED, deniedResume.terminationReason());
            assertEquals(0, deployExecs.get(), "Tightened policy on Pod B MUST fail-closed and block tool execution");
            Message.ToolMessage deniedTm = SessionProjector.deriveMessages(store.getActiveBranch("case9-deny")).stream()
                    .filter(Message.ToolMessage.class::isInstance)
                    .map(Message.ToolMessage.class::cast)
                    .findFirst().orElseThrow();
            assertTrue(deniedTm.toolResults().get(0).isError());
            assertTrue(deniedTm.toolResults().get(0).plainText().contains("Permission denied"));

            // Subcase 9b: Pod B resumes with valid BYOK RunOptions -> executes tool and completes using Pod B's client
            RunResult susp2 = podA.openSession("case9-ok", tenantPrincipal).prompt("deploy now", podAOpts, null);
            String approvalId2 = susp2.pendingApproval().orElseThrow().approvalId();

            RunOptions allowResumeOpts = RunOptions.builder()
                    .llmClient(byokClientPodB)
                    .model(MODEL_B)
                    .permissionPolicy(PermissionPolicy.requireApprovalForWrites())
                    .build();
            RunResult okResume = podB.openSession("case9-ok", tenantPrincipal)
                    .resumeApproval(approvalId2, ApprovalDecision.approveOnce(), allowResumeOpts, null);
            assertEquals(RunTerminationReason.COMPLETED, okResume.terminationReason());
            assertEquals("resumed-with-podB-byok", okResume.finalText());
            assertEquals(1, deployExecs.get());
            assertTrue(podBClientCalls.get() >= 1);
        }
    }

    private static final class MutableClock extends Clock {
        private volatile Instant current;

        MutableClock(Instant initial) {
            this.current = initial;
        }

        void advance(Duration delta) {
            this.current = this.current.plus(delta);
        }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return current; }
    }
}
