package dev.openhusky.sandbox.remote;

import dev.openhusky.sandbox.SandboxPaths;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Vendor-agnostic provisioning specification for creating a Tier L4 {@link RemoteAgentSandbox}.
 *
 * <p>Optional numeric fields ({@code vcpus}, {@code memoryMb}, {@code diskGb},
 * {@code autoSuspendAfterSeconds}) may be {@code null} to let the provider apply its defaults.</p>
 */
public record RemoteSandboxSpec(
        String name,
        String image,
        String workspaceRoot,
        Integer vcpus,
        Integer memoryMb,
        Integer diskGb,
        Integer autoSuspendAfterSeconds,
        Map<String, String> env,
        Map<String, String> metadata
) {

    public RemoteSandboxSpec {
        name = (name == null || name.isBlank()) ? null : name.trim();
        image = (image == null || image.isBlank()) ? null : image.trim();
        workspaceRoot = (workspaceRoot == null || workspaceRoot.isBlank())
                ? null
                : SandboxPaths.normalizePosixRoot(workspaceRoot.trim());
        if (vcpus != null && vcpus <= 0) {
            throw new IllegalArgumentException("vcpus must be > 0");
        }
        if (memoryMb != null && memoryMb <= 0) {
            throw new IllegalArgumentException("memoryMb must be > 0");
        }
        if (diskGb != null && diskGb <= 0) {
            throw new IllegalArgumentException("diskGb must be > 0");
        }
        if (autoSuspendAfterSeconds != null && autoSuspendAfterSeconds < 0) {
            throw new IllegalArgumentException("autoSuspendAfterSeconds must be >= 0");
        }
        env = copyStringMap(env, "env");
        metadata = copyStringMap(metadata, "metadata");
    }

    public static RemoteSandboxSpec defaults() {
        return builder().build();
    }

    public static Builder builder() {
        return new Builder();
    }

    private static Map<String, String> copyStringMap(Map<String, String> source, String fieldName) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        Map<String, String> copy = new LinkedHashMap<>(source.size());
        for (Map.Entry<String, String> entry : source.entrySet()) {
            String k = Objects.requireNonNull(entry.getKey(), fieldName + " key must not be null");
            String v = Objects.requireNonNull(entry.getValue(), fieldName + " value must not be null");
            copy.put(k, v);
        }
        return Collections.unmodifiableMap(copy);
    }

    public static final class Builder {
        private String name;
        private String image;
        private String workspaceRoot;
        private Integer vcpus;
        private Integer memoryMb;
        private Integer diskGb;
        private Integer autoSuspendAfterSeconds;
        private final Map<String, String> env = new LinkedHashMap<>();
        private final Map<String, String> metadata = new LinkedHashMap<>();

        private Builder() {}

        public Builder name(String name) {
            this.name = name;
            return this;
        }

        public Builder image(String image) {
            this.image = image;
            return this;
        }

        public Builder workspaceRoot(String workspaceRoot) {
            this.workspaceRoot = workspaceRoot;
            return this;
        }

        public Builder vcpus(Integer vcpus) {
            this.vcpus = vcpus;
            return this;
        }

        public Builder memoryMb(Integer memoryMb) {
            this.memoryMb = memoryMb;
            return this;
        }

        public Builder diskGb(Integer diskGb) {
            this.diskGb = diskGb;
            return this;
        }

        public Builder autoSuspendAfterSeconds(Integer autoSuspendAfterSeconds) {
            this.autoSuspendAfterSeconds = autoSuspendAfterSeconds;
            return this;
        }

        public Builder env(Map<String, String> env) {
            this.env.clear();
            if (env != null) {
                env.forEach((k, v) -> {
                    Objects.requireNonNull(k, "env key must not be null");
                    Objects.requireNonNull(v, "env value must not be null");
                    this.env.put(k, v);
                });
            }
            return this;
        }

        public Builder putEnv(String key, String value) {
            this.env.put(
                    Objects.requireNonNull(key, "env key must not be null"),
                    Objects.requireNonNull(value, "env value must not be null"));
            return this;
        }

        public Builder metadata(Map<String, String> metadata) {
            this.metadata.clear();
            if (metadata != null) {
                metadata.forEach((k, v) -> {
                    Objects.requireNonNull(k, "metadata key must not be null");
                    Objects.requireNonNull(v, "metadata value must not be null");
                    this.metadata.put(k, v);
                });
            }
            return this;
        }

        public Builder putMetadata(String key, String value) {
            this.metadata.put(
                    Objects.requireNonNull(key, "metadata key must not be null"),
                    Objects.requireNonNull(value, "metadata value must not be null"));
            return this;
        }

        public RemoteSandboxSpec build() {
            return new RemoteSandboxSpec(
                    name,
                    image,
                    workspaceRoot,
                    vcpus,
                    memoryMb,
                    diskGb,
                    autoSuspendAfterSeconds,
                    env,
                    metadata
            );
        }
    }
}
