package dev.openhusky.core.guardrail;

import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.quota.InMemoryTenantQuotaPolicy;
import dev.openhusky.core.quota.QuotaExceededException;
import dev.openhusky.core.quota.QuotaPolicy;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.tool.Principal;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

class BuiltInGuardrailsAndQuotaTest {

    private static final ModelSpec TEST_MODEL = ModelSpec.custom("test-model", 32_000, 4_096);

    @Test
    void regexPiiGuardrailDetectsAllBuiltInTypesValidatesChecksumsAndDefeats1CharStreamingSplit() {
        RegexPiiGuardrail guardrail = RegexPiiGuardrail.builder()
                .addCustomRule("EMP_ID", Pattern.compile("EMP-\\d{6}"), "[REDACTED:EMP]")
                .build();

        // Valid GB 11643-1999 ID: 11010519491231002X (standard GB sample)
        String validCnId = "11010519491231002X";
        String invalidCnId = "110105194912310029"; // wrong checksum
        assertTrue(RegexPiiGuardrail.isValidChineseIdCard(validCnId));
        assertFalse(RegexPiiGuardrail.isValidChineseIdCard(invalidCnId));

        // Valid Luhn card vs invalid Luhn order ID
        String validCard = "4111111111111111";
        String invalidCard = "4111111111111112";
        assertTrue(RegexPiiGuardrail.isValidLuhn(validCard));
        assertFalse(RegexPiiGuardrail.isValidLuhn(invalidCard));

        String fullText = "Phone 13812345678, ID " + validCnId + ", fakeID " + invalidCnId
                + ", email alice.bob@example.com, card " + validCard + ", order " + invalidCard
                + ", key sk-proj-abcdef1234567890XYZ, token Bearer abcdefghijklmnopqrstuvwx1234==, emp EMP-123456.";

        // 1. Input evaluation
        InputGuardrail.Result inRes = guardrail.evaluate(new InputGuardrail.Context(
                "s1", "r1", 1, Principal.anonymous(), InputGuardrail.Source.USER_PROMPT,
                Message.UserMessage.of(fullText), Map.of(), Map.of(), AbortSignal.none()));
        InputGuardrail.Result.Modify mod = assertInstanceOf(InputGuardrail.Result.Modify.class, inRes);
        String sanitizedIn = mod.sanitizedMessage().plainText();
        assertContainsAndNotRaw(sanitizedIn, "[REDACTED:PHONE]", "13812345678");
        assertContainsAndNotRaw(sanitizedIn, "[REDACTED:ID_CARD]", validCnId);
        assertTrue(sanitizedIn.contains(invalidCnId), "Invalid-checksum ID must NOT be falsely redacted");
        assertContainsAndNotRaw(sanitizedIn, "[REDACTED:EMAIL]", "alice.bob@example.com");
        assertContainsAndNotRaw(sanitizedIn, "[REDACTED:BANK_CARD]", validCard);
        assertTrue(sanitizedIn.contains(invalidCard), "Non-Luhn number must NOT be falsely redacted");
        assertContainsAndNotRaw(sanitizedIn, "[REDACTED:API_KEY]", "sk-proj-abcdef1234567890XYZ");
        assertFalse(sanitizedIn.contains("abcdefghijklmnopqrstuvwx1234"));
        assertContainsAndNotRaw(sanitizedIn, "[REDACTED:EMP]", "EMP-123456");

        // 2. Output streaming 1-char-at-a-time chunking -> ZERO partial PII leak!
        OutputStreamGuardrail.Context outCtx = new OutputStreamGuardrail.Context(
                "s1", "r1", 1, 1, 1, Principal.anonymous(), TEST_MODEL, Map.of(), Map.of(), AbortSignal.none());
        StringBuilder streamedOut = new StringBuilder();
        try (OutputStreamGuardrail.Session session = guardrail.openSession(outCtx)) {
            for (int i = 0; i < fullText.length(); i++) {
                OutputStreamGuardrail.ChunkAction action = session.onChunk(
                        OutputStreamGuardrail.Channel.TEXT, String.valueOf(fullText.charAt(i)));
                if (action instanceof OutputStreamGuardrail.ChunkAction.Emit emit) {
                    streamedOut.append(emit.text());
                } else {
                    assertInstanceOf(OutputStreamGuardrail.ChunkAction.Hold.class, action);
                }
            }
            OutputStreamGuardrail.FinalAction fin = session.onComplete(OutputStreamGuardrail.Channel.TEXT);
            OutputStreamGuardrail.FinalAction.Pass pass = assertInstanceOf(OutputStreamGuardrail.FinalAction.Pass.class, fin);
            streamedOut.append(pass.trailingText());
        }
        assertEquals(sanitizedIn, streamedOut.toString(),
                "1-char-at-a-time streaming redaction must match batch redaction identically");
    }

    @Test
    void keywordBlocklistGuardrailAcAutomatonHandlesSplitChunksAndZeroLatencyOnBenignText() {
        // 1. MASK mode across split chunks ("se" + "cr" + "et") + zero holdback on benign text
        KeywordBlocklistGuardrail maskGuard = KeywordBlocklistGuardrail.builder()
                .keywords("secret", "password", "机密文件")
                .mode(KeywordBlocklistGuardrail.Mode.MASK)
                .maskText("***")
                .build();

        OutputStreamGuardrail.Context ctx = new OutputStreamGuardrail.Context(
                "s1", "r1", 1, 1, 1, Principal.anonymous(), TEST_MODEL, Map.of(), Map.of(), AbortSignal.none());
        StringBuilder out = new StringBuilder();
        try (OutputStreamGuardrail.Session session = maskGuard.openSession(ctx)) {
            // Benign text MUST flush immediately with ZERO holdback
            OutputStreamGuardrail.ChunkAction benign = session.onChunk(OutputStreamGuardrail.Channel.TEXT, "Hello world ");
            OutputStreamGuardrail.ChunkAction.Emit benignEmit = assertInstanceOf(OutputStreamGuardrail.ChunkAction.Emit.class, benign);
            assertEquals("Hello world ", benignEmit.text());
            out.append(benignEmit.text());

            // Split keyword: "se" -> held, "cr" -> held, "et" -> masked!
            assertInstanceOf(OutputStreamGuardrail.ChunkAction.Hold.class,
                    session.onChunk(OutputStreamGuardrail.Channel.TEXT, "se"));
            assertInstanceOf(OutputStreamGuardrail.ChunkAction.Hold.class,
                    session.onChunk(OutputStreamGuardrail.Channel.TEXT, "cr"));
            OutputStreamGuardrail.ChunkAction hit = session.onChunk(OutputStreamGuardrail.Channel.TEXT, "et! ");
            out.append(assertInstanceOf(OutputStreamGuardrail.ChunkAction.Emit.class, hit).text());

            // False prefix: "pass" held -> "port" flushes "passport"!
            assertInstanceOf(OutputStreamGuardrail.ChunkAction.Hold.class,
                    session.onChunk(OutputStreamGuardrail.Channel.TEXT, "pass"));
            OutputStreamGuardrail.ChunkAction diverged = session.onChunk(OutputStreamGuardrail.Channel.TEXT, "port ");
            out.append(assertInstanceOf(OutputStreamGuardrail.ChunkAction.Emit.class, diverged).text());

            // CJK split keyword
            assertInstanceOf(OutputStreamGuardrail.ChunkAction.Hold.class,
                    session.onChunk(OutputStreamGuardrail.Channel.TEXT, "机密"));
            OutputStreamGuardrail.ChunkAction cjkHit = session.onChunk(OutputStreamGuardrail.Channel.TEXT, "文件");
            out.append(assertInstanceOf(OutputStreamGuardrail.ChunkAction.Emit.class, cjkHit).text());

            OutputStreamGuardrail.FinalAction.Pass fin = assertInstanceOf(
                    OutputStreamGuardrail.FinalAction.Pass.class,
                    session.onComplete(OutputStreamGuardrail.Channel.TEXT));
            out.append(fin.trailingText());
        }
        assertEquals("Hello world ***! passport ***", out.toString());

        // 2. BLOCK mode catches split keyword with zero leakage
        KeywordBlocklistGuardrail blockGuard = KeywordBlocklistGuardrail.builder()
                .keywords("forbidden")
                .mode(KeywordBlocklistGuardrail.Mode.BLOCK)
                .replacementText("Blocked!")
                .build();
        try (OutputStreamGuardrail.Session session = blockGuard.openSession(ctx)) {
            assertInstanceOf(OutputStreamGuardrail.ChunkAction.Hold.class,
                    session.onChunk(OutputStreamGuardrail.Channel.TEXT, "forb"));
            OutputStreamGuardrail.ChunkAction blk = session.onChunk(OutputStreamGuardrail.Channel.TEXT, "idden");
            OutputStreamGuardrail.ChunkAction.Block block = assertInstanceOf(OutputStreamGuardrail.ChunkAction.Block.class, blk);
            assertEquals("KEYWORD_BLOCKED", block.code());
            assertEquals("Blocked!", block.replacementText());
            assertFalse(block.retractPrevious());
        }
    }

    @Test
    void slidingWindowBatchOutputGuardrailCoversHoldOptimisticOverlapSentenceBoundaryFailOpenAndAbort() {
        List<String> inspectedWindows = Collections.synchronizedList(new ArrayList<>());

        // 1. HOLD_UNTIL_VERIFIED with overlap catching boundary-spanning phrase
        SlidingWindowBatchOutputGuardrail holdGuard = SlidingWindowBatchOutputGuardrail.builder("batch-hold",
                        req -> {
                            inspectedWindows.add(req.text());
                            if (req.text().contains("BAD_PHRASE")) {
                                return SlidingWindowBatchOutputGuardrail.ModerationVerdict.block(
                                        "UNSAFE", "matched across boundary", "Blocked");
                            }
                            return SlidingWindowBatchOutputGuardrail.ModerationVerdict.allow();
                        })
                .chunkSize(20)
                .overlapChars(10)
                .preferSentenceBoundary(false)
                .emitMode(SlidingWindowBatchOutputGuardrail.EmitMode.HOLD_UNTIL_VERIFIED)
                .build();

        OutputStreamGuardrail.Context ctx = new OutputStreamGuardrail.Context(
                "s1", "r1", 1, 1, 1, Principal.anonymous(), TEST_MODEL, Map.of(), Map.of(), AbortSignal.none());
        try (OutputStreamGuardrail.Session session = holdGuard.openSession(ctx)) {
            // 16 safe chars + "BAD_" = 20 chars -> slice 1 passes; next chunk starts with "PHRASE" -> overlap prepends "BAD_" -> caught!
            OutputStreamGuardrail.ChunkAction a1 = session.onChunk(OutputStreamGuardrail.Channel.TEXT, "1234567890123456BAD_");
            assertInstanceOf(OutputStreamGuardrail.ChunkAction.Emit.class, a1);
            OutputStreamGuardrail.ChunkAction a2 = session.onChunk(OutputStreamGuardrail.Channel.TEXT, "PHRASE12345678901234");
            OutputStreamGuardrail.ChunkAction.Block blk = assertInstanceOf(OutputStreamGuardrail.ChunkAction.Block.class, a2);
            assertEquals("UNSAFE", blk.code());
            assertFalse(blk.retractPrevious());
        }
        assertEquals(2, inspectedWindows.size());
        assertTrue(inspectedWindows.get(1).contains("BAD_PHRASE"));

        // 2. Sentence-boundary slicing
        List<String> sentenceWindows = Collections.synchronizedList(new ArrayList<>());
        SlidingWindowBatchOutputGuardrail sentenceGuard = SlidingWindowBatchOutputGuardrail.builder("batch-sent",
                        req -> {
                            sentenceWindows.add(req.text());
                            return SlidingWindowBatchOutputGuardrail.ModerationVerdict.allow();
                        })
                .chunkSize(20)
                .overlapChars(0)
                .preferSentenceBoundary(true)
                .build();
        try (OutputStreamGuardrail.Session session = sentenceGuard.openSession(ctx)) {
            session.onChunk(OutputStreamGuardrail.Channel.TEXT, "First sentence. Second sentence.");
            session.onComplete(OutputStreamGuardrail.Channel.TEXT);
        }
        assertEquals("First sentence.", sentenceWindows.get(0));

        // 3. OPTIMISTIC_STREAM emits immediately while async moderation is in-flight and surfaces Block(retractPrevious=true) on complete
        CountDownLatch releaseOptEval = new CountDownLatch(1);
        SlidingWindowBatchOutputGuardrail optGuard = SlidingWindowBatchOutputGuardrail.builder("batch-opt",
                        req -> {
                            try {
                                releaseOptEval.await(5, TimeUnit.SECONDS);
                            } catch (InterruptedException ignored) {
                                Thread.currentThread().interrupt();
                            }
                            return req.text().contains("FLAG")
                                    ? SlidingWindowBatchOutputGuardrail.ModerationVerdict.block("OPT_BLK", "flagged", "Retracted")
                                    : SlidingWindowBatchOutputGuardrail.ModerationVerdict.allow();
                        })
                .chunkSize(10)
                .overlapChars(2)
                .emitMode(SlidingWindowBatchOutputGuardrail.EmitMode.OPTIMISTIC_STREAM)
                .build();
        try (OutputStreamGuardrail.Session session = optGuard.openSession(ctx)) {
            OutputStreamGuardrail.ChunkAction immediate = session.onChunk(OutputStreamGuardrail.Channel.TEXT, "hello FLAG!");
            assertInstanceOf(OutputStreamGuardrail.ChunkAction.Emit.class, immediate);
            releaseOptEval.countDown();
            OutputStreamGuardrail.FinalAction fin = session.onComplete(OutputStreamGuardrail.Channel.TEXT);
            OutputStreamGuardrail.FinalAction.Block blk = assertInstanceOf(OutputStreamGuardrail.FinalAction.Block.class, fin);
            assertTrue(blk.retractPrevious(), "OPTIMISTIC_STREAM block must request retractPrevious=true");
        } finally {
            releaseOptEval.countDown();
        }

        // 4. failOpen(true) vs default fail-closed
        SlidingWindowBatchOutputGuardrail failOpenGuard = SlidingWindowBatchOutputGuardrail.builder("fail-open",
                        req -> { throw new RuntimeException("moderation timeout"); })
                .chunkSize(10)
                .overlapChars(0)
                .failOpen(true)
                .build();
        try (OutputStreamGuardrail.Session session = failOpenGuard.openSession(ctx)) {
            assertInstanceOf(OutputStreamGuardrail.ChunkAction.Emit.class,
                    session.onChunk(OutputStreamGuardrail.Channel.TEXT, "0123456789"));
        }

        // 5. AbortSignal cancellation before evaluator runs
        try (AbortSignal.Controller ctrl = AbortSignal.create()) {
            ctrl.abort("cancelled");
            OutputStreamGuardrail.Context abortedCtx = new OutputStreamGuardrail.Context(
                    "s1", "r1", 1, 1, 1, Principal.anonymous(), TEST_MODEL, Map.of(), Map.of(), ctrl.signal());
            try (OutputStreamGuardrail.Session session = holdGuard.openSession(abortedCtx)) {
                assertThrows(AbortSignal.AbortedException.class,
                        () -> session.onChunk(OutputStreamGuardrail.Channel.TEXT, "12345678901234567890"));
            }
        }
    }

    @Test
    void inMemoryTenantQuotaPolicyDeterministicClockSubagentExemptionWindowExpiryUtcRolloverAndConcurrencyStress() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-06-01T23:59:30Z"));
        InMemoryTenantQuotaPolicy policy = InMemoryTenantQuotaPolicy.builder()
                .maxConcurrentRuns(1)
                .requestsPerMinute(3)
                .tokensPerMinute(100)
                .maxDailyCostUsd(1.0)
                .clock(clock)
                .build();

        Principal tenantA = new Principal("u1", "tenant-a", Map.of());
        QuotaPolicy.RunQuotaRequest mainReq1 = new QuotaPolicy.RunQuotaRequest(
                "s1", "r1", tenantA, TEST_MODEL, false, null, null, "USER_PROMPT", Map.of());
        QuotaPolicy.QuotaLease lease1 = policy.acquireRun(mainReq1);

        // Second concurrent main run rejected
        QuotaPolicy.RunQuotaRequest mainReq2 = new QuotaPolicy.RunQuotaRequest(
                "s2", "r2", tenantA, TEST_MODEL, false, null, null, "USER_PROMPT", Map.of());
        QuotaExceededException concEx = assertThrows(QuotaExceededException.class, () -> policy.acquireRun(mainReq2));
        assertEquals("CONCURRENCY", concEx.quotaType());

        // Subagent run exempt from main concurrency cap by default (prevents self-deadlock), still counts RPM/TPM/cost!
        QuotaPolicy.RunQuotaRequest subReq = new QuotaPolicy.RunQuotaRequest(
                "s1-sub", "r1-sub", tenantA, TEST_MODEL, true, "s1", "r1", "SUBAGENT", Map.of());
        QuotaPolicy.QuotaLease subLease = policy.acquireRun(subReq);
        assertEquals(1, policy.snapshot("tenant-a").activeRuns());
        assertEquals(1, policy.snapshot("tenant-a").activeSubagentRuns());
        assertEquals(2, policy.snapshot("tenant-a").requestsInLastMinute());

        // Record tokens & cost on subagent -> shared into tenant ledger
        policy.recordStepUsage(subLease, new QuotaPolicy.StepUsageReport(
                1, 1, TEST_MODEL, TEST_MODEL.id(), new TokenUsage(60, 40, 0, 0), 0.60, false, false));
        policy.releaseRun(subLease, new QuotaPolicy.RunUsageSummary(
                RunTerminationReason.COMPLETED, new TokenUsage(60, 40, 0, 0), 0.60, 1, 1, 10L));
        // Duplicate release is idempotent
        policy.releaseRun(subLease, new QuotaPolicy.RunUsageSummary(
                RunTerminationReason.COMPLETED, TokenUsage.ZERO, 0.0, 0, 0, 0L));
        assertEquals(0, policy.snapshot("tenant-a").activeSubagentRuns());

        // TPM saturated (100/100) -> checkBeforeStep returns Deny with exact 60s retryAfter
        QuotaPolicy.StepQuotaDecision tpmDeny = policy.checkBeforeStep(lease1,
                new QuotaPolicy.StepQuotaRequest(1, 2, TEST_MODEL, 10, 100, TokenUsage.ZERO, 0.0));
        QuotaPolicy.StepQuotaDecision.Deny deny = assertInstanceOf(QuotaPolicy.StepQuotaDecision.Deny.class, tpmDeny);
        assertEquals("TPM", deny.quotaType());
        assertEquals(Duration.ofSeconds(60), deny.retryAfter());

        // Exceed daily cost -> Deny(DAILY_COST) with retryAfter = 30s until UTC midnight
        policy.recordStepUsage(lease1, new QuotaPolicy.StepUsageReport(
                1, 1, TEST_MODEL, TEST_MODEL.id(), new TokenUsage(10, 10, 0, 0), 0.50, false, false));
        QuotaPolicy.StepQuotaDecision costDeny = policy.checkBeforeStep(lease1,
                new QuotaPolicy.StepQuotaRequest(1, 2, TEST_MODEL, 1, 100, TokenUsage.ZERO, 0.50));
        QuotaPolicy.StepQuotaDecision.Deny dailyDeny = assertInstanceOf(QuotaPolicy.StepQuotaDecision.Deny.class, costDeny);
        assertEquals("DAILY_COST", dailyDeny.quotaType());
        assertEquals(Duration.ofSeconds(30), dailyDeny.retryAfter());

        policy.releaseRun(lease1, new QuotaPolicy.RunUsageSummary(
                RunTerminationReason.COMPLETED, TokenUsage.ZERO, 0.50, 1, 1, 10L));

        // Advance clock by 61s -> crosses UTC midnight AND expires 60s sliding windows!
        clock.advance(Duration.ofSeconds(61));
        InMemoryTenantQuotaPolicy.TenantSnapshot afterRollover = policy.snapshot("tenant-a");
        assertEquals(0, afterRollover.requestsInLastMinute());
        assertEquals(0L, afterRollover.tokensInLastMinute());
        assertEquals(0.0, afterRollover.dailyCostUsd(), 1e-9);

        QuotaPolicy.QuotaLease afterLease = policy.acquireRun(mainReq2);
        policy.releaseRun(afterLease, new QuotaPolicy.RunUsageSummary(
                RunTerminationReason.COMPLETED, TokenUsage.ZERO, 0.0, 1, 1, 5L));

        // High-concurrency virtual-thread stress test for concurrency cap accuracy
        InMemoryTenantQuotaPolicy stressPolicy = InMemoryTenantQuotaPolicy.builder()
                .maxConcurrentRuns(4)
                .build();
        ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor("quota-stress-");
        try {
            int workers = 32;
            AtomicInteger currentInFlight = new AtomicInteger();
            AtomicInteger peakInFlight = new AtomicInteger();
            AtomicInteger admitted = new AtomicInteger();
            AtomicInteger rejected = new AtomicInteger();
            CountDownLatch startGate = new CountDownLatch(1);
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < workers; i++) {
                final int idx = i;
                futures.add(exec.submit(() -> {
                    try {
                        startGate.await(5, TimeUnit.SECONDS);
                        QuotaPolicy.QuotaLease lease = stressPolicy.acquireRun(new QuotaPolicy.RunQuotaRequest(
                                "s-" + idx, "r-" + idx, tenantA, TEST_MODEL, false, null, null, "USER_PROMPT", Map.of()));
                        try {
                            int cur = currentInFlight.incrementAndGet();
                            peakInFlight.accumulateAndGet(cur, Math::max);
                            admitted.incrementAndGet();
                            Thread.sleep(15);
                        } finally {
                            currentInFlight.decrementAndGet();
                            stressPolicy.releaseRun(lease, new QuotaPolicy.RunUsageSummary(
                                    RunTerminationReason.COMPLETED, TokenUsage.ZERO, 0.0, 1, 1, 15L));
                        }
                    } catch (QuotaExceededException qex) {
                        rejected.incrementAndGet();
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                }));
            }
            startGate.countDown();
            for (Future<?> f : futures) {
                f.get(10, TimeUnit.SECONDS);
            }
            assertTrue(peakInFlight.get() <= 4, "Peak concurrent runs must never exceed 4, got " + peakInFlight.get());
            assertEquals(workers, admitted.get() + rejected.get());
            assertEquals(0, stressPolicy.snapshot("tenant-a").activeRuns(), "All leases must be released cleanly");
        } finally {
            HuskyExecutors.close(exec);
        }
    }

    private static void assertContainsAndNotRaw(String actual, String placeholder, String raw) {
        assertTrue(actual.contains(placeholder), "Expected placeholder " + placeholder + " in: " + actual);
        assertFalse(actual.contains(raw), "Raw sensitive value leaked (" + raw + ") in: " + actual);
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;
        private final ZoneId zone;

        MutableClock(Instant initial) {
            this(initial, ZoneOffset.UTC);
        }

        private MutableClock(Instant initial, ZoneId zone) {
            this.current = new AtomicReference<>(initial);
            this.zone = zone;
        }

        void advance(Duration delta) {
            current.updateAndGet(i -> i.plus(delta));
        }

        @Override public ZoneId getZone() { return zone; }
        @Override public Clock withZone(ZoneId zone) { return new MutableClock(current.get(), zone); }
        @Override public Instant instant() { return current.get(); }
    }
}
