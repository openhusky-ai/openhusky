package io.github.huskyruntime.skills;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.huskyruntime.ai.model.ToolSpec;
import io.github.huskyruntime.ai.transport.ProviderConfig;
import io.github.huskyruntime.core.tool.AgentTool;
import io.github.huskyruntime.core.tool.ToolContext;
import io.github.huskyruntime.core.tool.ToolExecutionMode;
import io.github.huskyruntime.core.tool.ToolResult;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Progressive Disclosure toolkit exposing {@code load_skill} and {@code read_skill_resource}
 * as read-only, {@link ToolExecutionMode#PARALLEL_SAFE} {@link AgentTool}s.
 */
public final class SkillToolkit {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();

    private SkillToolkit() {}

    public static List<AgentTool> tools(SkillRegistry registry) {
        return builder(registry).build();
    }

    public static Builder builder(SkillRegistry registry) {
        return new Builder(registry);
    }

    public static final class Builder {
        private final SkillRegistry registry;
        private Function<SkillMetadata, String> workspacePathResolver;

        private Builder(SkillRegistry registry) {
            this.registry = Objects.requireNonNull(registry, "registry");
        }

        public Builder workspacePathResolver(Function<SkillMetadata, String> workspacePathResolver) {
            this.workspacePathResolver = workspacePathResolver;
            return this;
        }

        public List<AgentTool> build() {
            return List.of(
                    new LoadSkillTool(registry, workspacePathResolver),
                    new ReadSkillResourceTool(registry)
            );
        }
    }

    public static final class LoadSkillTool implements AgentTool {

        private static final ToolSpec SPEC = buildSpec();

        private final SkillRegistry registry;
        private final Function<SkillMetadata, String> workspacePathResolver;

        LoadSkillTool(SkillRegistry registry, Function<SkillMetadata, String> workspacePathResolver) {
            this.registry = Objects.requireNonNull(registry, "registry");
            this.workspacePathResolver = workspacePathResolver;
        }

        @Override
        public ToolSpec spec() {
            return SPEC;
        }

        @Override
        public ToolExecutionMode executionMode() {
            return ToolExecutionMode.PARALLEL_SAFE;
        }

        @Override
        public boolean readOnly() {
            return true;
        }

        @Override
        public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
            Object rawName = arguments != null ? arguments.get("name") : null;
            if (!(rawName instanceof String s) || s.isBlank()) {
                return ToolResult.error("Missing required argument: name");
            }
            String skillName = s.trim();
            Optional<SkillDefinition> opt = registry.loadDefinition(skillName);
            if (opt.isEmpty()) {
                String available = registry.listMetadata().stream()
                        .map(SkillMetadata::name)
                        .collect(Collectors.joining(", "));
                String suffix = available.isEmpty() ? "(none)" : available;
                return ToolResult.error("Unknown skill: '" + skillName + "'. Available skills: " + suffix);
            }

            SkillDefinition def = opt.get();
            SkillMetadata meta = def.metadata();
            String workspaceLocation = workspacePathResolver != null ? workspacePathResolver.apply(meta) : null;
            if (workspaceLocation != null && workspaceLocation.isBlank()) {
                workspaceLocation = null;
            }

            StringBuilder out = new StringBuilder();
            out.append("<skill_content name=\"").append(escapeXmlAttr(meta.name())).append("\">\n");
            if (workspaceLocation != null) {
                out.append("<skill_location>").append(escapeXmlText(workspaceLocation)).append("</skill_location>\n");
            }
            if (!def.body().isEmpty()) {
                out.append(def.body());
            }
            if (!def.resources().isEmpty()) {
                out.append("\n\n<skill_resources>\n");
                for (SkillResource resource : def.resources()) {
                    out.append("- ").append(resource.relativePath())
                            .append(" (").append(resource.sizeBytes()).append(" bytes)\n");
                }
                out.append("</skill_resources>\n");
                out.append("Use `read_skill_resource` with `skill_name=\"")
                        .append(meta.name())
                        .append("\"` and a relative `path` above to inspect any resource file.");
                if (workspaceLocation != null) {
                    out.append(" Files and scripts listed above are also mounted under `<skill_location>`.");
                }
            }
            out.append("\n</skill_content>");

            Map<String, Object> details = new LinkedHashMap<>();
            details.put("skillName", meta.name());
            details.put("allowedTools", meta.allowedTools());
            details.put("resourceCount", def.resources().size());
            details.put("metadata", meta.metadata());
            if (workspaceLocation != null) {
                details.put("workspaceLocation", workspaceLocation);
            }

            return ToolResult.okWithDetails(out.toString(), details);
        }

        private static ToolSpec buildSpec() {
            ObjectNode schema = MAPPER.createObjectNode();
            schema.put("type", "object");
            ObjectNode props = schema.putObject("properties");
            ObjectNode nameProp = props.putObject("name");
            nameProp.put("type", "string");
            nameProp.put("description", "Exact skill name from <available_skills> to load.");
            ArrayNode req = schema.putArray("required");
            req.add("name");
            return new ToolSpec(
                    "load_skill",
                    "Load the full instructions and bundled resource listing for a named skill. Call it before acting on a task that names or clearly matches a skill in <available_skills>.",
                    schema
            );
        }
    }

    public static final class ReadSkillResourceTool implements AgentTool {

        private static final ToolSpec SPEC = buildSpec();

        private final SkillRegistry registry;

        ReadSkillResourceTool(SkillRegistry registry) {
            this.registry = Objects.requireNonNull(registry, "registry");
        }

        @Override
        public ToolSpec spec() {
            return SPEC;
        }

        @Override
        public ToolExecutionMode executionMode() {
            return ToolExecutionMode.PARALLEL_SAFE;
        }

        @Override
        public boolean readOnly() {
            return true;
        }

        @Override
        public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
            Object rawSkill = arguments != null ? arguments.get("skill_name") : null;
            if (!(rawSkill instanceof String s) || s.isBlank()) {
                return ToolResult.error("Missing required argument: skill_name");
            }
            Object rawPath = arguments != null ? arguments.get("path") : null;
            if (!(rawPath instanceof String p) || p.isBlank()) {
                return ToolResult.error("Missing required argument: path");
            }
            String skillName = s.trim();
            try {
                String normalizedPath = SkillPaths.validateResourceMapKey(p);
                String text = registry.readResourceText(skillName, normalizedPath);
                Map<String, Object> details = new LinkedHashMap<>();
                details.put("skillName", skillName);
                details.put("path", normalizedPath);
                details.put("bytes", text.getBytes(StandardCharsets.UTF_8).length);
                return ToolResult.okWithDetails(text, details);
            } catch (SkillException ex) {
                return ToolResult.error(ex.getMessage());
            }
        }

        private static ToolSpec buildSpec() {
            ObjectNode schema = MAPPER.createObjectNode();
            schema.put("type", "object");
            ObjectNode props = schema.putObject("properties");
            ObjectNode skillProp = props.putObject("skill_name");
            skillProp.put("type", "string");
            skillProp.put("description", "Name of the skill containing the resource.");
            ObjectNode pathProp = props.putObject("path");
            pathProp.put("type", "string");
            pathProp.put("description", "Relative path to the resource inside the skill (e.g. 'references/refund-matrix.md').");
            ArrayNode req = schema.putArray("required");
            req.add("skill_name");
            req.add("path");
            return new ToolSpec(
                    "read_skill_resource",
                    "Reads a UTF-8 text resource file bundled inside a loaded skill.",
                    schema
            );
        }
    }

    static String escapeXmlText(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '&' -> sb.append("&amp;");
                case '<' -> sb.append("&lt;");
                case '>' -> sb.append("&gt;");
                case '"' -> sb.append("&quot;");
                case '\'' -> sb.append("&apos;");
                default -> sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String escapeXmlAttr(String attr) {
        return escapeXmlText(attr);
    }
}
