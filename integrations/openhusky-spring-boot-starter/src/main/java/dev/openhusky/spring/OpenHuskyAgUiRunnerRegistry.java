package dev.openhusky.spring;

import dev.openhusky.agui.AgUiRunner;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Registry of {@link AgUiRunner} instances keyed by agent name (or {@code "default"} in single-agent mode).
 */
public final class OpenHuskyAgUiRunnerRegistry implements AutoCloseable {

    private final Map<String, AgUiRunner> runners;
    private final String defaultAgentName;
    private final boolean multiAgent;
    private final boolean ownsRunners;

    OpenHuskyAgUiRunnerRegistry(
            Map<String, AgUiRunner> runners,
            String defaultAgentName,
            boolean multiAgent,
            boolean ownsRunners
    ) {
        this.runners = Collections.unmodifiableMap(new LinkedHashMap<>(Objects.requireNonNull(runners, "runners")));
        this.defaultAgentName = defaultAgentName;
        this.multiAgent = multiAgent;
        this.ownsRunners = ownsRunners;
    }

    static OpenHuskyAgUiRunnerRegistry single(String name, AgUiRunner runner, boolean ownsRunner) {
        return new OpenHuskyAgUiRunnerRegistry(Map.of(name, runner), name, false, ownsRunner);
    }

    public Optional<AgUiRunner> find(String agentName) {
        if (agentName == null || agentName.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(runners.get(agentName.trim()));
    }

    public AgUiRunner require(String agentName) {
        return find(agentName).orElseThrow(() -> new IllegalStateException(
                "Unknown AG-UI agent '" + agentName + "' (configured: " + runners.keySet() + ")"));
    }

    public Optional<AgUiRunner> defaultRunner() {
        return defaultAgentName != null ? Optional.ofNullable(runners.get(defaultAgentName)) : Optional.empty();
    }

    public String defaultAgentName() {
        return defaultAgentName;
    }

    public Map<String, AgUiRunner> all() {
        return runners;
    }

    public Set<String> names() {
        return runners.keySet();
    }

    public boolean isMultiAgent() {
        return multiAgent;
    }

    public void abortAll(String reason) {
        for (AgUiRunner runner : runners.values()) {
            try {
                runner.abortAll(reason);
            } catch (RuntimeException ignored) {
                // Best-effort abort across all runners
            }
        }
    }

    @Override
    public void close() {
        if (!ownsRunners) {
            return;
        }
        for (AgUiRunner runner : runners.values()) {
            try {
                runner.close();
            } catch (RuntimeException ignored) {
                // Best-effort close across all runners
            }
        }
    }
}
