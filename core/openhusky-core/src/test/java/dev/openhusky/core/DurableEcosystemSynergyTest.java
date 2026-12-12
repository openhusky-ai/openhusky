package dev.openhusky.core;

import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.core.cluster.InMemoryRunControlPlane;
import dev.openhusky.core.cluster.InMemorySessionLeaseManager;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.durable.DurableJsonCodec;
import dev.openhusky.core.durable.DurableTurnRuntime;
import dev.openhusky.core.durable.InMemoryApprovalStore;
import dev.openhusky.core.durable.InMemoryToolExecutionJournal;
import dev.openhusky.core.durable.InMemoryTurnStore;
import dev.openhusky.core.durable.TurnRecord;
import dev.openhusky.core.durable.TurnStatus;
import dev.openhusky.core.durable.TurnSubmission;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.schedule.InMemoryScheduleStore;
import dev.openhusky.core.schedule.ScheduleDeliveryMode;
import dev.openhusky.core.schedule.ScheduleDispatcher;
import dev.openhusky.core.schedule.ScheduleRecord;
import dev.openhusky.core.schedule.ScheduleStatus;
import dev.openhusky.core.schedule.TimerCondition;
import dev.openhusky.core.subagent.BackgroundSubagentManager;
import dev.openhusky.core.subagent.BackgroundTaskRecord;
import dev.openhusky.core.subagent.BackgroundTaskStatus;
import dev.openhusky.core.subagent.InMemoryBackgroundTaskStore;
import dev.openhusky.core.subagent.ParentClosePolicy;
import dev.openhusky.core.subagent.SubagentDeliveryMode;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.SessionHeader;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Offline verification of RFC-028 Step 3 ecosystem synergy:
 * {@link BackgroundSubagentManager} and {@link ScheduleDispatcher} backed by {@link DurableTurnRuntime}.
 */
class DurableEcosystemSynergyTest {

    private static final ModelSpec MODEL = ModelSpec.custom("test-model", 128_000, 4096);

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void advance(Duration d) {
            current.updateAndGet(t -> t.plus(d));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }

    @Test
    void backgroundSubagentSubmitsDurableChildTurnSurvivesCrashAndDeliversInjectToParent() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-06-01T10:00:00Z"));
        InMemorySessionStore sessionStore = new InMemorySessionStore();
        InMemorySessionLeaseManager leaseManager = new InMemorySessionLeaseManager(clock);
        InMemoryRunControlPlane controlPlane = new InMemoryRunControlPlane();
        InMemoryApprovalStore approvalStore = new InMemoryApprovalStore(clock);
        InMemoryTurnStore turnStore = new InMemoryTurnStore(leaseManager, sessionStore, approvalStore, clock);
        InMemoryToolExecutionJournal journal = new InMemoryToolExecutionJournal(turnStore, sessionStore, clock);
        InMemoryBackgroundTaskStore taskStore = new InMemoryBackgroundTaskStore();

        List<RunControlPlane.Command.Inject> capturedInjects = new CopyOnWriteArrayList<>();

        LlmProvider childProvider = (req, sig, onEvent) -> new ChatResponse(
                Message.AssistantMessage.text("deep-research-summary"),
                StopReason.END_TURN,
                new TokenUsage(10, 5, 0, 0),
                MODEL.id());

        Principal principal = Principal.of("user-1", "tenant-1");
        String parentSessionId = "parent-sess-1";
        sessionStore.create(SessionHeader.builder(parentSessionId)
                .principalId(principal.id())
                .tenantId(principal.tenantId())
                .build());

        // Pod 1 runtime + DurableTurnRuntime (simulating launching pod that later crashes!)
        AgentRuntime pod1Runtime = AgentRuntime.builder()
                .instanceId("pod-1")
                .llmClient(new LlmClient(childProvider, List.of()))
                .model(MODEL)
                .sessionStore(sessionStore)
                .leaseManager(leaseManager)
                .controlPlane(controlPlane)
                .turnStore(turnStore)
                .toolExecutionJournal(journal)
                .approvalStore(approvalStore)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build();
        pod1Runtime.addInjectListener(capturedInjects::add);

        DurableTurnRuntime pod1Durable = DurableTurnRuntime.builder(pod1Runtime)
                .instanceId("pod-1")
                .autoStart(false)
                .clock(clock)
                .leaseTtl(Duration.ofSeconds(10))
                .build();

        // Pod 2 runtime + DurableTurnRuntime (healthy recovering pod sharing same stores!)
        AgentRuntime pod2Runtime = AgentRuntime.builder()
                .instanceId("pod-2")
                .llmClient(new LlmClient(childProvider, List.of()))
                .model(MODEL)
                .sessionStore(sessionStore)
                .leaseManager(leaseManager)
                .controlPlane(controlPlane)
                .turnStore(turnStore)
                .toolExecutionJournal(journal)
                .approvalStore(approvalStore)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build();
        pod2Runtime.addInjectListener(capturedInjects::add);

        DurableTurnRuntime pod2Durable = DurableTurnRuntime.builder(pod2Runtime)
                .instanceId("pod-2")
                .autoStart(false)
                .clock(clock)
                .leaseTtl(Duration.ofSeconds(10))
                .build();

        try (BackgroundSubagentManager pod1Manager = BackgroundSubagentManager.builder(pod1Runtime)
                .taskStore(taskStore)
                .durableTurnRuntime(pod1Durable)
                .collectWindow(Duration.ZERO)
                .allowCompletionWakeups(false)
                .clock(clock)
                .build();
             BackgroundSubagentManager pod2Manager = BackgroundSubagentManager.builder(pod2Runtime)
                     .taskStore(taskStore)
                     .durableTurnRuntime(pod2Durable)
                     .collectWindow(Duration.ZERO)
                     .allowCompletionWakeups(false)
                     .clock(clock)
                     .build()) {

            ToolContext toolCtx = new ToolContext(
                    parentSessionId, "run-parent-1", "tc-sub-1",
                    principal, AbortSignal.none(), ignored -> {}, Map.of(), Map.of(), "asst-1");

            // Launch async background subagent on Pod 1 (waitSeconds = 0)
            ToolResult launchResult = pod1Manager.launchOrWait(
                    toolCtx, "researcher", pod1Runtime, "Analyze RFC-028",
                    null, false, 3, 0, SubagentDeliveryMode.WAKEUP, ParentClosePolicy.DETACH);
            assertFalse(launchResult.isError(), launchResult.plainText());
            String taskId = String.valueOf(launchResult.details().get("taskId"));
            String childSessionId = String.valueOf(launchResult.details().get("childSessionId"));

            // Verify durable turn was submitted on childSessionId
            List<TurnRecord> childTurns = turnStore.listTurnsBySession(childSessionId, 10);
            assertEquals(1, childTurns.size());
            assertEquals(TurnStatus.QUEUED, childTurns.get(0).status());
            assertEquals(BackgroundSubagentManager.SOURCE_SUBAGENT, childTurns.get(0).source());

            // Simulate Pod 1 claiming the turn and crashing mid-flight!
            var claimedByPod1 = turnStore.claimNextRunnable("pod-1", Duration.ofSeconds(10), clock.instant());
            assertTrue(claimedByPod1.isPresent());
            assertEquals(TurnStatus.RUNNING, claimedByPod1.get().turn().status());

            // Pod 1 hard-crashes without releasing its lease (pod1Manager stops observing; pod1Durable never runs close)
            pod1Manager.close();

            // Advance clock past lease TTL -> Pod 2 reclaims and completes the child durable turn!
            clock.advance(Duration.ofSeconds(15));
            List<TurnRecord> reclaimed = pod2Durable.reclaimStaleOnce();
            assertEquals(1, reclaimed.size());
            clock.advance(Duration.ofSeconds(5));
            assertTrue(pod2Durable.processNextTurnOnce());

            TurnRecord finishedChildTurn = turnStore.getTurn(childTurns.get(0).turnId()).orElseThrow();
            assertEquals(TurnStatus.COMPLETED, finishedChildTurn.status());
            assertEquals("deep-research-summary", finishedChildTurn.finalOutputText());

            // Verify task record updated to COMPLETED and Command.Inject delivered to parent!
            BackgroundTaskRecord updatedTask = taskStore.get(taskId).orElseThrow();
            assertEquals(BackgroundTaskStatus.COMPLETED, updatedTask.status());
            assertEquals("deep-research-summary", updatedTask.resultText());

            assertFalse(capturedInjects.isEmpty(), "Parent should receive completion Command.Inject after crash recovery");
            RunControlPlane.Command.Inject inject = capturedInjects.get(0);
            assertEquals(parentSessionId, inject.sessionId());
            assertEquals(BackgroundSubagentManager.SOURCE_SUBAGENT, inject.source());
            assertTrue(inject.text().contains("deep-research-summary"));
            assertFalse(inject.discardOnAbort());
        } finally {
            pod1Durable.close();
            pod2Durable.close();
            pod2Runtime.close();
            pod1Runtime.close();
        }
    }

    @Test
    void scheduleDispatcherSubmitsIdempotentDurableTurnWithDeterministicKey() {
        MutableClock clock = new MutableClock(Instant.parse("2026-06-01T12:00:00Z"));
        InMemorySessionStore sessionStore = new InMemorySessionStore();
        InMemorySessionLeaseManager leaseManager = new InMemorySessionLeaseManager(clock);
        InMemoryApprovalStore approvalStore = new InMemoryApprovalStore(clock);
        InMemoryTurnStore turnStore = new InMemoryTurnStore(leaseManager, sessionStore, approvalStore, clock);
        InMemoryToolExecutionJournal journal = new InMemoryToolExecutionJournal(turnStore, sessionStore, clock);
        InMemoryScheduleStore scheduleStore = new InMemoryScheduleStore(clock);

        AtomicInteger llmCalls = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            llmCalls.incrementAndGet();
            return new ChatResponse(
                    Message.AssistantMessage.text("scheduled-check-ok"),
                    StopReason.END_TURN,
                    new TokenUsage(8, 4, 0, 0),
                    MODEL.id());
        };

        Principal principal = Principal.of("user-sched", "tenant-sched");
        String sessionId = "sched-durable-session";
        sessionStore.create(SessionHeader.builder(sessionId)
                .principalId(principal.id())
                .tenantId(principal.tenantId())
                .build());

        AgentRuntime runtime = AgentRuntime.builder()
                .instanceId("sched-pod-1")
                .llmClient(new LlmClient(provider, List.of()))
                .model(MODEL)
                .sessionStore(sessionStore)
                .leaseManager(leaseManager)
                .turnStore(turnStore)
                .toolExecutionJournal(journal)
                .approvalStore(approvalStore)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build();

        try (DurableTurnRuntime durableRuntime = DurableTurnRuntime.builder(runtime)
                .instanceId("sched-pod-1")
                .autoStart(false)
                .clock(clock)
                .build();
             ScheduleDispatcher dispatcher = ScheduleDispatcher.builder(runtime)
                     .scheduleStore(scheduleStore)
                     .durableTurnRuntime(durableRuntime)
                     .autoStart(false)
                     .clock(clock)
                     .build()) {

            ScheduleRecord scheduled = dispatcher.scheduleOnceDelay(
                    sessionId,
                    principal,
                    Duration.ofSeconds(15),
                    "Check deployment health",
                    TimerCondition.none(),
                    ScheduleDeliveryMode.WAKEUP,
                    "deploy-check",
                    Map.of("env", "staging")
            );
            assertEquals(ScheduleStatus.ACTIVE, scheduled.status());

            // Advance clock past runAt and fire schedule
            clock.advance(Duration.ofSeconds(20));
            int fired = dispatcher.pollOnceAndAwait();
            assertEquals(1, fired);

            // Verify durable turn was submitted with exact idempotencyKey = "sched:" + scheduleId + ":1"
            List<TurnRecord> turns = turnStore.listTurnsBySession(sessionId, 10);
            assertEquals(1, turns.size());
            TurnRecord turn = turns.get(0);
            assertEquals("sched:" + scheduled.scheduleId() + ":1", turn.idempotencyKey());
            assertEquals(ScheduleDispatcher.SOURCE_SCHEDULE, turn.source());
            assertEquals(TurnStatus.QUEUED, turn.status());

            // Duplicate submission with same idempotency key and identical payload deduplicates cleanly
            TurnSubmission duplicate = TurnSubmission.builder(
                            sessionId, DurableJsonCodec.decodeContentBlocks(turn.inputJson()))
                    .idempotencyKey("sched:" + scheduled.scheduleId() + ":1")
                    .source(ScheduleDispatcher.SOURCE_SCHEDULE)
                    .metadata(turn.metadata())
                    .build();
            TurnRecord deduped = durableRuntime.submit(principal, duplicate);
            assertEquals(turn.turnId(), deduped.turnId());
            assertEquals(1, turnStore.listTurnsBySession(sessionId, 10).size());

            // Worker executes the durable turn to COMPLETED
            assertTrue(durableRuntime.processNextTurnOnce());
            Optional<TurnRecord> completed = durableRuntime.getTurn(principal, turn.turnId());
            assertTrue(completed.isPresent());
            assertEquals(TurnStatus.COMPLETED, completed.get().status());
            assertEquals("scheduled-check-ok", completed.get().finalOutputText());
            assertEquals(1, llmCalls.get());
        } finally {
            runtime.close();
        }
    }
}
