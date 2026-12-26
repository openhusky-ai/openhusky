package dev.openhusky.cluster.jdbc.live;

import dev.openhusky.a2a.codec.A2aException;
import dev.openhusky.a2a.model.*;
import dev.openhusky.a2a.server.A2aTaskRunner;
import dev.openhusky.a2a.server.A2aTaskStore;
import dev.openhusky.ai.model.*;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.cluster.jdbc.JdbcCluster;
import dev.openhusky.cluster.jdbc.a2a.JdbcA2aTaskStore;
import dev.openhusky.core.durable.*;
import dev.openhusky.core.interaction.InteractionErrorCodes;
import dev.openhusky.core.interaction.AskUserTool;
import dev.openhusky.core.interaction.InteractionConfig;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.ApprovalMode;
import dev.openhusky.core.tool.Principal;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

@Tag("live")
class InteractionA2aLiveTest {
    private static final Principal OWNER = Principal.of("alice", "shop");

    @Test
    void approveAnswerAndCancelOnAnotherNode() {
        String url = System.getenv("OPENHUSKY_LIVE_JDBC_URL");
        assumeTrue(url != null && "true".equals(System.getenv("OPENHUSKY_ISOLATED_V6")));
        var ds = new InteractionCrossJvmLiveTest.SimpleDataSource(url,
                System.getenv("OPENHUSKY_LIVE_JDBC_USER"), System.getenv("OPENHUSKY_LIVE_JDBC_PASSWORD"));
        try (var a = JdbcCluster.builder(ds).interactionsEnabled(true).build();
             var b = JdbcCluster.builder(ds).interactionsEnabled(true).build();
             var first = runtime(a); var second = runtime(b);
             var wa = DurableTurnRuntime.builder(first).workerEnabled(false).build();
             var wb = DurableTurnRuntime.builder(second).workerEnabled(false).build()) {
            var ra = A2aTaskRunner.builder(first).durableTurnRuntime(wa)
                    .taskStore(JdbcA2aTaskStore.builder(ds).durableBindingEnabled(true).build()).build();
            var rb = A2aTaskRunner.builder(second).durableTurnRuntime(wb)
                    .taskStore(JdbcA2aTaskStore.builder(ds).durableBindingEnabled(true).build()).build();
            var ctx = UUID.randomUUID().toString();
            var send = message(ctx, null, "start", A2aPart.text("refund"));
            // 首次提交已持久化，模拟 A2A 投影写入失败，再从另一实例重试。
            var submitted = new java.util.concurrent.atomic.AtomicReference<String>();
            var failingStore = (A2aTaskStore) java.lang.reflect.Proxy.newProxyInstance(
                    A2aTaskStore.class.getClassLoader(), new Class<?>[]{A2aTaskStore.class}, (proxy, method, args) -> {
                        if (method.getName().equals("saveDurableBinding")) {
                            submitted.set(((A2aTask) args[0]).id());
                            throw new IllegalStateException("projection unavailable");
                        }
                        return method.invoke(rb.taskStore(), args);
                    });
            var failed = A2aTaskRunner.builder(second).durableTurnRuntime(wb).taskStore(failingStore).build();
            assertThrows(IllegalStateException.class, () -> failed.sendMessage(send, OWNER));
            assertNotNull(submitted.get());
            assertTrue(ra.taskStore().getDurableIncarnation(submitted.get()).isEmpty());
            var events = new ArrayList<A2aStreamEvent>();
            String id = ra.streamMessage(send, OWNER, null, AbortSignal.none(), events::add).id();
            assertEquals(submitted.get(), id);
            assertTrue(events.get(1) instanceof A2aStreamEvent.TaskStatusUpdateEvent e && e.isFinal());
            assertEquals(id, rb.sendMessage(send, OWNER).id());
            assertTrue(wb.processNextTurnOnce());
            var approval = ra.getTask(id, null, OWNER).status().message().dataParts().get(0).data();
            assertEquals("approval", approval.get("type"));
            ra.sendMessage(message(ctx, id, "approve", A2aPart.data(Map.of("type", "approval",
                    "approvalId", approval.get("approvalId"), "decision", "APPROVE_ONCE"))), OWNER);
            assertTrue(wa.processNextTurnOnce());
            var pending = rb.getTask(id, null, OWNER).status().message().dataParts().get(0).data();
            assertEquals("interaction", pending.get("type"));
            assertThrows(A2aException.class, () -> rb.getTask(id, null, Principal.of("bob", "shop")));
            rb.sendMessage(message(ctx, id, "answer", A2aPart.data(Map.of("type", "interaction",
                    "interactionId", pending.get("interactionId"), "answer", Map.of("order", "B")))), OWNER);
            assertTrue(wa.processNextTurnOnce());
            assertEquals(A2aTaskState.COMPLETED, rb.getTask(id, null, OWNER).status().state());

            var next = ra.sendMessage(message(UUID.randomUUID().toString(), null, "cancel-me", A2aPart.text("ask")), OWNER);
            assertTrue(wa.processNextTurnOnce());
            rb.cancelTask(next.id(), OWNER, "changed my mind");
            wb.processNextTurnOnce();
            assertEquals(A2aTaskState.CANCELED, ra.getTask(next.id(), null, OWNER).status().state());
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"repeat", "conflict", "cancel", "expire"})
    void raceAnswerAcrossWorkers(String competitor) throws Exception {
        String url = System.getenv("OPENHUSKY_LIVE_JDBC_URL");
        assumeTrue(url != null && "true".equals(System.getenv("OPENHUSKY_ISOLATED_V6")));
        var ds = new InteractionCrossJvmLiveTest.SimpleDataSource(url,
                System.getenv("OPENHUSKY_LIVE_JDBC_USER"), System.getenv("OPENHUSKY_LIVE_JDBC_PASSWORD"));
        String prefix = "r" + UUID.randomUUID().toString().substring(0, 8) + "_";
        try (var a = JdbcCluster.builder(ds).tablePrefix(prefix).schemaAutoInit(true).interactionsEnabled(true).build();
             var b = JdbcCluster.builder(ds).tablePrefix(prefix).interactionsEnabled(true).build();
             var first = runtime(a); var second = runtime(b);
             var wa = DurableTurnRuntime.builder(first).workerEnabled(false).build();
             var wb = DurableTurnRuntime.builder(second).workerEnabled(false).build()) {
            String id = wa.submit(OWNER, TurnSubmission.builder("session", "refund").build()).turnId();
            assertTrue(wa.processNextTurnOnce());
            String approval = wa.getTurn(OWNER, id).orElseThrow().checkpoint().activeApprovalId();
            wb.resumeApproval(OWNER, id, approval, dev.openhusky.core.policy.ApprovalDecision.approveOnce());
            assertTrue(wb.processNextTurnOnce());
            String question = wa.pendingInteraction(OWNER, id).orElseThrow().interactionId();
            var barrier = new java.util.concurrent.CyclicBarrier(2);
            var afterExpiry = java.time.Clock.offset(java.time.Clock.systemUTC(), java.time.Duration.ofDays(2));
            var other = new java.util.concurrent.FutureTask<Object>(() -> {
                barrier.await(5, java.util.concurrent.TimeUnit.SECONDS);
                return switch (competitor) {
                    case "repeat" -> answer(wb, id, question, "A");
                    case "conflict" -> answer(wb, id, question, "B");
                    case "cancel" -> wb.cancelTurn(OWNER, id, "stop");
                    default -> b.turnStore().expireDueInteractions(32, afterExpiry.instant());
                };
            });
            dev.openhusky.ai.util.HuskyExecutors.startThread("interaction-race", other);
            barrier.await(5, java.util.concurrent.TimeUnit.SECONDS);
            var receipt = answer(wa, id, question, "A");
            Object competing = other.get(15, java.util.concurrent.TimeUnit.SECONDS);
            var stored = a.turnStore().getInteraction(question).orElseThrow();
            if (competitor.equals("repeat")) {
                assertNotNull(receipt);
                assertEquals(receipt, competing);
            } else if (competitor.equals("conflict")) {
                assertNotEquals(receipt == null, competing == null);
                assertEquals(receipt == null ? "B" : "A", stored.requestId());
            } else {
                assertEquals(receipt != null, stored.state() == InteractionState.ANSWERED);
            }
            if (stored.state() == InteractionState.EXPIRED) {
                // 到期扫描写入的下次领取时间使用推进后的时钟。
                try (var resumed = DurableTurnRuntime.builder(first).workerEnabled(false).clock(afterExpiry).build()) {
                    assertTrue(resumed.processNextTurnOnce());
                }
            } else {
                assertTrue(wa.processNextTurnOnce());
            }
            assertEquals(competitor.equals("cancel") ? TurnStatus.CANCELLED : TurnStatus.COMPLETED,
                    wb.getTurn(OWNER, id).orElseThrow().status());
            assertFalse(wb.processNextTurnOnce());
        }
    }

    private static InteractionReceipt answer(DurableTurnRuntime worker, String id, String question, String choice) {
        try {
            return worker.answer(OWNER, id, question, choice, "{\"order\":\"" + choice + "\"}");
        } catch (DurableException e) {
            assertTrue(java.util.Set.of(InteractionErrorCodes.CONFLICT, InteractionErrorCodes.EXPIRED)
                    .contains(e.errorCode()), e.errorCode());
            return null;
        }
    }

    private static A2aSendParams message(String ctx, String id, String key, A2aPart part) {
        return new A2aSendParams(new A2aMessage(key, A2aMessage.ROLE_USER, List.of(part), ctx, id, Map.of()), null, Map.of());
    }

    private static AgentRuntime runtime(JdbcCluster cluster) {
        return AgentRuntime.builder().infrastructure(cluster.durableInfrastructure())
                .model(ModelSpec.custom("test", 32000, 1024))
                .provider((request, signal, listener) -> {
                    boolean done = request.messages().stream().anyMatch(Message.ToolMessage.class::isInstance);
                    var usage = new TokenUsage(1, 1, 0, 0);
                    var stop = done ? StopReason.END_TURN : StopReason.TOOL_USE;
                    ContentBlock block = done ? new ContentBlock.TextBlock("ok")
                            : new ContentBlock.ToolCallBlock("one", "ask_user", """
                            {"prompt":"Order?","fields":[{"id":"order","type":"text","label":"Order"}]}
                            """);
                    return new ChatResponse(new Message.AssistantMessage(List.of(block), stop, usage, Map.of()),
                            stop, usage, "test");
                }).interactionConfig(InteractionConfig.builder().enabled(true).build())
                .approvalMode(ApprovalMode.SUSPEND)
                .permissionPolicy(PermissionPolicy.failClosed().requireApproval("ask_user").build())
                .tool(new AskUserTool()).build();
    }
}
