package dev.openhusky.flow;

import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.AbortSignal;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ParallelFlowNestedAndAtomicMergeTest {

    @Test
    void nestedParallelOnSingleThreadPoolCompletesWithoutDeadlockAndLeavesPoolUsable() throws Exception {
        ExecutorService singleThread = Executors.newSingleThreadExecutor();
        try {
            Set<String> seenSessionIds = ConcurrentHashMap.newKeySet();
            FlowNode inner = Flows.parallel(
                    "inner",
                    FailurePolicy.COLLECT_ALL,
                    Flows.step("inner-a", "ia", ctx -> {
                        seenSessionIds.add(ctx.sessionId());
                        return "va";
                    }),
                    Flows.step("inner-b", "ib", ctx -> {
                        seenSessionIds.add(ctx.sessionId());
                        return "vb";
                    })
            );
            FlowNode outer = Flows.parallel(
                    "outer",
                    FailurePolicy.COLLECT_ALL,
                    inner,
                    Flows.step("outer-b", "ob", ctx -> {
                        seenSessionIds.add(ctx.sessionId());
                        return "vo";
                    })
            );

            FlowContext ctx = FlowContext.builder("nested-1t")
                    .executor(singleThread)
                    .input("go")
                    .build();

            FlowResult res = assertTimeoutPreemptively(Duration.ofSeconds(5), () -> Flows.run(outer, ctx));
            assertTrue(res.isCompleted());
            assertEquals("va", ctx.getString("ia"));
            assertEquals("vb", ctx.getString("ib"));
            assertEquals("vo", ctx.getString("ob"));
            assertEquals(3, seenSessionIds.size());
            assertFalse(seenSessionIds.contains("nested-1t"));

            // Caller-provided executor must remain open and usable afterward.
            assertFalse(singleThread.isShutdown());
            assertEquals("still-alive", singleThread.submit(() -> "still-alive").get(2, TimeUnit.SECONDS));
        } finally {
            singleThread.shutdownNow();
        }
    }

    @Test
    void nestedParallelOnTwoThreadPoolWithTwoOuterBranchesEachHavingNestedParallelCompletesCleanly() throws Exception {
        ExecutorService twoThreads = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch bothOuterStarted = new CountDownLatch(2);
            Set<String> leafSessions = ConcurrentHashMap.newKeySet();

            FlowNode outerBranch1 = Flows.sequential(
                    "outer-1",
                    Flows.step("barrier-1", ctx -> {
                        bothOuterStarted.countDown();
                        try {
                            bothOuterStarted.await(2, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new RuntimeException(e);
                        }
                        return "ok";
                    }),
                    Flows.parallel(
                            "inner-1",
                            Flows.step("i1-a", "k1a", ctx -> {
                                leafSessions.add(ctx.sessionId());
                                return "1a";
                            }),
                            Flows.parallel(
                                    "deep-1",
                                    Flows.step("d1-x", "k1x", ctx -> {
                                        leafSessions.add(ctx.sessionId());
                                        return "1x";
                                    }),
                                    Flows.step("d1-y", "k1y", ctx -> {
                                        leafSessions.add(ctx.sessionId());
                                        return "1y";
                                    })
                            )
                    )
            );

            FlowNode outerBranch2 = Flows.sequential(
                    "outer-2",
                    Flows.step("barrier-2", ctx -> {
                        bothOuterStarted.countDown();
                        try {
                            bothOuterStarted.await(2, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new RuntimeException(e);
                        }
                        return "ok";
                    }),
                    Flows.parallel(
                            "inner-2",
                            Flows.step("i2-a", "k2a", ctx -> {
                                leafSessions.add(ctx.sessionId());
                                return "2a";
                            }),
                            Flows.step("i2-b", "k2b", ctx -> {
                                leafSessions.add(ctx.sessionId());
                                return "2b";
                            })
                    )
            );

            FlowNode root = Flows.parallel("root-2t", outerBranch1, outerBranch2);
            FlowContext ctx = FlowContext.builder("nested-2t").executor(twoThreads).build();

            FlowResult res = assertTimeoutPreemptively(Duration.ofSeconds(5), () -> Flows.run(root, ctx));
            assertTrue(res.isCompleted());
            assertEquals("1a", ctx.getString("k1a"));
            assertEquals("1x", ctx.getString("k1x"));
            assertEquals("1y", ctx.getString("k1y"));
            assertEquals("2a", ctx.getString("k2a"));
            assertEquals("2b", ctx.getString("k2b"));
            assertEquals(5, leafSessions.size());
            assertFalse(twoThreads.isShutdown());
            assertEquals(42, twoThreads.submit(() -> 42).get(2, TimeUnit.SECONDS));
        } finally {
            twoThreads.shutdownNow();
        }
    }

    @Test
    void nestedParallelFailFastAndParentCancellationSkipRemainingInlineBranches() {
        ExecutorService singleThread = Executors.newSingleThreadExecutor();
        try {
            // 1. Nested FAIL_FAST stops remaining inline branches once one fails.
            AtomicInteger skippedCount = new AtomicInteger();
            FlowNode innerFailFast = Flows.parallel(
                    "inner-ff",
                    FailurePolicy.FAIL_FAST,
                    Flows.step("i-fail", ctx -> {
                        throw new IllegalStateException("inner boom");
                    }),
                    Flows.step("i-never-runs", ctx -> {
                        skippedCount.incrementAndGet();
                        return "ran";
                    })
            );
            FlowNode outerFailFast = Flows.parallel(
                    "outer-ff",
                    FailurePolicy.FAIL_FAST,
                    innerFailFast,
                    Flows.step("outer-sibling", ctx -> {
                        skippedCount.incrementAndGet();
                        return "ran";
                    })
            );

            FlowContext ffCtx = FlowContext.builder("nested-ff").executor(singleThread).build();
            FlowResult ffRes = assertTimeoutPreemptively(Duration.ofSeconds(5), () -> Flows.run(outerFailFast, ffCtx));
            assertTrue(ffRes.isFailed());
            assertInstanceOf(IllegalStateException.class, ffRes.error());
            assertEquals(0, skippedCount.get(), "Remaining inline & queued branches must not execute after FAIL_FAST");
            FlowResult innerRes = ffRes.branchResults().get("inner-ff");
            assertNotNull(innerRes);
            assertEquals(FlowStatus.FAILED, innerRes.branchResults().get("i-fail").status());
            assertEquals(FlowStatus.ABORTED, innerRes.branchResults().get("i-never-runs").status());

            // 2. Parent cancellation under COLLECT_ALL stops subsequent inline branches cleanly.
            AbortSignal.Controller parentAbort = AbortSignal.create();
            AtomicInteger postAbortExecs = new AtomicInteger();
            FlowNode innerCollect = Flows.parallel(
                    "inner-collect",
                    FailurePolicy.COLLECT_ALL,
                    Flows.step("triggers-abort", "beforeAbort", ctx -> {
                        parentAbort.abort("cancelled mid-flight");
                        return "done";
                    }),
                    Flows.step("after-abort", ctx -> {
                        postAbortExecs.incrementAndGet();
                        return "should-not-run";
                    })
            );
            FlowNode outerCollect = Flows.parallel(
                    "outer-collect",
                    FailurePolicy.COLLECT_ALL,
                    innerCollect
            );
            FlowContext abortCtx = FlowContext.builder("nested-abort")
                    .executor(singleThread)
                    .abortSignal(parentAbort.signal())
                    .build();
            FlowResult abortRes = assertTimeoutPreemptively(Duration.ofSeconds(5), () -> Flows.run(outerCollect, abortCtx));
            assertTrue(abortRes.isAborted());
            assertEquals(0, postAbortExecs.get(), "Inline branches after parent abort must be skipped");
            assertEquals(FlowStatus.ABORTED,
                    abortRes.branchResults().get("inner-collect").branchResults().get("after-abort").status());
        } finally {
            singleThread.shutdownNow();
        }
    }

    @Test
    void defaultUnboundedExecutorKeepsNestedParallelsConcurrent() {
        CountDownLatch innerBarrier = new CountDownLatch(2);
        FlowNode inner = Flows.parallel(
                "unbounded-inner",
                Flows.step("c1", "k1", ctx -> {
                    innerBarrier.countDown();
                    try {
                        assertTrue(innerBarrier.await(3, TimeUnit.SECONDS), "Inner branches must run concurrently");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(e);
                    }
                    return "v1";
                }),
                Flows.step("c2", "k2", ctx -> {
                    innerBarrier.countDown();
                    try {
                        assertTrue(innerBarrier.await(3, TimeUnit.SECONDS), "Inner branches must run concurrently");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(e);
                    }
                    return "v2";
                })
        );
        FlowNode outer = Flows.parallel("unbounded-outer", inner);
        FlowContext ctx = FlowContext.of("nested-unbounded", "go");

        FlowResult res = assertTimeoutPreemptively(Duration.ofSeconds(5), () -> Flows.run(outer, ctx));
        assertTrue(res.isCompleted());
        assertEquals("v1", ctx.getString("k1"));
        assertEquals("v2", ctx.getString("k2"));
    }

    @Test
    void rejectedSubmissionAbortsAndAwaitsAlreadySubmittedFuturesWithoutShuttingDownCallerExecutor() {
        ExecutorService backing = Executors.newFixedThreadPool(2);
        AtomicInteger submissions = new AtomicInteger();
        CountDownLatch firstStarted = new CountDownLatch(1);
        ExecutorService rejectingOnSecond = new AbstractExecutorService() {
            @Override
            public void shutdown() { backing.shutdown(); }
            @Override
            public List<Runnable> shutdownNow() { return backing.shutdownNow(); }
            @Override
            public boolean isShutdown() { return backing.isShutdown(); }
            @Override
            public boolean isTerminated() { return backing.isTerminated(); }
            @Override
            public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
                return backing.awaitTermination(timeout, unit);
            }
            @Override
            public void execute(Runnable command) {
                if (submissions.incrementAndGet() == 2) {
                    try {
                        firstStarted.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    throw new RejectedExecutionException("queue full");
                }
                backing.execute(command);
            }
        };

        try {
            AtomicBoolean firstObservedAbort = new AtomicBoolean(false);
            AtomicBoolean firstFinishedBeforeReturn = new AtomicBoolean(false);
            FlowNode slowFirst = new FlowNode() {
                @Override
                public String name() { return "b1"; }

                @Override
                public FlowResult execute(FlowContext context) {
                    firstStarted.countDown();
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                    while (!context.abortSignal().isAborted() && System.nanoTime() < deadline) {
                        Thread.onSpinWait();
                    }
                    firstObservedAbort.set(context.abortSignal().isAborted());
                    context.put("b1Key", "should-not-leak");
                    firstFinishedBeforeReturn.set(true);
                    context.abortSignal().throwIfAborted();
                    return FlowResult.completed("b1", "done", Map.of(), TokenUsage.ZERO, 0L, null);
                }
            };

            FlowNode parallel = Flows.parallel(
                    "reject-par",
                    FailurePolicy.COLLECT_ALL,
                    slowFirst,
                    Flows.step("b2", "k2", ctx -> "v2"),
                    Flows.step("b3", "k3", ctx -> "v3")
            );
            FlowContext ctx = FlowContext.builder("reject-sess")
                    .executor(rejectingOnSecond)
                    .variable("existing", "keep")
                    .build();

            FlowResult res = assertTimeoutPreemptively(Duration.ofSeconds(5), () -> Flows.run(parallel, ctx));
            assertTrue(res.isFailed());
            assertInstanceOf(RejectedExecutionException.class, res.error());
            assertTrue(res.outputs().isEmpty());
            assertTrue(firstObservedAbort.get(), "Already-submitted branch must receive abort signal on rejection");
            assertTrue(firstFinishedBeforeReturn.get(), "Already-submitted future must be awaited before returning");
            assertEquals("keep", ctx.getString("existing"));
            assertNull(ctx.get("b1Key"));
            assertFalse(backing.isShutdown(), "Caller executor must never be shut down by ParallelFlowNode");
            assertEquals(FlowStatus.FAILED, res.branchResults().get("b2").status());
            assertEquals(FlowStatus.ABORTED, res.branchResults().get("b3").status());
        } finally {
            backing.shutdownNow();
        }
    }

    @Test
    void runtimeOutputKeyCollisionLeavesParentContextAndOutputsUntouchedAcrossPolicies() {
        for (FailurePolicy policy : List.of(FailurePolicy.FAIL_FAST, FailurePolicy.COLLECT_ALL)) {
            // Collision between first and last branch, with middle branch writing unrelated keys
            FlowNode collisionFlow = Flows.parallel(
                    "col-" + policy.name(),
                    policy,
                    Flows.step("b1", ctx -> {
                        ctx.put("b1Only", "v1");
                        ctx.put("shared", "from-b1");
                        return "1";
                    }),
                    Flows.step("b2", ctx -> {
                        ctx.put("b2Only", "v2");
                        return "2";
                    }),
                    Flows.step("b3", ctx -> {
                        ctx.put("b3Only", "v3");
                        ctx.put("shared", "from-b3");
                        return "3";
                    })
            );

            FlowContext parentCtx = FlowContext.builder("col-sess-" + policy.name())
                    .variable("shared", "original-parent")
                    .variable("untouched", "keep-me")
                    .build();

            FlowResult res = Flows.run(collisionFlow, parentCtx);
            assertTrue(res.isFailed(), "Collision must fail under " + policy);
            assertInstanceOf(IllegalArgumentException.class, res.error());
            assertTrue(res.outputs().isEmpty(), "Failed collision must not emit partial outputs under " + policy);
            assertEquals("original-parent", parentCtx.get("shared"), "Parent pre-existing value must remain intact");
            assertEquals("keep-me", parentCtx.get("untouched"));
            assertFalse(parentCtx.variables().containsKey("b1Only"), "Branch 1 write must not pollute parent");
            assertFalse(parentCtx.variables().containsKey("b2Only"), "Branch 2 write must not pollute parent");
            assertFalse(parentCtx.variables().containsKey("b3Only"), "Branch 3 write must not pollute parent");
        }
    }

    @Test
    void nestedParallelCollisionDoesNotPolluteOuterBranchOrRootParent() {
        FlowNode innerColliding = Flows.parallel(
                "inner-col",
                FailurePolicy.COLLECT_ALL,
                Flows.step("in-1", ctx -> {
                    ctx.put("innerOnly", "leak");
                    ctx.put("dup", "a");
                    return "1";
                }),
                Flows.step("in-2", ctx -> {
                    ctx.put("dup", "b");
                    return "2";
                })
        );
        FlowNode outer = Flows.parallel(
                "outer-col",
                FailurePolicy.FAIL_FAST,
                Flows.sequential(
                        "outer-seq",
                        Flows.step("pre", ctx -> {
                            ctx.put("outerPre", "pre-val");
                            return "pre";
                        }),
                        innerColliding
                ),
                Flows.step("outer-ok", "outerOkKey", ctx -> "ok-val")
        );

        FlowContext rootCtx = FlowContext.builder("nested-col-root")
                .variable("dup", "root-dup")
                .build();

        FlowResult res = Flows.run(outer, rootCtx);
        assertTrue(res.isFailed());
        assertInstanceOf(IllegalArgumentException.class, res.error());
        assertTrue(res.outputs().isEmpty());
        assertEquals("root-dup", rootCtx.get("dup"));
        assertFalse(rootCtx.variables().containsKey("innerOnly"));
        assertFalse(rootCtx.variables().containsKey("outerPre"));
        assertFalse(rootCtx.variables().containsKey("outerOkKey"));
    }

    @Test
    void nonCollidingMergePreservesDeclarationOrderAndNullValuesAndDetectsNullKeyCollision() {
        // 1. Non-colliding deterministic declaration order + null-value preservation
        FlowNode nonColliding = Flows.parallel(
                "order-and-nulls",
                FailurePolicy.COLLECT_ALL,
                Flows.step("first", ctx -> {
                    ctx.put("k_first", "v1");
                    ctx.put("k_null", null);
                    return "1";
                }),
                Flows.step("second", ctx -> {
                    ctx.put("k_second", "v2");
                    return "2";
                }),
                Flows.step("third", ctx -> {
                    ctx.put("k_third", "v3");
                    return "3";
                })
        );

        FlowContext ctx = FlowContext.builder("order-null-sess")
                .variable("k_null", "before-null")
                .build();
        FlowResult res = Flows.run(nonColliding, ctx);
        assertTrue(res.isCompleted());
        assertTrue(ctx.variables().containsKey("k_null"));
        assertNull(ctx.get("k_null"));
        assertTrue(res.outputs().containsKey("k_null"));
        assertNull(res.outputs().get("k_null"));
        assertEquals(
                List.of("k_first", "k_null", "k_second", "k_third"),
                new ArrayList<>(res.outputs().keySet())
        );

        // 2. Null value colliding with non-null value on the same key must still fail atomically
        FlowNode nullCollision = Flows.parallel(
                "null-col",
                FailurePolicy.COLLECT_ALL,
                Flows.step("n1", ctx2 -> {
                    ctx2.put("safe", "v1");
                    ctx2.put("k", null);
                    return "1";
                }),
                Flows.step("n2", ctx2 -> {
                    ctx2.put("k", "non-null");
                    return "2";
                })
        );
        FlowContext ctx2 = FlowContext.builder("null-col-sess")
                .variable("k", "parent-val")
                .build();
        FlowResult res2 = Flows.run(nullCollision, ctx2);
        assertTrue(res2.isFailed());
        assertInstanceOf(IllegalArgumentException.class, res2.error());
        assertTrue(res2.outputs().isEmpty());
        assertEquals("parent-val", ctx2.get("k"));
        assertFalse(ctx2.variables().containsKey("safe"));
    }
}
