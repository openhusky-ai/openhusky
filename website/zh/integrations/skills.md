# Agent Skills 与 `AGENTS.md`（`openhusky-skills`）

`openhusky-skills` 实现了开放的 **`agentskills.io`** 渐进式技能标准与层级化 **`AGENTS.md`** 仓库指令加载——保持**零 SnakeYAML 依赖**与**零进程执行**（由 `SkillsArchitectureGuardrailTest` 自动守卫）。

## 为什么需要渐进式披露？

把所有运维手册、SQL 规范和合规流程一次性塞进 System Prompt，不仅每轮浪费数千 Token，还会稀释模型注意力。`openhusky-skills` 采用三段式按需加载：

1. **目录注入**：启动时仅通过 `SkillContextComposer` 将所有技能的轻量元数据（Frontmatter 中的 `name` + `description`）和仓库 `AGENTS.md` 指令注入系统提示。
2. **按需加载技能正文**：模型判断任务匹配某技能时，调用 `load_skill` 拉取完整的 `SKILL.md` 正文。
3. **惰性读取资源**：仅在需要模板、Schema 或参考文档时再调用 `read_skill_resource`，并受 `SkillPaths` 路径越界防护与 `maxResourceBytes`（默认 `64 KiB`）限制。

## 依赖引入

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

## 架构硬约束与安全边界

| 安全不变量 | 实现机制 |
| :--- | :--- |
| **零 SnakeYAML** | 内置轻量安全的 `FrontmatterParser` 解析 `SKILL.md` Frontmatter，消除 YAML 反序列化风险面。 |
| **零进程执行** | 严禁导入或调用 `ProcessBuilder` / `Runtime.exec`；所有脚本执行严格收口至 `openhusky-sandbox` 执行平面。 |
| **路径越界防护与字节上限** | `SkillPaths` 阻断目录穿越与逃逸软链；`maxResourceBytes`（默认 `65_536`）防止上下文溢出。 |
| **Last-Wins 覆盖优先级** | `SkillRegistry` 按 `addDirectory`、`addClasspath`、`addInMemory` 注册顺序确定性合并，支持原子快照热重载（`registry.reload()`）。 |

## 编写 `SKILL.md`

技能可放置在本地文件系统（`skills/<skill-name>/SKILL.md`）、Java Classpath（`classpath:skills/...`）或内存中：

```markdown
---
name: incident-postmortem
description: 按照公司 5-Whys 模板编写无指责 SRE 故障复盘报告。
---

# 故障复盘流程

1. 收集故障时间线、影响面与受影响租户范围。
2. 调用 `read_skill_resource` 读取 `references/template.md`。
3. 基于 5-Whys 定位根因并指派可落地的改进负责人与截止日期。
```

## 装配 `SkillRegistry`、`InstructionLoader` 与 `SkillContextComposer`

```java
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.skills.*;

import java.nio.file.Path;

SkillRegistry registry = SkillRegistry.builder()
        .addDirectory(Path.of("./skills"))
        .addClasspath("skills")
        .maxResourceBytes(65_536)
        .strict(false) // 非严格模式下将格式异常记录到 registry.loadErrors()，不阻断启动
        .build();

InstructionLoader.LoadedInstructions repoInstructions =
        InstructionLoader.load(Path.of("."), Path.of(".")); // 安全遍历层级 AGENTS.md

SkillContextComposer promptComposer = SkillContextComposer.builder()
        .baseSystemPrompt("你是企业 SRE 运维助手。")
        .instructions(repoInstructions)
        .skillRegistry(registry)
        .build();

AgentRuntime runtime = AgentRuntime.builder()
        .llmClient(client)
        .model(model)
        .systemPromptSupplier(promptComposer)
        .tools(SkillToolkit.tools(registry)) // 注册只读工具 load_skill 与 read_skill_resource
        .permissionPolicy(PermissionPolicy.failClosed()
                .allow("load_skill", "read_skill_resource")
                .build())
        .build();
```

## 将技能目录挂载到 `AgentSandbox` 沙箱

当技能包含配套脚本时，可通过 `registry.exportFiles(skillName)` 或 `registry.exportAllFiles()` 导出文件并写入沙箱，同时在 `SkillToolkit.builder(registry)` 上配置 `workspacePathResolver`，让加载的技能提示指向沙箱内挂载路径，执行面始终保持在 `openhusky-sandbox` 内：

```java
// 将导出的技能包批量挂载到 L0–L4 AgentSandbox 中，并通知 SkillToolkit 对应沙箱路径
sandbox.mountBundles(".skills", registry.exportAllFiles());

List<AgentTool> skillTools = SkillToolkit.builder(registry)
        .workspacePathResolver(meta -> ".skills/" + meta.name() + "/SKILL.md")
        .build();
```

## Spring Boot 自动装配

在 Spring Boot 中引入 `openhusky-skills` 并配置 `openhusky.skills.locations`（支持 `file:` 目录与 `classpath:` 前缀）后，`openhusky-spring-boot-starter` 会自动通过 `SystemPromptDecorator` 串联 `SkillContextComposer`，与 MCP `serverInstructions()` 及自定义系统提示自然叠加。

## 下一步

- [L0–L4 执行沙箱](/zh/integrations/sandbox) — 将导出的技能文件挂载进沙箱并安全执行脚本。
- [MCP 双向协议](/zh/integrations/mcp) — 将 `SkillContextComposer` 与 `McpToolkit.serverInstructions()` 组合注入。
- [Spring Boot 集成手册](/zh/manual/spring-boot-integration) — 了解 `SystemPromptDecorator` 如何自动串联 Skills 与 MCP 指令。
- [Spring Boot 配置参考](/zh/reference/configuration) — 查看 `openhusky.skills.*` 全部配置属性。
