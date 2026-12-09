package dev.openhusky.spring;

import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.skills.SkillRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

class OpenHuskySkillsAutoConfigurationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    OpenHuskySkillsAutoConfiguration.class,
                    OpenHuskyAutoConfiguration.class
            ));

    @Test
    void remainsDormantWithoutLocationsOrSkillSources() {
        LlmProvider provider = (req, sig, onEvent) -> new ChatResponse(
                Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, req.model().id());

        contextRunner
                .withBean(LlmProvider.class, () -> provider)
                .withPropertyValues("openhusky.provider.model=gpt-4.1")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(SkillRegistry.class);
                    assertThat(context).doesNotHaveBean(SystemPromptDecorator.class);
                });
    }

    @Test
    void loadsDirectorySkillsRegistersToolsAndComposesAvailableSkillsCatalog(@TempDir Path tempDir) throws Exception {
        Path skillDir = tempDir.resolve("refund-policy");
        Path refsDir = skillDir.resolve("references");
        Files.createDirectories(refsDir);
        Files.writeString(skillDir.resolve("SKILL.md"), """
                ---
                name: refund-policy
                description: Handle order refunds within 30 days.
                ---
                # Refund Policy
                Check order age first, then read references/guide.md.
                """, StandardCharsets.UTF_8);
        Files.writeString(refsDir.resolve("guide.md"), "Full refund within 30 days.", StandardCharsets.UTF_8);

        List<ChatRequest> captured = new CopyOnWriteArrayList<>();
        LlmProvider provider = (req, sig, onEvent) -> {
            captured.add(req);
            return new ChatResponse(
                    Message.AssistantMessage.text("done"),
                    StopReason.END_TURN,
                    TokenUsage.ZERO,
                    req.model().id()
            );
        };

        contextRunner
                .withBean("stubProv", LlmProvider.class, () -> provider)
                .withPropertyValues(
                        "openhusky.models.m1.provider=stubProv",
                        "openhusky.models.m1.model=gpt-4.1",
                        "openhusky.default-agent=support",
                        "openhusky.agents.support.model=m1",
                        "openhusky.agents.support.system-prompt=Support Specialist",
                        "openhusky.skills.locations=" + tempDir.toAbsolutePath(),
                        "openhusky.skills.strict=true",
                        "openhusky.skills.max-resource-bytes=16384"
                )
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    SkillRegistry registry = context.getBean(SkillRegistry.class);
                    assertThat(registry.maxResourceBytes()).isEqualTo(16384);
                    assertThat(registry.listMetadata()).extracting(m -> m.name())
                            .containsExactly("refund-policy");

                    AgentRuntime runtime = context.getBean(AgentRuntime.class);
                    AgentTool loadSkill = runtime.tools().get("load_skill");
                    AgentTool readResource = runtime.tools().get("read_skill_resource");
                    assertThat(loadSkill).isNotNull();
                    assertThat(readResource).isNotNull();

                    ToolResult loaded = loadSkill.execute(null, Map.of("name", "refund-policy"));
                    assertThat(loaded.isError()).isFalse();
                    assertThat(loaded.content().get(0).toString()).contains("Check order age first");

                    ToolResult resource = readResource.execute(null,
                            Map.of("skill_name", "refund-policy", "path", "references/guide.md"));
                    assertThat(resource.isError()).isFalse();
                    assertThat(resource.content().get(0).toString()).contains("Full refund within 30 days.");

                    runtime.openSession("s-1", Principal.of("u1")).prompt("refund please");
                    assertThat(captured).hasSize(1);
                    String prompt = captured.get(0).systemPrompt();
                    assertThat(prompt)
                            .contains("Support Specialist")
                            .contains("<available_skills>")
                            .contains("<name>refund-policy</name>")
                            .contains("<description>Handle order refunds within 30 days.</description>");
                });
    }
}
