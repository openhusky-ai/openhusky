package io.github.huskyruntime.sandbox;

import io.github.huskyruntime.ai.provider.AbortSignal;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Immutable command execution request for {@link AgentSandbox#exec(ExecRequest)}.
 */
public record ExecRequest(
        String command,
        String workingDirectory,
        Map<String, String> env,
        Duration timeout,
        AbortSignal abortSignal,
        int maxOutputBytes,
        Consumer<String> onOutputLine
) {
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(60);
    public static final int DEFAULT_MAX_OUTPUT_BYTES = OutputTruncator.DEFAULT_MAX_BYTES;

    public ExecRequest {
        if (command == null || command.isBlank()) {
            throw new IllegalArgumentException("command must not be blank");
        }
        workingDirectory = SandboxPaths.normalizeDirPath(workingDirectory);
        env = env == null || env.isEmpty() ? Map.of() : Map.copyOf(env);
        timeout = timeout == null ? DEFAULT_TIMEOUT : timeout;
        if (timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("timeout must be positive");
        }
        abortSignal = abortSignal == null ? AbortSignal.none() : abortSignal;
        if (maxOutputBytes <= 0) {
            throw new IllegalArgumentException("maxOutputBytes must be > 0");
        }
    }

    public static ExecRequest of(String command) {
        return builder(command).build();
    }

    public static Builder builder(String command) {
        return new Builder(command);
    }

    public static final class Builder {
        private final String command;
        private String workingDirectory = SandboxPaths.ROOT;
        private final Map<String, String> env = new LinkedHashMap<>();
        private Duration timeout = DEFAULT_TIMEOUT;
        private AbortSignal abortSignal = AbortSignal.none();
        private int maxOutputBytes = DEFAULT_MAX_OUTPUT_BYTES;
        private Consumer<String> onOutputLine;

        private Builder(String command) {
            if (command == null || command.isBlank()) {
                throw new IllegalArgumentException("command must not be blank");
            }
            this.command = command;
        }

        public Builder workingDirectory(String workingDirectory) {
            this.workingDirectory = workingDirectory;
            return this;
        }

        public Builder env(Map<String, String> env) {
            this.env.clear();
            if (env != null) {
                env.forEach((k, v) -> {
                    Objects.requireNonNull(k, "env key");
                    Objects.requireNonNull(v, "env value");
                    this.env.put(k, v);
                });
            }
            return this;
        }

        public Builder putEnv(String key, String value) {
            this.env.put(Objects.requireNonNull(key, "key"), Objects.requireNonNull(value, "value"));
            return this;
        }

        public Builder timeout(Duration timeout) {
            this.timeout = Objects.requireNonNull(timeout, "timeout");
            return this;
        }

        public Builder abortSignal(AbortSignal abortSignal) {
            this.abortSignal = abortSignal == null ? AbortSignal.none() : abortSignal;
            return this;
        }

        public Builder maxOutputBytes(int maxOutputBytes) {
            if (maxOutputBytes <= 0) {
                throw new IllegalArgumentException("maxOutputBytes must be > 0");
            }
            this.maxOutputBytes = maxOutputBytes;
            return this;
        }

        public Builder onOutputLine(Consumer<String> onOutputLine) {
            this.onOutputLine = onOutputLine;
            return this;
        }

        public ExecRequest build() {
            return new ExecRequest(command, workingDirectory, env, timeout, abortSignal, maxOutputBytes, onOutputLine);
        }
    }
}
