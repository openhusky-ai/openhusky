package dev.openhusky.cluster.redis;

import dev.openhusky.core.durable.*;
import dev.openhusky.core.interaction.InteractionKind;
import dev.openhusky.core.runtime.SessionAccessPolicy;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.InMemorySessionStore;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class WakeupTurnStoreInteractionForwardingTest {

    @Test
    void wakeupTurnStoreForwardsAllInteractionMethodsVerbatim() {
        Instant now = Instant.parse("2026-12-27T00:00:00Z");
        InMemorySessionStore ss = new InMemorySessionStore();
        InMemoryTurnStore delegate = new InMemoryTurnStore(
                new dev.openhusky.core.cluster.InMemorySessionLeaseManager(), ss,
                new InMemoryApprovalStore(), Clock.fixed(now, java.time.ZoneOffset.UTC));
        new InMemoryToolExecutionJournal(delegate, ss);
        WakeupTurnStore wakeup = new WakeupTurnStore(delegate, TurnWakeupChannel.noop());

        assertTrue(wakeup.supportsInteractions());
        Principal alice = Principal.of("alice", "t1");
        TurnRecord turn = wakeup.submit(alice, SessionAccessPolicy.PRINCIPAL_ISOLATED,
                TurnSubmission.builder("s1", "hi").build(), TurnQuotas.unlimited(), now);
        ClaimedTurn claimed = wakeup.claimNextRunnable("w1", Duration.ofSeconds(30), now).orElseThrow();
        ToolInvocationId inv = new ToolInvocationId(turn.turnId(), "asst-1", "call-1");
        InteractionParkSpec spec = new InteractionParkSpec(
                "int-1", inv, 1, "book_pickup", null, "{}", "dig",
                ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION, InteractionKind.EXTERNAL,
                "{}", "pickup", "fp", null, now.plus(Duration.ofHours(1)));

        TurnRecord parked = wakeup.parkInteraction(turn.turnId(), claimed.ownership(), turn.checkpoint(), spec, now);
        assertEquals(TurnStatus.SUSPENDED_WAITING_INTERACTION, parked.status());
        assertTrue(wakeup.getInteraction("int-1").isPresent());
        assertTrue(wakeup.findOpenInteraction(turn.turnId(), turn.executionIncarnation()).isPresent());
        assertTrue(wakeup.findInteractionByInvocation(inv).isPresent());
        assertEquals(List.of("int-1"), wakeup.listDueDispatchCandidateIds(10, 3, now));

        var claim = wakeup.claimInteractionDispatch("int-1", 3, Duration.ofSeconds(30), now).orElseThrow();
        assertTrue(wakeup.recordDispatchUncertain("int-1", claim.claimToken(), "ERR", Duration.ofSeconds(1), now));
        var claim2 = wakeup.claimInteractionDispatch("int-1", 3, Duration.ofSeconds(30), now.plusSeconds(2)).orElseThrow();
        assertTrue(wakeup.recordDispatchAccepted("int-1", claim2.claimToken(), now.plusSeconds(2)));

        var submitted = wakeup.submitInteractionResultAndResume(
                turn.turnId(), turn.executionIncarnation(), "int-1", InteractionKind.EXTERNAL,
                "svc", "req-1", "digest-1", "{\"isError\":false,\"content\":\"ok\"}", now.plusSeconds(3));
        assertFalse(submitted.idempotentHit());
        assertEquals(TurnStatus.QUEUED, submitted.turn().status());
        assertTrue(wakeup.expireDueInteractions(10, now.plus(Duration.ofHours(2))).isEmpty());
        assertFalse(wakeup.revokeInteractionDispatch("int-1", "REV", "{}", now.plusSeconds(4)));
        assertFalse(wakeup.recordDispatchRejected("int-1", "bad-tok", "REJ", "{}", now.plusSeconds(4)));
    }
}
