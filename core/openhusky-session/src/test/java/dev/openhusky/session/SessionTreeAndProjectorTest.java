package dev.openhusky.session;

import dev.openhusky.ai.model.Message;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SessionTreeAndProjectorTest {

    @Test
    void supportsNonDestructiveCompactionAndSessionFork() {
        InMemorySessionStore store = new InMemorySessionStore();
        String sid = "session-1";

        store.append(sid, new SessionEntry.MessageEntry("e1", null, Instant.now(), Message.UserMessage.of("msg1")));
        store.append(sid, new SessionEntry.MessageEntry("e2", "e1", Instant.now(), Message.AssistantMessage.text("reply1")));
        store.append(sid, new SessionEntry.CompactionEntry("e3", "e2", Instant.now(), "Earlier summary", null, 2, Map.of(), BranchSnapshot.EMPTY));
        store.append(sid, new SessionEntry.MessageEntry("e4", "e3", Instant.now(), Message.UserMessage.of("msg2")));

        // Full audit branch preserves all 4 entries
        List<SessionEntry> branch = store.getActiveBranch(sid);
        assertEquals(4, branch.size());

        // Projected model messages start cleanly from compaction anchor + msg2
        List<Message> projected = SessionProjector.deriveMessages(branch);
        assertEquals(2, projected.size());
        assertTrue(projected.get(0).plainText().contains("Earlier summary"));
        assertEquals("msg2", projected.get(1).plainText());

        // Fork from e2 (pre-compaction) preserves original history cleanly
        String forked = store.fork(sid, "e2", "session-fork");
        List<Message> forkedMessages = SessionProjector.deriveMessages(store.getActiveBranch(forked));
        assertEquals(2, forkedMessages.size());
        assertEquals("msg1", forkedMessages.get(0).plainText());
        assertEquals("reply1", forkedMessages.get(1).plainText());
    }
}
