package dev.openhusky.eval;

/**
 * SPI for scrubbing secrets, credentials, or PII from a {@link TrajectoryCassette}
 * before it is filtered or written to a {@link TrajectorySink}.
 */
@FunctionalInterface
public interface TrajectoryRedactor {

    TrajectoryCassette redact(TrajectoryCassette cassette);

    static TrajectoryRedactor noop() {
        return cassette -> cassette;
    }

    static TrajectoryRedactor defaultSensitiveKeys() {
        return DefaultSensitiveKeyRedactor.DEFAULT;
    }
}
