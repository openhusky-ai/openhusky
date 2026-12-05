# Agent Skills 与 `AGENTS.md` (`openhusky-skills`)

`openhusky-skills` 基于 JDK 17+ 标准库（零 `snakeyaml` 依赖、零进程执行）完整实现了 [`agentskills.io`](https://agentskills.io) 规范与层级化 `AGENTS.md` 工程指令加载，通过三阶段渐进式披露机制在不膨胀系统提示词的前提下为 Agent 注入复杂领域知识与标准操作流程（SOP）。

::: code-group

```xml [Maven]
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-skills</artifactId>
    <version>0.5.0</version>
</dependency>
```

```kotlin [Gradle (Kotlin)]
implementation("dev.openhusky:openhusky-skills:0.5.0")
```

:::

---

## 三阶段渐进式披露（Progressive Disclosure）与 Prompt Cache 优化

将数十份详尽的业务 SOP、规范文档和参考模板全部塞入 `systemPrompt`，不仅消耗大量初始输入 Token，而且一旦任一技能正文更新，整个系统提示词前缀的 Prompt Cache 就会全部失效。

`openhusky-skills` 采用标准的三阶段按需加载架构：

1. **阶段 1 — 轻量级目录索引（`<available_skills>`）**：`SkillContextComposer` 仅将每个技能的名称（`name`）与简短摘要（`description`）序列化为极简 XML 目录追加在基础系统提示词尾部，使基础指令前缀保持稳定并最大化 Prompt Cache 命中率。
2. **阶段 2 — 按需加载技能正文（`load_skill`）**：当任务匹配某个技能的 `<description>` 时，模型调用只读并行工具 `load_skill(name)`，获取 `SKILL.md` 完整正文及其附带的资源清单（`<skill_resources>`）与可选沙箱挂载路径（`<skill_location>`）。
3. **阶段 3 — 按需读取附属参考文件（`read_skill_resource`）**：当正文指导模型查阅特定文档或模板时，模型再调用 `read_skill_resource(skill_name, path)` 读取受字节上限与编码校验保护的 UTF-8 资源文件（如 `references/refund-matrix.md`）。

`SkillToolkit.tools(registry)` 暴露的 `load_skill` 与 `read_skill_resource` 均声明为 `ToolExecutionMode.PARALLEL_SAFE` 且 `readOnly() == true`，可与 `PermissionPolicy.allowReadOnlyTools()` 无缝配合。

---

## `SKILL.md` 格式与目录布局规范

每个技能目录名称必须与 `SKILL.md` YAML Frontmatter 中的 `name` 字段严格一致（由 `FrontmatterParser` 校验）：

```text
.skills/
└── refund-policy/
    ├── SKILL.md
    └── references/
        ├── refund-matrix.md
        └── vip-escalation.md
```

`SKILL.md` 示例：

```markdown
---
name: refund-policy
description: 企业 B2B 退款资格评估、SLA 违约赔付计算与升级审批规范。
license: Apache-2.0
compatibility: openhusky >= 0.5.0
allowed-tools:
  - lookup_order
  - issue_refund
metadata:
  owner: billing-ops
  revision: "2026.1"
---

# 退款与赔付标准操作流程

1. 核对订单履约时间与客户合同等级。
2. 调用 `read_skill_resource` 读取 `references/refund-matrix.md` 确认具体赔付比例。
3. 超过 $500 的退款必须经人工审批确认后方可调用 `issue_refund`。
```

`FrontmatterParser` 强制校验以下约束（无需 SnakeYAML）：
- `name`：必填，长度 `<= 64`，仅允许小写字母、数字与单个连字符 `^[a-z0-9](?:[a-z0-9-]*[a-z0-9])?$`（禁止连续 `--`）。
- `description`：必填，长度 `<= 1024`。
- `compatibility`：可选，长度 `<= 500`。
- `allowed-tools`：支持 YAML 块列表、内联数组或空格分隔列表。**注意**：`SkillMetadata.allowedTools()` 仅作为可观测与提示元数据，**绝不会绕过 `openhusky-core` 的 `PermissionPolicy` 强制控制**。

---

## 技能源（`SkillSource`）与 `SkillRegistry`

`SkillRegistry` 支持组合多个 `SkillSource`，按注册顺序采用 **Last-Wins（后者覆盖前者）** 优先级合并，并通过 `AtomicReference<Snapshot>` 提供无锁并发读取与 `ReentrantLock` 保护的 `reload()` 热重载：

| `SkillSource` 实现类 | 适用场景 |
|---|---|
| `DirectorySkillSource` | 从本地文件系统目录 `<root>/<skill-name>/SKILL.md` 加载，提供 `toRealPath()` 符号链接逃逸与路径穿越校验。 |
| `ClasspathSkillSource` | 从 JAR 包或 Classpath 路径（同时支持 `file:` 与 `jar:` URL）加载随应用打包分发的标准技能包。 |
| `InMemorySkillSource` | 直接从内存字符串或数据库动态构建技能与资源文件，适用于多租户 SaaS 按租户隔离加载专属 SOP，或零磁盘单元测试。 |

### 组合示例：Skills + 层级化 `AGENTS.md` + `SkillContextComposer`

`InstructionLoader` 从 `rootDir` 向下逐级遍历至 `workingDir`（外层到内层，内层更具针对性的指令后置覆盖外层），同时支持可选全局指令文件（`addGlobalFile`），基于 `toRealPath()` 自动去重，并受 `maxFileBytes`（默认 `32 KiB`）与 `maxTotalBytes`（默认 `64 KiB`）UTF-8 安全截断保护：

```java
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.skills.ClasspathSkillSource;
import dev.openhusky.skills.DirectorySkillSource;
import dev.openhusky.skills.InMemorySkillSource;
import dev.openhusky.skills.InstructionLoader;
import dev.openhusky.skills.SkillContextComposer;
import dev.openhusky.skills.SkillRegistry;
import dev.openhusky.skills.SkillToolkit;

import java.nio.file.Path;
import java.util.Map;

Path repoRoot = Path.of("/workspace/my-service");
Path subModuleDir = repoRoot.resolve("billing-module");

SkillRegistry registry = SkillRegistry.builder()
        .addSource(ClasspathSkillSource.of("builtin-skills"))
        .addSource(DirectorySkillSource.of(repoRoot.resolve(".skills")))
        .addSource(InMemorySkillSource.of("""
                ---
                name: tenant-sla-sop
                description: 租户专属 SLA 升级处置指南。
                ---
                遇到 P1 故障请参考附表。
                """, Map.of("references/sla-tiers.md", "| Tier | Response |\n|---|---|\n| P1 | 15m |")))
        .strict(false)                // 非严格模式将坏技能记录至 registry.loadErrors() 而不中断启动
        .maxResourceBytes(65_536)     // 单资源读取上限（默认 64 KiB）
        .build();

InstructionLoader instructions = InstructionLoader.builder()
        .rootDir(repoRoot)
        .workingDir(subModuleDir)
        .filenames("AGENTS.md")
        .addGlobalFile(Path.of(System.getProperty("user.home"), ".openhusky/AGENTS.md"))
        .build();

SkillContextComposer promptComposer = SkillContextComposer.builder()
        .baseSystemPrompt("你是一位严格遵守工程与合规规范的企业智能体。")
        .instructionLoader(instructions)
        .skillRegistry(registry)
        .build();

AgentRuntime runtime = AgentRuntime.builder()
        .llmClient(llmClient)
        .model(modelSpec)
        .systemPromptSupplier(promptComposer)
        .tools(SkillToolkit.tools(registry))
        .permissionPolicy(PermissionPolicy.failClosed().allowReadOnlyTools().build())
        .build();
```

---

## 安全控制与防护边界

- **符号链接逃逸与路径穿越拒绝**：`SkillPaths.validateAndNormalizeRelativePath(...)` 拒绝任何包含 `..`、绝对路径前导 `/`、`\` 反斜杠或 `\0` 空字节的资源路径；`DirectorySkillSource` 在列举与读取时强制校验 `realTarget.startsWith(realRoot)`，阻断符号链接跳出技能目录。
- **二进制与编码防御**：`SkillRegistry.readResourceText(...)` 先检测空字节（拒绝读取二进制文件），再以 `CodingErrorAction.REPORT` 严格校验 UTF-8 解码，并受 `maxResourceBytes`（默认 `65,536` 字节）限制。
- **零进程执行不变量**：`openhusky-skills` 绝不执行技能目录中的任何脚本；如需在容器或 OS 沙箱中执行技能附带脚本，可通过 `registry.exportAllFiles()` 将技能包导出并显式挂载到 `AgentSandbox`（参见[沙箱执行层](/zh/integrations/sandbox)）。
