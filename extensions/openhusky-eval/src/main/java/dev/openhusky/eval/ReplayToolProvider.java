package dev.openhusky.eval;

import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolProvider;
import dev.openhusky.core.tool.ToolResolutionContext;
import dev.openhusky.core.tool.ToolResult;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Offline replay {@link ToolProvider} synthesizing fail-closed stub {@link AgentTool}s from
 * recorded {@link TrajectoryCassette}s so trajectories using dynamic tools, MCP servers, or
 * {@code RunOptions.extraTools} can be replayed 100% offline alongside {@link ReplayToolInterceptor}.
 *
 * <p>Stub tools intentionally throw {@link IllegalStateException} if executed directly without
 * {@link ReplayToolInterceptor} attached, guaranteeing zero accidental real side effects.</p>
 */
public final class ReplayToolProvider implements ToolProvider {

    private static final ObjectNode MINIMAL_OBJECT_SCHEMA = createMinimalObjectSchema();

    private static ObjectNode createMinimalObjectSchema() {
        ObjectNode node = ProviderConfig.sharedObjectMapper().createObjectNode();
        node.put("type", "object");
        return node;
    }

    private final boolean stepScoped;
    private final List<AgentTool> unionTools;
    private final List<List<AgentTool>> stepToolLists;
    private final AtomicInteger stepCursor = new AtomicInteger(0);

    private ReplayToolProvider(Builder builder) {
        this.stepScoped = builder.stepScoped;
        Set<String> excluded = Set.copyOf(builder.excludedToolNames);

        Map<String, ToolSpec> unionSpecs = new LinkedHashMap<>();
        List<List<AgentTool>> perStep = new ArrayList<>();

        for (TrajectoryCassette cassette : builder.cassettes) {
            for (RecordedStep step : cassette.steps()) {
                List<ToolSpec> reqTools = (step != null && step.request() != null)
                        ? step.request().tools()
                        : List.of();
                Map<String, ToolSpec> stepSpecs = new LinkedHashMap<>();
                for (ToolSpec spec : reqTools) {
                    if (spec == null || spec.name() == null || spec.name().isBlank()) {
                        continue;
                    }
                    if (excluded.contains(spec.name())) {
                        continue;
                    }
                    unionSpecs.putIfAbsent(spec.name(), spec);
                    stepSpecs.putIfAbsent(spec.name(), spec);
                }
                if (stepScoped) {
                    List<AgentTool> stepStubs = new ArrayList<>(stepSpecs.size());
                    for (ToolSpec spec : stepSpecs.values()) {
                        stepStubs.add(new FailClosedReplayStubTool(spec));
                    }
                    perStep.add(List.copyOf(stepStubs));
                }
            }
            // Synthesize minimal fallback specs for any RecordedToolCall not present in RecordedStep.request().tools()
            for (RecordedToolCall call : cassette.toolCalls()) {
                if (call == null || call.toolName() == null || call.toolName().isBlank()) {
                    continue;
                }
                String name = call.toolName();
                if (excluded.contains(name) || unionSpecs.containsKey(name)) {
                    continue;
                }
                unionSpecs.put(name, new ToolSpec(name, "Recorded replay stub tool: " + name, MINIMAL_OBJECT_SCHEMA.deepCopy()));
            }
        }

        List<AgentTool> unionStubs = new ArrayList<>(unionSpecs.size());
        for (ToolSpec spec : unionSpecs.values()) {
            unionStubs.add(new FailClosedReplayStubTool(spec));
        }
        this.unionTools = List.copyOf(unionStubs);
        this.stepToolLists = List.copyOf(perStep);
    }

    public static ReplayToolProvider fromCassette(TrajectoryCassette cassette) {
        return builder().fromCassette(cassette).build();
    }

    public static ReplayToolProvider fromCassettes(Collection<TrajectoryCassette> cassettes) {
        return builder().fromCassettes(cassettes).build();
    }

    public static Builder builder() {
        return new Builder();
    }

    @Override
    public List<AgentTool> resolve(ToolResolutionContext context) {
        if (!stepScoped) {
            return unionTools;
        }
        if (stepToolLists.isEmpty()) {
            return unionTools;
        }
        int idx = stepCursor.getAndIncrement();
        if (idx >= stepToolLists.size()) {
            idx = stepToolLists.size() - 1;
        }
        return stepToolLists.get(idx);
    }

    /** Resets the step cursor back to 0 when {@code stepScoped(true)} is used across multiple runs. */
    public void resetStepCursor() {
        stepCursor.set(0);
    }

    public static final class Builder {
        private final List<TrajectoryCassette> cassettes = new ArrayList<>();
        private final Set<String> excludedToolNames = new LinkedHashSet<>();
        private boolean stepScoped = false;

        private Builder() {}

        public Builder fromCassette(TrajectoryCassette cassette) {
            cassettes.add(Objects.requireNonNull(cassette, "cassette"));
            return this;
        }

        public Builder fromCassettes(Collection<TrajectoryCassette> cassettes) {
            Objects.requireNonNull(cassettes, "cassettes");
            for (TrajectoryCassette c : cassettes) {
                fromCassette(c);
            }
            return this;
        }

        public Builder fromJsonl(Path jsonlFile) {
            Objects.requireNonNull(jsonlFile, "jsonlFile");
            return fromCassettes(TrajectoryCodec.readAll(jsonlFile));
        }

        public Builder excludeToolNames(String... toolNames) {
            if (toolNames != null) {
                for (String name : toolNames) {
                    if (name != null && !name.isBlank()) {
                        excludedToolNames.add(name.trim());
                    }
                }
            }
            return this;
        }

        public Builder excludeToolNames(Collection<String> toolNames) {
            if (toolNames != null) {
                for (String name : toolNames) {
                    if (name != null && !name.isBlank()) {
                        excludedToolNames.add(name.trim());
                    }
                }
            }
            return this;
        }

        public Builder excludeStaticTools(AgentRuntime runtime) {
            Objects.requireNonNull(runtime, "runtime");
            excludedToolNames.addAll(runtime.tools().keySet());
            return this;
        }

        public Builder stepScoped(boolean stepScoped) {
            this.stepScoped = stepScoped;
            return this;
        }

        public ReplayToolProvider build() {
            return new ReplayToolProvider(this);
        }
    }

    private static final class FailClosedReplayStubTool implements AgentTool {
        private final ToolSpec spec;

        FailClosedReplayStubTool(ToolSpec spec) {
            this.spec = spec;
        }

        @Override
        public ToolSpec spec() {
            return spec;
        }

        @Override
        public boolean readOnly() {
            return false;
        }

        @Override
        public ToolExecutionMode executionMode() {
            return ToolExecutionMode.SEQUENTIAL;
        }

        @Override
        public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
            throw new IllegalStateException(
                    "ReplayToolProvider stub tool '" + spec.name()
                            + "' cannot be executed directly; attach ReplayToolInterceptor.");
        }
    }
}
