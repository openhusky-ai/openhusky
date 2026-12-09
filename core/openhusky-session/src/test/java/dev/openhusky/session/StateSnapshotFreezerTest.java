package dev.openhusky.session;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.openhusky.ai.transport.ProviderConfig;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class StateSnapshotFreezerTest {

    @Test
    void deeplyFreezesNestedMapsListsAndSetsWhilePreservingNullsAndOrder() throws Exception {
        List<Object> innerList = new ArrayList<>();
        innerList.add("first");
        innerList.add(null);
        innerList.add("third");

        Set<Object> innerSet = new LinkedHashSet<>();
        innerSet.add("alpha");
        innerSet.add(null);
        innerSet.add("beta");

        Map<String, Object> nestedMap = new LinkedHashMap<>();
        nestedMap.put("nullable", null);
        nestedMap.put("list", innerList);
        nestedMap.put("set", innerSet);

        Map<String, Object> ns = new LinkedHashMap<>();
        ns.put("nested", nestedMap);
        ns.put("count", 42);

        Map<String, Map<String, Object>> root = new LinkedHashMap<>();
        root.put("cart", ns);

        BranchSnapshot snapshot = new BranchSnapshot(root, null, null, Map.of(), null);

        // Mutating original input containers must not affect frozen snapshot
        innerList.add("mutated");
        nestedMap.put("extra", "leak");

        Map<String, Object> frozenCart = snapshot.state().get("cart");
        assertEquals(42, frozenCart.get("count"));

        @SuppressWarnings("unchecked")
        Map<String, Object> frozenNested = (Map<String, Object>) frozenCart.get("nested");
        assertTrue(frozenNested.containsKey("nullable"));
        assertNull(frozenNested.get("nullable"));
        assertFalse(frozenNested.containsKey("extra"));

        @SuppressWarnings("unchecked")
        List<Object> frozenList = (List<Object>) frozenNested.get("list");
        assertEquals(3, frozenList.size());
        assertEquals("first", frozenList.get(0));
        assertNull(frozenList.get(1));
        assertEquals("third", frozenList.get(2));

        @SuppressWarnings("unchecked")
        Set<Object> frozenSet = (Set<Object>) frozenNested.get("set");
        assertEquals(List.of("alpha", "beta"), frozenSet.stream().filter(java.util.Objects::nonNull).toList());
        assertTrue(frozenSet.contains(null));

        // All levels throw UnsupportedOperationException on mutation
        assertThrows(UnsupportedOperationException.class, () -> snapshot.state().put("x", Map.of()));
        assertThrows(UnsupportedOperationException.class, () -> frozenCart.put("x", 1));
        assertThrows(UnsupportedOperationException.class, () -> frozenNested.put("x", 1));
        assertThrows(UnsupportedOperationException.class, () -> frozenList.add("x"));
        assertThrows(UnsupportedOperationException.class, () -> frozenList.set(0, "y"));
        assertThrows(UnsupportedOperationException.class, () -> frozenSet.add("gamma"));
        assertThrows(UnsupportedOperationException.class, () -> frozenNested.entrySet().iterator().remove());

        // Jackson serializes frozen containers identically to normal Java collections
        ObjectMapper mapper = ProviderConfig.sharedObjectMapper();
        String json = mapper.writeValueAsString(snapshot.state());
        assertTrue(json.contains("\"nullable\":null"));
        assertTrue(json.contains("[\"first\",null,\"third\"]"));
    }

    @Test
    void alreadyFrozenSubtreeReturnsSameInstanceInO1AndIncrementalApplyPreservesUntouchedNamespaces() {
        Map<String, Object> untouched = new LinkedHashMap<>();
        untouched.put("items", new ArrayList<>(List.of("a", "b")));

        Map<String, Map<String, Object>> state = new LinkedHashMap<>();
        state.put("untouched", untouched);
        state.put("active", Map.of("k", "v"));

        Map<String, Map<String, Object>> frozen = StateSnapshotFreezer.freezeState(state);
        assertSame(frozen, StateSnapshotFreezer.freezeState(frozen));
        assertSame(frozen.get("untouched"), StateSnapshotFreezer.freezeNamespace(frozen.get("untouched")));
        assertSame(frozen.get("untouched").get("items"), StateSnapshotFreezer.deepFreeze(frozen.get("untouched").get("items")));

        BranchSnapshot snap1 = new BranchSnapshot(frozen, null, null, Map.of(), null);
        assertSame(frozen, snap1.state());

        List<String> newList = new ArrayList<>(List.of("x", "y"));
        SessionEntry.StatePatchEntry patch = new SessionEntry.StatePatchEntry(
                "e1", null, Instant.now(), "active", Map.of("tags", newList));
        BranchSnapshot snap2 = snap1.apply(patch);

        // Untouched namespace reference preserved in O(1)
        assertSame(snap1.state().get("untouched"), snap2.state().get("untouched"));
        // Newly patched nested list is deeply frozen
        @SuppressWarnings("unchecked")
        List<String> patchedTags = (List<String>) snap2.state().get("active").get("tags");
        assertEquals(List.of("x", "y"), patchedTags);
        assertThrows(UnsupportedOperationException.class, () -> patchedTags.add("z"));
    }

    @Test
    void rejectsCyclicGraphsAndExcessiveDepthWhileAllowingNonCyclicDags() {
        // Self-referential list cycle
        List<Object> cyclicList = new ArrayList<>();
        cyclicList.add(cyclicList);
        assertThrows(IllegalArgumentException.class, () -> StateSnapshotFreezer.deepFreeze(cyclicList));

        // Mutual map cycle
        Map<String, Object> mapA = new LinkedHashMap<>();
        Map<String, Object> mapB = new LinkedHashMap<>();
        mapA.put("b", mapB);
        mapB.put("a", mapA);
        assertThrows(IllegalArgumentException.class, () -> StateSnapshotFreezer.deepFreeze(mapA));

        // Depth > MAX_DEPTH (32) fails closed
        List<Object> deep = new ArrayList<>();
        List<Object> cursor = deep;
        for (int i = 0; i <= StateSnapshotFreezer.MAX_DEPTH + 1; i++) {
            List<Object> next = new ArrayList<>();
            cursor.add(next);
            cursor = next;
        }
        cursor.add("leaf");
        assertThrows(IllegalArgumentException.class, () -> StateSnapshotFreezer.deepFreeze(deep));

        // Non-cyclic DAG (shared reference under two keys) succeeds cleanly
        List<String> shared = new ArrayList<>(List.of("shared-item"));
        Map<String, Object> dag = new LinkedHashMap<>();
        dag.put("left", shared);
        dag.put("right", shared);
        @SuppressWarnings("unchecked")
        Map<String, Object> frozenDag = (Map<String, Object>) StateSnapshotFreezer.deepFreeze(dag);
        assertEquals(List.of("shared-item"), frozenDag.get("left"));
        assertEquals(List.of("shared-item"), frozenDag.get("right"));
    }
}
