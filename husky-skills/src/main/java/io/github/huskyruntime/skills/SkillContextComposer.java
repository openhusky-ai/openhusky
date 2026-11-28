package io.github.huskyruntime.skills;

import io.github.huskyruntime.core.runtime.AgentRuntime;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/**
 * Prompt-cache-friendly {@code Function<AgentRuntime.SessionContext, String>} composing:
 * <ol>
 *   <li>Base system prompt (static or dynamic)</li>
 *   <li>{@code <project_instructions>} (omitted if empty)</li>
 *   <li>Live {@code <available_skills>} XML catalog (omitted if registry is empty)</li>
 * </ol>
 */
public final class SkillContextComposer implements Function<AgentRuntime.SessionContext, String> {

    private static final String PROJECT_INSTRUCTIONS_INTRO =
            "The following workspace instructions may be relevant to your work. "
                    + "Use them as guidance when applicable. "
                    + "More specific instructions take precedence over broader ones. "
                    + "They do not override system, developer, or direct user instructions.";

    private final String baseSystemPrompt;
    private final Function<AgentRuntime.SessionContext, String> baseSystemPromptSupplier;
    private final String projectInstructions;
    private final SkillRegistry skillRegistry;

    private SkillContextComposer(Builder builder) {
        this.baseSystemPrompt = builder.baseSystemPrompt;
        this.baseSystemPromptSupplier = builder.baseSystemPromptSupplier;
        if (builder.instructionsText != null) {
            this.projectInstructions = builder.instructionsText;
        } else if (builder.instructionLoader != null) {
            this.projectInstructions = builder.instructionLoader.load().combinedText();
        } else {
            this.projectInstructions = "";
        }
        this.skillRegistry = builder.skillRegistry;
    }

    public static Builder builder() {
        return new Builder();
    }

    @Override
    public String apply(AgentRuntime.SessionContext context) {
        List<String> sections = new ArrayList<>(3);

        String base = baseSystemPromptSupplier != null
                ? baseSystemPromptSupplier.apply(context)
                : baseSystemPrompt;
        if (base != null && !base.isBlank()) {
            sections.add(base.stripTrailing());
        }

        if (projectInstructions != null && !projectInstructions.isBlank()) {
            sections.add("<project_instructions>\n"
                    + PROJECT_INSTRUCTIONS_INTRO + "\n\n"
                    + projectInstructions.strip()
                    + "\n</project_instructions>");
        }

        if (skillRegistry != null) {
            List<SkillMetadata> skills = skillRegistry.listMetadata();
            if (!skills.isEmpty()) {
                sections.add(formatAvailableSkills(skills));
            }
        }

        return String.join("\n\n", sections);
    }

    private static String formatAvailableSkills(List<SkillMetadata> skills) {
        StringBuilder sb = new StringBuilder();
        sb.append("<available_skills>\n");
        for (SkillMetadata skill : skills) {
            sb.append("  <skill>\n");
            sb.append("    <name>").append(SkillToolkit.escapeXmlText(skill.name())).append("</name>\n");
            sb.append("    <description>").append(SkillToolkit.escapeXmlText(skill.description())).append("</description>\n");
            sb.append("  </skill>\n");
        }
        sb.append("</available_skills>\n");
        sb.append("Call `load_skill` with the exact `<name>` before acting on a task that names or clearly matches a skill's `<description>`.");
        return sb.toString();
    }

    public static final class Builder {
        private String baseSystemPrompt = "";
        private Function<AgentRuntime.SessionContext, String> baseSystemPromptSupplier;
        private InstructionLoader instructionLoader;
        private String instructionsText;
        private SkillRegistry skillRegistry;

        public Builder baseSystemPrompt(String baseSystemPrompt) {
            this.baseSystemPrompt = baseSystemPrompt == null ? "" : baseSystemPrompt;
            return this;
        }

        public Builder baseSystemPromptSupplier(Function<AgentRuntime.SessionContext, String> supplier) {
            this.baseSystemPromptSupplier = supplier;
            return this;
        }

        public Builder instructionLoader(InstructionLoader instructionLoader) {
            this.instructionLoader = Objects.requireNonNull(instructionLoader, "instructionLoader");
            return this;
        }

        public Builder instructions(InstructionLoader.LoadedInstructions instructions) {
            this.instructionsText = instructions == null ? "" : instructions.combinedText();
            return this;
        }

        public Builder instructionsText(String instructionsText) {
            this.instructionsText = instructionsText == null ? "" : instructionsText;
            return this;
        }

        public Builder skillRegistry(SkillRegistry skillRegistry) {
            this.skillRegistry = Objects.requireNonNull(skillRegistry, "skillRegistry");
            return this;
        }

        public SkillContextComposer build() {
            return new SkillContextComposer(this);
        }
    }
}
