package dev.openhusky.core;

import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.event.EventContext;
import dev.openhusky.core.memory.AsyncMemoryIngestionListener;
import dev.openhusky.core.memory.InMemoryMemoryStore;
import dev.openhusky.core.memory.MemoryExtractor;
import dev.openhusky.core.memory.MemoryPutRequest;
import dev.openhusky.core.memory.MemoryRecord;
import dev.openhusky.core.memory.MemoryScope;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionHeader;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class AsyncMemoryIngestionListenerTest {

    private static final ModelSpec MODEL = ModelSpec.custom("test-model", 32_000, 4_096);

    @Test
    void extractsMemoriesOffThreadOnRunFinishedAndCompactionAndDrainsOnClose() throws Exception {
        InMemorySessionStore sessionStore = new InMemorySessionStore();
        InMemoryMemoryStore memoryStore = InMemoryMemoryStore.create();

        String sessionId = "sess-ingest-1";
        sessionStore.create(SessionHeader.defaults(sessionId));
        SessionEntry e1 = sessionStore.append(sessionId, new SessionEntry.MessageEntry(
                "e1", null, Instant.now(), Message.UserMessage.of("My favorite editor is Neovim")));
        sessionStore.append(sessionId, new SessionEntry.MessageEntry(
                "e2", e1.id(), Instant.now(), Message.AssistantMessage.text("Noted!")));

        CountDownLatch twoCompleted = new CountDownLatch(2);
        List<String> callingThreads = new CopyOnWriteArrayList<>();
        List<MemoryExtractor.Trigger> triggers = new CopyOnWriteArrayList<>();
        String callerThreadName = Thread.currentThread().getName();

        AsyncMemoryIngestionListener listener = AsyncMemoryIngestionListener.builder(
                        sessionStore,
                        memoryStore,
                        ctx -> {
                            callingThreads.add(Thread.currentThread().getName());
                            triggers.add(ctx.trigger());
                            twoCompleted.countDown();
                            return List.of(MemoryPutRequest.builder("editor", "Neovim").tag("tools").build());
                        })
                .agentId("coder")
                .namespace("prefs")
                .build();

        Principal principal = Principal.of("u1", "t1");
        EventContext evCtx = new EventContext(sessionId, principal, MODEL);

        // Non-eligible termination reasons are skipped
        listener.accept(evCtx, new AgentEvent.RunFinished(
                sessionId, "run-aborted", StopReason.END_TURN, RunTerminationReason.ABORTED,
                TokenUsage.ZERO, 10L, null, Instant.now()));
        listener.accept(evCtx, new AgentEvent.RunFinished(
                sessionId, "run-blocked", StopReason.END_TURN, RunTerminationReason.GUARDRAIL_BLOCKED,
                TokenUsage.ZERO, 10L, null, Instant.now()));

        // Eligible events trigger extraction
        listener.accept(evCtx, new AgentEvent.RunFinished(
                sessionId, "run-1", StopReason.END_TURN, RunTerminationReason.COMPLETED,
                TokenUsage.ZERO, 10L, null, Instant.now()));
        listener.accept(evCtx, new AgentEvent.CompactionApplied(
                sessionId, "run-1", 10, 4, Instant.now()));

        assertTrue(twoCompleted.await(5, TimeUnit.SECONDS));
        listener.close();

        assertEquals(2, triggers.size());
        assertTrue(triggers.contains(MemoryExtractor.Trigger.RUN_FINISHED));
        assertTrue(triggers.contains(MemoryExtractor.Trigger.COMPACTION_APPLIED));
        for (String t : callingThreads) {
            assertNotEquals(callerThreadName, t);
        }

        MemoryScope expectedScope = MemoryScope.forPrincipal(principal, "coder", "prefs");
        MemoryRecord rec = memoryStore.getByKey(expectedScope, "editor").orElseThrow();
        assertEquals("Neovim", rec.content());
    }

    @Test
    void isolatesExtractorErrorsEnforcesBackpressureAndSkipsDeletedSession() throws Exception {
        InMemorySessionStore sessionStore = new InMemorySessionStore();
        InMemoryMemoryStore memoryStore = InMemoryMemoryStore.create();

        String s1 = "sess-err";
        sessionStore.create(SessionHeader.defaults(s1));
        sessionStore.append(s1, new SessionEntry.MessageEntry(
                "e1", null, Instant.now(), Message.UserMessage.of("hello")));

        CountDownLatch errorCaptured = new CountDownLatch(1);
        AtomicReference<Throwable> capturedError = new AtomicReference<>();

        try (AsyncMemoryIngestionListener errorListener = AsyncMemoryIngestionListener.builder(
                        sessionStore,
                        memoryStore,
                        ctx -> { throw new IllegalStateException("boom"); })
                .onError((ctx, err) -> {
                    capturedError.set(err);
                    errorCaptured.countDown();
                })
                .build()) {
            EventContext ctx = new EventContext(s1, Principal.anonymous(), MODEL);
            assertDoesNotThrow(() -> errorListener.accept(ctx, new AgentEvent.RunFinished(
                    s1, "r1", StopReason.END_TURN, RunTerminationReason.COMPLETED,
                    TokenUsage.ZERO, 5L, null, Instant.now())));
            assertTrue(errorCaptured.await(5, TimeUnit.SECONDS));
            assertInstanceOf(IllegalStateException.class, capturedError.get());

            // Deleted / missing session skips cleanly without invoking extractor
            assertDoesNotThrow(() -> errorListener.accept(
                    new EventContext("missing-session", Principal.anonymous(), MODEL),
                    new AgentEvent.RunFinished("missing-session", "r2", StopReason.END_TURN,
                            RunTerminationReason.COMPLETED, TokenUsage.ZERO, 5L, null, Instant.now())));
        }

        // Semaphore backpressure: maxConcurrentExtractions=1 drops saturated submissions non-blockingly
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        AtomicInteger invoked = new AtomicInteger();

        try (AsyncMemoryIngestionListener bounded = AsyncMemoryIngestionListener.builder(
                        sessionStore,
                        memoryStore,
                        ctx -> {
                            invoked.incrementAndGet();
                            firstStarted.countDown();
                            try {
                                releaseFirst.await(5, TimeUnit.SECONDS);
                            } catch (InterruptedException ignored) {
                                Thread.currentThread().interrupt();
                            }
                            return List.of();
                        })
                .maxConcurrentExtractions(1)
                .shutdownTimeout(Duration.ofSeconds(2))
                .build()) {
            EventContext ctx = new EventContext(s1, Principal.anonymous(), MODEL);
            AgentEvent.RunFinished ev = new AgentEvent.RunFinished(
                    s1, "r1", StopReason.END_TURN, RunTerminationReason.COMPLETED,
                    TokenUsage.ZERO, 5L, null, Instant.now());
            bounded.accept(ctx, ev);
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS));

            // Second submission while first holds semaphore must return immediately and be dropped
            bounded.accept(ctx, ev);
            releaseFirst.countDown();
        }
        assertEquals(1, invoked.get());
    }
}
