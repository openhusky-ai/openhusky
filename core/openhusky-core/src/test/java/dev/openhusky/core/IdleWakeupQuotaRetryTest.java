package dev.openhusky.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.quota.InMemoryTenantQuotaPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.WakeupOutcome;
import dev.openhusky.core.schedule.InMemoryScheduleStore;
import dev.openhusky.core.schedule.ScheduleDeliveryMode;
import dev.openhusky.core.schedule.ScheduleDispatcher;
import dev.openhusky.core.schedule.ScheduleRecord;
import dev.openhusky.core.schedule.ScheduleStatus;
import dev.openhusky.core.schedule.TimerCondition;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionHeader;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class IdleWakeupQuotaRetryTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ModelSpec TEST_MODEL = ModelSpec.custom("test-model", 32_000, 4_096);

    @Test
    void directDeliverInjectAsyncRollsBackOnStep1TpmDenialAndSucceedsOnSameCommandIdRetry() throws Exception {
        AtomicBoolean tightQuota = new AtomicBoolean(true);
        InMemoryTenantQuotaPolicy quotaPolicy = InMemoryTenantQuotaPolicy.builder()
                .limitsResolver(tenant -> InMemoryTenantQuotaPolicy.TenantLimits.builder()
                        .tokensPerMinute(tightQuota.get() ? 1L : 100_000L)
                        .build())
                .stepRateLimitBehavior(InMemoryTenantQuotaPolicy.StepRateLimitBehavior.DENY)
                .build();

        AtomicInteger llmCalls = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            llmCalls.incrementAndGet();
            return new ChatResponse(
                    Message.AssistantMessage.text("wakeup-handled"),
                    StopReason.END_TURN, new TokenUsage(10, 5, 0, 0), TEST_MODEL.id());
        };

        InMemorySessionStore store = new InMemorySessionStore();
        Principal principal = Principal.of("u1", "tenant-r06");
        store.create(SessionHeader.builder("s-r06-direct")
                .tenantId(principal.tenantId())
                .principalId(principal.id())
                .build());

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(TEST_MODEL)
                .sessionStore(store)
                .quotaPolicy(quotaPolicy)
                .build()) {
            String commandId = "cmd-r06-same-id";
            RunControlPlane.Command.Inject inject = new RunControlPlane.Command.Inject(
                    commandId, "s-r06-direct", "Check incoming alert payload", "EXTERNAL",
                    Map.of(), false, principal.id(), Instant.now());

            // 1. Step-1 TPM denial -> FAILED_TRANSIENT, 0 LLM calls, 0 persisted user messages
            WakeupOutcome first = runtime.deliverInjectAsync("s-r06-direct", principal, inject, true)
                    .get(5, TimeUnit.SECONDS);
            assertEquals(WakeupOutcome.Status.FAILED_TRANSIENT, first.status());
            assertEquals(0, llmCalls.get());
            assertTrue(store.getActiveBranch("s-r06-direct").isEmpty(),
                    "Denied step-1 wakeup must not persist duplicate user message");

            // 2. After quota recovers, retrying with the SAME commandId succeeds and calls LLM once
            tightQuota.set(false);
            WakeupOutcome second = runtime.deliverInjectAsync("s-r06-direct", principal, inject, true)
                    .get(5, TimeUnit.SECONDS);
            assertEquals(WakeupOutcome.Status.WOKEN_AND_COMPLETED, second.status());
            assertEquals(1, llmCalls.get());
            long userMsgCount = store.getActiveBranch("s-r06-direct").stream()
                    .filter(e -> e instanceof SessionEntry.MessageEntry me
                            && me.message() instanceof Message.UserMessage)
                    .count();
            assertEquals(1L, userMsgCount, "Retried wakeup must persist the injected user message exactly once");
        }
    }

    @Test
    void scheduleDispatcherOneShotRetriesAfterStep1TpmDenialAndDeadLettersOnPersistentDenial() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-12T07:00:00Z"));
        AtomicBoolean tightQuota = new AtomicBoolean(true);
        InMemoryTenantQuotaPolicy quotaPolicy = InMemoryTenantQuotaPolicy.builder()
                .limitsResolver(tenant -> InMemoryTenantQuotaPolicy.TenantLimits.builder()
                        .tokensPerMinute(tightQuota.get() ? 1L : 100_000L)
                        .build())
                .stepRateLimitBehavior(InMemoryTenantQuotaPolicy.StepRateLimitBehavior.DENY)
                .clock(clock)
                .build();

        AtomicInteger llmCalls = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            llmCalls.incrementAndGet();
            return new ChatResponse(
                    Message.AssistantMessage.text("scheduled-ok"),
                    StopReason.END_TURN, new TokenUsage(10, 5, 0, 0), TEST_MODEL.id());
        };

        InMemorySessionStore sessionStore = new InMemorySessionStore();
        Principal principal = Principal.of("u1", "tenant-sched");
        sessionStore.create(SessionHeader.builder("s-r06-sched")
                .tenantId(principal.tenantId())
                .principalId(principal.id())
                .build());
        sessionStore.create(SessionHeader.builder("s-r06-dlq")
                .tenantId(principal.tenantId())
                .principalId(principal.id())
                .build());

        InMemoryScheduleStore scheduleStore = new InMemoryScheduleStore(clock);
        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(TEST_MODEL)
                .sessionStore(sessionStore)
                .quotaPolicy(quotaPolicy)
                .build();
             ScheduleDispatcher dispatcher = ScheduleDispatcher.builder(runtime)
                     .scheduleStore(scheduleStore)
                     .clock(clock)
                     .minInterval(Duration.ofSeconds(1))
                     .maxFailures(2)
                     .autoStart(false)
                     .build()) {
            // Part A: Recoverable transient step-1 TPM denial on ONE_SHOT schedule
            ScheduleRecord sched = dispatcher.scheduleOnceDelay(
                    "s-r06-sched", principal, Duration.ofSeconds(5),
                    "Run daily report", TimerCondition.none(), ScheduleDeliveryMode.WAKEUP, null, Map.of());

            clock.advance(Duration.ofSeconds(6));
            assertEquals(1, dispatcher.pollOnceAndAwait());
            ScheduleRecord afterFail1 = scheduleStore.get(sched.scheduleId()).orElseThrow();
            assertEquals(ScheduleStatus.ACTIVE, afterFail1.status(),
                    "Step-1 TPM denial must not falsely complete ONE_SHOT schedule");
            assertEquals(0, afterFail1.fireCount(), "fireCount must remain 0 after failed attempt");
            assertEquals(1, afterFail1.consecutiveFailures());
            assertEquals(0, llmCalls.get());
            assertTrue(sessionStore.getActiveBranch("s-r06-sched").isEmpty());

            // Recover quota and advance past backoff -> retry runs LLM once and completes schedule
            tightQuota.set(false);
            clock.set(afterFail1.nextRunAt().plusSeconds(1));
            assertEquals(1, dispatcher.pollOnceAndAwait());
            ScheduleRecord afterRetry = scheduleStore.get(sched.scheduleId()).orElseThrow();
            assertEquals(ScheduleStatus.COMPLETED, afterRetry.status());
            assertEquals(1, afterRetry.fireCount());
            assertEquals(1, llmCalls.get());

            // Part B: Persistent denial hits maxFailures=2 -> DEAD_LETTER
            tightQuota.set(true);
            ScheduleRecord dlqSched = dispatcher.scheduleOnceDelay(
                    "s-r06-dlq", principal, Duration.ofSeconds(5),
                    "Will dead letter", TimerCondition.none(), ScheduleDeliveryMode.WAKEUP, null, Map.of());

            clock.advance(Duration.ofSeconds(6));
            assertEquals(1, dispatcher.pollOnceAndAwait());
            ScheduleRecord dlqAfter1 = scheduleStore.get(dlqSched.scheduleId()).orElseThrow();
            assertEquals(ScheduleStatus.ACTIVE, dlqAfter1.status());
            assertEquals(1, dlqAfter1.consecutiveFailures());

            clock.set(dlqAfter1.nextRunAt().plusSeconds(1));
            assertEquals(1, dispatcher.pollOnceAndAwait());
            ScheduleRecord dlqAfter2 = scheduleStore.get(dlqSched.scheduleId()).orElseThrow();
            assertEquals(ScheduleStatus.DEAD_LETTER, dlqAfter2.status());
            assertEquals(0, dlqAfter2.fireCount());
            assertEquals(2, dlqAfter2.consecutiveFailures());
            assertEquals(1, llmCalls.get(), "Persistent denial must never invoke LLM");
        }
    }

    @Test
    void step2QuotaExceededAfterStep1ToolCallDoesNotReturnFailedTransient() throws Exception {
        // TPM=50: step 1 has ~10 est input tokens (passes) and reports 60 actual tokens -> step 2 denied!
        InMemoryTenantQuotaPolicy quotaPolicy = InMemoryTenantQuotaPolicy.builder()
                .tokensPerMinute(50L)
                .stepRateLimitBehavior(InMemoryTenantQuotaPolicy.StepRateLimitBehavior.DENY)
                .build();

        AtomicInteger llmCalls = new AtomicInteger();
        AtomicInteger toolExecutions = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            int call = llmCalls.incrementAndGet();
            if (call == 1) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("tc-1", "side_effect", "{}")),
                                StopReason.TOOL_USE, new TokenUsage(30, 30, 0, 0), Map.of()),
                        StopReason.TOOL_USE, new TokenUsage(30, 30, 0, 0), TEST_MODEL.id());
            }
            return new ChatResponse(
                    Message.AssistantMessage.text("step2"),
                    StopReason.END_TURN, new TokenUsage(10, 5, 0, 0), TEST_MODEL.id());
        };

        ObjectNode schema = MAPPER.createObjectNode();
        schema.put("type", "object");
        schema.putObject("properties");
        AgentTool sideEffectTool = new AgentTool() {
            private final ToolSpec spec = new ToolSpec("side_effect", "side_effect", schema);
            @Override public ToolSpec spec() { return spec; }
            @Override public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                toolExecutions.incrementAndGet();
                return ToolResult.ok("executed");
            }
        };

        InMemorySessionStore store = new InMemorySessionStore();
        Principal principal = Principal.of("u1", "tenant-step2");
        store.create(SessionHeader.builder("s-r06-step2")
                .tenantId(principal.tenantId())
                .principalId(principal.id())
                .build());

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(TEST_MODEL)
                .tool(sideEffectTool)
                .permissionPolicy(PermissionPolicy.allowAll())
                .sessionStore(store)
                .quotaPolicy(quotaPolicy)
                .build()) {
            RunControlPlane.Command.Inject inject = new RunControlPlane.Command.Inject(
                    "cmd-step2", "s-r06-step2", "go", "EXTERNAL",
                    Map.of(), false, principal.id(), Instant.now());

            WakeupOutcome outcome = runtime.deliverInjectAsync("s-r06-step2", principal, inject, true)
                    .get(5, TimeUnit.SECONDS);
            assertEquals(WakeupOutcome.Status.WOKEN_AND_COMPLETED, outcome.status(),
                    "Step-2 QUOTA_EXCEEDED after step-1 tool side effect must not trigger automatic retry");
            assertEquals(1, llmCalls.get());
            assertEquals(1, toolExecutions.get());
        }
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> now;

        MutableClock(Instant initial) {
            this.now = new AtomicReference<>(initial);
        }

        void advance(Duration delta) {
            now.updateAndGet(t -> t.plus(delta));
        }

        void set(Instant instant) {
            now.set(instant);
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
            return now.get();
        }
    }
}
