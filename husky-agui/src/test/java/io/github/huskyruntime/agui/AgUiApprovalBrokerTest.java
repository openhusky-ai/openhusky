package io.github.huskyruntime.agui;

import io.github.huskyruntime.ai.provider.AbortSignal;
import io.github.huskyruntime.core.policy.ApprovalDecision;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class AgUiApprovalBrokerTest {

    @Test
    void requestApprovalUnblocksImmediatelyOnAbortSignal() throws Exception {
        AgUiApprovalBroker broker = new AgUiApprovalBroker(Duration.ofSeconds(30));
        ApprovalDecision.Request req = new ApprovalDecision.Request(
                "appr-1", "s1", "r1", "tc1", "shell_exec", Map.of("command", "rm -rf /tmp/x"), "confirm");

        try (AbortSignal.Controller controller = AbortSignal.create();
             var exec = Executors.newVirtualThreadPerTaskExecutor()) {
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
        }
    }
}
