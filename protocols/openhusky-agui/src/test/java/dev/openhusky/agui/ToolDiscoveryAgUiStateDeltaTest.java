package dev.openhusky.agui;

import dev.openhusky.core.event.AgentEvent;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies AG-UI mapping of RFC-032's {@code openhusky.toolDiscovery.slot} state patch
 * into a non-null JSON Patch {@code add} operation (strict RFC 6902 clients require the
 * parent namespace object before applying child pointers).
 */
class ToolDiscoveryAgUiStateDeltaTest {

    @Test
    void mapsNonNullToolDiscoverySlotToAddOperation() {
        AgUiEventMapper mapper = new AgUiEventMapper("thread-1", "run-1");
        Map<String, Object> slotValue = Map.of(
                "version", 1,
                "scopeFingerprint", "0123456789abcdef",
                "names", List.of("gh_create_pr", "order_lookup")
        );
        AgentEvent.StateDelta delta = new AgentEvent.StateDelta(
                "s-1",
                "run-1",
                "openhusky.toolDiscovery",
                Map.of("slot", slotValue),
                Instant.now()
        );

        List<AgUiEvent> mapped = mapper.map(delta);
        assertEquals(1, mapped.size());
        AgUiEvent.StateDelta out = assertInstanceOf(AgUiEvent.StateDelta.class, mapped.get(0));
        assertEquals(1, out.delta().size());
        JsonPatchOp op = out.delta().get(0);
        assertEquals("add", op.op());
        assertEquals("/openhusky.toolDiscovery/slot", op.path());
        assertEquals(slotValue, op.value());
    }
}
