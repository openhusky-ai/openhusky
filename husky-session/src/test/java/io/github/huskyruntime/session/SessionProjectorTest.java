package io.github.huskyruntime.session;

import io.github.huskyruntime.ai.model.Message;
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

        List<SessionEntry> branch = List.of(
                new SessionEntry.SessionInfoEntry("i1", null, t0, "Initial Title", Map.of()),
                new SessionEntry.ModelChangeEntry("m1", "i1", t0.plusSeconds(1), "openai", "gpt-4o", "medium"),
                new SessionEntry.StatePatchEntry("s1", "m1", t0.plusSeconds(2), "cart", cartAdd),
                new SessionEntry.StatePatchEntry("s2", "s1", t0.plusSeconds(3), "ui", Map.of("theme", "dark")),
                new SessionEntry.MessageEntry("e1", "s2", t0.plusSeconds(4), Message.UserMessage.of("old question")),
                new SessionEntry.MessageEntry("e2", "e1", t0.plusSeconds(5), Message.AssistantMessage.text("old answer")),
                new SessionEntry.MessageEntry("e3", "e2", t0.plusSeconds(6), Message.UserMessage.of("kept question")),
                new SessionEntry.CustomEntry("c-hidden", "e3", t0.plusSeconds(7), "telemetry", Map.of("ms", 12), false),
                new SessionEntry.CompactionEntry("comp1", "c-hidden", t0.plusSeconds(8), "Compact summary", "e3", 1200, Map.of()),
                new SessionEntry.StatePatchEntry("s3", "comp1", t0.plusSeconds(9), "cart", cartRemoveCoupon),
                new SessionEntry.SessionInfoEntry("i2", "s3", t0.plusSeconds(10), "Updated Title", Map.of()),
                new SessionEntry.ModelChangeEntry("m2", "i2", t0.plusSeconds(11), "anthropic", "claude-sonnet-4-5", "high"),
                new SessionEntry.CustomEntry("c-visible", "m2", t0.plusSeconds(12), "branch_summary", Map.of("summary", "Branch B checked stock"), true),
                new SessionEntry.MessageEntry("e4", "c-visible", t0.plusSeconds(13), Message.UserMessage.of("latest question"))
        );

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
    }
}
