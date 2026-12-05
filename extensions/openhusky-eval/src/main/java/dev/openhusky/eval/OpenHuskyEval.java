package dev.openhusky.eval;

import dev.openhusky.core.runtime.AgentRuntime;

import java.util.Objects;

/**
 * Entry point for installing lossless trajectory recording onto an {@link AgentRuntime.Builder}.
 */
public final class OpenHuskyEval {

    private OpenHuskyEval() {}

    /**
     * Installs a {@link TrajectoryRecorder} with default redaction and full recording onto {@code builder}.
     */
    public static TrajectoryRecorder installRecorder(AgentRuntime.Builder builder, TrajectorySink sink) {
        return installRecorder(builder, sink, TrajectoryRecorderConfig.defaults());
    }

    /**
     * Installs a {@link TrajectoryRecorder} onto {@code builder}, wiring its {@code eventListener},
     * {@code stepInterceptor}, and {@code toolInterceptor}.
     */
    public static TrajectoryRecorder installRecorder(
            AgentRuntime.Builder builder,
            TrajectorySink sink,
            TrajectoryRecorderConfig config
    ) {
        Objects.requireNonNull(builder, "builder");
        Objects.requireNonNull(sink, "sink");
        TrajectoryRecorder recorder = new TrajectoryRecorder(sink, config);
        builder.eventListener(recorder.eventListener());
        builder.stepInterceptor(recorder.stepInterceptor());
        builder.toolInterceptor(recorder.toolInterceptor());
        return recorder;
    }
}
