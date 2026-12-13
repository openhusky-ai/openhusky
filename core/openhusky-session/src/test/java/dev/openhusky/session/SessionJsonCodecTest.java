package dev.openhusky.session;

import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SessionJsonCodecTest {

    @Test
    void roundTripsSessionHeaderAndAllSixSessionEntryVariantsLosslessly() {
        Instant t0 = Instant.parse("2026-11-28T07:00:00.123456Z");
        SessionHeader header = SessionHeader.builder("sess-codec-1")
                .createdAt(t0)
                .tenantId("acme")
                .principalId("user-42")
                .agentId("shopping-guide")
                .sessionKey("feishu:oc_12345")
                .parentSessionId("sess-parent")
                .parentEntryId("e-0")
                .metadata(Map.of("cwd", "/workspace/app", "delegationDepth", 2))
                .build();

        SessionHeader decodedHeader = SessionJsonCodec.decodeHeader(SessionJsonCodec.encodeHeader(header));
        assertEquals(header, decodedHeader);

        // 1. MessageEntry with all ContentBlock variants & AssistantMessage accounting
        Message.AssistantMessage richAssistant = new Message.AssistantMessage(
                List.of(
                        ContentBlock.ThinkingBlock.signed("reasoning step 1", "sig-crypt-1"),
                        new ContentBlock.ThinkingBlock("", "sig-redacted-2", true),
                        new ContentBlock.TextBlock("Let me look that up."),
                        ContentBlock.ImageBlock.fromUrl("https://example.com/shoe.png"),
                        ContentBlock.ToolCallBlock.signed("call-1", "search_catalog", "{\"q\":\"nike\"}", "thought-sig-xyz")
                ),
                StopReason.TOOL_USE,
                new TokenUsage(120, 45, 300, 50),
                Map.of("provider", "gemini", "step", 1)
        );
        SessionEntry.MessageEntry e1 = new SessionEntry.MessageEntry("e1", null, t0.plusSeconds(1), richAssistant);

        // ToolMessage with multimodal ToolResultBlock (TextBlock + base64 ImageBlock, isError=true/false)
        Message.ToolMessage toolMsg = new Message.ToolMessage(
                List.of(
                        new ContentBlock.ToolResultBlock(
                                "call-1",
                                "search_catalog",
                                List.of(
                                        new ContentBlock.TextBlock("Found 2 shoes"),
                                        ContentBlock.ImageBlock.fromBase64("image/png", "iVBORw0KGgo=")
                                ),
                                false
                        ),
                        ContentBlock.ToolResultBlock.text("call-2", "inventory_check", "Timeout", true)
                ),
                Map.of("batch", 1)
        );
        SessionEntry.MessageEntry e2 = new SessionEntry.MessageEntry("e2", "e1", t0.plusSeconds(2), toolMsg);

        // 2. CompactionEntry
        SessionEntry.CompactionEntry e3 = new SessionEntry.CompactionEntry(
                "e3", "e2", t0.plusSeconds(3),
                "Summary of earlier turns", "e2", 4500, Map.of("strategy", "sliding"), BranchSnapshot.EMPTY);

        // 3. StatePatchEntry with null value representing key deletion
        Map<String, Object> patch = new LinkedHashMap<>();
        patch.put("cartCount", 2);
        patch.put("coupon", null);
        SessionEntry.StatePatchEntry e4 = new SessionEntry.StatePatchEntry(
                "e4", "e3", t0.plusSeconds(4), "checkout", patch);

        // 4. ModelChangeEntry
        SessionEntry.ModelChangeEntry e5 = new SessionEntry.ModelChangeEntry(
                "e5", "e4", t0.plusSeconds(5), "anthropic", "claude-sonnet-4-5", "high");

        // 5. SessionInfoEntry
        SessionEntry.SessionInfoEntry e6 = new SessionEntry.SessionInfoEntry(
                "e6", "e5", t0.plusSeconds(6), "Running Shoe Hunt", Map.of("pinned", true));

        // 6. CustomEntry (both modelVisible=true and modelVisible=false)
        SessionEntry.CustomEntry e7 = new SessionEntry.CustomEntry(
                "e7", "e6", t0.plusSeconds(7), "branch_summary", Map.of("summary", "Branch A findings"), true);
        SessionEntry.CustomEntry e8 = new SessionEntry.CustomEntry(
                "e8", "e7", t0.plusSeconds(8), "plugin_state", Map.of("cursor", 99));

        // 7. ApprovalGrantEntry (grant and clear)
        SessionEntry.ApprovalGrantEntry e9 = new SessionEntry.ApprovalGrantEntry(
                "e9", "e8", t0.plusSeconds(9), "refund_order", "sha256-policy-a", false);
        SessionEntry.ApprovalGrantEntry e10 = new SessionEntry.ApprovalGrantEntry(
                "e10", "e9", t0.plusSeconds(10), null, "", true);

        // 8. PendingApprovalEntry (with signed ToolCallBlock, multimodal ToolResultBlock, details & modifications)
        SessionEntry.PendingApprovalEntry e11 = new SessionEntry.PendingApprovalEntry(
                "e11", "e10", t0.plusSeconds(11),
                "appr-123", "run-9", 2, 3,
                SessionEntry.PendingApprovalEntry.STATUS_PENDING,
                "e1",
                "call-2", "refund_order", "{\"orderId\":\"O-42\",\"amount\":99}",
                "Requires human confirmation",
                List.of(ContentBlock.ToolCallBlock.signed("call-3", "send_email", "{\"to\":\"u@example.com\"}", "sig-3")),
                List.of(new ContentBlock.ToolResultBlock(
                        "call-1", "read_order",
                        List.of(
                                new ContentBlock.TextBlock("Order O-42 total $99"),
                                ContentBlock.ImageBlock.fromBase64("image/png", "iVBORw0KGgo=")
                        ),
                        false)),
                Map.of("call-1", Map.of("elapsedMs", 12)),
                Map.of("call-1", "{\"verified\":true}"),
                "claude-sonnet-4-5", "anthropic", "sha256-policy-a",
                Map.of("ticket", "T-7")
        );

        // 9. ProfileChangeEntry
        SessionEntry.ProfileChangeEntry e12 = new SessionEntry.ProfileChangeEntry(
                "e12", "e11", t0.plusSeconds(12),
                "billing", "triage", "Customer asked for invoice refund", true
        );
        SessionEntry.ProfileChangeEntry e13 = new SessionEntry.ProfileChangeEntry(
                "e13", "e12", t0.plusSeconds(13),
                null, "billing", "non_sticky_turn_reset", false
        );

        List<SessionEntry> entries = List.of(e1, e2, e3, e4, e5, e6, e7, e8, e9, e10, e11, e12, e13);
        for (SessionEntry entry : entries) {
            String json = SessionJsonCodec.encodeEntry(entry);
            SessionEntry decoded = SessionJsonCodec.decodeEntry(json);
            assertEquals(entry, decoded, "Lossless round-trip failed for " + entry.getClass().getSimpleName());
        }
        assertTrue(SessionJsonCodec.encodeEntry(e12).contains("\"entryType\":\"profile_change\""));

        // Verify SystemMessage & UserMessage round-trip
        Message sys = Message.SystemMessage.of("You are helpful.");
        Message usr = Message.UserMessage.of("Hi", Map.of("steering", true));
        assertEquals(sys, SessionJsonCodec.decodeMessage(SessionJsonCodec.encodeMessage(sys)));
        assertEquals(usr, SessionJsonCodec.decodeMessage(SessionJsonCodec.encodeMessage(usr)));

        // Verify StatePatchEntry null value was preserved in JSON and decoded map
        SessionEntry.StatePatchEntry decodedPatch = (SessionEntry.StatePatchEntry)
                SessionJsonCodec.decodeEntry(SessionJsonCodec.encodeEntry(e4));
        assertTrue(decodedPatch.patch().containsKey("coupon"));
        assertNull(decodedPatch.patch().get("coupon"));
    }

    @Test
    void roundTripsBranchSnapshotAndSelfContainedCompactionEntryAndLegacyJson() {
        Instant t0 = Instant.parse("2026-12-08T09:00:00Z");
        SessionEntry.ModelChangeEntry model = new SessionEntry.ModelChangeEntry(
                "m1", "e1", t0, "anthropic", "claude-sonnet-4-5", "high");
        SessionEntry.PendingApprovalEntry pending = new SessionEntry.PendingApprovalEntry(
                "p1", "m1", t0.plusSeconds(1), "appr-snap-1", "run-1", 1, 2,
                SessionEntry.PendingApprovalEntry.STATUS_PENDING, "a1",
                "tc-1", "refund", "{\"id\":7}", "Confirm",
                List.of(), List.of(), Map.of(), Map.of(),
                "claude-sonnet-4-5", "anthropic", "fp-1", Map.of());
        BranchSnapshot snapshot = new BranchSnapshot(
                Map.of("cart", Map.of("qty", 3), "emptyNs", Map.of()),
                "Checkout Flow",
                model,
                Map.of("fp-1", java.util.Set.of("refund", "write_file")),
                pending,
                new SessionEntry.ProfileChangeEntry("pc1", "p1", t0.plusSeconds(1), "billing", "triage", "refund", true)
        );

        String snapJson = SessionJsonCodec.encodeBranchSnapshot(snapshot);
        BranchSnapshot decodedSnap = SessionJsonCodec.decodeBranchSnapshot(snapJson);
        assertEquals(snapshot, decodedSnap);
        assertEquals("billing", decodedSnap.activeProfileId());
        assertEquals(BranchSnapshot.EMPTY, SessionJsonCodec.decodeBranchSnapshot(null));
        assertEquals(BranchSnapshot.EMPTY, SessionJsonCodec.decodeBranchSnapshot("   "));

        // Pre-RFC-025 BranchSnapshot JSON without activeProfile deserializes cleanly with activeProfile == null
        String preRfc025SnapshotJson = "{\"state\":{\"cart\":{\"qty\":2}},\"title\":\"Legacy\","
                + "\"activeModel\":null,\"approvedToolsByPolicy\":{},\"pendingApproval\":null}";
        BranchSnapshot decodedLegacySnap = SessionJsonCodec.decodeBranchSnapshot(preRfc025SnapshotJson);
        assertNull(decodedLegacySnap.activeProfile());
        assertNull(decodedLegacySnap.activeProfileId());
        assertEquals("Legacy", decodedLegacySnap.title());
        assertEquals(Map.of("qty", 2), decodedLegacySnap.state().get("cart"));

        SessionEntry.CompactionEntry selfContained = new SessionEntry.CompactionEntry(
                "comp-1", "p1", t0.plusSeconds(2), "Compacted", "e-kept", 8000,
                Map.of("messagesBefore", 20), snapshot);
        SessionEntry decodedComp = SessionJsonCodec.decodeEntry(SessionJsonCodec.encodeEntry(selfContained));
        assertEquals(selfContained, decodedComp);
        assertEquals(snapshot, ((SessionEntry.CompactionEntry) decodedComp).baseSnapshot());

        // CompactionEntry JSON without baseSnapshot is rejected as corrupted
        String missingBaseSnapshotJson = "{\"entryType\":\"compaction\",\"id\":\"comp-legacy\",\"parentId\":\"e1\","
                + "\"timestamp\":\"2026-12-08T09:00:00Z\",\"summary\":\"old\",\"firstKeptEntryId\":\"e2\","
                + "\"tokensBefore\":100,\"metadata\":{}}";
        assertThrows(SessionCorruptionException.class,
                () -> SessionJsonCodec.decodeEntry(missingBaseSnapshotJson));
    }

    @Test
    void rejectsCorruptedJsonWithSessionCorruptionException() {
        assertThrows(SessionCorruptionException.class, () -> SessionJsonCodec.decodeEntry("{not-valid-json"));
        assertThrows(SessionCorruptionException.class, () -> SessionJsonCodec.decodeHeader("{\"id\":\"s1\"}"));
        assertThrows(SessionCorruptionException.class, () -> SessionJsonCodec.decodeEntry("   "));
    }

    @Test
    void roundTripsPendingApprovalStepInTurnAndFallsBackForLegacyJson() {
        Instant t0 = Instant.parse("2026-12-12T05:00:00Z");
        SessionEntry.PendingApprovalEntry explicit = new SessionEntry.PendingApprovalEntry(
                "pa-1", "e-prev", t0, "appr-1", "run-1", 2, 5, 2,
                SessionEntry.PendingApprovalEntry.STATUS_PENDING, "a1",
                "tc-1", "refund", "{}", "Confirm",
                List.of(), List.of(), Map.of(), Map.of(),
                "claude-sonnet-4-5", "anthropic", "fp-1", Map.of());
        String encoded = SessionJsonCodec.encodeEntry(explicit);
        assertTrue(encoded.contains("\"stepInTurn\":2"));
        SessionEntry.PendingApprovalEntry decoded = (SessionEntry.PendingApprovalEntry) SessionJsonCodec.decodeEntry(encoded);
        assertEquals(explicit, decoded);
        assertEquals(2, decoded.stepInTurn());

        // Legacy JSON missing stepInTurn: turnIndex == 1 falls back to stepIndex; turnIndex > 1 falls back to 1
        String legacyTurn1Json = "{\"entryType\":\"pending_approval\",\"id\":\"pa-leg-1\",\"parentId\":\"e0\","
                + "\"timestamp\":\"2026-12-12T05:00:00Z\",\"approvalId\":\"a-leg-1\",\"runId\":\"r1\","
                + "\"turnIndex\":1,\"stepIndex\":3,\"status\":\"PENDING\",\"assistantMessageEntryId\":\"a1\","
                + "\"pendingToolCallId\":\"tc1\",\"pendingToolName\":\"t\",\"pendingToolArgumentsJson\":\"{}\"}";
        SessionEntry.PendingApprovalEntry leg1 = (SessionEntry.PendingApprovalEntry) SessionJsonCodec.decodeEntry(legacyTurn1Json);
        assertEquals(3, leg1.stepInTurn());

        String legacyTurn2Json = "{\"entryType\":\"pending_approval\",\"id\":\"pa-leg-2\",\"parentId\":\"e0\","
                + "\"timestamp\":\"2026-12-12T05:00:00Z\",\"approvalId\":\"a-leg-2\",\"runId\":\"r1\","
                + "\"turnIndex\":2,\"stepIndex\":5,\"status\":\"PENDING\",\"assistantMessageEntryId\":\"a1\","
                + "\"pendingToolCallId\":\"tc1\",\"pendingToolName\":\"t\",\"pendingToolArgumentsJson\":\"{}\"}";
        SessionEntry.PendingApprovalEntry leg2 = (SessionEntry.PendingApprovalEntry) SessionJsonCodec.decodeEntry(legacyTurn2Json);
        assertEquals(1, leg2.stepInTurn());
    }

    @Test
    void roundTripsStatePatchEntryWithProvenanceNullDeletionsAndLegacyFallback() {
        Instant t0 = Instant.parse("2026-12-12T10:00:00Z");
        Map<String, Object> patch = new LinkedHashMap<>();
        patch.put("balance", 42);
        patch.put("expiredCoupon", null);
        patch.put("currency", "USD");

        SessionEntry.StatePatchEntry withProvenance = new SessionEntry.StatePatchEntry(
                "sp-prov-1", "e-prev", t0, "billing", patch, "turn-123", "turn-123:asst-1:call_0");

        String encoded = SessionJsonCodec.encodeEntry(withProvenance);
        assertTrue(encoded.contains("\"turnId\":\"turn-123\""));
        assertTrue(encoded.contains("\"invocationId\":\"turn-123:asst-1:call_0\""));
        assertTrue(encoded.contains("\"expiredCoupon\":null"));

        SessionEntry.StatePatchEntry decoded = (SessionEntry.StatePatchEntry) SessionJsonCodec.decodeEntry(encoded);
        assertEquals(withProvenance, decoded);
        assertEquals("turn-123", decoded.turnId());
        assertEquals("turn-123:asst-1:call_0", decoded.invocationId());
        assertTrue(decoded.patch().containsKey("expiredCoupon"));
        assertNull(decoded.patch().get("expiredCoupon"));
        assertEquals(42, decoded.patch().get("balance"));
        assertEquals("USD", decoded.patch().get("currency"));

        // 5-arg delegating constructor produces null provenance and preserves null deletions
        SessionEntry.StatePatchEntry fiveArg = new SessionEntry.StatePatchEntry(
                "sp-5arg", "e-prev", t0, "billing", patch);
        assertNull(fiveArg.turnId());
        assertNull(fiveArg.invocationId());
        assertTrue(fiveArg.patch().containsKey("expiredCoupon"));
        assertNull(fiveArg.patch().get("expiredCoupon"));

        // Blank provenance normalizes to null
        SessionEntry.StatePatchEntry blankProv = new SessionEntry.StatePatchEntry(
                "sp-blank", "e-prev", t0, "billing", patch, "   ", "");
        assertNull(blankProv.turnId());
        assertNull(blankProv.invocationId());

        // Legacy JSON without turnId / invocationId deserializes cleanly
        String legacyJson = "{\"entryType\":\"state_patch\",\"id\":\"sp-leg\",\"parentId\":\"e0\","
                + "\"timestamp\":\"2026-12-12T10:00:00Z\",\"namespace\":\"cart\","
                + "\"patch\":{\"count\":1,\"removed\":null}}";
        SessionEntry.StatePatchEntry decodedLegacy = (SessionEntry.StatePatchEntry) SessionJsonCodec.decodeEntry(legacyJson);
        assertNull(decodedLegacy.turnId());
        assertNull(decodedLegacy.invocationId());
        assertNull(decodedLegacy.executionIncarnation());
        assertEquals(1, decodedLegacy.patch().get("count"));
        assertTrue(decodedLegacy.patch().containsKey("removed"));
        assertNull(decodedLegacy.patch().get("removed"));

        // 8-arg constructor round-trips executionIncarnation cleanly
        SessionEntry.StatePatchEntry withIncarnation = new SessionEntry.StatePatchEntry(
                "sp-inc-1", "e-prev", t0, "billing", patch, "turn-123", "turn-123:asst-1:call_0", "inc-uuid-99");
        String encodedInc = SessionJsonCodec.encodeEntry(withIncarnation);
        assertTrue(encodedInc.contains("\"executionIncarnation\":\"inc-uuid-99\""));
        SessionEntry.StatePatchEntry decodedInc = (SessionEntry.StatePatchEntry) SessionJsonCodec.decodeEntry(encodedInc);
        assertEquals(withIncarnation, decodedInc);
        assertEquals("inc-uuid-99", decodedInc.executionIncarnation());
    }
}
