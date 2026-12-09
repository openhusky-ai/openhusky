package dev.openhusky.devui;

import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.core.knowledge.Citation;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.session.BranchSnapshot;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionHeader;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class DevUiSessionInspectorTest {

    private static final ModelSpec MODEL = new ModelSpec(
            "gpt-4.1",
            "openai",
            ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
            128_000,
            4_096,
            ModelSpec.Capabilities.full(),
            ModelSpec.Pricing.ZERO
    );

    @Test
    void buildsWaterfallStateDiffsContextCompactionBranchTreeHandoffsAndCitations() {
        InMemorySessionStore store = new InMemorySessionStore();
        String sessionId = "sess-inspect-1";
        store.create(SessionHeader.defaults(sessionId));

        Instant t0 = Instant.parse("2026-12-09T10:00:00.000Z");

        // 1. User turn 1 (will be archived after compaction)
        store.append(sessionId, new SessionEntry.MessageEntry(
                "e1", null, t0, Message.UserMessage.of("Old question")));
        store.append(sessionId, new SessionEntry.MessageEntry(
                "e2", "e1", t0.plusMillis(100),
                new Message.AssistantMessage(
                        List.of(new ContentBlock.TextBlock("Old answer")),
                        StopReason.END_TURN,
                        new TokenUsage(20, 10, 0, 0),
                        Map.of("ttftMs", 25L, "generationMs", 75L, "durationMs", 100L)
                )));

        // 2. Compaction entry keeping from e4 onward
        store.append(sessionId, new SessionEntry.CompactionEntry(
                "e3", "e2", t0.plusMillis(150),
                "Summary of old turn", "e4", 500, Map.of(), BranchSnapshot.EMPTY));

        // 3. Handoff to specialist profile
        store.append(sessionId, new SessionEntry.ProfileChangeEntry(
                "e4", "e3", t0.plusMillis(200), "billing", "triage", "Billing issue", true));

        // 4. User turn 2 + LLM tool call + HITL wait + Tool result with Citation + Approval modification + StatePatch ADD/REPLACE/REMOVE
        store.append(sessionId, new SessionEntry.MessageEntry(
                "e5", "e4", t0.plusMillis(250), Message.UserMessage.of("Refund order #42")));

        Map<String, Object> stepMeta = new LinkedHashMap<>();
        stepMeta.put("ttftMs", 30L);
        stepMeta.put("generationMs", 90L);
        stepMeta.put("durationMs", 120L);
        stepMeta.put("sentRequestTokens", 345);
        store.append(sessionId, new SessionEntry.MessageEntry(
                "e6", "e5", t0.plusMillis(370),
                new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("tc-1", "issue_refund", "{\"orderId\":\"42\"}")),
                        StopReason.TOOL_USE,
                        new TokenUsage(80, 20, 10, 0),
                        stepMeta
                )));

        // Suspended HITL wait (PENDING -> RESOLVED)
        store.append(sessionId, new SessionEntry.PendingApprovalEntry(
                "e7", "e6", t0.plusMillis(380), "appr-1", "run-1", 2, 1,
                SessionEntry.PendingApprovalEntry.STATUS_PENDING,
                "e6", "tc-1", "issue_refund", "{\"orderId\":\"42\"}", "Needs manager OK",
                List.of(), List.of(), Map.of(), Map.of(), "gpt-4.1", "openai", "fp", Map.of()));
        store.append(sessionId, new SessionEntry.PendingApprovalEntry(
                "e8", "e7", t0.plusMillis(580), "appr-1", "run-1", 2, 1,
                SessionEntry.PendingApprovalEntry.STATUS_RESOLVED,
                "e6", "tc-1", "issue_refund", "{\"orderId\":\"42\"}", "Approved",
                List.of(), List.of(), Map.of(), Map.of(), "gpt-4.1", "openai", "fp", Map.of()));

        // ToolMessage with citations and approvalModifications
        Citation cit = new Citation("doc-42", "Refund Policy", "kb://refund", "Full refunds within 30 days", 0.95, Map.of());
        Map<String, Object> toolMeta = Map.of(
                "toolDetails", Map.of("tc-1", Map.of(Citation.DETAILS_KEY, List.of(cit.toMap()))),
                "approvalModifications", Map.of("tc-1", "{\"orderId\":\"42\",\"note\":\"mgr\"}")
        );
        store.append(sessionId, new SessionEntry.MessageEntry(
                "e9", "e8", t0.plusMillis(620),
                new Message.ToolMessage(
                        List.of(new ContentBlock.ToolResultBlock(
                                "tc-1", "issue_refund", List.of(new ContentBlock.TextBlock("Refunded $50")), false)),
                        toolMeta
                )));

        // StatePatches: ADD, REPLACE, REMOVE + plan namespace
        store.append(sessionId, new SessionEntry.StatePatchEntry(
                "e10", "e9", t0.plusMillis(630), "billing", Map.of("status", "pending", "temp", "x")));
        Map<String, Object> patch2 = new LinkedHashMap<>();
        patch2.put("status", "refunded");
        patch2.put("temp", null);
        store.append(sessionId, new SessionEntry.StatePatchEntry(
                "e11", "e10", t0.plusMillis(640), "billing", patch2));
        store.append(sessionId, new SessionEntry.StatePatchEntry(
                "e12", "e11", t0.plusMillis(650), "plan",
                Map.of("goal", "Complete refund", "steps", List.of(Map.of("id", "s1", "title", "Refund", "status", "completed")))));

        // Create an alternate branch from e5 so branchTree includes off-active nodes!
        store.setLeaf(sessionId, "e5");
        store.append(sessionId, new SessionEntry.MessageEntry(
                "e-alt", "e5", t0.plusMillis(700), Message.AssistantMessage.text("Alternate branch reply")));
        // Rewind back to e12
        store.setLeaf(sessionId, "e12");

        try (AgentRuntime rt = AgentRuntime.builder()
                .provider((req, sig, ev) -> null)
                .model(MODEL)
                .sessionStore(store)
                .build()) {

            DevUiDtos.SessionDetailDto detail = DevUiSessionInspector.inspect(
                    "support",
                    rt,
                    null,
                    sessionId,
                    store.getHeader(sessionId).orElseThrow(),
                    store.getActiveBranch(sessionId),
                    store.getAllEntries(sessionId),
                    store.currentLeafId(sessionId).orElse(null)
            );

            assertEquals("billing", detail.activeProfileId());
            assertTrue(detail.hasPlan());
            assertEquals("refunded", detail.projectedState().get("billing").get("status"));
            assertFalse(detail.projectedState().get("billing").containsKey("temp"));

            // Waterfall spans: verify llm_step TTFT/gen, tool_call citations + approvalModified, handoff, compaction, approval_wait
            DevUiDtos.WaterfallSpanDto llmStep2 = detail.traceWaterfall().stream()
                    .filter(s -> "llm_step".equals(s.kind()) && "e6".equals(s.entryId()))
                    .findFirst().orElseThrow();
            assertEquals(30L, llmStep2.ttftMs());
            assertEquals(90L, llmStep2.generationMs());
            assertEquals(120L, llmStep2.durationMs());
            assertEquals(345, llmStep2.sentRequestTokens());
            assertEquals("billing", llmStep2.profileId());

            DevUiDtos.WaterfallSpanDto toolSpan = detail.traceWaterfall().stream()
                    .filter(s -> "tool_call".equals(s.kind()))
                    .findFirst().orElseThrow();
            assertEquals("issue_refund", toolSpan.toolName());
            assertEquals(Boolean.TRUE, toolSpan.approvalModified());
            assertEquals(1, toolSpan.citationsCount());

            DevUiDtos.WaterfallSpanDto approvalWait = detail.traceWaterfall().stream()
                    .filter(s -> "approval_wait".equals(s.kind()))
                    .findFirst().orElseThrow();
            assertEquals(200L, approvalWait.durationMs());

            assertTrue(detail.traceWaterfall().stream().anyMatch(s -> "handoff".equals(s.kind())));
            assertTrue(detail.traceWaterfall().stream().anyMatch(s -> "compaction".equals(s.kind())));

            // StatePatch diffs (ADD, REPLACE, REMOVE)
            assertEquals(3, detail.stateHistory().size());
            DevUiDtos.StatePatchDiffDto diff2 = detail.stateHistory().get(1);
            assertTrue(diff2.diffs().stream().anyMatch(d -> "status".equals(d.key()) && "REPLACE".equals(d.op())));
            assertTrue(diff2.diffs().stream().anyMatch(d -> "temp".equals(d.key()) && "REMOVE".equals(d.op()) && "x".equals(d.oldValue()) && d.newValue() == null));

            // Context compaction split
            DevUiDtos.ContextInspectorDto ctx = detail.contextInspector();
            assertEquals(2, ctx.archivedCount()); // e1 and e2 archived before e4
            assertEquals(10, ctx.activeWindowCount()); // e3 anchor + e4..e12
            assertEquals(1, ctx.compactions().size());
            assertEquals(128_000, ctx.modelContextWindow());

            // Branch tree includes e-alt marked off-active-branch
            DevUiDtos.BranchTreeNodeDto altNode = detail.branchTree().stream()
                    .filter(n -> "e-alt".equals(n.id())).findFirst().orElseThrow();
            assertFalse(altNode.onActiveBranch());
            assertFalse(altNode.isLeaf());

            DevUiDtos.BranchTreeNodeDto leafNode = detail.branchTree().stream()
                    .filter(n -> "e12".equals(n.id())).findFirst().orElseThrow();
            assertTrue(leafNode.onActiveBranch());
            assertTrue(leafNode.isLeaf());

            // Handoff timeline
            assertEquals(1, detail.handoffTimeline().size());
            assertEquals("billing", detail.handoffTimeline().get(0).profileId());
        }
    }
}
