package dev.openhusky.eval;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Thread-safe in-memory {@link TrajectorySink} for unit tests, CI assertions, and interactive inspection.
 */
public final class InMemoryTrajectorySink implements TrajectorySink {

    private final ReentrantLock lock = new ReentrantLock();
    private final List<TrajectoryCassette> cassettes = new ArrayList<>();

    @Override
    public void accept(TrajectoryCassette cassette) {
        Objects.requireNonNull(cassette, "cassette");
        lock.lock();
        try {
            cassettes.add(cassette);
        } finally {
            lock.unlock();
        }
    }

    public List<TrajectoryCassette> cassettes() {
        lock.lock();
        try {
            return List.copyOf(cassettes);
        } finally {
            lock.unlock();
        }
    }

    public Optional<TrajectoryCassette> last() {
        lock.lock();
        try {
            return cassettes.isEmpty() ? Optional.empty() : Optional.of(cassettes.get(cassettes.size() - 1));
        } finally {
            lock.unlock();
        }
    }

    public int size() {
        lock.lock();
        try {
            return cassettes.size();
        } finally {
            lock.unlock();
        }
    }

    public void clear() {
        lock.lock();
        try {
            cassettes.clear();
        } finally {
            lock.unlock();
        }
    }
}
