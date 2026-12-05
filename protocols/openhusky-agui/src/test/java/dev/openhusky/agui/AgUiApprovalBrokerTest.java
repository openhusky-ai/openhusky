package dev.openhusky.agui;

import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.policy.ApprovalDecision;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class AgUiApprovalBrokerTest {

    @Test
    void requestApprovalUnblocksImmediatelyOnAbortSignal() throws Exception {
        AgUiApprovalBroker broker = new AgUiApprovalBroker(Duration.ofSeconds(30));
        ApprovalDecision.Request req = new ApprovalDecision.Request(
                "appr-1", "s1", "r1", "tc1", "shell_exec", Map.of("command", "rm -rf /tmp/x"), "confirm");

        ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor();
        try (AbortSignal.Controller controller = AbortSignal.create()) {
            long start = System.nanoTime();
            Future<?> future = exec.submit(() -> assertThrows(
                    AbortSignal.AbortedException.class,
                    () -> broker.requestApproval(req, controller.signal())
            ));

            // Wait briefly until registered as pending
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (!broker.hasPending("appr-1") && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }
            assertTrue(broker.hasPending("appr-1"));

            controller.abort("user clicked stop");
            future.get(2, TimeUnit.SECONDS);

            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(elapsedMs < 2_000, "Abort should unblock immediately instead of waiting 30s timeout");
            assertFalse(broker.hasPending("appr-1"));
            assertEquals(0, broker.pendingCount());
        } finally {
            HuskyExecutors.close(exec);
        }
    }

    @Test
    void prepareApprovalAllowsResolveBeforeRequestApprovalStarts() {
        AgUiApprovalBroker broker = new AgUiApprovalBroker(Duration.ofSeconds(30));
        ApprovalDecision.Request req = new ApprovalDecision.Request(
                "appr-early", "s1", "r1", "tc1", "delete_file", Map.of(), "confirm");

        // Simulates runtime registering approvalId before emitting ApprovalRequested
        broker.prepareApproval(req);
        assertTrue(broker.hasPending("appr-early"));
        assertEquals(1, broker.pendingCount());
        assertEquals("s1", broker.sessionIdFor("appr-early").orElseThrow());

        // Client responds before the approval thread enters requestApproval()
        assertTrue(broker.resolve("appr-early", ApprovalDecision.approveOnce()));
        assertFalse(broker.resolve("appr-early", ApprovalDecision.approveOnce()), "Duplicate resolve must return false");
        assertFalse(broker.hasPending("appr-early"));
        assertEquals(0, broker.pendingCount());

        // requestApproval() consumes the pre-resolved decision immediately and cleans up
        ApprovalDecision decision = broker.requestApproval(req, AbortSignal.none());
        assertTrue(decision.isApproved());
        assertEquals(ApprovalDecision.Kind.APPROVE_ONCE, decision.kind());
        assertEquals(0, broker.pendingCount());
    }

    @Test
    void cancelApprovalAndCancelAllCleanUpPendingEntries() {
        AgUiApprovalBroker broker = new AgUiApprovalBroker(Duration.ofSeconds(30));
        ApprovalDecision.Request r1 = new ApprovalDecision.Request("a1", "s1", "r1", "tc1", "t", Map.of(), "c");
        ApprovalDecision.Request r2 = new ApprovalDecision.Request("a2", "s2", "r2", "tc2", "t", Map.of(), "c");

        broker.prepareApproval(r1);
        broker.prepareApproval(r2);
        assertEquals(2, broker.pendingCount());

        broker.cancelApproval("a1", "aborted before wait");
        assertFalse(broker.hasPending("a1"));
        assertEquals(1, broker.pendingCount());

        assertEquals(1, broker.cancelAll("Server shutting down"));
        assertEquals(0, broker.pendingCount());
    }
}
