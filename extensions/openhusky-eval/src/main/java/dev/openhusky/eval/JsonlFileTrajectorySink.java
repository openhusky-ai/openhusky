package dev.openhusky.eval;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Crash-safe append-only JSONL file {@link TrajectorySink} guarded by a virtual-thread-safe
 * {@link ReentrantLock}. Each cassette is encoded as a single UTF-8 JSON line and flushed immediately.
 */
public final class JsonlFileTrajectorySink implements TrajectorySink, AutoCloseable {

    private final Path path;
    private final ReentrantLock lock = new ReentrantLock();
    private BufferedWriter writer;
    private boolean closed;

    public JsonlFileTrajectorySink(Path path) {
        this.path = Objects.requireNonNull(path, "path");
    }

    public Path path() {
        return path;
    }

    @Override
    public void accept(TrajectoryCassette cassette) {
        Objects.requireNonNull(cassette, "cassette");
        String line = TrajectoryCodec.encode(cassette);
        lock.lock();
        try {
            if (closed) {
                throw new IllegalStateException("JsonlFileTrajectorySink is already closed: " + path);
            }
            if (writer == null) {
                Path parent = path.toAbsolutePath().getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                writer = Files.newBufferedWriter(
                        path,
                        StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE,
                        StandardOpenOption.WRITE,
                        StandardOpenOption.APPEND
                );
            }
            writer.write(line);
            writer.newLine();
            writer.flush();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to append TrajectoryCassette to " + path, e);
        } finally {
            lock.unlock();
        }
    }

    public List<TrajectoryCassette> readAll() {
        lock.lock();
        try {
            if (writer != null) {
                writer.flush();
            }
            return TrajectoryCodec.readAll(path);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to flush TrajectoryCassette JSONL before read: " + path, e);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void close() {
        lock.lock();
        try {
            closed = true;
            if (writer != null) {
                writer.close();
                writer = null;
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to close JsonlFileTrajectorySink: " + path, e);
        } finally {
            lock.unlock();
        }
    }
}
