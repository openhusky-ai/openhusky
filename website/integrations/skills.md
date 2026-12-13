# Agent Skills & `AGENTS.md` (`openhusky-skills`)

`openhusky-skills` implements the open **`agentskills.io`** progressive skill format and hierarchical **`AGENTS.md`** repository instruction loading — with **zero SnakeYAML** and **zero process execution** (strictly enforced by `SkillsArchitectureGuardrailTest`).

## Why Progressive Disclosure?

Stuffing every runbook, SQL guide, and compliance procedure into the system prompt wastes thousands of tokens on every turn and degrades model accuracy. With `openhusky-skills`, context loads in three stages:

1. **Catalog injection**: Only lightweight skill metadata (`name` + `description` from YAML frontmatter) and hierarchical `AGENTS.md` instructions are injected via `SkillContextComposer`.
2. **On-demand skill instructions**: When a task matches a skill, the agent calls `load_skill` to pull the full `SKILL.md` body.
3. **Lazy resource reads**: Supporting templates, schemas, or reference files are read on demand via `read_skill_resource`, bounded by `SkillPaths` traversal guards and `maxResourceBytes` (`64 KiB` default).

## Dependencies

::: code-group

```xml [Maven]
<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>dev.openhusky</groupId>
            <artifactId>openhusky-bom</artifactId>
            <version>0.7.2</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
    </dependencies>
</dependencyManagement>

<dependencies>
    <dependency>
        <groupId>dev.openhusky</groupId>
        <artifactId>openhusky-skills</artifactId>
    </dependency>
</dependencies>
```

```kotlin [Gradle (Kotlin DSL)]
dependencies {
    implementation(platform("dev.openhusky:openhusky-bom:0.7.2"))
    implementation("dev.openhusky:openhusky-skills")
}
```

:::

## Security & Architecture Invariants

| Guardrail | Mechanism |
| --- | --- |
| **Zero SnakeYAML** | Custom `FrontmatterParser` parses `SKILL.md` YAML frontmatter safely without SnakeYAML deserialization gadgets. |
| **Zero process execution** | `ProcessBuilder` and `Runtime.exec` are forbidden in `openhusky-skills`; script execution lives strictly in `openhusky-sandbox`. |
| **Path-jail & byte caps** | `SkillPaths` blocks directory traversal and symlinks outside each skill root; `maxResourceBytes` (`65_536` default) prevents context overflow. |
| **Last-Wins precedence** | `SkillRegistry` merges `addDirectory`, `addClasspath`, and `addInMemory` sources deterministically with atomic snapshot reloads (`registry.reload()`). |

## Authoring a `SKILL.md`

Place skills on the filesystem (`skills/<skill-name>/SKILL.md`), on the Java classpath (`classpath:skills/...`), or inline in memory:

```markdown
---
name: incident-postmortem
description: Draft blameless SRE incident postmortems following Acme's 5-Whys template.
---

# Incident Postmortem Procedure

1. Gather incident timeline, blast radius, and customer impact.
2. Read `references/template.md` using `read_skill_resource`.
3. Identify root cause using 5-Whys and assign concrete action items with owners.
```

## Wiring `SkillRegistry`, `InstructionLoader` & `SkillContextComposer`

```java
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.skills.*;

import java.nio.file.Path;

SkillRegistry registry = SkillRegistry.builder()
        .addDirectory(Path.of("./skills"))
        .addClasspath("skills")
        .maxResourceBytes(65_536)
        .strict(false) // Record malformed skills in registry.loadErrors() instead of failing startup
        .build();

InstructionLoader.LoadedInstructions repoInstructions =
        InstructionLoader.load(Path.of("."), Path.of(".")); // Walks AGENTS.md hierarchy safely

SkillContextComposer promptComposer = SkillContextComposer.builder()
        .baseSystemPrompt("You are an enterprise SRE assistant.")
        .instructions(repoInstructions)
        .skillRegistry(registry)
        .build();

AgentRuntime runtime = AgentRuntime.builder()
        .llmClient(client)
        .model(model)
        .systemPromptSupplier(promptComposer)
        .tools(SkillToolkit.tools(registry)) // Registers read-only load_skill & read_skill_resource
        .permissionPolicy(PermissionPolicy.failClosed()
                .allow("load_skill", "read_skill_resource")
                .build())
        .build();
```

## Mounting Skills Inside `AgentSandbox`

When an agent executes scripts bundled inside a skill directory, export skill files cleanly via `registry.exportFiles(skillName)` or `registry.exportAllFiles()` and configure `workspacePathResolver` on `SkillToolkit.builder(registry)` so loaded skills point to their mounted sandbox path. Execution itself always stays strictly inside `openhusky-sandbox`:

```java
// Mount exported skill bundles directly into an L0–L4 AgentSandbox, then point SkillToolkit to them
sandbox.mountBundles(".skills", registry.exportAllFiles());

List<AgentTool> skillTools = SkillToolkit.builder(registry)
        .workspacePathResolver(meta -> ".skills/" + meta.name() + "/SKILL.md")
        .build();
```

## Spring Boot Auto-Configuration

When `openhusky-skills` is on the classpath, configure `openhusky.skills.locations` in `application.yml` (`file:` directories or `classpath:` prefixes). `openhusky-spring-boot-starter` chains `SkillContextComposer` through `SystemPromptDecorator` automatically so it composes cleanly alongside MCP server instructions and custom system prompts.

## Next Steps

- [Execution Sandboxes (L0–L4)](/integrations/sandbox) — Mount exported skill files and run scripts safely across L0–L4 sandboxes.
- [MCP Client & Server](/integrations/mcp) — Compose `SkillContextComposer` with `McpToolkit.serverInstructions()`.
- [Spring Boot Integration](/manual/spring-boot-integration) — Chain `SystemPromptDecorator` with Skills and MCP instructions.
- [Spring Boot Configuration](/reference/configuration) — See all `openhusky.skills.*` properties.
