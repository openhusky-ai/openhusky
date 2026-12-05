package dev.openhusky.a2a.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;
import java.util.Objects;

/**
 * Capability / skill descriptor advertised on an {@link AgentCard}.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public record AgentSkill(
        String id,
        String name,
        String description,
        List<String> tags,
        List<String> examples,
        List<String> inputModes,
        List<String> outputModes
) {
    public AgentSkill {
        id = Objects.requireNonNull(id, "id");
        name = (name == null || name.isBlank()) ? id : name;
        description = description == null ? "" : description;
        tags = tags == null ? List.of() : List.copyOf(tags);
        examples = examples == null ? List.of() : List.copyOf(examples);
        inputModes = inputModes == null ? List.of() : List.copyOf(inputModes);
        outputModes = outputModes == null ? List.of() : List.copyOf(outputModes);
    }

    public static AgentSkill of(String id, String name, String description) {
        return new AgentSkill(id, name, description, List.of(), List.of(), List.of("text/plain"), List.of("text/plain"));
    }
}
