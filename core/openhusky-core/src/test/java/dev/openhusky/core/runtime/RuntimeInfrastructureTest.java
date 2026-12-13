package dev.openhusky.core.runtime;

import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.durable.DurableSessionConflictException;
import dev.openhusky.core.durable.DurableTurnRuntime;
import dev.openhusky.core.durable.InMemoryTurnStore;
import dev.openhusky.core.durable.TurnStatus;
import dev.openhusky.core.durable.TurnSubmission;
import dev.openhusky.core.tool.Principal;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class RuntimeInfrastructureTest {

    @Test
    void onlyTheFinalIndividualValueMustMatchTheBundle() {
        var infra = DurableInfrastructure.inMemory();
        var base = infra.runtime();
        var first = RuntimeInfrastructure.inMemory().sessionStore();
        try (var matched = AgentRuntime.builder().sessionStore(first).sessionStore(base.sessionStore())
                     .infrastructure(infra).build();
             var individual = AgentRuntime.builder().sessionStore(first).turnStore(infra.turnStore()).build();
             var copy = individual.toBuilder().sessionStore(base.sessionStore()).turnStore(null).build();
             var direct = AgentRuntime.builder().infrastructure(base).turnStore(infra.turnStore()).build();
             var directCopy = direct.toBuilder().turnStore(null).build()) {
            assertSame(base.sessionStore(), matched.sessionStore());
            assertSame(base.sessionStore(), copy.sessionStore());
            assertNull(copy.turnStore());
            assertNull(directCopy.turnStore());
            assertThrows(IllegalStateException.class, () -> direct.toBuilder().sessionStore(first).build());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"turnStore", "toolExecutionJournal", "approvalStore"})
    void conflictingWorkerCannotReattachTheStoreToAnotherControlPlane(String name) {
        var infra = DurableInfrastructure.inMemory();
        var other = DurableInfrastructure.inMemory();
        try (var owner = AgentRuntime.builder().infrastructure(infra).model(ModelSpec.custom("local", 4096, 512))
                     .provider((request, signal, sink) -> new ChatResponse(Message.AssistantMessage.text("done"),
                             StopReason.END_TURN, TokenUsage.ZERO, "local")).build();
             var worker = DurableTurnRuntime.builder(owner).autoStart(false).build();
             var runtime = AgentRuntime.builder().infrastructure(other.runtime())
                     .turnStore(name.equals("turnStore") ? other.turnStore() : infra.turnStore())
                     .toolExecutionJournal(other.toolExecutionJournal()).build()) {
            var candidate = DurableTurnRuntime.builder(runtime).autoStart(false).turnStore(infra.turnStore());
            if (name.equals("toolExecutionJournal")) {
                candidate.toolExecutionJournal(infra.toolExecutionJournal());
            } else if (name.equals("approvalStore")) {
                candidate.approvalStore(infra.runtime().approvalStore());
            }
            assertTrue(assertThrows(IllegalStateException.class, candidate::build).getMessage().contains(name));

            var turn = worker.submit(Principal.anonymous(), TurnSubmission.text("s", "go"));
            assertTrue(worker.processNextTurnOnce());
            var plane = owner.controlPlane();
            plane.publish(new RunControlPlane.Command.Abort("late", "s", turn.turnId(), "late", "u",
                    Instant.now(), turn.executionIncarnation()));
            assertEquals(1, infra.turnStore().purgeTerminalTurns(Instant.now().plusSeconds(60), 1).size());
            assertTrue(plane.pollAbort("s", turn.turnId(), turn.executionIncarnation()).isEmpty());
        }
    }

    @Test
    void localDurableSharesStoresAndRejectsInlineWrites() {
        Clock clock = Clock.fixed(Instant.parse("2030-02-01T12:00:00Z"), ZoneOffset.UTC);
        var infra = DurableInfrastructure.inMemory(clock);
        var base = infra.runtime();
        var turns = assertInstanceOf(InMemoryTurnStore.class, infra.turnStore());
        assertSame(base.sessionStore(), turns.sessionStore());
        assertSame(base.leaseManager(), turns.leaseManager());
        assertSame(base.approvalStore(), turns.approvalStore());
        var user = Principal.anonymous();
        try (var runtime = AgentRuntime.builder().model(ModelSpec.custom("local", 4096, 512))
                .provider((request, signal, sink) -> new ChatResponse(Message.AssistantMessage.text("done"),
                        StopReason.END_TURN, TokenUsage.ZERO, "local"))
                .infrastructure(infra).build();
             var worker = DurableTurnRuntime.builder(runtime).autoStart(false).build()) {
            assertSame(base.controlPlane(), runtime.controlPlane());
            assertSame(infra.toolExecutionJournal(), worker.toolExecutionJournal());
            assertSame(base.approvalStore(), worker.approvalStore());
            var turn = worker.submit(user, TurnSubmission.text("s", "go"));
            assertEquals(clock.instant(), turn.createdAt());
            assertTrue(worker.processNextTurnOnce());
            assertEquals(TurnStatus.COMPLETED, worker.getTurn(user, turn.turnId()).orElseThrow().status());
            assertThrows(DurableSessionConflictException.class, () -> runtime.openSession("s", user).prompt("inline"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"sessionStore", "leaseManager", "controlPlane", "approvalStore", "turnStore", "toolExecutionJournal"})
    void rejectsConflictingComponentInEitherOrderAtBuild(String name) {
        var infra = DurableInfrastructure.inMemory();
        var other = DurableInfrastructure.inMemory();
        Consumer<AgentRuntime.Builder> configure = switch (name) {
            case "sessionStore" -> b -> b.sessionStore(other.runtime().sessionStore());
            case "leaseManager" -> b -> b.leaseManager(other.runtime().leaseManager());
            case "controlPlane" -> b -> b.controlPlane(other.runtime().controlPlane());
            case "approvalStore" -> b -> b.approvalStore(other.runtime().approvalStore());
            case "turnStore" -> b -> b.turnStore(other.turnStore());
            case "toolExecutionJournal" -> b -> b.toolExecutionJournal(other.toolExecutionJournal());
            default -> throw new AssertionError(name);
        };
        var before = AgentRuntime.builder();
        configure.accept(before);
        before.infrastructure(infra);
        var after = AgentRuntime.builder().infrastructure(infra);
        configure.accept(after);
        assertTrue(assertThrows(IllegalStateException.class, before::build).getMessage().contains(name));
        assertTrue(assertThrows(IllegalStateException.class, after::build).getMessage().contains(name));
        try (var runtime = AgentRuntime.builder().infrastructure(infra).build()) {
            var copy = runtime.toBuilder();
            configure.accept(copy);
            assertTrue(assertThrows(IllegalStateException.class, copy::build).getMessage().contains(name));
            var cleared = runtime.toBuilder();
            switch (name) {
                case "sessionStore" -> cleared.sessionStore(null);
                case "leaseManager" -> cleared.leaseManager(null);
                case "controlPlane" -> cleared.controlPlane(null);
                case "approvalStore" -> cleared.approvalStore(null);
                case "turnStore" -> cleared.turnStore(null);
                case "toolExecutionJournal" -> cleared.toolExecutionJournal(null);
            }
            assertTrue(assertThrows(IllegalStateException.class, cleared::build).getMessage().contains(name));
        }
    }

    @Test
    void repeatedBundlesAndComponentsCompareByIdentity() {
        var infra = DurableInfrastructure.inMemory();
        var base = infra.runtime();
        var same = DurableInfrastructure.builder(base).turnStore(infra.turnStore())
                .toolExecutionJournal(infra.toolExecutionJournal()).build();
        try (var runtime = AgentRuntime.builder().sessionStore(base.sessionStore()).infrastructure(base)
                .infrastructure(infra).infrastructure(same).infrastructure(base)
                .leaseManager(base.leaseManager()).controlPlane(base.controlPlane()).approvalStore(base.approvalStore())
                .turnStore(infra.turnStore()).toolExecutionJournal(infra.toolExecutionJournal()).build()) {
            assertSame(infra.turnStore(), runtime.turnStore());
        }
        var other = DurableInfrastructure.inMemory();
        var conflict = AgentRuntime.builder().infrastructure(infra)
                .infrastructure(new DurableInfrastructure(base, other.turnStore(), infra.toolExecutionJournal()));
        assertTrue(assertThrows(IllegalStateException.class, conflict::build).getMessage().contains("turnStore"));
        var mixed = AgentRuntime.builder().infrastructure(other.runtime()).infrastructure(infra);
        assertTrue(assertThrows(IllegalStateException.class, mixed::build).getMessage().contains("sessionStore"));
        var cleared = AgentRuntime.builder().infrastructure(infra).turnStore(null);
        assertTrue(assertThrows(IllegalStateException.class, cleared::build).getMessage().contains("turnStore"));
    }

    @Test
    void directBundleRequiresAllFourComponentsAndLeavesDurableOptIn() {
        var base = RuntimeInfrastructure.inMemory();
        var builder = RuntimeInfrastructure.builder().sessionStore(base.sessionStore())
                .leaseManager(base.leaseManager()).controlPlane(base.controlPlane());
        assertEquals("approvalStore", assertThrows(NullPointerException.class, builder::build).getMessage());
        var direct = builder.approvalStore(base.approvalStore()).build();
        try (var runtime = AgentRuntime.builder().infrastructure(direct).build()) {
            assertSame(base.sessionStore(), runtime.sessionStore());
            assertNull(runtime.turnStore());
            assertNull(runtime.toolExecutionJournal());
        }
        var durable = DurableInfrastructure.builder(direct);
        assertEquals("turnStore", assertThrows(NullPointerException.class, durable::build).getMessage());
        durable.turnStore(DurableInfrastructure.inMemory().turnStore());
        assertEquals("toolExecutionJournal", assertThrows(NullPointerException.class, durable::build).getMessage());
    }
}
