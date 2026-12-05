package dev.openhusky.a2a.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.Objects;

/**
 * Organization or publisher metadata exposed on an {@link AgentCard}.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public record AgentProvider(
        String organization,
        String url
) {
    public AgentProvider {
        organization = Objects.requireNonNull(organization, "organization");
    }
}
