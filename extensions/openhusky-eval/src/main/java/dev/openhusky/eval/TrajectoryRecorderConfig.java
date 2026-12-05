package dev.openhusky.eval;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * Immutable configuration for {@link TrajectoryRecorder}.
 */
public record TrajectoryRecorderConfig(
        String agentName,
        TrajectoryRedactor redactor,
        TrajectoryFilter filter,
        TraceContextSupplier traceContextSupplier,
        Function<String, String> trajectoryIdGenerator,
        Set<String> canonicalIgnoredArgPaths,
        Map<String, Object> staticMetadata,
        boolean captureFinalState
) {
    public TrajectoryRecorderConfig {
        agentName = (agentName == null || agentName.isBlank()) ? null : agentName.trim();
        redactor = redactor != null ? redactor : TrajectoryRedactor.defaultSensitiveKeys();
        filter = filter != null ? filter : TrajectoryFilter.all();
        traceContextSupplier = traceContextSupplier != null ? traceContextSupplier : TraceContextSupplier.none();
        trajectoryIdGenerator = trajectoryIdGenerator != null ? trajectoryIdGenerator : runId -> runId;
        canonicalIgnoredArgPaths = canonicalIgnoredArgPaths == null ? Set.of() : Set.copyOf(canonicalIgnoredArgPaths);
        staticMetadata = (staticMetadata == null || staticMetadata.isEmpty())
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(staticMetadata));
    }

    public static TrajectoryRecorderConfig defaults() {
        return builder().build();
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private String agentName;
        private TrajectoryRedactor redactor = TrajectoryRedactor.defaultSensitiveKeys();
        private TrajectoryFilter filter = TrajectoryFilter.all();
        private TraceContextSupplier traceContextSupplier = TraceContextSupplier.none();
        private Function<String, String> trajectoryIdGenerator = runId -> runId;
        private final Set<String> canonicalIgnoredArgPaths = new LinkedHashSet<>();
        private final Map<String, Object> staticMetadata = new LinkedHashMap<>();
        private boolean captureFinalState = true;

        private Builder() {}

        public Builder agentName(String agentName) {
            this.agentName = agentName;
            return this;
        }

        public Builder redactor(TrajectoryRedactor redactor) {
            this.redactor = redactor != null ? redactor : TrajectoryRedactor.noop();
            return this;
        }

        public Builder filter(TrajectoryFilter filter) {
            this.filter = filter != null ? filter : TrajectoryFilter.all();
            return this;
        }

        public Builder traceContextSupplier(TraceContextSupplier traceContextSupplier) {
            this.traceContextSupplier = traceContextSupplier != null ? traceContextSupplier : TraceContextSupplier.none();
            return this;
        }

        public Builder trajectoryIdGenerator(Function<String, String> trajectoryIdGenerator) {
            this.trajectoryIdGenerator = trajectoryIdGenerator != null ? trajectoryIdGenerator : runId -> runId;
            return this;
        }

        public Builder ignoreArgPaths(String... paths) {
            if (paths != null) {
                for (String p : paths) {
                    if (p != null && !p.isBlank()) {
                        this.canonicalIgnoredArgPaths.add(p.trim());
                    }
                }
            }
            return this;
        }

        public Builder ignoreArgPaths(Collection<String> paths) {
            if (paths != null) {
                for (String p : paths) {
                    if (p != null && !p.isBlank()) {
                        this.canonicalIgnoredArgPaths.add(p.trim());
                    }
                }
            }
            return this;
        }

        public Builder metadata(String key, Object value) {
            Objects.requireNonNull(key, "key");
            this.staticMetadata.put(key, value);
            return this;
        }

        public Builder metadata(Map<String, Object> metadata) {
            if (metadata != null) {
                this.staticMetadata.putAll(metadata);
            }
            return this;
        }

        public Builder captureFinalState(boolean captureFinalState) {
            this.captureFinalState = captureFinalState;
            return this;
        }

        public TrajectoryRecorderConfig build() {
            return new TrajectoryRecorderConfig(
                    agentName,
                    redactor,
                    filter,
                    traceContextSupplier,
                    trajectoryIdGenerator,
                    canonicalIgnoredArgPaths,
                    staticMetadata,
                    captureFinalState
            );
        }
    }
}
