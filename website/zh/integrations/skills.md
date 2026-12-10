# Agent Skills

`openhusky-skills` 实现了开放的 **Agent Skills** 技能包标准与仓库指令加载（`AGENTS.md` / `CLAUDE.md`），让专业领域知识、SOP 手册与模板资源以**渐进式按需披露（Progressive Disclosure）**的方式注入 Agent，既保持提示词精简，又杜绝无关上下文污染。

## 架构硬约束与安全边界

为了确保技能包绝对安全、可安全嵌入任何受控服务，`openhusky-skills` 经 ArchUnit 强制执行三项安全不变量：

- **零 SnakeYAML 依赖**：内置轻量安全的 `FrontmatterParser`，避免 YAML 反序列化漏洞面。
- **零进程执行**：严禁调用 `ProcessBuilder` 或 `Runtime.exec`；所有脚本执行严格收口至 [L0–L4 执行沙箱](/zh/integrations/sandbox)。
- **路径穿越防护与字节上限**：`SkillPaths` 严格限制资源读取在技能根目录内，并强制 `maxResourceBytes`（默认 64 KiB）防止上下文溢出。

## 依赖引入

```xml
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-skills</artifactId>
</dependency>
```

## 技能目录结构

每个技能是一个包含 `SKILL.md` 的目录，头部采用轻量 Frontmatter 声明名称与触发描述，正文写详细 SOP，并可附带只读参考文件：

```text
skills/
└── incident-response/
    ├── SKILL.md
    └── references/
        └── escalation-matrix.md
```

```markdown
---
name: incident-response
description: 线上 P0/P1 故障响应流程、止血检查清单与升级矩阵
---

# 线上故障响应 SOP
1. 先确认影响面与最近一次变更记录...
2. 如需联系人与升级 SLA，调用 `read_skill_resource` 读取 `references/escalation-matrix.md`。
```

## 渐进式披露接入方式

OpenHusky 采用三段式渐进加载：

1. **首轮仅注入精简目录**：通过 `SkillContextComposer` 将所有技能的 `name + description` 摘要（以及项目 `AGENTS.md`）拼接到系统提示，仅消耗极少 Token。
2. **按需加载技能正文**：模型判断任务匹配某项技能时，主动调用 `SkillToolkit` 提供的 `load_skill` 工具加载完整 `SKILL.md` 正文。
3. **按需读取附带资源**：仅当需要深入参考资料时，再调用 `read_skill_resource` 读取 `references/*` 下的只读文件。

```java
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.skills.*;

import java.nio.file.Path;

SkillRegistry registry = SkillRegistry.builder()
        .source(new DirectorySkillSource(Path.of("skills")))
        .source(new ClasspathSkillSource("META-INF/skills"))
        .maxResourceBytes(65_536)
        .build();

SkillContextComposer promptComposer = SkillContextComposer.builder()
        .baseSystemPrompt("你是企业 SRE 运维助手。")
        .skillRegistry(registry)
        .instructions(InstructionLoader.load(Path.of("."), Path.of(".")))
        .build();

AgentRuntime runtime = AgentRuntime.builder()
        .provider(provider)
        .model(model)
        .systemPromptSupplier(promptComposer)
        .tools(SkillToolkit.tools(registry)) // 注册 load_skill 与 read_skill_resource
        .permissionPolicy(PermissionPolicy.failClosed()
                .allow("load_skill", "read_skill_resource")
                .build())
        .build();
```

::: tip 与执行沙箱联动
如果技能包包含可执行脚本（如 `scripts/diagnose.py`），可将其只读挂载到 [L0–L4 执行沙箱](/zh/integrations/sandbox) 的工作目录中，由沙箱隔离执行，保持知识面与执行面彻底解耦。
:::

## 下一步

- [L0–L4 执行沙箱](/zh/integrations/sandbox) — 了解如何安全挂载技能脚本并在容器或微虚机中执行
- [Spring Boot 配置参考](/zh/reference/configuration) — 通过 `openhusky.skills.*` 一键扫描目录与 Classpath 技能包
