package dev.openhusky.harness;

import dev.openhusky.session.SessionEntry;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class HarnessSessionViewMapperTest {

    @Test
    void encodesProfileChangeEntryForUiWithoutThrowing() {
        Instant ts = Instant.parse("2026-12-09T12:00:00Z");
        SessionEntry.ProfileChangeEntry entry = new SessionEntry.ProfileChangeEntry(
                "pc-1", "e1", ts, "billing", "triage", "Customer requested refund", true);

        Map<String, Object> encoded = HarnessSessionViewMapper.encodeEntryForUi(entry);
        assertEquals("pc-1", encoded.get("id"));
        assertEquals("e1", encoded.get("parentId"));
        assertEquals("profile_change", encoded.get("entryType"));
        assertEquals("billing", encoded.get("profileId"));
        assertEquals("triage", encoded.get("previousProfileId"));
        assertEquals("Customer requested refund", encoded.get("reason"));
        assertEquals(true, encoded.get("sticky"));
    }
}
