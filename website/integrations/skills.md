# Agent Skills & `AGENTS.md` (`openhusky-skills`)

`openhusky-skills` implements the open **`agentskills.io`** progressive skill format and hierarchical **`AGENTS.md`** repository instruction loading — with **zero SnakeYAML** and **zero process execution** (strictly enforced by ArchUnit).

## Why Progressive Skills?

Stuffing every runbook, SQL guide, and compliance procedure into the system prompt wastes thousands of tokens on every turn and degrades model focus. With `openhusky-skills`:
1. Only lightweight skill metadata (`name` + `description` from YAML frontmatter) is injected into the system prompt catalog.
2. When a task matches a skill, the agent calls `load_skill` to pull the full `SKILL.md` instructions on demand.
3. Supporting templates, schemas, or reference files are read lazily via `read_skill_resource` (strictly jailed with path-traversal protection and byte caps).

## Maven Dependency

```xml
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-skills</artifactId>
</dependency>
```

## Authoring a `SKILL.md`

Place skills on the filesystem (`skills/<skill-name>/SKILL.md`), on the Java classpath (`classpath:skills/...`), or in memory:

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
import dev.openhusky.skills.*;

SkillRegistry registry = SkillRegistry.builder()
        .addDirectory(Path.of("./skills"))
        .addClasspath("skills")
        .maxResourceBytes(65_536)
        .strict(false) // Record malformed skills in registry.loadErrors() instead of crashing startup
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
        .tools(SkillToolkit.tools(registry)) // registers load_skill & read_skill_resource (both readOnly=true)
        .permissionPolicy(PermissionPolicy.failClosed()
                .allow("load_skill", "read_skill_resource")
                .build())
        .build();
```

### Mounting Skills Inside Sandboxes

When an agent also executes scripts inside an `AgentSandbox`, export skill directories cleanly via `registry.exportFiles(skillName)` or `registry.exportAllFiles()` and provide a `workspacePathResolver` on `SkillToolkit.builder(registry)` so loaded skills point to their mounted sandbox path. Execution itself always stays strictly inside `openhusky-sandbox`.

### Spring Boot Auto-Configuration

When `openhusky-skills` is on the classpath, configure `openhusky.skills.locations` in `application.yml` (`file:` directories or `classpath:` prefixes). The starter chains `SkillContextComposer` through `SystemPromptDecorator` automatically so it composes cleanly alongside MCP server instructions and custom system prompts.

## Next Steps

- [Execution Sandboxes (L0–L4)](/integrations/sandbox) — Execute scripts and inspect workspaces safely across L0–L4 sandboxes.
- [Spring Boot Integration](/manual/spring-boot-integration) — Chain `SystemPromptDecorator` with Skills and MCP server instructions.
- [Spring Boot Configuration](/reference/configuration) — See all `openhusky.skills.*` properties.
