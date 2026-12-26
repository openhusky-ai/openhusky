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

    @Test
    void mapsOriginsAndEmptyNamesResetSlotToNonNullAddOperation() {
        AgUiEventMapper mapper = new AgUiEventMapper("thread-1", "run-1");

        Map<String, Object> withOrigins = Map.of(
                "version", 1,
                "scopeFingerprint", "abcdef0123456789",
                "names", List.of("gh_create_pr"),
                "origins", Map.of("gh_create_pr", "call_ts_1")
        );
        List<AgUiEvent> mappedOrigins = mapper.map(new AgentEvent.StateDelta(
                "s-1", "run-1", "openhusky.toolDiscovery", Map.of("slot", withOrigins), Instant.now()));
        JsonPatchOp originsOp = assertInstanceOf(AgUiEvent.StateDelta.class, mappedOrigins.get(0)).delta().get(0);
        assertEquals("add", originsOp.op());
        assertEquals("/openhusky.toolDiscovery/slot", originsOp.path());
        assertEquals(withOrigins, originsOp.value());

        Map<String, Object> emptyNamesReset = Map.of(
                "version", 1,
                "scopeFingerprint", "abcdef0123456789",
                "names", List.of()
        );
        List<AgUiEvent> mappedReset = mapper.map(new AgentEvent.StateDelta(
                "s-1", "run-1", "openhusky.toolDiscovery", Map.of("slot", emptyNamesReset), Instant.now()));
        JsonPatchOp resetOp = assertInstanceOf(AgUiEvent.StateDelta.class, mappedReset.get(0)).delta().get(0);
        assertEquals("add", resetOp.op());
        assertEquals("/openhusky.toolDiscovery/slot", resetOp.path());
        assertEquals(emptyNamesReset, resetOp.value());
    }
}
