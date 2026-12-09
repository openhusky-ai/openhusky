package dev.openhusky.session;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.AbstractList;
import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.ListIterator;
import java.util.Map;
import java.util.RandomAccess;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Lightweight, zero-dependency deep immutability helper for session state snapshots.
 *
 * <p>Recursively freezes standard Java {@link Map}, {@link List}, and {@link Set} containers while:
 * <ul>
 *   <li>preserving {@code null} elements and {@code null} nested map values (never using {@code Map.copyOf});</li>
 *   <li>skipping known immutable scalars and already-frozen subtrees in O(1);</li>
 *   <li>failing closed with {@link IllegalArgumentException} on cyclic graphs or nesting deeper than {@link #MAX_DEPTH}.</li>
 * </ul>
 */
public final class StateSnapshotFreezer {

    public static final int MAX_DEPTH = 32;

    private StateSnapshotFreezer() {}

    /**
     * Deeply freezes {@code value} if it is a standard Java {@link Map}, {@link List}, or {@link Set}.
     * Known immutable scalars, empty JDK immutable singletons, and already-frozen containers are returned in O(1).
     */
    public static Object deepFreeze(Object value) {
        return deepFreezeInternal(value, 0, null);
    }

    /**
     * Deeply freezes a single state namespace map, preserving insertion order and any {@code null} nested values.
     */
    public static Map<String, Object> freezeNamespace(Map<String, Object> namespace) {
        if (namespace == null || namespace.isEmpty()) {
            return Map.of();
        }
        if (namespace instanceof DeeplyFrozen) {
            return namespace;
        }
        IdentityHashMap<Object, Boolean> visiting = new IdentityHashMap<>();
        visiting.put(namespace, Boolean.TRUE);
        try {
            Map<String, Object> copy = new LinkedHashMap<>(namespace.size());
            for (Map.Entry<String, Object> entry : namespace.entrySet()) {
                copy.put(entry.getKey(), deepFreezeInternal(entry.getValue(), 1, visiting));
            }
            return copy.isEmpty() ? Map.of() : new FrozenMap<>(copy);
        } finally {
            visiting.remove(namespace);
        }
    }

    /**
     * Deeply freezes a full namespaced state snapshot ({@code Map<namespace, Map<key, value>>}).
     * Already-frozen outer maps and untouched already-frozen namespaces return in O(1).
     */
    public static Map<String, Map<String, Object>> freezeState(Map<String, Map<String, Object>> state) {
        if (state == null || state.isEmpty()) {
            return Map.of();
        }
        if (state instanceof DeeplyFrozen) {
            return state;
        }
        Map<String, Map<String, Object>> copy = new LinkedHashMap<>(state.size());
        for (Map.Entry<String, Map<String, Object>> entry : state.entrySet()) {
            if (entry.getKey() != null) {
                copy.put(entry.getKey(), freezeNamespace(entry.getValue()));
            }
        }
        return copy.isEmpty() ? Map.of() : new FrozenMap<>(copy);
    }

    private static Object deepFreezeInternal(Object value, int depth, IdentityHashMap<Object, Boolean> visiting) {
        if (isImmutableScalar(value) || value instanceof DeeplyFrozen) {
            return value;
        }
        if (value == Map.of() || value == List.of() || value == Set.of()) {
            return value;
        }
        if (value instanceof Map<?, ?> map) {
            if (map.isEmpty()) {
                return Map.of();
            }
            checkDepthAndCycle(map, depth, visiting);
            IdentityHashMap<Object, Boolean> active = visiting != null ? visiting : new IdentityHashMap<>();
            active.put(map, Boolean.TRUE);
            try {
                Map<Object, Object> copy = new LinkedHashMap<>(map.size());
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    Object frozenKey = deepFreezeInternal(entry.getKey(), depth + 1, active);
                    Object frozenVal = deepFreezeInternal(entry.getValue(), depth + 1, active);
                    copy.put(frozenKey, frozenVal);
                }
                return new FrozenMap<>(copy);
            } finally {
                active.remove(map);
            }
        }
        if (value instanceof List<?> list) {
            if (list.isEmpty()) {
                return List.of();
            }
            checkDepthAndCycle(list, depth, visiting);
            IdentityHashMap<Object, Boolean> active = visiting != null ? visiting : new IdentityHashMap<>();
            active.put(list, Boolean.TRUE);
            try {
                List<Object> copy = new ArrayList<>(list.size());
                for (Object elem : list) {
                    copy.add(deepFreezeInternal(elem, depth + 1, active));
                }
                return new FrozenList<>(copy);
            } finally {
                active.remove(list);
            }
        }
        if (value instanceof Set<?> set) {
            if (set.isEmpty()) {
                return Set.of();
            }
            checkDepthAndCycle(set, depth, visiting);
            IdentityHashMap<Object, Boolean> active = visiting != null ? visiting : new IdentityHashMap<>();
            active.put(set, Boolean.TRUE);
            try {
                Set<Object> copy = new LinkedHashSet<>(set.size());
                for (Object elem : set) {
                    copy.add(deepFreezeInternal(elem, depth + 1, active));
                }
                return new FrozenSet<>(copy);
            } finally {
                active.remove(set);
            }
        }
        return value;
    }

    private static void checkDepthAndCycle(Object container, int depth, IdentityHashMap<Object, Boolean> visiting) {
        if (depth > MAX_DEPTH || (visiting != null && visiting.containsKey(container))) {
            throw new IllegalArgumentException(
                    "Cyclic or excessively nested state snapshot value (max depth " + MAX_DEPTH + ")");
        }
    }

    private static boolean isImmutableScalar(Object value) {
        return value == null
                || value instanceof String
                || value instanceof Boolean
                || value instanceof Character
                || value instanceof Byte
                || value instanceof Short
                || value instanceof Integer
                || value instanceof Long
                || value instanceof Float
                || value instanceof Double
                || value instanceof BigInteger
                || value instanceof BigDecimal
                || value instanceof Enum<?>
                || value instanceof Instant
                || value instanceof LocalDate
                || value instanceof LocalTime
                || value instanceof LocalDateTime
                || value instanceof OffsetDateTime
                || value instanceof ZonedDateTime
                || value instanceof Duration
                || value instanceof UUID
                || value instanceof URI;
    }

    /** Internal marker indicating this container and all standard nested containers are deeply frozen. */
    private interface DeeplyFrozen {}

    private static final class FrozenMap<K, V> extends AbstractMap<K, V> implements DeeplyFrozen {
        private final Map<K, V> delegate;

        FrozenMap(Map<K, V> backedCopy) {
            this.delegate = Collections.unmodifiableMap(backedCopy);
        }

        @Override
        public int size() {
            return delegate.size();
        }

        @Override
        public boolean isEmpty() {
            return delegate.isEmpty();
        }

        @Override
        public boolean containsKey(Object key) {
            return delegate.containsKey(key);
        }

        @Override
        public boolean containsValue(Object value) {
            return delegate.containsValue(value);
        }

        @Override
        public V get(Object key) {
            return delegate.get(key);
        }

        @Override
        public Set<K> keySet() {
            return delegate.keySet();
        }

        @Override
        public Collection<V> values() {
            return delegate.values();
        }

        @Override
        public Set<Entry<K, V>> entrySet() {
            return delegate.entrySet();
        }

        @Override
        public void forEach(BiConsumer<? super K, ? super V> action) {
            delegate.forEach(action);
        }
    }

    private static final class FrozenList<E> extends AbstractList<E> implements RandomAccess, DeeplyFrozen {
        private final List<E> delegate;

        FrozenList(List<E> backedCopy) {
            this.delegate = Collections.unmodifiableList(backedCopy);
        }

        @Override
        public E get(int index) {
            return delegate.get(index);
        }

        @Override
        public int size() {
            return delegate.size();
        }

        @Override
        public boolean isEmpty() {
            return delegate.isEmpty();
        }

        @Override
        public boolean contains(Object o) {
            return delegate.contains(o);
        }

        @Override
        public int indexOf(Object o) {
            return delegate.indexOf(o);
        }

        @Override
        public int lastIndexOf(Object o) {
            return delegate.lastIndexOf(o);
        }

        @Override
        public Iterator<E> iterator() {
            return delegate.iterator();
        }

        @Override
        public ListIterator<E> listIterator() {
            return delegate.listIterator();
        }

        @Override
        public ListIterator<E> listIterator(int index) {
            return delegate.listIterator(index);
        }

        @Override
        public List<E> subList(int fromIndex, int toIndex) {
            return delegate.subList(fromIndex, toIndex);
        }

        @Override
        public Object[] toArray() {
            return delegate.toArray();
        }

        @Override
        public <T> T[] toArray(T[] a) {
            return delegate.toArray(a);
        }

        @Override
        public void forEach(Consumer<? super E> action) {
            delegate.forEach(action);
        }
    }

    private static final class FrozenSet<E> extends AbstractSet<E> implements DeeplyFrozen {
        private final Set<E> delegate;

        FrozenSet(Set<E> backedCopy) {
            this.delegate = Collections.unmodifiableSet(backedCopy);
        }

        @Override
        public Iterator<E> iterator() {
            return delegate.iterator();
        }

        @Override
        public int size() {
            return delegate.size();
        }

        @Override
        public boolean isEmpty() {
            return delegate.isEmpty();
        }

        @Override
        public boolean contains(Object o) {
            return delegate.contains(o);
        }

        @Override
        public Object[] toArray() {
            return delegate.toArray();
        }

        @Override
        public <T> T[] toArray(T[] a) {
            return delegate.toArray(a);
        }

        @Override
        public void forEach(Consumer<? super E> action) {
            delegate.forEach(action);
        }
    }
}
