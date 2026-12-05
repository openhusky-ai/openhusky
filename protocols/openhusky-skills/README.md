# `openhusky-skills`

Pure JDK 21 implementation of the open [`agentskills.io`](https://agentskills.io) `SKILL.md` standard and hierarchical `AGENTS.md` instruction loading for `openhusky-core` (`dev.openhusky.skills`).

## Capabilities

- **3-Stage Progressive Disclosure**:
  1. `<available_skills>` compact XML catalog injected via `SkillContextComposer`
  2. `load_skill` (`readOnly() == true`, `PARALLEL_SAFE`) returns full `SKILL.md` instructions and relative resource listing
  3. `read_skill_resource` (`readOnly() == true`, `PARALLEL_SAFE`) lazily reads UTF-8 reference files with traversal/symlink/binary guards
- **Multi-Source Discovery with Last-Wins Precedence (`SkillRegistry`)**:
  - `DirectorySkillSource`: `<root>/<skill-name>/SKILL.md` with strict `toRealPath()` symlink-escape protection
  - `InMemorySkillSource`: programmatic/DB/config-center skills with zero disk footprint
  - `ClasspathSkillSource`: packaged JAR (`jar:`) and exploded (`file:`) skills in pure JDK 21
  - Lock-free `AtomicReference` snapshot reads + `reload()` hot-refresh + `exportFiles()` bundle export for Execution Plane sandboxes
- **Pure JDK 21 `FrontmatterParser`**:
  - Zero SnakeYAML dependency; supports UTF-8 BOM, CRLF, quotes, comments, `|` / `>` / `|-` / `>-` multiline blocks, nested `metadata`, and `allowed-tools`
- **Hierarchical `InstructionLoader`**:
  - Outer-to-inner `AGENTS.md` traversal from `rootDir` to `workingDir`, global file prepend, `toRealPath()` deduplication, and per-file/total byte budgets

## Quickstart

```java
SkillRegistry registry = SkillRegistry.builder()
        .addClasspath("META-INF/skills")
        .addDirectory(Path.of(".agents/skills"))
        .build();

InstructionLoader instructions = InstructionLoader.builder()
        .rootDir(repoRoot)
        .workingDir(cwd)
        .build();

AgentRuntime runtime = AgentRuntime.builder()
        .provider(provider)
        .model(model)
        .systemPromptSupplier(SkillContextComposer.builder()
                .baseSystemPrompt("You are a helpful assistant.")
                .instructionLoader(instructions)
                .skillRegistry(registry)
                .build())
        .tools(SkillToolkit.tools(registry))
        .permissionPolicy(PermissionPolicy.readOnly())
        .build();
```

## Testing

```bash
./mvnw -B -ntp test -pl protocols/openhusky-skills
```
