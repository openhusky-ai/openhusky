package io.github.huskyruntime.ai.model;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Objects;

/**
 * Wire-level tool specification sent to LLM providers.
 */
public record ToolSpec(
        String name,
        String description,
        JsonNode inputSchema
) {
    public ToolSpec {
        name = Objects.requireNonNull(name, "name");
        description = description == null ? "" : description;
        inputSchema = Objects.requireNonNull(inputSchema, "inputSchema");
    }
}
