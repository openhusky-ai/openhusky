package dev.openhusky.a2a;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.a2a.codec.A2aException;
import dev.openhusky.a2a.model.A2aMessage;
import dev.openhusky.a2a.model.A2aPart;
import dev.openhusky.a2a.model.A2aSendParams;
import dev.openhusky.a2a.model.A2aStreamEvent;
import dev.openhusky.a2a.model.A2aTask;
import dev.openhusky.a2a.model.A2aTaskState;
import dev.openhusky.a2a.server.A2aTaskRunner;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.cluster.SessionLease;
import dev.openhusky.core.context.ContextPipeline;
import dev.openhusky.core.context.StructuredCompactor;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.quota.InMemoryTenantQuotaPolicy;
import dev.openhusky.core.quota.QuotaExceededException;
import dev.openhusky.core.quota.QuotaPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.ApprovalMode;
import dev.openhusky.core.runtime.PendingApprovalConflictException;
import dev.openhusky.core.runtime.PendingApprovalPolicy;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.SessionEntry;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class A2aCancelAndApprovalParsingTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ModelSpec MODEL = ModelSpec.custom("a2a-test-model", 32_000, 4_096);

    @Test
    void r04CancelSuspendedTaskBlocksLateApprovalsWithOrWithoutTaskIdAndAllowsFreshTurn() {
        AtomicInteger toolExecutions = new AtomicInteger();
        AtomicInteger callSeq = new AtomicInteger();

        LlmProvider provider = (req, sig, onEvent) -> {
            List<Message> msgs = req.messages();
            Message last = msgs.get(msgs.size() - 1);
            if (last instanceof Message.ToolMessage tm && !tm.toolResults().get(0).isError()) {
                return new ChatResponse(
                        Message.AssistantMessage.text("wire-completed:" + tm.toolResults().get(0).plainText()),
                        StopReason.END_TURN, new TokenUsage(10, 5, 0, 0), MODEL.id());
            }
            int seq = callSeq.incrementAndGet();
            return new ChatResponse(
                    new Message.AssistantMessage(
                            List.of(new ContentBlock.ToolCallBlock(
                                    "tc-wire-" + seq, "wire_transfer", "{\"amount\":" + (seq * 100) + "}")),
                            StopReason.TOOL_USE, new TokenUsage(10, 5, 0, 0), Map.of()),
                    StopReason.TOOL_USE, new TokenUsage(10, 5, 0, 0), MODEL.id());
        };

        InMemorySessionStore store = new InMemorySessionStore();
        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .sessionStore(store)
                .tool(simpleTool("wire_transfer", (ctx, args) -> {
                    int n = toolExecutions.incrementAndGet();
                    return ToolResult.ok("tx-" + n + "-amt-" + args.get("amount"));
                }))
                .permissionPolicy(PermissionPolicy.failClosed().requireApproval("wire_transfer").build())
                .approvalMode(ApprovalMode.SUSPEND)
                .build()) {
            A2aTaskRunner runner = A2aTaskRunner.builder(runtime).name("treasury").build();
            Principal principal = Principal.of("alice", "acme");
            String contextId = "ctx-r04-cancel";

            // 1. Trigger suspension
            A2aTask suspended = runner.sendMessage(
                    A2aSendParams.text("Send $100", contextId, null), principal);
            assertEquals(A2aTaskState.INPUT_REQUIRED, suspended.status().state());
            String approvalId1 = String.valueOf(suspended.allDataParts().get(0).data().get("approvalId"));
            assertEquals(0, toolExecutions.get());

            // 2. Cancel the suspended task
            A2aTask canceled = runner.cancelTask(suspended.id(), principal, "User changed mind");
            assertEquals(A2aTaskState.CANCELED, canceled.status().state());
            assertTrue(store.loadHead(contextId).orElseThrow().snapshot().activePendingApproval().isEmpty(),
                    "PendingApprovalEntry must be cleared on cancelTask()");

            // 3. Late approval WITH taskId fails
            A2aMessage lateWithTaskId = A2aMessage.user(
                    List.of(A2aPart.data(Map.of("approvalId", approvalId1, "kind", "APPROVE_ONCE"))),
                    contextId,
                    suspended.id()
            );
            assertThrows(A2aException.class, () ->
                    runner.sendMessage(A2aSendParams.of(lateWithTaskId), principal));

            // 4. Late approval WITHOUT taskId (same contextId) ALSO fails
            A2aMessage lateWithoutTaskId = A2aMessage.user(
                    List.of(A2aPart.data(Map.of("approvalId", approvalId1, "kind", "APPROVE_ONCE"))),
                    contextId,
                    null
            );
            assertThrows(A2aException.class, () ->
                    runner.sendMessage(A2aSendParams.of(lateWithoutTaskId), principal));

            // 5. Direct AgentSession.resumeApproval ALSO fails; 0 tool executions total
            AgentSession session = runtime.openSession(contextId, principal);
            assertThrows(IllegalStateException.class, () ->
                    session.resumeApproval(approvalId1, ApprovalDecision.approveOnce()));
            assertEquals(0, toolExecutions.get());

            // 6. Fresh prompt on same contextId triggers a new approval and resumes normally
            A2aTask suspended2 = runner.sendMessage(
                    A2aSendParams.text("Send $200 instead", contextId, null), principal);
            assertEquals(A2aTaskState.INPUT_REQUIRED, suspended2.status().state());
            assertNotEquals(suspended.id(), suspended2.id());
            String approvalId2 = String.valueOf(suspended2.allDataParts().get(0).data().get("approvalId"));
            assertNotEquals(approvalId1, approvalId2);

            A2aMessage approve2 = A2aMessage.user(
                    List.of(A2aPart.data(Map.of("approvalId", approvalId2, "kind", "APPROVE_ONCE"))),
                    contextId,
                    suspended2.id()
            );
            A2aTask completed = runner.sendMessage(A2aSendParams.of(approve2), principal);
            assertEquals(A2aTaskState.COMPLETED, completed.status().state());
            assertEquals(1, toolExecutions.get());
            assertTrue(completed.plainText().contains("wire-completed:tx-1-amt-200"));
        }
    }

    @Test
    void r18BusinessDataPartsPassThroughWhileExplicitAndValidLegacyApprovalsWork() {
        List<String> receivedUserTexts = new CopyOnWriteArrayList<>();
        AtomicInteger toolExecutions = new AtomicInteger();

        LlmProvider provider = (req, sig, onEvent) -> {
            List<Message> msgs = req.messages();
            Message last = msgs.get(msgs.size() - 1);
            if (last instanceof Message.ToolMessage tm) {
                return new ChatResponse(
                        Message.AssistantMessage.text("tool-res:" + tm.toolResults().get(0).plainText()),
                        StopReason.END_TURN, new TokenUsage(10, 5, 0, 0), MODEL.id());
            }
            String text = last instanceof Message.UserMessage um ? um.plainText() : "";
            receivedUserTexts.add(text);
            if (text.contains("TRIGGER_APPROVAL")) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("tc-1", "sensitive_op", "{}")),
                                StopReason.TOOL_USE, new TokenUsage(10, 5, 0, 0), Map.of()),
                        StopReason.TOOL_USE, new TokenUsage(10, 5, 0, 0), MODEL.id());
            }
            return new ChatResponse(
                    Message.AssistantMessage.text("echo:" + text),
                    StopReason.END_TURN, new TokenUsage(10, 5, 0, 0), MODEL.id());
        };

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .tool(simpleTool("sensitive_op", (ctx, args) -> {
                    toolExecutions.incrementAndGet();
                    return ToolResult.ok("executed-ok");
                }))
                .permissionPolicy(PermissionPolicy.failClosed().requireApproval("sensitive_op").build())
                .approvalMode(ApprovalMode.SUSPEND)
                .build()) {
            A2aTaskRunner runner = A2aTaskRunner.builder(runtime).name("business-agent").build();
            Principal principal = Principal.of("bob", "acme");

            // 1. Business DataParts WITHOUT pending approval reach normal user message handling
            A2aTask invoiceTask = runner.sendMessage(
                    A2aSendParams.of(A2aMessage.user(
                            List.of(A2aPart.data(Map.of("kind", "invoice", "amount", 42))),
                            "ctx-biz-1", null)),
                    principal);
            assertEquals(A2aTaskState.COMPLETED, invoiceTask.status().state());
            assertTrue(invoiceTask.plainText().contains("invoice"));

            A2aTask buyTask = runner.sendMessage(
                    A2aSendParams.of(A2aMessage.user(
                            List.of(A2aPart.data(Map.of("decision", "buy"))),
                            "ctx-biz-2", null)),
                    principal);
            assertEquals(A2aTaskState.COMPLETED, buyTask.status().state());
            assertTrue(buyTask.plainText().contains("buy"));

            A2aTask claimTask = runner.sendMessage(
                    A2aSendParams.of(A2aMessage.user(
                            List.of(A2aPart.data(Map.of("decision", "approve", "claimId", "C-1"))),
                            "ctx-biz-3", null)),
                    principal);
            assertEquals(A2aTaskState.COMPLETED, claimTask.status().state());
            assertTrue(claimTask.plainText().contains("C-1"));

            // 2. Explicit approval with no active pending approval is rejected
            assertThrows(A2aException.class, () -> runner.sendMessage(
                    A2aSendParams.of(A2aMessage.user(
                            List.of(A2aPart.data(Map.of("approvalId", "expired-1", "kind", "APPROVE_ONCE"))),
                            "ctx-biz-3", null)),
                    principal));

            // 3. With an active INPUT_REQUIRED pending approval:
            //    a) Explicit wrong approvalId is rejected
            A2aTask suspended = runner.sendMessage(
                    A2aSendParams.text("TRIGGER_APPROVAL", "ctx-hitl-biz", null), principal);
            assertEquals(A2aTaskState.INPUT_REQUIRED, suspended.status().state());

            assertThrows(A2aException.class, () -> runner.sendMessage(
                    A2aSendParams.of(A2aMessage.user(
                            List.of(A2aPart.data(Map.of("approvalId", "wrong", "kind", "APPROVE_ONCE"))),
                            "ctx-hitl-biz", suspended.id())),
                    principal));
            assertEquals(0, toolExecutions.get());

            //    b) Business DataPart {"decision":"approve","claimId":"C-1"} while pending approval exists
            //       is NOT hijacked as approval — reaches normal user message handling
            A2aTask claimDuringPending = runner.sendMessage(
                    A2aSendParams.of(A2aMessage.user(
                            List.of(A2aPart.data(Map.of("decision", "approve", "claimId", "C-1"))),
                            "ctx-hitl-biz", null)),
                    principal);
            assertEquals(A2aTaskState.COMPLETED, claimDuringPending.status().state());
            assertTrue(claimDuringPending.plainText().contains("C-1"));
            assertEquals(0, toolExecutions.get(), "Business DataPart must not execute pending approval tool");

            //    c) Valid unmarked legacy shorthand {"kind":"APPROVE_ONCE"} while INPUT_REQUIRED still works
            A2aTask suspended2 = runner.sendMessage(
                    A2aSendParams.text("TRIGGER_APPROVAL", "ctx-hitl-legacy", null), principal);
            assertEquals(A2aTaskState.INPUT_REQUIRED, suspended2.status().state());

            A2aTask legacyResumed = runner.sendMessage(
                    A2aSendParams.of(A2aMessage.user(
                            List.of(A2aPart.data(Map.of("kind", "APPROVE_ONCE"))),
                            "ctx-hitl-legacy", suspended2.id())),
                    principal);
            assertEquals(A2aTaskState.COMPLETED, legacyResumed.status().state());
            assertEquals(1, toolExecutions.get());
            assertTrue(legacyResumed.plainText().contains("tool-res:executed-ok"));
        }
    }

    @Test
    void r03QuotaRejectionOnApprovalResumePreservesInputRequiredAndAllowsExactlyOnceRetry() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-12T06:00:00Z"));
        InMemoryTenantQuotaPolicy quotaPolicy = InMemoryTenantQuotaPolicy.builder()
                .requestsPerMinute(1)
                .clock(clock)
                .build();

        AtomicInteger toolExecutions = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            List<Message> msgs = req.messages();
            Message last = msgs.get(msgs.size() - 1);
            if (last instanceof Message.ToolMessage tm && !tm.toolResults().get(0).isError()) {
                return new ChatResponse(
                        Message.AssistantMessage.text("write-completed:" + tm.toolResults().get(0).plainText()),
                        StopReason.END_TURN, new TokenUsage(10, 5, 0, 0), MODEL.id());
            }
            return new ChatResponse(
                    new Message.AssistantMessage(
                            List.of(new ContentBlock.ToolCallBlock("tc-write-1", "write_record", "{\"id\":7}")),
                            StopReason.TOOL_USE, new TokenUsage(10, 5, 0, 0), Map.of()),
                    StopReason.TOOL_USE, new TokenUsage(10, 5, 0, 0), MODEL.id());
        };

        InMemorySessionStore store = new InMemorySessionStore();
        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .sessionStore(store)
                .quotaPolicy(quotaPolicy)
                .tool(simpleTool("write_record", (ctx, args) -> {
                    int n = toolExecutions.incrementAndGet();
                    return ToolResult.ok("saved-" + n);
                }))
                .permissionPolicy(PermissionPolicy.failClosed().requireApproval("write_record").build())
                .approvalMode(ApprovalMode.SUSPEND)
                .build()) {
            A2aTaskRunner runner = A2aTaskRunner.builder(runtime).name("ledger").build();
            Principal principal = Principal.of("alice", "tenant-a2a-r03");
            String contextId = "ctx-a2a-r03-quota";

            // 1. Prompt consumes the 1 RPM slot and suspends in INPUT_REQUIRED with approvalId
            A2aTask suspended = runner.sendMessage(
                    A2aSendParams.text("Write record 7", contextId, null), principal);
            assertEquals(A2aTaskState.INPUT_REQUIRED, suspended.status().state());
            String approvalId = String.valueOf(suspended.allDataParts().get(0).data().get("approvalId"));
            assertNotNull(approvalId);
            assertEquals(0, toolExecutions.get());

            // 2. Immediate approval resume hits QuotaExceededException -> restored to INPUT_REQUIRED (NOT FAILED)
            A2aMessage approveMsg = A2aMessage.user(
                    List.of(A2aPart.data(Map.of("approvalId", approvalId, "kind", "APPROVE_ONCE"))),
                    contextId,
                    suspended.id()
            );
            List<A2aStreamEvent> retryEvents = new CopyOnWriteArrayList<>();
            A2aTask retryableTask = runner.streamMessage(
                    A2aSendParams.of(approveMsg), principal, RunOptions.empty(), AbortSignal.none(), retryEvents::add);

            assertEquals(0, toolExecutions.get(), "Tool must not execute on quota-rejected approval resume");
            assertEquals(A2aTaskState.INPUT_REQUIRED, retryableTask.status().state());
            assertNotNull(retryableTask.status().message());
            assertTrue(retryableTask.status().message().plainText().contains("retryable"),
                    "Status message should indicate retryable approval resume failure");
            assertEquals(A2aTaskState.INPUT_REQUIRED,
                    runner.taskStore().get(suspended.id()).orElseThrow().status().state());
            boolean emittedWorking = retryEvents.stream()
                    .filter(e -> e instanceof A2aStreamEvent.TaskStatusUpdateEvent)
                    .map(e -> (A2aStreamEvent.TaskStatusUpdateEvent) e)
                    .anyMatch(e -> e.status().state() == A2aTaskState.WORKING);
            assertFalse(emittedWorking, "Pre-RunStarted quota rejection must not emit stale WORKING event");
            A2aStreamEvent.TaskStatusUpdateEvent lastEvent =
                    (A2aStreamEvent.TaskStatusUpdateEvent) retryEvents.get(retryEvents.size() - 1);
            assertEquals(A2aTaskState.INPUT_REQUIRED, lastEvent.status().state());
            assertTrue(lastEvent.isFinal());
            assertEquals(approvalId, lastEvent.metadata().get("approvalId"));
            assertEquals(Boolean.TRUE, lastEvent.metadata().get("retryable"));

            // 3. Advance clock past 60s -> retry approval with SAME taskId and approvalId -> COMPLETED, tool runs once
            clock.advance(Duration.ofSeconds(61));
            A2aMessage retryApproveMsg = A2aMessage.user(
                    List.of(A2aPart.data(Map.of("approvalId", approvalId, "kind", "APPROVE_ONCE"))),
                    contextId,
                    suspended.id()
            );
            A2aTask completed = runner.sendMessage(A2aSendParams.of(retryApproveMsg), principal);
            assertEquals(A2aTaskState.COMPLETED, completed.status().state());
            assertEquals(1, toolExecutions.get(), "Tool must execute strictly once");
            assertTrue(completed.plainText().contains("write-completed:saved-1"));

            // 4. Duplicate approval submission afterwards is rejected with A2aException and tool count stays 1
            A2aMessage duplicateWithTaskId = A2aMessage.user(
                    List.of(A2aPart.data(Map.of("approvalId", approvalId, "kind", "APPROVE_ONCE"))),
                    contextId,
                    suspended.id()
            );
            assertThrows(A2aException.class, () ->
                    runner.sendMessage(A2aSendParams.of(duplicateWithTaskId), principal));

            A2aMessage duplicateWithoutTaskId = A2aMessage.user(
                    List.of(A2aPart.data(Map.of("approvalId", approvalId, "kind", "APPROVE_ONCE"))),
                    contextId,
                    null
            );
            assertThrows(A2aException.class, () ->
                    runner.sendMessage(A2aSendParams.of(duplicateWithoutTaskId), principal));
            assertEquals(1, toolExecutions.get());
        }
    }

    @Test
    void r03SessionBusyFromUnrelatedOperationPreservesInputRequiredAndAllowsRetry() {
        AtomicInteger toolExecutions = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            List<Message> msgs = req.messages();
            Message last = msgs.get(msgs.size() - 1);
            if (last instanceof Message.ToolMessage tm && !tm.toolResults().get(0).isError()) {
                return new ChatResponse(
                        Message.AssistantMessage.text("busy-retry-completed:" + tm.toolResults().get(0).plainText()),
                        StopReason.END_TURN, new TokenUsage(10, 5, 0, 0), MODEL.id());
            }
            return new ChatResponse(
                    new Message.AssistantMessage(
                            List.of(new ContentBlock.ToolCallBlock("tc-busy-1", "write_record", "{\"id\":11}")),
                            StopReason.TOOL_USE, new TokenUsage(10, 5, 0, 0), Map.of()),
                    StopReason.TOOL_USE, new TokenUsage(10, 5, 0, 0), MODEL.id());
        };

        InMemorySessionStore store = new InMemorySessionStore();
        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .sessionStore(store)
                .tool(simpleTool("write_record", (ctx, args) -> {
                    int n = toolExecutions.incrementAndGet();
                    return ToolResult.ok("saved-" + n);
                }))
                .permissionPolicy(PermissionPolicy.failClosed().requireApproval("write_record").build())
                .approvalMode(ApprovalMode.SUSPEND)
                .build()) {
            A2aTaskRunner runner = A2aTaskRunner.builder(runtime).name("ledger").build();
            Principal principal = Principal.of("alice", "tenant-a2a-r03-busy");
            String contextId = "ctx-a2a-r03-unrelated-busy";

            // 1. Suspend task in INPUT_REQUIRED
            A2aTask suspended = runner.sendMessage(
                    A2aSendParams.text("Write record 11", contextId, null), principal);
            assertEquals(A2aTaskState.INPUT_REQUIRED, suspended.status().state());
            String approvalId = String.valueOf(suspended.allDataParts().get(0).data().get("approvalId"));
            assertNotNull(approvalId);
            assertEquals(0, toolExecutions.get());

            // 2. Hold session lease from an unrelated operation (e.g., compactNow) and submit A2A approval
            A2aMessage approveMsg = A2aMessage.user(
                    List.of(A2aPart.data(Map.of("approvalId", approvalId, "kind", "APPROVE_ONCE"))),
                    contextId,
                    suspended.id()
            );
            List<A2aStreamEvent> busyEvents = new CopyOnWriteArrayList<>();
            try (SessionLease unrelatedLease = runtime.leaseManager()
                    .tryAcquire(contextId, "compactor", "compactNow", Duration.ofSeconds(30))
                    .orElseThrow()) {
                assertNotNull(unrelatedLease);
                A2aTask busyResult = runner.streamMessage(
                        A2aSendParams.of(approveMsg), principal, RunOptions.empty(), AbortSignal.none(), busyEvents::add);

                assertEquals(0, toolExecutions.get(), "Tool must not execute when session is busy with compactNow");
                assertEquals(A2aTaskState.INPUT_REQUIRED, busyResult.status().state(),
                        "Task must stay INPUT_REQUIRED (never stuck in WORKING) when hitting unrelated SessionBusyException");
                assertEquals(A2aTaskState.INPUT_REQUIRED,
                        runner.taskStore().get(suspended.id()).orElseThrow().status().state(),
                        "Stored task in taskStore must remain INPUT_REQUIRED");

                boolean emittedWorking = busyEvents.stream()
                        .filter(e -> e instanceof A2aStreamEvent.TaskStatusUpdateEvent)
                        .map(e -> (A2aStreamEvent.TaskStatusUpdateEvent) e)
                        .anyMatch(e -> e.status().state() == A2aTaskState.WORKING);
                assertFalse(emittedWorking, "No WORKING stream event may be emitted when approval fails with SessionBusyException");

                A2aStreamEvent.TaskStatusUpdateEvent lastBusyEvent =
                        (A2aStreamEvent.TaskStatusUpdateEvent) busyEvents.get(busyEvents.size() - 1);
                assertEquals(A2aTaskState.INPUT_REQUIRED, lastBusyEvent.status().state());
                assertTrue(lastBusyEvent.isFinal());
                assertEquals(approvalId, lastBusyEvent.metadata().get("approvalId"));
                assertEquals(Boolean.TRUE, lastBusyEvent.metadata().get("retryable"));
            }

            assertFalse(runtime.leaseManager().isLeased(contextId));

            // 3. Release unrelated lease -> retry the exact same A2A approval -> COMPLETED, tool executes once
            List<A2aStreamEvent> retryEvents = new CopyOnWriteArrayList<>();
            A2aTask completed = runner.streamMessage(
                    A2aSendParams.of(approveMsg), principal, RunOptions.empty(), AbortSignal.none(), retryEvents::add);
            assertEquals(A2aTaskState.COMPLETED, completed.status().state());
            assertEquals(1, toolExecutions.get(), "Tool must execute strictly once after retry");
            assertTrue(completed.plainText().contains("busy-retry-completed:saved-1"));
            assertTrue(retryEvents.stream()
                    .filter(e -> e instanceof A2aStreamEvent.TaskStatusUpdateEvent)
                    .map(e -> (A2aStreamEvent.TaskStatusUpdateEvent) e)
                    .anyMatch(e -> e.status().state() == A2aTaskState.WORKING),
                    "Successful approval retry should emit WORKING once RunStarted fires");
        }
    }

    @Test
    void r03ConcurrentCancelDuringRetryableApprovalFailureDoesNotReactivateTask() {
        AtomicInteger toolExecutions = new AtomicInteger();
        AtomicInteger acquireCalls = new AtomicInteger();
        AtomicReference<A2aTaskRunner> runnerRef = new AtomicReference<>();
        AtomicReference<String> taskIdRef = new AtomicReference<>();
        Principal principal = Principal.of("alice", "tenant-a2a-r03-cancel");

        QuotaPolicy cancelDuringSecondAcquire = request -> {
            int call = acquireCalls.incrementAndGet();
            if (call == 2) {
                // Simulate concurrent cancelTask() while resumeApproval holds the session lease in admission
                runnerRef.get().cancelTask(taskIdRef.get(), principal, "Canceled during quota check");
                throw new QuotaExceededException("RPM", "Rate limit exceeded", Duration.ofSeconds(60));
            }
            Principal p = request.principal();
            return new QuotaPolicy.QuotaLease(
                    "lease-" + UUID.randomUUID(),
                    p.tenantId(),
                    p.id(),
                    request.sessionId(),
                    request.runId(),
                    request.isSubagent(),
                    request.parentRunId(),
                    Instant.now(),
                    Map.of()
            );
        };

        LlmProvider provider = (req, sig, onEvent) -> {
            List<Message> msgs = req.messages();
            Message last = msgs.get(msgs.size() - 1);
            if (last instanceof Message.UserMessage um && um.plainText().contains("Fresh prompt")) {
                return new ChatResponse(
                        Message.AssistantMessage.text("fresh-turn-ok"),
                        StopReason.END_TURN, new TokenUsage(10, 5, 0, 0), MODEL.id());
            }
            return new ChatResponse(
                    new Message.AssistantMessage(
                            List.of(new ContentBlock.ToolCallBlock("tc-write-2", "write_record", "{\"id\":9}")),
                            StopReason.TOOL_USE, new TokenUsage(10, 5, 0, 0), Map.of()),
                    StopReason.TOOL_USE, new TokenUsage(10, 5, 0, 0), MODEL.id());
        };

        InMemorySessionStore store = new InMemorySessionStore();
        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .sessionStore(store)
                .quotaPolicy(cancelDuringSecondAcquire)
                .pendingApprovalPolicy(PendingApprovalPolicy.REJECT_UNTIL_RESOLVED)
                .tool(simpleTool("write_record", (ctx, args) -> {
                    toolExecutions.incrementAndGet();
                    return ToolResult.ok("should-never-run");
                }))
                .permissionPolicy(PermissionPolicy.failClosed().requireApproval("write_record").build())
                .approvalMode(ApprovalMode.SUSPEND)
                .build()) {
            A2aTaskRunner runner = A2aTaskRunner.builder(runtime).name("ledger").build();
            runnerRef.set(runner);
            String contextId = "ctx-a2a-r03-cancel-race";

            // 1. Trigger INPUT_REQUIRED suspension
            A2aTask suspended = runner.sendMessage(
                    A2aSendParams.text("Write record 9", contextId, null), principal);
            assertEquals(A2aTaskState.INPUT_REQUIRED, suspended.status().state());
            taskIdRef.set(suspended.id());
            String approvalId = String.valueOf(suspended.allDataParts().get(0).data().get("approvalId"));

            // 2. Approval resume races with cancelTask() and then hits QuotaExceededException
            A2aMessage approveMsg = A2aMessage.user(
                    List.of(A2aPart.data(Map.of("approvalId", approvalId, "kind", "APPROVE_ONCE"))),
                    contextId,
                    suspended.id()
            );
            List<A2aStreamEvent> streamEvents = new CopyOnWriteArrayList<>();
            A2aTask resultTask = runner.streamMessage(
                    A2aSendParams.of(approveMsg), principal, RunOptions.empty(), AbortSignal.none(), streamEvents::add);

            // Invariant 1: Task is CANCELED (returned & stored), no WORKING/INPUT_REQUIRED emitted
            assertEquals(A2aTaskState.CANCELED, resultTask.status().state(),
                    "Concurrent cancellation must not be overwritten back to INPUT_REQUIRED");
            assertEquals(A2aTaskState.CANCELED,
                    runner.taskStore().get(suspended.id()).orElseThrow().status().state());
            assertEquals(0, toolExecutions.get());

            boolean emittedWorking = streamEvents.stream()
                    .filter(e -> e instanceof A2aStreamEvent.TaskStatusUpdateEvent)
                    .map(e -> (A2aStreamEvent.TaskStatusUpdateEvent) e)
                    .anyMatch(e -> e.status().state() == A2aTaskState.WORKING);
            assertFalse(emittedWorking, "Must not emit WORKING when approval resume fails before RunStarted");

            boolean emittedInputRequired = streamEvents.stream()
                    .filter(e -> e instanceof A2aStreamEvent.TaskStatusUpdateEvent)
                    .map(e -> (A2aStreamEvent.TaskStatusUpdateEvent) e)
                    .anyMatch(e -> e.status().state() == A2aTaskState.INPUT_REQUIRED);
            assertFalse(emittedInputRequired, "Must not emit INPUT_REQUIRED after task transitioned to CANCELED");

            A2aStreamEvent.TaskStatusUpdateEvent finalEvent =
                    (A2aStreamEvent.TaskStatusUpdateEvent) streamEvents.get(streamEvents.size() - 1);
            assertEquals(A2aTaskState.CANCELED, finalEvent.status().state());
            assertTrue(finalEvent.isFinal());

            // Invariant 2: PendingApprovalEntry is cleaned up (not orphaned) in SessionStore
            assertTrue(store.loadHead(contextId).orElseThrow().snapshot().activePendingApproval().isEmpty(),
                    "Canceled approval must not remain orphaned in SessionStore");

            // Invariant 3: SessionLease is released
            assertFalse(runtime.leaseManager().isLeased(contextId),
                    "Session lease must be released after canceled retryable failure");

            // 3. Subsequent retry against the canceled task is rejected
            assertThrows(A2aException.class, () ->
                    runner.sendMessage(A2aSendParams.of(approveMsg), principal));
            assertEquals(0, toolExecutions.get());

            // Invariant 4: Brand-new user prompt on the same contextId succeeds under REJECT_UNTIL_RESOLVED
            A2aTask freshTurn = runner.sendMessage(
                    A2aSendParams.text("Fresh prompt after cancel", contextId, null), principal);
            assertEquals(A2aTaskState.COMPLETED, freshTurn.status().state());
            assertTrue(freshTurn.plainText().contains("fresh-turn-ok"));
            assertEquals(0, toolExecutions.get());
        }
    }

    @Test
    void cancelTaskDuringRealCompactNowCleansUpPendingApprovalAndAllowsNextTurn() throws Exception {
        CountDownLatch compactionStarted = new CountDownLatch(1);
        CountDownLatch allowCompactionFinish = new CountDownLatch(1);
        AtomicInteger toolExecutions = new AtomicInteger();

        LlmProvider provider = (req, sig, onEvent) -> {
            if (req.systemPrompt() != null && req.systemPrompt().contains("conversation-state summarizer")) {
                compactionStarted.countDown();
                try {
                    assertTrue(allowCompactionFinish.await(5, TimeUnit.SECONDS),
                            "Timed out waiting for allowCompactionFinish gate");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(e);
                }
                return new ChatResponse(
                        Message.AssistantMessage.text("## Goal\nCompacted warmup history."),
                        StopReason.END_TURN, new TokenUsage(10, 5, 0, 0), MODEL.id());
            }
            List<Message> msgs = req.messages();
            Message last = msgs.get(msgs.size() - 1);
            if (last instanceof Message.UserMessage um && um.plainText().contains("Warmup")) {
                return new ChatResponse(
                        Message.AssistantMessage.text("warmup-ok"),
                        StopReason.END_TURN, new TokenUsage(10, 5, 0, 0), MODEL.id());
            }
            if (last instanceof Message.UserMessage um && um.plainText().contains("Fresh prompt")) {
                return new ChatResponse(
                        Message.AssistantMessage.text("fresh-after-compact-ok"),
                        StopReason.END_TURN, new TokenUsage(10, 5, 0, 0), MODEL.id());
            }
            return new ChatResponse(
                    new Message.AssistantMessage(
                            List.of(new ContentBlock.ToolCallBlock("tc-compact-1", "write_record", "{\"id\":42}")),
                            StopReason.TOOL_USE, new TokenUsage(10, 5, 0, 0), Map.of()),
                    StopReason.TOOL_USE, new TokenUsage(10, 5, 0, 0), MODEL.id());
        };

        InMemorySessionStore store = new InMemorySessionStore();
        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .sessionStore(store)
                .pendingApprovalPolicy(PendingApprovalPolicy.REJECT_UNTIL_RESOLVED)
                .contextPipeline(ContextPipeline.builder()
                        .protectedTailMessages(2)
                        .keepRecentTokens(0)
                        .compactor(StructuredCompactor.usingActiveClient())
                        .build())
                .tool(simpleTool("write_record", (ctx, args) -> {
                    toolExecutions.incrementAndGet();
                    return ToolResult.ok("should-never-run");
                }))
                .permissionPolicy(PermissionPolicy.failClosed().requireApproval("write_record").build())
                .approvalMode(ApprovalMode.SUSPEND)
                .build()) {
            A2aTaskRunner runner = A2aTaskRunner.builder(runtime).name("ledger").build();
            Principal principal = Principal.of("alice", "tenant-a2a-compact-cancel");
            String contextId = "ctx-a2a-cancel-during-compact";

            // Warmup turn so compactNow() has a safe cut point prior to the suspended turn
            A2aTask warmup = runner.sendMessage(A2aSendParams.text("Warmup turn", contextId, null), principal);
            assertEquals(A2aTaskState.COMPLETED, warmup.status().state());

            // Turn 1 suspends A2A task in INPUT_REQUIRED
            A2aTask suspended = runner.sendMessage(
                    A2aSendParams.text("Write record 42", contextId, null), principal);
            assertEquals(A2aTaskState.INPUT_REQUIRED, suspended.status().state());
            String approvalId = String.valueOf(suspended.allDataParts().get(0).data().get("approvalId"));
            assertTrue(store.loadHead(contextId).orElseThrow().snapshot().activePendingApproval().isPresent());

            // Start real session.compactNow() on a background thread and pause inside LLM summarization
            AgentSession session = runtime.openSession(contextId, principal);
            AtomicBoolean compacted = new AtomicBoolean(false);
            AtomicReference<Throwable> compactError = new AtomicReference<>();
            Thread compactThread = HuskyExecutors.startThread("test-compact-now", () -> {
                try {
                    compacted.set(session.compactNow());
                } catch (Throwable t) {
                    compactError.set(t);
                }
            });

            try {
                assertTrue(compactionStarted.await(5, TimeUnit.SECONDS),
                        "compactNow() must reach LLM summarization while holding SessionLease");
                assertTrue(runtime.leaseManager().isLeased(contextId),
                        "compactNow() must hold the SessionLease during summarization");

                // While compactNow() holds the SessionLease, cancel the suspended A2A task
                A2aTask canceled = runner.cancelTask(suspended.id(), principal, "Cancel during compaction");
                assertEquals(A2aTaskState.CANCELED, canceled.status().state());
                assertTrue(runtime.controlPlane().isApprovalCancelled(contextId, approvalId),
                        "Cancellation intent must be durably recorded in RunControlPlane");
            } finally {
                allowCompactionFinish.countDown();
            }

            compactThread.join(5_000L);
            assertFalse(compactThread.isAlive(), "compactNow() thread must terminate promptly");
            assertNull(compactError.get(), () -> "compactNow() failed unexpectedly: " + compactError.get());
            assertTrue(compacted.get(), "compactNow() must persist a CompactionEntry");

            // Invariant 1: A2A Task status is CANCELED
            assertEquals(A2aTaskState.CANCELED,
                    runner.taskStore().get(suspended.id()).orElseThrow().status().state());

            // Invariant 2: SessionLease is released
            assertFalse(runtime.leaseManager().isLeased(contextId),
                    "SessionLease must be released after compactNow() completes");

            // Invariant 3: PendingApprovalEntry is EMPTY (cleaned up by compactNow's lease-release finalizer)
            assertTrue(store.loadHead(contextId).orElseThrow().snapshot().activePendingApproval().isEmpty(),
                    "PendingApprovalEntry must be cleaned up before compactNow() releases its lease");

            // Invariant 4: Brand-new user prompt on the same contextId succeeds (COMPLETED) under REJECT_UNTIL_RESOLVED
            A2aTask freshTurn = runner.sendMessage(
                    A2aSendParams.text("Fresh prompt after compaction cancel", contextId, null), principal);
            assertEquals(A2aTaskState.COMPLETED, freshTurn.status().state());
            assertTrue(freshTurn.plainText().contains("fresh-after-compact-ok"));
            assertEquals(0, toolExecutions.get());

            // Late approval for the canceled task is rejected and tool count remains 0
            A2aMessage lateApproval = A2aMessage.user(
                    List.of(A2aPart.data(Map.of("approvalId", approvalId, "kind", "APPROVE_ONCE"))),
                    contextId,
                    suspended.id()
            );
            assertThrows(A2aException.class, () ->
                    runner.sendMessage(A2aSendParams.of(lateApproval), principal));
            assertEquals(0, toolExecutions.get());
        }
    }

    @Test
    void cancelledApprovalSelfHealsOnNextPromptAfterLeaseHolderCrashWhileUncancelledStillConflicts() {
        AtomicInteger toolExecutions = new AtomicInteger();
        AtomicInteger toolCallSeq = new AtomicInteger();

        LlmProvider provider = (req, sig, onEvent) -> {
            List<Message> msgs = req.messages();
            Message last = msgs.get(msgs.size() - 1);
            if (last instanceof Message.UserMessage um && um.plainText().contains("Fresh prompt")) {
                return new ChatResponse(
                        Message.AssistantMessage.text("fresh-after-crash-ok"),
                        StopReason.END_TURN, new TokenUsage(10, 5, 0, 0), MODEL.id());
            }
            int seq = toolCallSeq.incrementAndGet();
            return new ChatResponse(
                    new Message.AssistantMessage(
                            List.of(new ContentBlock.ToolCallBlock("tc-crash-" + seq, "write_record", "{\"id\":" + seq + "}")),
                            StopReason.TOOL_USE, new TokenUsage(10, 5, 0, 0), Map.of()),
                    StopReason.TOOL_USE, new TokenUsage(10, 5, 0, 0), MODEL.id());
        };

        InMemorySessionStore store = new InMemorySessionStore();
        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .sessionStore(store)
                .pendingApprovalPolicy(PendingApprovalPolicy.REJECT_UNTIL_RESOLVED)
                .tool(simpleTool("write_record", (ctx, args) -> {
                    toolExecutions.incrementAndGet();
                    return ToolResult.ok("should-never-run");
                }))
                .permissionPolicy(PermissionPolicy.failClosed().requireApproval("write_record").build())
                .approvalMode(ApprovalMode.SUSPEND)
                .build()) {
            A2aTaskRunner runner = A2aTaskRunner.builder(runtime).name("ledger").build();
            Principal principal = Principal.of("alice", "tenant-a2a-crash-heal");
            String contextId = "ctx-a2a-crash-heal";

            // 1. Turn 1 suspends with approvalId1
            A2aTask suspended1 = runner.sendMessage(
                    A2aSendParams.text("Write record 1", contextId, null), principal);
            assertEquals(A2aTaskState.INPUT_REQUIRED, suspended1.status().state());
            String approvalId1 = String.valueOf(suspended1.allDataParts().get(0).data().get("approvalId"));

            // 2. Simulate lease-holder crash: mark approvalId1 cancelled in RunControlPlane while
            //    PendingApprovalEntry remains unfinalized in SessionStore
            assertTrue(runtime.controlPlane().markApprovalCancelled(contextId, approvalId1, "crashed-pod"));
            assertEquals(approvalId1,
                    store.loadHead(contextId).orElseThrow().snapshot().activePendingApproval().orElseThrow().approvalId());

            // 3. Brand-new prompt under REJECT_UNTIL_RESOLVED self-heals the cancelled approval cleanly
            A2aTask freshTurn = runner.sendMessage(
                    A2aSendParams.text("Fresh prompt after crash", contextId, null), principal);
            assertEquals(A2aTaskState.COMPLETED, freshTurn.status().state());
            assertTrue(freshTurn.plainText().contains("fresh-after-crash-ok"));
            assertTrue(store.loadHead(contextId).orElseThrow().snapshot().activePendingApproval().isEmpty(),
                    "Self-healed cancelled approval must be cleared from SessionStore");
            assertEquals(0, toolExecutions.get());

            AgentSession session = runtime.openSession(contextId, principal);
            boolean hasCancelToolMsg = session.history().stream()
                    .anyMatch(e -> e instanceof SessionEntry.MessageEntry me
                            && me.message() instanceof Message.ToolMessage tm
                            && tm.toolResults().size() == 1
                            && tm.toolResults().get(0).isError()
                            && tm.toolResults().get(0).plainText().contains("Approval cancelled"));
            assertTrue(hasCancelToolMsg, "Self-healing must close the unclosed tool call with an error ToolMessage");

            // 4. Trigger a DIFFERENT uncancelled approvalId2
            A2aTask suspended2 = runner.sendMessage(
                    A2aSendParams.text("Write record 2", contextId, null), principal);
            assertEquals(A2aTaskState.INPUT_REQUIRED, suspended2.status().state());
            String approvalId2 = String.valueOf(suspended2.allDataParts().get(0).data().get("approvalId"));
            assertNotEquals(approvalId1, approvalId2);
            assertFalse(runtime.controlPlane().isApprovalCancelled(contextId, approvalId2));

            // 5. Uncancelled approvalId2 MUST STILL throw PendingApprovalConflictException under REJECT_UNTIL_RESOLVED
            PendingApprovalConflictException conflict = assertThrows(
                    PendingApprovalConflictException.class,
                    () -> session.prompt("Should conflict on uncancelled approval"));
            assertEquals(approvalId2, conflict.approvalId());
            assertEquals(approvalId2,
                    store.loadHead(contextId).orElseThrow().snapshot().activePendingApproval().orElseThrow().approvalId());
            assertEquals(0, toolExecutions.get());
        }
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> now;

        MutableClock(Instant initial) {
            this.now = new AtomicReference<>(initial);
        }

        void advance(Duration delta) {
            now.updateAndGet(t -> t.plus(delta));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    }

    private static AgentTool simpleTool(String name, ToolFn fn) {
        ObjectNode schema = MAPPER.createObjectNode();
        schema.put("type", "object");
        schema.putObject("properties");
        ToolSpec spec = new ToolSpec(name, name, schema);
        return new AgentTool() {
            @Override
            public ToolSpec spec() {
                return spec;
            }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                return fn.apply(context, arguments);
            }
        };
    }

    @FunctionalInterface
    private interface ToolFn {
        ToolResult apply(ToolContext ctx, Map<String, Object> args);
    }
}
