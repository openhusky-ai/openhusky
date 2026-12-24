package dev.openhusky.cluster.jdbc;

import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.durable.DurableTurnRuntime;
import dev.openhusky.core.durable.ToolRecoveryPolicy;
import dev.openhusky.core.durable.TurnRecord;
import dev.openhusky.core.durable.TurnStatus;
import dev.openhusky.core.durable.TurnSubmission;
import dev.openhusky.core.durable.TurnWakeupChannel;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.ApprovalMode;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.jdbc.JdbcDialect;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import javax.sql.DataSource;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
class JdbcNudgeAndWakeupOptimizationTest {

    private static final ModelSpec MODEL = ModelSpec.custom("test-jdbc-wakeup", 64_000, 2_048);
    private static final Principal ALICE = Principal.of("alice", "t1");

    private static JdbcDataSource newH2PostgresModeDs(String name) {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + name + "_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        return ds;
    }

    @Test
    void multiplexesNotificationsAndSkipsControlDbPollsWhenNoNudgeListeners() throws Exception {
        JdbcDataSource rawDs = newH2PostgresModeDs("nudge_mux");
        JdbcClusterSchema.initControlPlaneTables(rawDs, JdbcDialect.POSTGRESQL, JdbcDialect.DEFAULT_TABLE_PREFIX);
        AtomicInteger controlSqlCount = new AtomicInteger();

        DataSource countingDs = (DataSource) Proxy.newProxyInstance(
                JdbcNudgeAndWakeupOptimizationTest.class.getClassLoader(),
                new Class<?>[]{DataSource.class},
                (p, method, args) -> {
                    if ("getConnection".equals(method.getName())) {
                        Connection conn = (Connection) method.invoke(rawDs, args);
                        return Proxy.newProxyInstance(
                                JdbcNudgeAndWakeupOptimizationTest.class.getClassLoader(),
                                new Class<?>[]{Connection.class},
                                (cp, cm, ca) -> {
                                    if ("prepareStatement".equals(cm.getName()) && ca != null && ca.length > 0
                                            && String.valueOf(ca[0]).contains("control_commands")) {
                                        controlSqlCount.incrementAndGet();
                                    }
                                    return cm.invoke(conn, ca);
                                });
                    }
                    return method.invoke(rawDs, args);
                });

        try (JdbcNudgeDispatcher dispatcher = new JdbcNudgeDispatcher(
                countingDs,
                JdbcDialect.POSTGRESQL,
                "openhusky_control_commands",
                Duration.ofMillis(25),
                Duration.ofSeconds(3),
                "oh_chan",
                null)) {

            AtomicInteger workHits = new AtomicInteger();
            AtomicInteger term1Hits = new AtomicInteger();
            AtomicInteger term2Hits = new AtomicInteger();
            AtomicInteger sessHits = new AtomicInteger();

            try (AutoCloseable wSub = dispatcher.subscribeWorkAvailable(workHits::incrementAndGet);
                 AutoCloseable t1Sub = dispatcher.subscribeTurnTerminal("turn-1", term1Hits::incrementAndGet);
                 AutoCloseable t2Sub = dispatcher.subscribeTurnTerminal("turn-2", term2Hits::incrementAndGet)) {

                // With zero control-plane session subscriptions, control DB must NOT be polled
                Thread.sleep(100);
                assertEquals(0, controlSqlCount.get());

                // Route all 3 payload categories cleanly
                dispatcher.handlePgNotification(JdbcNudgeDispatcher.TURN_WORK_PAYLOAD);
                dispatcher.handlePgNotification(JdbcNudgeDispatcher.TURN_TERM_PREFIX + "turn-1");
                dispatcher.handlePgNotification("__oh:unknown:future");
                dispatcher.handlePgNotification("sess-legacy");

                assertEquals(1, workHits.get());
                assertEquals(1, term1Hits.get());
                assertEquals(0, term2Hits.get());
                assertEquals(0, sessHits.get());

                // Subscribe control-plane nudge listener -> verify healthy vs unhealthy poll intervals
                try (AutoCloseable cSub = dispatcher.subscribe("sess-legacy", sessHits::incrementAndGet)) {
                    dispatcher.handlePgNotification("sess-legacy");
                    assertEquals(1, sessHits.get());
                    assertEquals(0, workHits.get() - 1);

                    // Healthy PG LISTEN relaxes poll interval to pgFallbackPollInterval (3s)
                    dispatcher.setPgListenHealthyForTest(true);
                    assertEquals(Duration.ofSeconds(3), dispatcher.effectiveControlPollInterval());
                    Thread.sleep(80);
                    int healthyQueries = controlSqlCount.get();
                    Thread.sleep(120);
                    assertEquals(healthyQueries, controlSqlCount.get(),
                            "Healthy PG LISTEN should relax polling to 3s with zero extra 25ms polls");

                    // Disconnect immediately reverts to pollInterval (25ms) and runs compensation polls
                    dispatcher.setPgListenHealthyForTest(false);
                    assertEquals(Duration.ofMillis(25), dispatcher.effectiveControlPollInterval());
                    Thread.sleep(120);
                    assertTrue(controlSqlCount.get() > healthyQueries,
                            "Unhealthy PG LISTEN must immediately resume 25ms fallback polling");
                }
            }
        }
    }

    @Test
    void jdbcPgTurnWakeupChannelThrottlesWorkNotifiesAndWiresViaJdbcCluster() {
        JdbcDataSource rawDs = newH2PostgresModeDs("pg_throttle");
        List<String> emittedPayloads = new CopyOnWriteArrayList<>();

        DataSource pgNotifyInterceptDs = (DataSource) Proxy.newProxyInstance(
                JdbcNudgeAndWakeupOptimizationTest.class.getClassLoader(),
                new Class<?>[]{DataSource.class},
                (p, method, args) -> {
                    if ("getConnection".equals(method.getName())) {
                        Connection conn = (Connection) method.invoke(rawDs, args);
                        return Proxy.newProxyInstance(
                                JdbcNudgeAndWakeupOptimizationTest.class.getClassLoader(),
                                new Class<?>[]{Connection.class},
                                (cp, cm, ca) -> {
                                    if ("prepareStatement".equals(cm.getName()) && ca != null && ca.length > 0
                                            && String.valueOf(ca[0]).startsWith("SELECT pg_notify")) {
                                        String[] captured = new String[2];
                                        return Proxy.newProxyInstance(
                                                JdbcNudgeAndWakeupOptimizationTest.class.getClassLoader(),
                                                new Class<?>[]{PreparedStatement.class},
                                                (psp, psm, psa) -> {
                                                    if ("setString".equals(psm.getName()) && psa != null && psa.length == 2) {
                                                        int idx = (Integer) psa[0];
                                                        if (idx == 1 || idx == 2) {
                                                            captured[idx - 1] = (String) psa[1];
                                                        }
                                                        return null;
                                                    }
                                                    if ("execute".equals(psm.getName())) {
                                                        emittedPayloads.add(captured[0] + ":" + captured[1]);
                                                        return Boolean.FALSE;
                                                    }
                                                    if ("close".equals(psm.getName())) {
                                                        return null;
                                                    }
                                                    return null;
                                                });
                                    }
                                    return cm.invoke(conn, ca);
                                });
                    }
                    return method.invoke(rawDs, args);
                });

        try (JdbcCluster cluster = JdbcCluster.builder(pgNotifyInterceptDs)
                .dialect(JdbcDialect.POSTGRESQL)
                .schemaAutoInit(true)
                .pgNotifyChannel("openhusky_wakeup")
                .pgFallbackPollInterval(Duration.ofSeconds(4))
                .build()) {

            JdbcPgTurnWakeupChannel channel = assertInstanceOf(
                    JdbcPgTurnWakeupChannel.class, cluster.turnWakeupChannel().orElseThrow());
            assertSame(channel, cluster.turnStore().wakeupChannel().orElseThrow());

            // 固定相对时间，避免首次 JDBC 调用耗时跨过节流边界。
            long start = System.nanoTime();
            long window = TimeUnit.MILLISECONDS.toNanos(10);
            String work = "openhusky_wakeup:" + JdbcNudgeDispatcher.TURN_WORK_PAYLOAD;
            for (int i = 0; i < 20; i++) {
                channel.publishWorkAvailableAt(start + i * window / 20);
            }
            channel.publishWorkAvailableAt(start + window - 1);
            assertEquals(List.of(work), emittedPayloads);

            channel.publishWorkAvailableAt(start + window);
            channel.publishWorkAvailableAt(start + window);
            assertEquals(List.of(work, work), emittedPayloads);

            channel.publishTurnTerminal("turn-a");
            channel.publishTurnTerminal("turn-b");
            assertTrue(emittedPayloads.contains("openhusky_wakeup:" + JdbcNudgeDispatcher.TURN_TERM_PREFIX + "turn-a"));
            assertTrue(emittedPayloads.contains("openhusky_wakeup:" + JdbcNudgeDispatcher.TURN_TERM_PREFIX + "turn-b"));
        }
    }

    @Test
    void h2FileModePersistsSuspendedTurnAcrossClusterRestartAndResumesToCompletion(@TempDir Path tempDir) {
        String fileUrl = "jdbc:h2:file:" + tempDir.resolve("openhusky-dev").toAbsolutePath() + ";AUTO_SERVER=TRUE";
        AtomicInteger toolExecutions = new AtomicInteger();

        AgentTool refundTool = new AgentTool() {
            @Override public ToolSpec spec() {
                return new ToolSpec("issue_refund", "Refund order",
                        ProviderConfig.sharedObjectMapper().createObjectNode().put("type", "object"));
            }
            @Override public boolean readOnly() { return false; }
            @Override public ToolRecoveryPolicy recoveryPolicy() { return ToolRecoveryPolicy.FAIL_TO_MODEL; }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                toolExecutions.incrementAndGet();
                return ToolResult.ok("refunded-100");
            }
        };

        LlmProvider provider = (req, sig, listener) -> {
            boolean hasToolResult = req.messages().stream().anyMatch(Message.ToolMessage.class::isInstance);
            if (!hasToolResult) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("call-ref-1", "issue_refund", "{}")),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(
                    Message.AssistantMessage.text("Refund completed after restart"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        String turnId;
        String approvalId;

        // Phase 1: Start process 1, execute until SUSPENDED_WAITING_APPROVAL, then shut down completely
        JdbcDataSource ds1 = new JdbcDataSource();
        ds1.setURL(fileUrl);
        ds1.setUser("sa");
        ds1.setPassword("");

        try (JdbcCluster cluster1 = JdbcCluster.builder(ds1).schemaAutoInit(true).build();
             AgentRuntime rt1 = AgentRuntime.builder()
                     .provider(provider)
                     .model(MODEL)
                     .infrastructure(cluster1.durableInfrastructure())
                     .approvalMode(ApprovalMode.SUSPEND)
                     .permissionPolicy(PermissionPolicy.failClosed().requireApproval("issue_refund").build())
                     .tool(refundTool)
                     .build();
             DurableTurnRuntime worker1 = DurableTurnRuntime.builder(rt1).autoStart(false).build()) {

            TurnRecord submitted = worker1.submit(ALICE, TurnSubmission.text("sess-h2-file", "refund please"));
            turnId = submitted.turnId();
            assertTrue(worker1.processNextTurnOnce());

            TurnRecord suspended = worker1.getTurn(ALICE, turnId).orElseThrow();
            assertEquals(TurnStatus.SUSPENDED_WAITING_APPROVAL, suspended.status());
            approvalId = suspended.checkpoint().activeApprovalId();
            assertNotNull(approvalId);
            assertEquals(0, toolExecutions.get());
        }

        // Phase 2: Fresh DataSource + JdbcCluster + AgentRuntime + DurableTurnRuntime (simulated restart)
        JdbcDataSource ds2 = new JdbcDataSource();
        ds2.setURL(fileUrl);
        ds2.setUser("sa");
        ds2.setPassword("");

        try (JdbcCluster cluster2 = JdbcCluster.builder(ds2).schemaAutoInit(false).build();
             AgentRuntime rt2 = AgentRuntime.builder()
                     .provider(provider)
                     .model(MODEL)
                     .infrastructure(cluster2.durableInfrastructure())
                     .approvalMode(ApprovalMode.SUSPEND)
                     .permissionPolicy(PermissionPolicy.failClosed().requireApproval("issue_refund").build())
                     .tool(refundTool)
                     .build();
             DurableTurnRuntime worker2 = DurableTurnRuntime.builder(rt2).autoStart(false).build()) {

            TurnRecord recovered = worker2.getTurn(ALICE, turnId).orElseThrow();
            assertEquals(TurnStatus.SUSPENDED_WAITING_APPROVAL, recovered.status());

            worker2.resumeApproval(ALICE, turnId, approvalId, ApprovalDecision.approveOnce());
            assertTrue(worker2.processNextTurnOnce());

            TurnRecord completed = worker2.getTurn(ALICE, turnId).orElseThrow();
            assertEquals(TurnStatus.COMPLETED, completed.status());
            assertEquals("Refund completed after restart", completed.finalOutputText());
            assertEquals(1, toolExecutions.get());
        }
    }

    @Test
    void defaultPgListenSupplierQuotesMixedCaseChannelNormalizesAutoCommitAndCommitsPgNotify() throws Exception {
        BlockingQueue<String> incomingNotifications = new LinkedBlockingQueue<>();
        List<String> listenSql = new CopyOnWriteArrayList<>();
        List<String> emittedPayloads = new CopyOnWriteArrayList<>();
        AtomicInteger setAutoCommitTrueCalls = new AtomicInteger();
        AtomicInteger notifyCommitCalls = new AtomicInteger();
        AtomicBoolean listenAutoCommit = new AtomicBoolean(false);
        AtomicBoolean notifyAutoCommit = new AtomicBoolean(false);
        AtomicInteger connectionRequests = new AtomicInteger();

        org.postgresql.PGConnection stubPgConn = timeoutMillis -> {
            String payload;
            try {
                payload = incomingNotifications.poll(Math.min(timeoutMillis, 50), TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return new org.postgresql.PGNotification[0];
            }
            if (payload == null) {
                return new org.postgresql.PGNotification[0];
            }
            return new org.postgresql.PGNotification[]{() -> payload};
        };

        Connection mockListenConn = (Connection) Proxy.newProxyInstance(
                JdbcNudgeAndWakeupOptimizationTest.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getAutoCommit" -> listenAutoCommit.get();
                    case "setAutoCommit" -> {
                        boolean v = (Boolean) args[0];
                        listenAutoCommit.set(v);
                        if (v) {
                            setAutoCommitTrueCalls.incrementAndGet();
                        }
                        yield null;
                    }
                    case "createStatement" -> Proxy.newProxyInstance(
                            JdbcNudgeAndWakeupOptimizationTest.class.getClassLoader(),
                            new Class<?>[]{Statement.class},
                            (sp, sm, sa) -> {
                                if ("execute".equals(sm.getName()) && sa != null && sa.length == 1) {
                                    listenSql.add(String.valueOf(sa[0]));
                                    return Boolean.FALSE;
                                }
                                if ("close".equals(sm.getName())) {
                                    return null;
                                }
                                return null;
                            });
                    case "unwrap" -> {
                        if (args != null && args.length == 1 && args[0] == org.postgresql.PGConnection.class) {
                            yield stubPgConn;
                        }
                        throw new UnsupportedOperationException("Cannot unwrap " + args[0]);
                    }
                    case "close", "commit", "rollback" -> null;
                    case "isClosed" -> Boolean.FALSE;
                    default -> null;
                });

        Connection mockNotifyConn = (Connection) Proxy.newProxyInstance(
                JdbcNudgeAndWakeupOptimizationTest.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getAutoCommit" -> notifyAutoCommit.get();
                    case "commit" -> {
                        notifyCommitCalls.incrementAndGet();
                        yield null;
                    }
                    case "prepareStatement" -> {
                        String[] captured = new String[2];
                        yield Proxy.newProxyInstance(
                                JdbcNudgeAndWakeupOptimizationTest.class.getClassLoader(),
                                new Class<?>[]{PreparedStatement.class},
                                (psp, psm, psa) -> switch (psm.getName()) {
                                    case "setString" -> {
                                        int idx = (Integer) psa[0];
                                        if (idx == 1 || idx == 2) {
                                            captured[idx - 1] = (String) psa[1];
                                        }
                                        yield null;
                                    }
                                    case "execute" -> {
                                        emittedPayloads.add(captured[0] + ":" + captured[1]);
                                        yield Boolean.FALSE;
                                    }
                                    case "close" -> null;
                                    default -> null;
                                });
                    }
                    case "close", "rollback" -> null;
                    case "isClosed" -> Boolean.FALSE;
                    default -> null;
                });

        // First connection is used by publishWorkAvailable/publishTurnTerminal; LISTEN opens via default supplier
        DataSource pgDs = (DataSource) Proxy.newProxyInstance(
                JdbcNudgeAndWakeupOptimizationTest.class.getClassLoader(),
                new Class<?>[]{DataSource.class},
                (p, method, args) -> {
                    if ("getConnection".equals(method.getName())) {
                        int n = connectionRequests.incrementAndGet();
                        return n == 1 ? mockListenConn : mockNotifyConn;
                    }
                    return null;
                });

        try (JdbcCluster cluster = JdbcCluster.builder(pgDs)
                .dialect(JdbcDialect.POSTGRESQL)
                .pgNotifyChannel("OpenHuskyWakeup")
                .build()) {

            TurnWakeupChannel wakeup = cluster.turnWakeupChannel().orElseThrow();
            JdbcNudgeDispatcher dispatcher = cluster.controlPlane().nudgeDispatcher();
            CountDownLatch workReceived = new CountDownLatch(1);
            CountDownLatch termReceived = new CountDownLatch(1);

            try (AutoCloseable wSub = wakeup.subscribeWorkAvailable(workReceived::countDown);
                 AutoCloseable tSub = wakeup.subscribeTurnTerminal("turn-mixed", termReceived::countDown)) {

                long healthyDeadline = System.currentTimeMillis() + 2_000L;
                while (System.currentTimeMillis() < healthyDeadline && !dispatcher.isPgListenHealthy()) {
                    Thread.sleep(10);
                }
                assertTrue(dispatcher.isPgListenHealthy(), "PG LISTEN loop must mark pgListenHealthy=true");
                assertEquals(List.of("LISTEN \"OpenHuskyWakeup\""), listenSql,
                        "Mixed-case PG channel must be double-quoted to avoid lowercase folding");
                assertEquals(1, setAutoCommitTrueCalls.get(),
                        "LISTEN connection with autoCommit=false must be flipped to autoCommit=true");
                assertTrue(listenAutoCommit.get());

                // Route notifications received through the default PG LISTEN loop
                incomingNotifications.add(JdbcNudgeDispatcher.TURN_WORK_PAYLOAD);
                incomingNotifications.add(JdbcNudgeDispatcher.TURN_TERM_PREFIX + "turn-mixed");
                assertTrue(workReceived.await(2, TimeUnit.SECONDS), "PG LISTEN loop must route work wakeup");
                assertTrue(termReceived.await(2, TimeUnit.SECONDS), "PG LISTEN loop must route terminal wakeup");

                // Emit pg_notify over autoCommit=false connection -> must call commit()
                wakeup.publishWorkAvailable();
                wakeup.publishTurnTerminal("turn-mixed");
                assertEquals(2, notifyCommitCalls.get(),
                        "emitNotify must commit() when borrowed connection has autoCommit=false");
                assertTrue(emittedPayloads.contains("OpenHuskyWakeup:" + JdbcNudgeDispatcher.TURN_WORK_PAYLOAD));
                assertTrue(emittedPayloads.contains("OpenHuskyWakeup:" + JdbcNudgeDispatcher.TURN_TERM_PREFIX + "turn-mixed"));
            }
        }
    }
}
