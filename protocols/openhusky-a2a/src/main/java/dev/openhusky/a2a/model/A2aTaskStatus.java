package dev.openhusky.a2a.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.Objects;

/**
 * Current lifecycle status of an {@link A2aTask}.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public record A2aTaskStatus(
        A2aTaskState state,
        A2aMessage message,
        Instant timestamp
) {
    public A2aTaskStatus {
        state = Objects.requireNonNull(state, "state");
        timestamp = timestamp == null ? Instant.now() : timestamp;
    }

    public static A2aTaskStatus of(A2aTaskState state) {
        return new A2aTaskStatus(state, null, Instant.now());
    }

    public static A2aTaskStatus of(A2aTaskState state, A2aMessage message) {
        return new A2aTaskStatus(state, message, Instant.now());
    }
}
