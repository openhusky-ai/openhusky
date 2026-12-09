package dev.openhusky.session;

import dev.openhusky.ai.model.Message;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SessionProjectorTest {

    @Test
    void projectsCompactionWithFirstKeptWindowCustomVisibilityStateTitleAndActiveModel() {
        Instant t0 = Instant.parse("2026-11-28T08:00:00Z");

        Map<String, Object> cartAdd = new LinkedHashMap<>();
        cartAdd.put("item", "pegasus-41");
        cartAdd.put("coupon", "SAVE10");
        cartAdd.put("qty", 1);

        Map<String, Object> cartRemoveCoupon = new LinkedHashMap<>();
        cartRemoveCoupon.put("coupon", null);
        cartRemoveCoupon.put("qty", 2);

        List<SessionEntry> preCompaction = List.of(
                new SessionEntry.SessionInfoEntry("i1", null, t0, "Initial Title", Map.of()),
                new SessionEntry.ModelChangeEntry("m1", "i1", t0.plusSeconds(1), "openai", "gpt-4o", "medium"),
                new SessionEntry.StatePatchEntry("s1", "m1", t0.plusSeconds(2), "cart", cartAdd),
                new SessionEntry.StatePatchEntry("s2", "s1", t0.plusSeconds(3), "ui", Map.of("theme", "dark")),
                new SessionEntry.MessageEntry("e1", "s2", t0.plusSeconds(4), Message.UserMessage.of("old question")),
                new SessionEntry.MessageEntry("e2", "e1", t0.plusSeconds(5), Message.AssistantMessage.text("old answer")),
                new SessionEntry.MessageEntry("e3", "e2", t0.plusSeconds(6), Message.UserMessage.of("kept question")),
                new SessionEntry.CustomEntry("c-hidden", "e3", t0.plusSeconds(7), "telemetry", Map.of("ms", 12), false)
        );
        BranchSnapshot compBase = SessionProjector.computeBaseSnapshot(preCompaction, "e3");

        List<SessionEntry> branch = new java.util.ArrayList<>(preCompaction);
        branch.addAll(List.of(
                new SessionEntry.CompactionEntry("comp1", "c-hidden", t0.plusSeconds(8), "Compact summary", "e3", 1200, Map.of(), compBase),
                new SessionEntry.StatePatchEntry("s3", "comp1", t0.plusSeconds(9), "cart", cartRemoveCoupon),
                new SessionEntry.SessionInfoEntry("i2", "s3", t0.plusSeconds(10), "Updated Title", Map.of()),
                new SessionEntry.ModelChangeEntry("m2", "i2", t0.plusSeconds(11), "anthropic", "claude-sonnet-4-5", "high"),
                new SessionEntry.CustomEntry("c-visible", "m2", t0.plusSeconds(12), "branch_summary", Map.of("summary", "Branch B checked stock"), true),
                new SessionEntry.MessageEntry("e4", "c-visible", t0.plusSeconds(13), Message.UserMessage.of("latest question"))
        ));

        SessionProjection projection = SessionProjector.project(branch);

        // Messages: compaction summary + kept window (e3, c-hidden skipped) + post-compaction visible (c-visible, e4)
        assertEquals(4, projection.messages().size());
        assertTrue(projection.messages().get(0).plainText().contains("Compact summary"));
        assertEquals("kept question", projection.messages().get(1).plainText());
        assertInstanceOf(Message.UserMessage.class, projection.messages().get(2));
        assertTrue(projection.messages().get(2).plainText().contains("Branch B checked stock"));
        assertEquals("branch_summary", projection.messages().get(2).metadata().get("customEntryType"));
        assertEquals("latest question", projection.messages().get(3).plainText());

        // deriveMessages delegates cleanly
        assertEquals(projection.messages(), SessionProjector.deriveMessages(branch));

        // State survives compaction and folds multi-namespace + null key deletion
        assertEquals(Map.of("item", "pegasus-41", "qty", 2), projection.state().get("cart"));
        assertFalse(projection.state().get("cart").containsKey("coupon"));
        assertEquals(Map.of("theme", "dark"), projection.state().get("ui"));

        // Title & active model reflect latest entries
        assertEquals("Updated Title", projection.title());
        assertNotNull(projection.activeModel());
        assertEquals("anthropic", projection.activeModel().providerId());
        assertEquals("claude-sonnet-4-5", projection.activeModel().modelId());
        assertEquals("high", projection.activeModel().reasoningEffort());
    }

    @Test
    void returnsEmptyProjectionForEmptyOrNullBranch() {
        SessionProjection empty = SessionProjector.project(null);
        assertTrue(empty.messages().isEmpty());
        assertTrue(empty.state().isEmpty());
        assertNull(empty.title());
        assertNull(empty.activeModel());
        assertTrue(empty.approvedToolsByPolicy().isEmpty());
        assertTrue(empty.activePendingApproval().isEmpty());
    }

    @Test
    void foldsApprovalGrantsAndPendingApprovalCheckpoints() {
        Instant t0 = Instant.parse("2026-12-04T11:00:00Z");

        List<SessionEntry> branch = List.of(
                new SessionEntry.ApprovalGrantEntry("g1", null, t0, "write_file", "fp-A", false),
                new SessionEntry.ApprovalGrantEntry("g2", "g1", t0.plusSeconds(1), "refund", "fp-B", false),
                new SessionEntry.PendingApprovalEntry(
                        "p1", "g2", t0.plusSeconds(2), "appr-1", "run-1", 1, 1,
                        SessionEntry.PendingApprovalEntry.STATUS_PENDING, "m1",
                        "c1", "refund", "{}", "confirm",
                        List.of(), List.of(), Map.of(), Map.of(),
                        "gpt-4o", "openai", "fp-A", Map.of())
        );

        SessionProjection proj1 = SessionProjector.project(branch);
        assertEquals(java.util.Set.of("write_file"), proj1.approvedToolsByPolicy().get("fp-A"));
        assertEquals(java.util.Set.of("refund"), proj1.approvedToolsByPolicy().get("fp-B"));
        assertTrue(proj1.activePendingApproval().isPresent());
        assertEquals("appr-1", proj1.activePendingApproval().get().approvalId());

        // Resolving appr-1 clears activePendingApproval; clearing all grants resets approvedToolsByPolicy
        List<SessionEntry> resolvedBranch = new java.util.ArrayList<>(branch);
        resolvedBranch.add(new SessionEntry.PendingApprovalEntry(
                "p2", "p1", t0.plusSeconds(3), "appr-1", "run-1", 1, 1,
                SessionEntry.PendingApprovalEntry.STATUS_RESOLVED, "m1",
                "c1", "refund", "{}", "resolved",
                List.of(), List.of(), Map.of(), Map.of(),
                "gpt-4o", "openai", "fp-A", Map.of()));
        resolvedBranch.add(new SessionEntry.ApprovalGrantEntry("g3", "p2", t0.plusSeconds(4), null, "", true));
        resolvedBranch.add(new SessionEntry.ApprovalGrantEntry("g4", "g3", t0.plusSeconds(5), "deploy", "fp-C", false));

        SessionProjection proj2 = SessionProjector.project(resolvedBranch);
        assertTrue(proj2.activePendingApproval().isEmpty());
        assertFalse(proj2.approvedToolsByPolicy().containsKey("fp-A"));
        assertFalse(proj2.approvedToolsByPolicy().containsKey("fp-B"));
        assertEquals(java.util.Set.of("deploy"), proj2.approvedToolsByPolicy().get("fp-C"));

        // Canonical SessionProjection.EMPTY constant has empty grants and no pending approval
        assertTrue(SessionProjection.EMPTY.approvedToolsByPolicy().isEmpty());
        assertTrue(SessionProjection.EMPTY.activePendingApproval().isEmpty());
        assertNull(SessionProjection.EMPTY.activeProfile());
        assertNull(SessionProjection.EMPTY.activeProfileId());
    }

    @Test
    void foldsProfileChangeAcrossCompactionAndExtractsSearchableText() {
        Instant t0 = Instant.parse("2026-12-09T10:00:00Z");
        SessionEntry.ProfileChangeEntry pc1 = new SessionEntry.ProfileChangeEntry(
                "pc1", null, t0, "triage", null, "initial", true);
        SessionEntry.MessageEntry m1 = new SessionEntry.MessageEntry(
                "m1", "pc1", t0.plusSeconds(1), Message.UserMessage.of("refund please"));
        SessionEntry.ProfileChangeEntry pc2 = new SessionEntry.ProfileChangeEntry(
                "pc2", "m1", t0.plusSeconds(2), "billing", "triage", "customer requested refund", true);
        SessionEntry.MessageEntry m2 = new SessionEntry.MessageEntry(
                "m2", "pc2", t0.plusSeconds(3), Message.UserMessage.of("kept turn"));

        assertTrue(BranchSnapshot.isSnapshotMutating(pc1));
        BranchSnapshot applied = BranchSnapshot.EMPTY.apply(pc1).apply(pc2);
        assertEquals("billing", applied.activeProfileId());
        assertEquals(pc2, applied.activeProfile());

        List<SessionEntry> preCompaction = List.of(pc1, m1, pc2, m2);
        BranchSnapshot baseSnapshot = SessionProjector.computeBaseSnapshot(preCompaction, "m2");
        assertEquals("billing", baseSnapshot.activeProfileId());

        SessionEntry.CompactionEntry comp = new SessionEntry.CompactionEntry(
                "comp1", "m2", t0.plusSeconds(4), "Summary", "m2", 500, Map.of(), baseSnapshot);
        List<SessionEntry> activeWindow = SessionProjector.sliceActiveWindow(
                List.of(pc1, m1, pc2, m2, comp));
        SessionProjection windowProjection = SessionProjector.project(activeWindow);
        assertEquals("billing", windowProjection.activeProfileId());
        assertEquals(pc2, windowProjection.activeProfile());

        // Reset to root (profileId = null) updates activeProfile to non-null entry with null profileId
        SessionEntry.ProfileChangeEntry pcReset = new SessionEntry.ProfileChangeEntry(
                "pc3", "comp1", t0.plusSeconds(5), null, "billing", "non_sticky_turn_reset", false);
        SessionProjection afterReset = SessionProjector.project(List.of(pc1, m1, pc2, m2, comp, pcReset));
        assertNotNull(afterReset.activeProfile());
        assertNull(afterReset.activeProfileId());
        assertFalse(afterReset.activeProfile().sticky());

        String searchable = SessionProjector.searchableText(pc2);
        assertTrue(searchable.contains("billing"));
        assertTrue(searchable.contains("triage"));
        assertTrue(searchable.contains("customer requested refund"));
    }
}
