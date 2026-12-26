package dev.openhusky.cluster.redis.live;

import dev.openhusky.ai.model.*;
import dev.openhusky.cluster.jdbc.JdbcCluster;
import dev.openhusky.cluster.redis.RedisClientConfig;
import dev.openhusky.cluster.redis.RedisClusterOverlay;
import dev.openhusky.core.durable.*;
import dev.openhusky.core.interaction.*;
import dev.openhusky.core.tool.ToolContext;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.tool.Principal;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

@Tag("live")
class InteractionFailoverLiveTest {
    private static final Principal USER = Principal.of("customer", "shop");
    private static final String FORM = """
            {"prompt":"Which order?","fields":[{"id":"order","type":"text","label":"Order"}]}
            """;

    // 该测试独占已完成 V6 迁移的临时数据库，测试后由调用方销毁。
    @ParameterizedTest
    @ValueSource(strings = {"jdbc", "pg", "redis", "external"})
    void resumeAfterForcedProcessExit(String mode) throws Exception {
        String url = System.getenv("OPENHUSKY_LIVE_JDBC_URL");
        assumeTrue(url != null && "true".equals(System.getenv("OPENHUSKY_ISOLATED_V6")));
        assumeTrue(!mode.equals("pg") || url.startsWith("jdbc:postgresql:"));
        assumeTrue(!mode.equals("redis") || System.getenv("REDIS_URL") != null);
        String id = UUID.randomUUID().toString();
        Process node = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), InteractionFailoverLiveTest.class.getName(), mode, id)
                .inheritIO().start();
        try (var cluster = cluster(mode);
             var redis = overlay(mode, cluster);
             var runtime = runtime(cluster, redis, false, false);
             var worker = DurableTurnRuntime.builder(runtime).autoStart(false).build()) {
            long stop = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
            while (worker.getTurn(USER, id).map(TurnRecord::status).orElse(null) != TurnStatus.SUSPENDED_WAITING_INTERACTION) {
                assertTrue(node.isAlive() && System.nanoTime() < stop, "node A failed to suspend");
                Thread.sleep(80);
            }
            PendingInteraction pending = worker.pendingInteraction(USER, id).orElseThrow();
            if (mode.equals("external")) {
                assertNull(pending.question());
                while (cluster.turnStore().getInteraction(pending.interactionId()).orElseThrow().dispatchState()
                        != InteractionDispatchState.ACCEPTED) {
                    assertTrue(node.isAlive() && System.nanoTime() < stop, "node A failed to dispatch");
                    Thread.sleep(80);
                }
            } else {
                assertEquals("Which order?", pending.question().prompt());
            }
            node.destroyForcibly();
            assertTrue(node.waitFor(10, TimeUnit.SECONDS));
            assertNotEquals(0, node.exitValue());
            worker.start();
            if (redis != null) redis.pubSubHub().forceDisconnectForTest();
            long start;
            // 另一节点提交回答，不使用 worker 的本地信号。
            try (var other = cluster(mode); var notifier = overlay(mode, other);
                 var submitter = runtime(other, notifier, false, false);
                 var api = DurableTurnRuntime.builder(submitter).workerEnabled(false).build()) {
                start = System.nanoTime();
                if (mode.equals("external")) {
                    var service = Principal.of("pickup-service", "shop");
                    var result = ExternalJobResult.ok("booking-B");
                    var first = api.completeExternal(service, id, pending.interactionId(), "callback", result);
                    assertEquals(first, api.completeExternal(service, id, pending.interactionId(), "callback", result));
                    assertEquals(1, cluster.turnStore().getInteraction(pending.interactionId()).orElseThrow().attempts());
                } else {
                    var first = api.answer(USER, id, pending.interactionId(), "answer", "{\"order\":\"B\"}");
                    assertEquals(first, api.answer(USER, id, pending.interactionId(), "answer", "{\"order\":\"B\"}"));
                }
            }
            var done = worker.awaitCompletion(USER, id, Duration.ofSeconds(15));
            assertEquals(TurnStatus.COMPLETED, done.status(), done.errorCode());
            assertEquals("received B", done.finalOutputText());
            System.out.printf("RFC-033 %s resume to terminal %d ms%n", mode,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
        } finally {
            node.destroyForcibly();
            node.waitFor(10, TimeUnit.SECONDS);
        }
    }

    public static void main(String[] args) throws Exception {
        try (var cluster = cluster(args[0]);
             var redis = overlay(args[0], cluster);
             var runtime = runtime(cluster, redis, true, args[0].equals("external"));
             var worker = DurableTurnRuntime.builder(runtime).autoStart(false).build()) {
            worker.submit(USER, TurnSubmission.builder("session-" + args[1], "return").turnId(args[1]).build());
            assertTrue(worker.processNextTurnOnce());
            if (args[0].equals("external")) worker.runInteractionMaintenanceOnce();
            Thread.sleep(45000);
        }
    }

    private static JdbcCluster cluster(String mode) {
        var ds = ScheduleWakeupLiveIntegrationTest.driverDataSource(System.getenv("OPENHUSKY_LIVE_JDBC_URL"),
                System.getenv("OPENHUSKY_LIVE_JDBC_USER"), System.getenv("OPENHUSKY_LIVE_JDBC_PASSWORD"));
        var builder = JdbcCluster.builder(ds).interactionsEnabled(true);
        if (mode.equals("pg")) builder.pgNotifyChannel("oh33_interactions");
        return builder.build();
    }

    private static RedisClusterOverlay overlay(String mode, JdbcCluster cluster) {
        return mode.equals("redis") ? RedisClusterOverlay.builder(cluster.durableInfrastructure(),
                RedisClientConfig.uri(System.getenv("REDIS_URL"))).keyPrefix("oh33:").build() : null;
    }

    private static AgentRuntime runtime(JdbcCluster cluster, RedisClusterOverlay redis, boolean producer, boolean external) {
        InteractionTool pickup = new InteractionTool() {
            public ToolSpec spec() {
                return new ToolSpec("pickup", "Arrange pickup", JsonNodeFactory.instance.objectNode().put("type", "object"));
            }
            public InteractionKind kind() { return InteractionKind.EXTERNAL; }
            public String adapterId() { return "pickup"; }
            public InteractionPlan prepare(ToolContext context, Map<String, Object> args) {
                return new InteractionPlan.ExternalJob("pickup", JsonNodeFactory.instance.objectNode().put("order","B"),
                        Duration.ofMinutes(5));
            }
        };
        return AgentRuntime.builder().infrastructure(redis == null ? cluster.durableInfrastructure() : redis.durableInfrastructure())
                .model(ModelSpec.custom("test", 32000, 1024))
                .provider((req, sig, events) -> {
                    TokenUsage usage = new TokenUsage(1, 1, 0, 0);
                    var stop = producer ? StopReason.TOOL_USE : StopReason.END_TURN;
                    if (!producer) {
                        var last = (Message.ToolMessage) req.messages().get(req.messages().size() - 1);
                        var result = last.toolResults().get(0);
                        assertEquals("original", result.toolCallId());
                        assertTrue(result.content().toString().contains("B"));
                        assertFalse(result.isError());
                    }
                    ContentBlock content = producer ? new ContentBlock.ToolCallBlock("original", external ? "pickup" : "ask_user", external ? "{}" : FORM)
                            : new ContentBlock.TextBlock("received B");
                    return new ChatResponse(new Message.AssistantMessage(List.of(content), stop, usage, Map.of()),
                            stop, usage, "test");
                }).interactionConfig(InteractionConfig.builder().enabled(true)
                        .adapter("pickup", (job, signal) -> {
                            assertTrue(producer);
                            assertFalse(job.durableIdempotencyKey().isBlank());
                            assertEquals("B", job.payload().path("order").asText());
                            return ExternalJobAdapter.DispatchOutcome.accepted();
                        })
                        .callbackPolicy((actor, job) -> "pickup-service".equals(actor.id())
                                && "shop".equals(job.tenantId()) && job.tenantId().equals(actor.tenantId()))
                        .build())
                .permissionPolicy(PermissionPolicy.failClosed().allow("ask_user").allow("pickup").build()).tool(pickup).tool(new AskUserTool()).build();
    }
}
