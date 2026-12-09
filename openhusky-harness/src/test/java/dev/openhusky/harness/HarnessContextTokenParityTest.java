package dev.openhusky.harness;

import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.core.context.ContextPipeline;
import dev.openhusky.session.BranchSnapshot;
import dev.openhusky.session.SessionEntry;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HarnessContextTokenParityTest {

    @Test
    void harnessViewMapperMatchesCoreContextPipelineSingleSourceOfTruth() {
        // 1. Empty branch
        assertEquals(0, HarnessSessionViewMapper.computeBranchStats(List.of()).contextTokens());

        // 2. Usage-anchored branch with hidden reasoning + trailing user message
        Message.AssistantMessage assistantWithHiddenThoughts = new Message.AssistantMessage(
                List.of(new ContentBlock.TextBlock("All set.")),
                StopReason.END_TURN,
                new TokenUsage(3_000, 4_000, 5_000, 500),
                Map.of()
        );
        List<SessionEntry> activeBranch = List.of(
                new SessionEntry.MessageEntry("e1", null, Instant.now(), Message.UserMessage.of("analyze repo")),
                new SessionEntry.MessageEntry("e2", "e1", Instant.now(), assistantWithHiddenThoughts),
                new SessionEntry.MessageEntry("e3", "e2", Instant.now(), Message.UserMessage.of("再检查一下测试"))
        );

        HarnessSessionViewMapper.BranchStats stats = HarnessSessionViewMapper.computeBranchStats(activeBranch);
        int coreEstimate = ContextPipeline.estimateBranchContextTokens(activeBranch);
        assertEquals(coreEstimate, stats.contextTokens());
        assertEquals(3, stats.messageCount());
        assertTrue(stats.contextTokens() > 8_500 && stats.contextTokens() < 9_000,
                "UI and core must both anchor on totalInputTokens without hidden-reasoning inflation, got "
                        + stats.contextTokens());

        // 3. Post-compaction branch resets usage anchor
        List<SessionEntry> postCompaction = List.of(
                activeBranch.get(0),
                activeBranch.get(1),
                new SessionEntry.CompactionEntry("c1", "e2", Instant.now(), "summary", "e3", coreEstimate, Map.of(), BranchSnapshot.EMPTY),
                activeBranch.get(2)
        );
        assertEquals(
                ContextPipeline.estimateBranchContextTokens(postCompaction),
                HarnessSessionViewMapper.computeBranchStats(postCompaction).contextTokens());

        // 4. Branch with persisted A2 sentRequestTokens metadata preserves raw-branch parity in UI meter
        Message.AssistantMessage assistantWithA2Meta = new Message.AssistantMessage(
                List.of(new ContentBlock.TextBlock("All set.")),
                StopReason.END_TURN,
                new TokenUsage(3_000, 4_000, 5_000, 500),
                Map.of(
                        ContextPipeline.META_SENT_REQUEST_TOKENS, 7_200,
                        ContextPipeline.META_SENT_ESTIMATOR_ID, ContextPipeline.estimatorFingerprint(null)
                )
        );
        List<SessionEntry> a2Branch = List.of(
                activeBranch.get(0),
                new SessionEntry.MessageEntry("e2", "e1", Instant.now(), assistantWithA2Meta),
                activeBranch.get(2)
        );
        int a2CoreBranchEstimate = ContextPipeline.estimateBranchContextTokens(a2Branch);
        HarnessSessionViewMapper.BranchStats a2Stats = HarnessSessionViewMapper.computeBranchStats(a2Branch);
        assertEquals(a2CoreBranchEstimate, a2Stats.contextTokens());
        assertEquals(coreEstimate, a2Stats.contextTokens(),
                "UI branch meter (prunedProjected == null) must stay 100% consistent with live raw-branch trailing formula");
    }
}
