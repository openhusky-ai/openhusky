package dev.openhusky.eval;

/**
 * Storage destination SPI for recorded {@link TrajectoryCassette}s.
 */
@FunctionalInterface
public interface TrajectorySink {

    void accept(TrajectoryCassette cassette);
}
