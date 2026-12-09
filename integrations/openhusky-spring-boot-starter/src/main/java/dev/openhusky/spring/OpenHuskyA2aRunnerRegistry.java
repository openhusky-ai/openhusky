package dev.openhusky.spring;

import dev.openhusky.a2a.server.A2aTaskRunner;
import dev.openhusky.a2a.model.AgentCard;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Registry of {@link A2aTaskRunner} and {@link AgentCard} pairs keyed by agent name
 * (or {@code "default"} in single-agent mode).
 */
public final class OpenHuskyA2aRunnerRegistry {

    public record RegisteredA2aAgent(String name, AgentCard agentCard, A2aTaskRunner taskRunner) {
        public RegisteredA2aAgent {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(agentCard, "agentCard");
            Objects.requireNonNull(taskRunner, "taskRunner");
        }
    }

    private final Map<String, RegisteredA2aAgent> entries;
    private final String defaultAgentName;
    private final boolean multiAgent;

    OpenHuskyA2aRunnerRegistry(
            Map<String, RegisteredA2aAgent> entries,
            String defaultAgentName,
            boolean multiAgent
    ) {
        this.entries = Collections.unmodifiableMap(new LinkedHashMap<>(Objects.requireNonNull(entries, "entries")));
        this.defaultAgentName = defaultAgentName;
        this.multiAgent = multiAgent;
    }

    static OpenHuskyA2aRunnerRegistry single(String name, AgentCard agentCard, A2aTaskRunner taskRunner) {
        return new OpenHuskyA2aRunnerRegistry(
                Map.of(name, new RegisteredA2aAgent(name, agentCard, taskRunner)),
                name,
                false
        );
    }

    public Optional<RegisteredA2aAgent> find(String agentName) {
        if (agentName == null || agentName.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(entries.get(agentName.trim()));
    }

    public RegisteredA2aAgent require(String agentName) {
        return find(agentName).orElseThrow(() -> new IllegalStateException(
                "Unknown A2A agent '" + agentName + "' (configured: " + entries.keySet() + ")"));
    }

    public Optional<RegisteredA2aAgent> defaultAgent() {
        return defaultAgentName != null ? Optional.ofNullable(entries.get(defaultAgentName)) : Optional.empty();
    }

    public String defaultAgentName() {
        return defaultAgentName;
    }

    public Map<String, RegisteredA2aAgent> all() {
        return entries;
    }

    public Set<String> names() {
        return entries.keySet();
    }

    public boolean isMultiAgent() {
        return multiAgent;
    }
}
