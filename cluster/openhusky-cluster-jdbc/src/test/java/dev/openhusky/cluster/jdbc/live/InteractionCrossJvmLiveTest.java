package dev.openhusky.cluster.jdbc.live;

import com.sun.net.httpserver.HttpServer;
import dev.openhusky.cluster.jdbc.*;
import dev.openhusky.core.durable.*;
import dev.openhusky.core.interaction.*;
import dev.openhusky.core.runtime.SessionAccessPolicy;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.jdbc.JdbcDialect;
import dev.openhusky.session.jdbc.JdbcSessionStore;
import dev.openhusky.session.jdbc.SqlDialect;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.sql.Connection;
import java.sql.SQLException;
import java.io.PrintWriter;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Repeatable cross-JVM {@code @Tag("live")} verification harness for real PostgreSQL / MySQL
 * (RFC-033 §7).
 *
 * <p>Required env vars:</p>
 * <ul>
 *   <li>{@code OPENHUSKY_LIVE_JDBC_URL} (e.g. {@code jdbc:postgresql://127.0.0.1:5432/openhusky} or
 *       {@code jdbc:mysql://127.0.0.1:3306/openhusky})</li>
 *   <li>{@code OPENHUSKY_LIVE_JDBC_USER}</li>
 *   <li>{@code OPENHUSKY_LIVE_JDBC_PASSWORD}</li>
 * </ul>
 * <p>Optional env vars:</p>
 * <ul>
 *   <li>{@code OPENHUSKY_LIVE_TABLE_PREFIX} (defaults to a random isolated prefix per run)</li>
 * </ul>
 *
 * <p>Note: uses a local loopback idempotent mock pickup HTTP server to verify raw HTTP dispatch
 * attempts vs deduplicated business acceptance count.</p>
 */
@Tag("live")
class InteractionCrossJvmLiveTest {

    static final class SimpleDataSource implements DataSource {
        private final String url;
        private final String user;
        private final String password;
        SimpleDataSource(String url, String user, String password) {
            this.url = url; this.user = user; this.password = password;
        }
        @Override public Connection getConnection() throws SQLException {
            return DriverManager.getConnection(url, user, password);
        }
        @Override public Connection getConnection(String u, String p) throws SQLException {
            return DriverManager.getConnection(url, u, p);
        }
        @Override public PrintWriter getLogWriter() { return null; }
        @Override public void setLogWriter(PrintWriter out) {}
        @Override public void setLoginTimeout(int seconds) {}
        @Override public int getLoginTimeout() { return 0; }
        @Override public Logger getParentLogger() { return Logger.getGlobal(); }
        @Override public <T> T unwrap(Class<T> iface) throws SQLException { throw new SQLException("Not a wrapper"); }
        @Override public boolean isWrapperFor(Class<?> iface) { return false; }
    }

    /**
     * Standalone child JVM entry point performing the Node B half of the cross-JVM handoff.
     * Arguments: {@code <turnId> <interactionId> <invAsstId> <invCallId> <prefix>}
     */
    public static void main(String[] args) throws Exception {
        String url = System.getenv("OPENHUSKY_LIVE_JDBC_URL");
        String user = System.getenv("OPENHUSKY_LIVE_JDBC_USER");
        String pass = System.getenv("OPENHUSKY_LIVE_JDBC_PASSWORD");
        String turnId = args[0];
        String interactionId = args[1];
        String asstId = args[2];
        String callId = args[3];
        String prefix = args[4];
        String action = args[5];

        DataSource ds = new SimpleDataSource(url, user, pass);
        SqlDialect dialect = url.contains(":mysql:") ? JdbcDialect.MYSQL : JdbcDialect.POSTGRESQL;
        JdbcSessionLeaseManager lm = JdbcSessionLeaseManager.builder(ds)
                .dialect(dialect).tablePrefix(prefix).schemaAutoInit(false).build();
        JdbcSessionStore ss = JdbcSessionStore.builder(ds)
                .dialect(dialect).tablePrefix(prefix).fencingGuard(lm.fencingGuard()).schemaAutoInit(false).build();
        JdbcApprovalStore as = JdbcApprovalStore.builder(ds)
                .dialect(dialect).tablePrefix(prefix).schemaAutoInit(false).build();
        JdbcTurnStore ts = JdbcTurnStore.builder(ds)
                .dialect(dialect).tablePrefix(prefix).leaseManager(lm).sessionStore(ss).approvalStore(as)
                .schemaAutoInit(false).interactionsEnabled(true).build();
        JdbcToolExecutionJournal journal = JdbcToolExecutionJournal.builder(ds, ts)
                .dialect(dialect).tablePrefix(prefix).sessionStore(ss).build();

        ToolInvocationId inv = new ToolInvocationId(turnId, asstId, callId);
        if ("callback".equals(action)) {
            Instant now = Instant.now();
            TurnRecord t = ts.getTurn(turnId).orElseThrow();
            ts.submitInteractionResultAndResume(
                    turnId, t.executionIncarnation(), interactionId, InteractionKind.EXTERNAL,
                    "pickup-svc", "cb-jvm-b", "digest-cb",
                    ExternalJobResult.ok("PICKUP-LIVE-1").toJson(), null);
        } else if ("expire_and_reconcile".equals(action)) {
            Instant future = Instant.now().plus(Duration.ofHours(3));
            List<InteractionRecord> exp = ts.expireDueInteractions(32, future);
            if (exp.isEmpty() || exp.get(0).state() != InteractionState.UNCERTAIN) {
                throw new IllegalStateException("Expected UNCERTAIN expiry in Node B, got: " + exp);
            }
            ClaimedTurn claimed = ts.claimNextRunnable("node-b", Duration.ofSeconds(30), future).orElseThrow();
            if (!journal.markWaitingUnknown(claimed.turn().sessionId(), claimed.ownership(), inv, future)) {
                throw new IllegalStateException("markWaitingUnknown returned false in Node B");
            }
            ts.suspend(turnId, claimed.ownership(), TurnStatus.SUSPENDED_UNKNOWN_EFFECT,
                    claimed.turn().checkpoint().toBuilder()
                            .phase(ContinuationPhase.UNKNOWN_EFFECT_PENDING)
                            .unknownToolCallId(callId).build(), future);
            try {
                journal.reconcile(turnId, inv, ReconciliationResolution.allowRetry("must-fail"), "op-b", future);
                throw new IllegalStateException("ALLOW_RETRY must be rejected for interaction invocation");
            } catch (DurableException expected) {
                if (!InteractionErrorCodes.CONFLICT.equals(expected.errorCode())) {
                    throw expected;
                }
            }
            ReconciliationOutcome out = journal.reconcile(turnId, inv,
                    ReconciliationResolution.supplyResult(JournalResultPayload.okText("verified-b"), "checked"),
                    "op-b", future);
            if (!out.turnResumed()) {
                throw new IllegalStateException("SUPPLY_RESULT did not resume turn");
            }
        } else {
            throw new IllegalArgumentException("Unknown action: " + action);
        }
    }

    @Test
    void exhaustedClaimsDoNotStarveNewJob() {
        String url = System.getenv("OPENHUSKY_LIVE_JDBC_URL");
        Assumptions.assumeTrue(url != null && "true".equals(System.getenv("OPENHUSKY_ISOLATED_V6")));
        var ds = new SimpleDataSource(url, System.getenv("OPENHUSKY_LIVE_JDBC_USER"),
                System.getenv("OPENHUSKY_LIVE_JDBC_PASSWORD"));
        String prefix = "f" + UUID.randomUUID().toString().substring(0, 8) + "_";
        try (var cluster = JdbcCluster.builder(ds).tablePrefix(prefix).schemaAutoInit(true).interactionsEnabled(true).build()) {
            var store = cluster.turnStore();
            Instant now = Instant.now();
            for (int i = 0; i <= 32; i++) {
                var turn = store.submit(Principal.of("alice"), TurnSubmission.builder("session-" + i, "book").build(),
                        TurnQuotas.unlimited(), now);
                var worker = store.claimNextRunnable("worker", Duration.ofSeconds(30), now).orElseThrow();
                var invocation = new ToolInvocationId(turn.turnId(), "assistant", "call");
                String id = "job-" + i;
                store.parkInteraction(turn.turnId(), worker.ownership(), turn.checkpoint(),
                        new InteractionParkSpec(id, invocation, 1, "book", null, "{}", "digest",
                                ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION, InteractionKind.EXTERNAL,
                                "{}", "pickup", "fp", null, now.plusSeconds(i == 32 ? 7200 : 3600)), now);
                if (i == 32) break;
                // 模拟三次领取后进程均退出，租约自然到期。
                for (int attempt = 0; attempt < 3; attempt++) {
                    store.claimInteractionDispatch(id, 3, Duration.ofSeconds(10), now.plusSeconds(11L * attempt)).orElseThrow();
                }
                assertNull(store.getInteraction(id).orElseThrow().nextDispatchAt());
            }
            assertEquals(List.of("job-32"), store.listDueDispatchCandidateIds(32, 3, now.plusSeconds(40)));
            var overdue = store.expireDueInteractions(32, now.plusSeconds(3601));
            assertEquals(32, overdue.size());
            assertTrue(overdue.stream().allMatch(row -> row.state() == InteractionState.UNCERTAIN));
            assertEquals(List.of("job-32"), store.listDueDispatchCandidateIds(32, 3, now.plusSeconds(3602)));
        }
    }

    @Test
    void crossJvmRealDatabaseUncertainReconcileAndIdempotentDispatch() throws Exception {
        String url = System.getenv("OPENHUSKY_LIVE_JDBC_URL");
        String user = System.getenv("OPENHUSKY_LIVE_JDBC_USER");
        String pass = System.getenv("OPENHUSKY_LIVE_JDBC_PASSWORD");
        Assumptions.assumeTrue(url != null && !url.isBlank(), "OPENHUSKY_LIVE_JDBC_URL not set");
        Assumptions.assumeTrue(user != null && !user.isBlank(), "OPENHUSKY_LIVE_JDBC_USER not set");

        String prefix = Optional.ofNullable(System.getenv("OPENHUSKY_LIVE_TABLE_PREFIX"))
                .filter(s -> !s.isBlank())
                .orElse("oh33_" + (System.nanoTime() % 1_000_000) + "_");
        DataSource ds = new SimpleDataSource(url, user, pass != null ? pass : "");
        SqlDialect dialect = url.contains(":mysql:") ? JdbcDialect.MYSQL : JdbcDialect.POSTGRESQL;

        JdbcSessionLeaseManager lm = JdbcSessionLeaseManager.builder(ds)
                .dialect(dialect).tablePrefix(prefix).schemaAutoInit(true).build();
        JdbcSessionStore ss = JdbcSessionStore.builder(ds)
                .dialect(dialect).tablePrefix(prefix).fencingGuard(lm.fencingGuard()).schemaAutoInit(true).build();
        JdbcApprovalStore as = JdbcApprovalStore.builder(ds)
                .dialect(dialect).tablePrefix(prefix).schemaAutoInit(true).build();
        JdbcTurnStore ts = JdbcTurnStore.builder(ds)
                .dialect(dialect).tablePrefix(prefix).leaseManager(lm).sessionStore(ss).approvalStore(as)
                .schemaAutoInit(true).interactionsEnabled(true).build();
        JdbcToolExecutionJournal.builder(ds, ts)
                .dialect(dialect).tablePrefix(prefix).sessionStore(ss).build();

        // Loopback idempotent mock pickup server counting raw HTTP requests vs accepted business keys
        AtomicInteger rawRequests = new AtomicInteger();
        Set<String> acceptedKeys = ConcurrentHashMap.newKeySet();
        HttpServer mockPickup = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockPickup.createContext("/pickup", ex -> {
            rawRequests.incrementAndGet();
            String idemKey = ex.getRequestHeaders().getFirst("Idempotency-Key");
            if (idemKey != null) acceptedKeys.add(idemKey);
            byte[] resp = "{\"accepted\":true}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(202, resp.length);
            ex.getResponseBody().write(resp);
            ex.close();
        });
        mockPickup.start();
        try {
            String pickupUrl = "http://127.0.0.1:" + mockPickup.getAddress().getPort() + "/pickup";
            Principal alice = Principal.of("alice", "t-live");
            TurnRecord t = ts.submit(alice, SessionAccessPolicy.PRINCIPAL_ISOLATED,
                    TurnSubmission.builder("live-s1-" + prefix, "book").build(), TurnQuotas.unlimited(), null);
            ClaimedTurn claimed = ts.claimNextRunnable("node-a", Duration.ofSeconds(30), null).orElseThrow();
            ToolInvocationId inv = new ToolInvocationId(t.turnId(), "asst-live", "call-live");
            Instant expires = Instant.now().plus(Duration.ofHours(1));
            ts.parkInteraction(t.turnId(), claimed.ownership(), t.checkpoint(),
                    new InteractionParkSpec("int-live-" + prefix, inv, 1, "book_pickup", null, "{}", "dig",
                            ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION, InteractionKind.EXTERNAL,
                            "{\"order\":\"o1\"}", "pickup", "fp", null, expires), null);

            // Simulate 2 duplicate HTTP dispatches to the idempotent pickup endpoint
            var dc = ts.claimInteractionDispatch("int-live-" + prefix, 3, Duration.ofSeconds(30), null).orElseThrow();
            HttpClient hc = HttpClient.newHttpClient();
            for (int i = 0; i < 2; i++) {
                HttpResponse<String> r = hc.send(HttpRequest.newBuilder(URI.create(pickupUrl))
                        .header("Idempotency-Key", dc.durableIdempotencyKey())
                        .POST(HttpRequest.BodyPublishers.ofString("{\"order\":\"o1\"}")).build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(202, r.statusCode());
            }
            assertEquals(2, rawRequests.get(), "Two raw dispatch attempts expected");
            assertEquals(1, acceptedKeys.size(), "Idempotent pickup service must accept only once");

            // Spawn Node B as a real separate JVM process to run UNCERTAIN -> UNKNOWN -> reject ALLOW_RETRY -> SUPPLY_RESULT
            int exit = runChildJvm(url, user, pass != null ? pass : "",
                    t.turnId(), "int-live-" + prefix, "asst-live", "call-live", prefix, "expire_and_reconcile");
            assertEquals(0, exit, "Child JVM Node B must succeed");

            ClaimedTurn resumed = ts.claimNextRunnable("node-a", Duration.ofSeconds(30), Instant.now().plus(Duration.ofHours(3))).orElseThrow();
            assertEquals(t.turnId(), resumed.turn().turnId());
            ts.markTerminal(t.turnId(), resumed.ownership(), TurnStatus.COMPLETED,
                    resumed.turn().checkpoint().toBuilder().phase(ContinuationPhase.TERMINAL).build(),
                    dev.openhusky.core.runtime.RunTerminationReason.COMPLETED, "done", null, null, null);
        } finally {
            mockPickup.stop(0);
        }
    }

    private static int runChildJvm(String url, String user, String pass,
                                   String turnId, String interId, String asstId, String callId,
                                   String prefix, String action) throws IOException, InterruptedException {
        String javaBin = ProcessHandle.current().info().command().orElse("java");
        String cp = System.getProperty("java.class.path");
        ProcessBuilder pb = new ProcessBuilder(
                javaBin, "-cp", cp,
                InteractionCrossJvmLiveTest.class.getName(),
                turnId, interId, asstId, callId, prefix, action);
        pb.environment().put("OPENHUSKY_LIVE_JDBC_URL", url);
        pb.environment().put("OPENHUSKY_LIVE_JDBC_USER", user);
        pb.environment().put("OPENHUSKY_LIVE_JDBC_PASSWORD", pass);
        pb.inheritIO();
        Process process = pb.start();
        try {
            assertTrue(process.waitFor(45, java.util.concurrent.TimeUnit.SECONDS), "Child JVM timed out");
            return process.exitValue();
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }
}
