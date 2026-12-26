package dev.openhusky.core.tool;

/**
 * Immutable projection of a discoverable tool passed to {@link ToolSearchStrategy} (RFC-032 §3.1).
 *
 * <p>Deliberately excludes JSON schemas, {@link AgentTool} references, session handles, and
 * execution state so external/remote search indexes only receive explicitly authorized metadata.</p>
 */
public record ToolSearchCandidate(
        String name,
        String description,
        String group,
        String groupDescription
) {
    public ToolSearchCandidate {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("ToolSearchCandidate name must be non-blank");
        }
        description = description == null ? "" : description;
        group = (group == null || group.isBlank()) ? null : group.trim();
        groupDescription = (groupDescription == null || groupDescription.isBlank()) ? null : groupDescription;
    }
}
