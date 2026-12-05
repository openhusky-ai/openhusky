package dev.openhusky.a2a.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * Protocol capabilities advertised by an A2A agent in its {@link AgentCard}.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public record AgentCapabilities(
        String a2aVersion,
        boolean streaming,
        boolean pushNotifications,
        boolean stateTransitionHistory,
        boolean extendedAgentCard
) {
    public static final String DEFAULT_A2A_VERSION = "0.3.0";

    public AgentCapabilities {
        a2aVersion = (a2aVersion == null || a2aVersion.isBlank()) ? DEFAULT_A2A_VERSION : a2aVersion;
    }

    public static AgentCapabilities defaults() {
        return new AgentCapabilities(DEFAULT_A2A_VERSION, true, false, true, false);
    }

    public static AgentCapabilities withStreaming(boolean streaming) {
        return new AgentCapabilities(DEFAULT_A2A_VERSION, streaming, false, true, false);
    }
}
