package dev.openhusky.core.runtime;

import dev.openhusky.ai.error.TransientLlmException;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.cluster.RunControlPlane.Command.Inject;
import dev.openhusky.core.context.ContextPipeline;
import dev.openhusky.core.guardrail.InputGuardrail;
import dev.openhusky.core.schedule.InMemoryScheduleStore;
import dev.openhusky.core.schedule.ScheduleDeliveryMode;
import dev.openhusky.core.schedule.ScheduleDispatcher;
import dev.openhusky.core.schedule.ScheduleRecord;
import dev.openhusky.core.schedule.ScheduleStatus;
import dev.openhusky.core.schedule.TimerCondition;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionHeader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class WakeupDispatcherTest {

    private static Inject inject(String id) {
        return new Inject(id, "s", id, "EXTERNAL", Map.of(), false, "user", Instant.now());
    }

    @ParameterizedTest
    @ValueSource(strings = {"shutdown", "rejection", "queued"})
    void publisherCannotReleaseAnotherRuntimesCommittedInject(String failure) throws Exception {
        var infra = RuntimeInfrastructure.inMemory();
        var calls = new AtomicInteger();
        var executor = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(), HuskyExecutors.newThreadFactory("publisher-", 0));
        try (var publisher = AgentRuntime.builder().infrastructure(infra).toolExecutor(executor).build();
             var consumer = AgentRuntime.builder().infrastructure(infra).model(ModelSpec.custom("local", 4096, 512))
                     .provider((request, signal, sink) -> {
                         calls.incrementAndGet();
                         return new ChatResponse(Message.AssistantMessage.text("done"),
                                 StopReason.END_TURN, TokenUsage.ZERO, "local");
                     }).build()) {
            infra.sessionStore().create(SessionHeader.builder("s").build());
            var trigger = inject("trigger");
            var submitted = new CompletableFuture<Void>();
            publisher.addInjectListener(cmd -> {
                assertEquals(WakeupOutcome.Status.WOKEN_AND_COMPLETED,
                        consumer.deliverInjectAsync("s", null, inject("other"), true).join().status());
                switch (failure) {
                    case "shutdown" -> publisher.shutdownGracefully(null);
                    case "rejection" -> executor.shutdown();
                    case "queued" -> executor.execute(() -> {
                        submitted.join();
                        publisher.shutdownGracefully(null);
                    });
                }
            });
            var delivery = publisher.deliverInjectAsync("s", null, trigger, true);
            submitted.complete(null);
            assertEquals(WakeupOutcome.Status.FAILED_TRANSIENT, delivery.get(5, TimeUnit.SECONDS).status());
            assertTrue(infra.sessionStore().getAllEntries("s").stream().anyMatch(entry ->
                    entry instanceof SessionEntry.MessageEntry msg && msg.message().plainText().contains("trigger")));
            assertEquals(WakeupOutcome.duplicateIgnored(),
                    consumer.deliverInjectAsync("s", null, trigger, true).get(5, TimeUnit.SECONDS));
            assertEquals(1, calls.get());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void dualRuntimeScheduleRetryDoesNotReExecuteAlreadyCommittedOccurrence() throws Exception {
        var now = new AtomicReference<>(Instant.parse("2026-05-01T10:00:00Z"));
        Clock clock = new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return now.get(); }
        };
        var infra = RuntimeInfrastructure.inMemory(clock);
        var scheduleStore = new InMemoryScheduleStore(clock);
        var llmCalls = new AtomicInteger();
        var principal = Principal.of("u-sched");
        infra.sessionStore().create(SessionHeader.builder("s")
                .tenantId(principal.tenantId())
                .principalId(principal.id())
                .build());

        try (var runtimeA = AgentRuntime.builder().instanceId("pod-a").infrastructure(infra)
                     .model(ModelSpec.custom("local", 4096, 512))
                     .provider((req, sig, sink) -> {
                         llmCalls.incrementAndGet();
                         return new ChatResponse(Message.AssistantMessage.text("from-a"),
                                 StopReason.END_TURN, TokenUsage.ZERO, "local");
                     }).build();
             var runtimeB = AgentRuntime.builder().instanceId("pod-b").infrastructure(infra)
                     .model(ModelSpec.custom("local", 4096, 512))
                     .provider((req, sig, sink) -> {
                         llmCalls.incrementAndGet();
                         return new ChatResponse(Message.AssistantMessage.text("from-b"),
                                 StopReason.END_TURN, TokenUsage.ZERO, "local");
                     }).build();
             var dispatcherA = ScheduleDispatcher.builder(runtimeA)
                     .scheduleStore(scheduleStore).clock(clock).maxFailures(3).autoStart(false).build();
             var dispatcherB = ScheduleDispatcher.builder(runtimeB)
                     .scheduleStore(scheduleStore).clock(clock).maxFailures(3).autoStart(false).build()) {

            ScheduleRecord rec = dispatcherA.scheduleOnceDelay(
                    "s", principal, Duration.ofSeconds(10), "Run once",
                    TimerCondition.none(), ScheduleDeliveryMode.WAKEUP, null, Map.of());

            // When A publishes sched:...:1:a0, B consumes and commits it during another wakeup, then A shuts down.
            runtimeA.addInjectListener(cmd -> {
                assertEquals(WakeupOutcome.Status.WOKEN_AND_COMPLETED,
                        runtimeB.deliverInjectAsync("s", principal, inject("other-trigger"), true).join().status());
                runtimeA.shutdownGracefully(null);
            });

            now.set(now.get().plusSeconds(10));
            assertEquals(1, dispatcherA.pollOnceAndAwait());
            assertEquals(ScheduleStatus.ACTIVE, scheduleStore.get(rec.scheduleId()).orElseThrow().status());
            assertEquals(1, scheduleStore.get(rec.scheduleId()).orElseThrow().consecutiveFailures());
            assertEquals(1, llmCalls.get());

            // After retry backoff, B publishes sched:...:1:a1; it must be skipped and completed without a second LLM call.
            now.set(now.get().plusSeconds(10));
            assertEquals(1, dispatcherB.pollOnceAndAwait());
            ScheduleRecord completed = scheduleStore.get(rec.scheduleId()).orElseThrow();
            assertEquals(ScheduleStatus.COMPLETED, completed.status());
            assertEquals(1, completed.fireCount());
            assertEquals(1, llmCalls.get(), "Already committed schedule occurrence must not execute twice");

            long scheduleEntries = infra.sessionStore().getAllEntries("s").stream()
                    .filter(e -> e instanceof SessionEntry.MessageEntry me
                            && me.message() instanceof Message.UserMessage um
                            && rec.scheduleId().equals(um.metadata().get("scheduleId")))
                    .count();
            assertEquals(1L, scheduleEntries, "Session history must contain only one schedule message");
            assertTrue(infra.controlPlane().drainInject("s").isEmpty());
        }
    }

    @Test
    void dualRuntimeScheduleRetryAfterCompactionDoesNotReExecute() throws Exception {
        var now = new AtomicReference<>(Instant.parse("2026-05-01T10:00:00Z"));
        Clock clock = new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return now.get(); }
        };
        var infra = RuntimeInfrastructure.inMemory(clock);
        var scheduleStore = new InMemoryScheduleStore(clock);
        var llmCalls = new AtomicInteger();
        var principal = Principal.of("u-sched-compact");
        infra.sessionStore().create(SessionHeader.builder("s")
                .tenantId(principal.tenantId())
                .principalId(principal.id())
                .build());

        ContextPipeline compactingPipeline = ContextPipeline.builder()
                .compactor(request -> new ContextPipeline.CompactionOutcome("summary", List.of()))
                .protectedTailMessages(2)
                .keepRecentTokens(0)
                .build();

        try (var runtimeA = AgentRuntime.builder().instanceId("pod-a").infrastructure(infra)
                     .model(ModelSpec.custom("local", 4096, 512))
                     .contextStrategy(compactingPipeline)
                     .provider((req, sig, sink) -> {
                         llmCalls.incrementAndGet();
                         return new ChatResponse(Message.AssistantMessage.text("from-a"),
                                 StopReason.END_TURN, TokenUsage.ZERO, "local");
                     }).build();
             var runtimeB = AgentRuntime.builder().instanceId("pod-b").infrastructure(infra)
                     .model(ModelSpec.custom("local", 4096, 512))
                     .contextStrategy(compactingPipeline)
                     .provider((req, sig, sink) -> {
                         llmCalls.incrementAndGet();
                         return new ChatResponse(Message.AssistantMessage.text("from-b"),
                                 StopReason.END_TURN, TokenUsage.ZERO, "local");
                     }).build();
             var dispatcherA = ScheduleDispatcher.builder(runtimeA)
                     .scheduleStore(scheduleStore).clock(clock).maxFailures(3).autoStart(false).build();
             var dispatcherB = ScheduleDispatcher.builder(runtimeB)
                     .scheduleStore(scheduleStore).clock(clock).maxFailures(3).autoStart(false).build()) {

            ScheduleRecord rec = dispatcherA.scheduleOnceDelay(
                    "s", principal, Duration.ofSeconds(10), "Run once",
                    TimerCondition.none(), ScheduleDeliveryMode.WAKEUP, null, Map.of());

            runtimeA.addInjectListener(cmd -> {
                assertEquals(WakeupOutcome.Status.WOKEN_AND_COMPLETED,
                        runtimeB.deliverInjectAsync("s", principal, inject("other-trigger"), true).join().status());
                runtimeA.shutdownGracefully(null);
            });

            now.set(now.get().plusSeconds(10));
            assertEquals(1, dispatcherA.pollOnceAndAwait());
            assertEquals(1, llmCalls.get());

            // Add another turn and compact so the original schedule UserMessage exits loadActiveWindow().
            runtimeB.openSession("s", principal).prompt("follow-up message 1");
            runtimeB.openSession("s", principal).prompt("follow-up message 2");
            assertTrue(runtimeB.openSession("s", principal).compactNow());
            int callsBeforeRetry = llmCalls.get();
            assertFalse(infra.sessionStore().loadActiveWindow("s").orElseThrow().entries().stream()
                    .anyMatch(e -> e instanceof SessionEntry.MessageEntry me
                            && me.message() instanceof Message.UserMessage um
                            && rec.scheduleId().equals(um.metadata().get("scheduleId"))),
                    "Original schedule message must have been compacted out of active window");

            // After retry backoff, B publishes sched:...:1:a1; it must still be deduplicated across compaction.
            now.set(now.get().plusSeconds(10));
            assertEquals(1, dispatcherB.pollOnceAndAwait());
            assertEquals(ScheduleStatus.COMPLETED, scheduleStore.get(rec.scheduleId()).orElseThrow().status());
            assertEquals(callsBeforeRetry, llmCalls.get(),
                    "Compacted already-committed schedule occurrence must not execute a second time");
        }
    }

    @Test
    void transientScheduleFailureFollowedByGuardrailBlockedTurnStillRetries() throws Exception {
        var now = new AtomicReference<>(Instant.parse("2026-05-01T10:00:00Z"));
        Clock clock = new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return now.get(); }
        };
        var infra = RuntimeInfrastructure.inMemory(clock);
        var scheduleStore = new InMemoryScheduleStore(clock);
        var llmCalls = new AtomicInteger();
        var principal = Principal.of("u-sched-guardrail");
        infra.sessionStore().create(SessionHeader.builder("s")
                .tenantId(principal.tenantId())
                .principalId(principal.id())
                .build());

        InputGuardrail blockForbidden = ctx -> ctx.plainText().contains("FORBIDDEN")
                ? new InputGuardrail.Result.Block("POLICY", "Blocked", "Cannot comply.",
                        InputGuardrail.HistoryPolicy.PERSIST_REFUSAL_ONLY)
                : InputGuardrail.Result.allow();

        try (var runtime = AgentRuntime.builder().infrastructure(infra)
                     .model(ModelSpec.custom("local", 4096, 512))
                     .inputGuardrail(blockForbidden)
                     .provider((req, sig, sink) -> {
                         if (llmCalls.incrementAndGet() == 1) {
                             throw new TransientLlmException("Upstream 503", "test", 503, "busy", null);
                         }
                         return new ChatResponse(Message.AssistantMessage.text("recovered"),
                                 StopReason.END_TURN, TokenUsage.ZERO, "local");
                     }).build();
             var dispatcher = ScheduleDispatcher.builder(runtime)
                     .scheduleStore(scheduleStore).clock(clock).maxFailures(3).autoStart(false).build()) {

            ScheduleRecord rec = dispatcher.scheduleOnceDelay(
                    "s", principal, Duration.ofSeconds(10), "Check health",
                    TimerCondition.none(), ScheduleDeliveryMode.WAKEUP, null, Map.of());

            // Attempt 0 fails on step 1 with 503.
            now.set(now.get().plusSeconds(10));
            assertEquals(1, dispatcher.pollOnceAndAwait());
            assertEquals(1, llmCalls.get());
            assertEquals(ScheduleStatus.ACTIVE, scheduleStore.get(rec.scheduleId()).orElseThrow().status());

            // Another turn is blocked with PERSIST_REFUSAL_ONLY, persisting a refusal AssistantMessage.
            RunResult blocked = runtime.openSession("s", principal).prompt("FORBIDDEN request");
            assertEquals(RunTerminationReason.GUARDRAIL_BLOCKED, blocked.terminationReason());
            assertEquals(1, llmCalls.get());

            // Attempt 1 retry must STILL invoke the LLM and succeed.
            now.set(now.get().plusSeconds(10));
            assertEquals(1, dispatcher.pollOnceAndAwait());
            assertEquals(2, llmCalls.get(), "Retry after 503 + guardrail refusal must still invoke LLM");
            assertEquals(ScheduleStatus.COMPLETED, scheduleStore.get(rec.scheduleId()).orElseThrow().status());
        }
    }

    @Test
    void releaseOnlyAllowsRetryOfConsumedInjectsInAValidSession() {
        var plane = RuntimeInfrastructure.inMemory().controlPlane();
        var trigger = inject("trigger");
        assertTrue(plane.publishIdempotent(trigger));
        plane.releaseConsumedInject("s", trigger.commandId());
        assertFalse(plane.publishIdempotent(trigger));
        assertEquals(List.of(trigger), plane.drainInject("s"));
        plane.publish(new Inject("unrelated", "other", "other", "EXTERNAL", Map.of(), false, "user", Instant.now()));
        plane.releaseConsumedInject("other", trigger.commandId());
        assertFalse(plane.publishIdempotent(trigger));
        plane.releaseConsumedInject(null, trigger.commandId());
        assertFalse(plane.publishIdempotent(trigger));
        plane.releaseConsumedInject("s", trigger.commandId());
        assertTrue(plane.publishIdempotent(trigger));
    }

    @Test
    void transientResolverFailureReleasesTriggerAndRestoresOtherInputsInOrder() throws Exception {
        try (AgentRuntime runtime = AgentRuntime.builder()
                .wakeupRunOptionsResolver(ctx -> fail("Unified resolver must take precedence"))
                .runOptionsResolver(ctx -> {
                    throw new TransientLlmException("temporary", "test", 503, null, null);
                }).build()) {
            runtime.sessionStore().create(SessionHeader.builder("s").build());
            Inject first = inject("first");
            Inject second = inject("second");
            Inject trigger = inject("trigger");
            runtime.deliverInject("s", null, first, false);
            runtime.deliverInject("s", null, second, false);

            WakeupOutcome outcome = runtime.deliverInjectAsync("s", null, trigger, true).get(5, TimeUnit.SECONDS);

            assertEquals(WakeupOutcome.Status.FAILED_TRANSIENT, outcome.status());
            assertFalse(runtime.leaseManager().isLeased("s"));
            assertTrue(runtime.sessionStore().getActiveBranch("s").isEmpty());
            assertFalse(runtime.controlPlane().publishIdempotent(first));
            assertTrue(runtime.controlPlane().publishIdempotent(trigger));
            assertEquals(List.of(first, second, trigger), runtime.controlPlane().drainInject("s"));
        }
    }

    @Test
    void permanentLegacyResolverFailureCommitsOnlyTrigger() throws Exception {
        try (AgentRuntime runtime = AgentRuntime.builder()
                .wakeupRunOptionsResolver(ctx -> { throw new IllegalArgumentException("disabled"); }).build()) {
            runtime.sessionStore().create(SessionHeader.builder("s").build());
            Inject pending = inject("pending");
            Inject trigger = inject("trigger");
            runtime.deliverInject("s", null, pending, false);

            WakeupOutcome outcome = runtime.deliverInjectAsync("s", null, trigger, true).get(5, TimeUnit.SECONDS);

            assertEquals(WakeupOutcome.Status.FAILED_PERMANENT, outcome.status());
            assertFalse(runtime.leaseManager().isLeased("s"));
            assertEquals(WakeupOutcome.duplicateIgnored(),
                    runtime.deliverInjectAsync("s", null, trigger, true).join());
            assertEquals(List.of(pending), runtime.controlPlane().drainInject("s"));
        }
    }

    @Test
    void shutdownDuringPublishRejectsWakeupButAllowsQueueOnlyDelivery() {
        try (AgentRuntime runtime = AgentRuntime.builder().build()) {
            runtime.sessionStore().create(SessionHeader.builder("s").build());
            Inject trigger = inject("trigger");
            Inject late = inject("late");
            runtime.addInjectListener(cmd -> runtime.shutdownGracefully(null));
            assertEquals(WakeupOutcome.Status.FAILED_TRANSIENT,
                    runtime.deliverInjectAsync("s", null, trigger, true).join().status());
            assertTrue(runtime.isShuttingDown());
            assertEquals(WakeupOutcome.Status.FAILED_TRANSIENT,
                    runtime.deliverInjectAsync("s", null, late, true).join().status());
            assertEquals(WakeupOutcome.deliveredToActive(),
                    runtime.deliverInjectAsync("s", null, late, false).join());
            assertFalse(runtime.leaseManager().isLeased("s"));
            try (AgentRuntime successor = runtime.toBuilder().build()) {
                assertEquals(WakeupOutcome.duplicateIgnored(),
                        successor.deliverInjectAsync("s", null, trigger, true).join());
                assertEquals(List.of(trigger, late), successor.controlPlane().drainInject("s"));
            }
        }
    }

    @Test
    void sentinelRequiresACompleteTrailingToken() {
        assertTrue(WakeupDispatcher.isNoActionSentinel("done:HEARTBEAT_OK  "));
        assertTrue(AgentRuntime.isNoActionSentinel("done - NO_ACTION"));
        assertFalse(AgentRuntime.isNoActionSentinel("NOT_NO_ACTION"));
        assertFalse(AgentRuntime.isNoActionSentinel("NO_ACTION yet"));
        assertFalse(AgentRuntime.isNoActionSentinel(null));
    }
}
