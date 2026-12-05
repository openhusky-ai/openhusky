# 工具与结构化输出

OpenHusky 将声明式 `@Tool` 注解扫描、虚拟线程并发调度、运行时安全参数注入、共享状态增量同步与强类型结构化输出（`promptStructured`）整合在同一套编程模型中。

---

## 声明式 `@Tool` 与 `@ToolParam` 完整规范

通过 `AgentRuntime.Builder.toolsFrom(beans...)` 注册普通 Java 对象时，`AnnotatedToolScanner`（或在 Spring 中由支持 AOP 代理的 `SpringAnnotatedToolScanner`）会提取注解并自动生成 Jackson JSON Schema。

### `@Tool` 属性参考

| 属性 | 类型 | 默认值 | 说明 |
|---|---|---|---|
| `name` | `String` | `""` | 显式工具名；留空时自动将 Java 方法名由 `camelCase` 转换为 `snake_case`。 |
| `description` | `String` | *必填* | 向模型与人工审批界面展示的工具语义描述。 |
| `mode` | `ToolExecutionMode` | `ToolExecutionMode.SEQUENTIAL` | 同一步内多工具调用时的并发调度模式（`PARALLEL_SAFE` 或 `SEQUENTIAL`）。 |
| `readOnly` | `boolean` | `false` | 是否为严格只读且无外部副作用的工具。默认 `false`（遵循 Fail-Closed 基线）。 |
| `timeoutSeconds` | `long` | `-1` | 单工具执行超时（秒）；`<= 0` 时继承 `AgentRuntime.toolTimeout()`（默认 2 分钟）。 |

### `@ToolParam` 属性参考

| 属性 | 类型 | 默认值 | 说明 |
|---|---|---|---|
| `name` | `String` | `""` | JSON Schema 属性名；留空时回退至编译期保留的 Java 参数名（需开启 `-parameters`）。 |
| `description` | `String` | `""` | 写入 JSON Schema `description` 字段的参数说明。 |
| `required` | `boolean` | `true` | 是否标记为必填参数（`Optional<T>` 参数无论此值如何均视为可选）。 |

---

## 支持的 Java 参数类型与 JSON Schema 生成规则

`JsonSchemaGenerator` 为 `@Tool` 参数扫描与 `promptStructured(...)` 共用，支持以下类型映射与约束规则：

- **基础类型与常见标量**：`String` / `CharSequence` → `string`；`int` / `Integer` / `long` / `Long` / `short` / `Short` / `byte` / `Byte` / `BigInteger` → `integer`；`double` / `Double` / `float` / `Float` / `BigDecimal` → `number`；`boolean` / `Boolean` → `boolean`。
- **JDK 时间与标识类型**：`Instant`、`LocalDate`、`LocalTime`、`LocalDateTime`、`OffsetDateTime`、`ZonedDateTime`、`Duration`、`UUID`、`URI` 自动映射为 `string` 并附带 ISO-8601 或格式说明。
- **枚举类型**：自动生成 `{"type": "string", "enum": [...]}`，支持读取枚举常量上的 `@JsonProperty` 覆盖线协议名称。
- **集合、数组与映射**：`List<T>` / `Set<T>` / `Collection<T>` / Java 数组映射为 `array`；`Map<String, V>` 在普通（非 strict）模式下映射为带 `additionalProperties` 的 `object`，而在结构化输出 `strict = true` 模式下会主动拒绝开放式 `Map` 以满足模型厂商严格 Schema 要求。
- **`Optional<T>` 与嵌套 `record` / POJO**：自动识别循环类型引用避免栈溢出；支持读取字段、Record 组件或规范构造参数上的 `@ToolParam`、`@JsonProperty`、`@JsonPropertyDescription` 与 `@JsonIgnore`；在 `strict = true` 模式下自动为所有对象添加 `additionalProperties: false` 并通过可空类型展开 `Optional<T>`。

---

## 运行时自动注入参数（Schema 隔离保证）

`@Tool` 方法签名中可直接声明以下三种运行时对象。`AnnotatedToolScanner` 会将其自动绑定到调用上下文，并**保证绝不会出现在提交给大模型的 JSON Schema 中**，杜绝模型通过参数注入伪造身份或绕过权限控制的风险：

| 注入类型 | 运行时来源 | 典型用途 |
|---|---|---|
| `ToolContext` | 当前工具调用上下文 | 调用 `ctx.emitProgress(...)` 实时推送进度；读取 `sessionId()`、`runId()`、`toolCallId()`、确定性幂等键 `idempotencyKey()`（`sessionId:runId:toolCallId`）与 `attributes()`。 |
| `Principal` | 已鉴权会话的调用方主体 | 直接读取 `principal.id()` 与 `principal.tenantId()`，强制限定 SQL / API 查询租户边界。 |
| `AbortSignal` | 当前工具链路的协作取消令牌 | 在耗时网络请求或轮询前调用 `signal.throwIfAborted()` 或注册 `signal.onAbort(...)`。 |

---

## 编程式实现 `AgentTool` SPI

对于动态生成的工具（如数据库元数据驱动工具、外部协议适配器），可直接实现 `dev.openhusky.core.tool.AgentTool` 接口并通过 `.tool(...)` 或 `.tools(...)` 注册：

```java
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolResult;

import java.time.Duration;
import java.util.Map;

public final class DynamicSqlLookupTool implements AgentTool {

    private final ToolSpec spec;

    public DynamicSqlLookupTool() {
        ObjectNode schema = ProviderConfig.sharedObjectMapper().createObjectNode();
        schema.put("type", "object");
        schema.putObject("properties")
                .putObject("customerId")
                .put("type", "string")
                .put("description", "客户唯一标识");
        schema.putArray("required").add("customerId");
        this.spec = new ToolSpec("lookup_customer_tier", "查询客户等级与 SLA 权益。", schema);
    }

    @Override
    public ToolSpec spec() {
        return spec;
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
    public Duration timeout() {
        return Duration.ofSeconds(10);
    }

    @Override
    public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
        String tenantId = context.principal().tenantId();
        String customerId = String.valueOf(arguments.get("customerId"));
        context.emitProgress("正在检索租户 " + tenantId + " 的客户档案...");
        return ToolResult.ok("{\"customerId\":\"" + customerId + "\",\"tier\":\"ENTERPRISE\"}");
    }
}
```

---

## 并发调度器：`PARALLEL_SAFE` 与 `SEQUENTIAL`

当模型在单次推理步中同时发出多个工具调用请求时，`ToolBatchExecutor` 按以下规则调度：

1. **批内分类**：只有同时满足 `tool.executionMode() == ToolExecutionMode.PARALLEL_SAFE` 且当前 `PermissionPolicy.evaluate(tool) == Decision.ALLOW` 的调用才会进入并行批；其余工具（包括 `SEQUENTIAL` 与需人工审批的 `REQUIRE_APPROVAL` 工具）全部进入串行队列。如果并行批仅包含 1 个调用，会自动走零额外包装的串行快速路径。
2. **虚拟线程扇出与确定性序归集**：并行批提交至 `AgentRuntime.toolExecutor()`（默认虚拟线程执行器）并发执行，每个任务携带独立的超时看门狗与联动 `AbortSignal.Controller`；所有结果通过 `BatchResultLedger` 严格按照模型原始请求的 `toolCallId` 顺序汇总写入 `Message.ToolMessage`。
3. **工具边界纠偏检查**：在执行完并行批后、以及每两个串行工具之间，调度器检查 `steeringQueue`。一旦发现纠偏指令，立即跳过尚未执行的串行工具（合成提示跳过的 `ToolResultBlock` 以保证协议配对完整性）并将纠偏指令注入下一推理步。

### 可选流式提前工具执行（`eagerToolExecution`，RFC-016）

默认情况下（`eagerToolExecution = false`），`AgentLoop` 会在整段 LLM 流式输出完成后再调度工具。在延迟敏感场景中，可通过 `AgentRuntime.Builder.eagerToolExecution(true)` 或按请求 `RunOptions.Builder.eagerToolExecution(true)` 显式开启流式提前执行：

- 一旦底层模型在流式阶段发出 `StreamEvent.ToolCallEnd`（全面支持 Anthropic、OpenAI Responses、OpenAI Chat Completions 与 Google Gemini），`EagerToolDispatcher` 立即将满足 **`PARALLEL_SAFE` + `ALLOW`** 的工具提前派发至 `toolExecutor()` 并发运行（`SEQUENTIAL`、`REQUIRE_APPROVAL` 与 `DENY` 工具 **绝不** 提前执行）。
- **零前置副作用保障**：在 `StepFinished` 之前，提前执行的进度事件先缓冲在内存中，且绝不写入 `SessionStore`；若流式响应报错、触发重试、被中止或收到 `steer()`，所有在途提前任务会立即取消并丢弃。
- **保序归集与细粒度观测**：`StepFinished` 后按原始 `toolCalls` 顺序与同批其他串行/审批工具无缝混合归集，并在 `AgentEvent.ToolCallFinished` 中准确上报 `approvalWaitMs`、`executionMs` 与 `eagerlyExecuted = true`。

---

## `ToolResult` 工厂方法与共享状态增量

`ToolResult` 封装返回给大模型的 `ContentBlock` 列表（支持 `TextBlock` 与多模态 `ImageBlock`）、可选的状态增量补丁与仅面向前端 UI 的 `details` 载荷：

| 工厂方法 | 返回用途 |
|---|---|
| `ToolResult.ok(String text)` | 返回单段文本结果（`isError = false`）。 |
| `ToolResult.ok(List<ContentBlock> content)` | 返回包含文本与图像的多模态结果。 |
| `ToolResult.ok(List<ContentBlock> content, Map<String, Object> details)` | 返回多模态结果并附带前端展示元数据 `details`。 |
| `ToolResult.okWithDetails(String text, Map<String, Object> details)` | 返回文本结果与 `details`（同时透传至 `AgentEvent.ToolCallFinished` 并持久化在 `Message.ToolMessage.metadata()` 的 `"toolDetails"` 下，供 `AgUiSessionProjector` 重建历史 UI 卡片，不计入模型提示词文本）。 |
| `ToolResult.okWithState(String text, String namespace, Map<String, Object> stateDelta)` | 在返回模型文本的同时，持久化一条 `StatePatchEntry` 并广播 `AgentEvent.StateDelta`。 |
| `ToolResult.error(String message)` / `error(String message, Map<String, Object> details)` | 返回标记为 `isError = true` 的错误结果（不会中断循环，由模型根据报错自主调整下一步）。 |

::: tip `stateDelta` 的 `null` 键删除语义
`ToolResult.okWithState(text, namespace, stateDelta)` 内部使用保序 `LinkedHashMap` 存储补丁并保留 `null` 值。在 `SessionProjector` 状态折叠与 AG-UI RFC 6902 映射中，某键值为 `null` 语义上等价于**删除该键**（`remove` 操作），切勿使用 `Map.copyOf(...)` 构造包含 `null` 值的补丁。
:::

```java
import java.util.LinkedHashMap;
import java.util.Map;

Map<String, Object> patch = new LinkedHashMap<>();
patch.put("cart", updatedCart);
patch.put("temporaryPromoBanner", null); // 从命名空间状态中删除该键
return ToolResult.okWithState("购物车已更新。", "storefront", patch);
```

---

## 流式进度上报与大输出溢写保护

- **实时进度（`ctx.emitProgress`）**：工具内部在长耗时步骤中调用 `context.emitProgress("已处理 60%...")`，运行时立即触发 `AgentEvent.ToolCallProgress`（在 AG-UI 中映射为 `openhusky:tool_progress` 自定义事件）。
- **大输出溢写保护（`OutputOffloadToolInterceptor`）**：防止单次工具返回数兆文本占用上下文窗口，同时完整保留非文本的 `ImageBlock` 与 `details` 字段：
  - `OutputOffloadToolInterceptor.inMemory(32_768)`：超过 32,768 字符时保留按比例截取的首尾内容（默认 `headRatio = 0.60`、`tailRatio = 0.20`），并在 `details` 中标注 `truncated=true` 与 `originalChars`。
  - `OutputOffloadToolInterceptor.spillingTo(Path.of("./offload"), 32_768)`：通过原子临时文件移动将完整原始输出落盘至 `<offloadDir>/<sessionId>/<toolCallId>.txt`，并将路径写入预览提示与 `details.offloadPath`，供后续需要时按片段读取。

---

## 强类型结构化输出（`promptStructured`）

当服务端流程或前端界面需要经 Schema 校验的确定性 Java 对象（`record`、POJO 或泛型集合）时，使用 `AgentSession.promptStructured(...)`：

```java
import com.fasterxml.jackson.core.type.TypeReference;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.StructuredOutputException;
import dev.openhusky.core.runtime.StructuredOutputOptions;
import dev.openhusky.core.runtime.StructuredRunResult;

import java.util.List;

public record TicketTriage(
        String category,
        String severity,
        double confidence,
        List<String> citedPolicies,
        boolean requiresSupervisor,
        String recommendedAction
) {}

StructuredOutputOptions options = StructuredOutputOptions.builder()
        .schemaName("ticket_triage")
        .schemaDescription("企业工单智能分诊结构化结果")
        .strict(true)
        .maxValidationRetries(2)
        .build();

try {
    StructuredRunResult<TicketTriage> result = session.promptStructured(
            "分诊工单 #884：企业客户在轮换证书后 SSO SAML 断言验证失败。",
            TicketTriage.class,
            options,
            null
    );
    TicketTriage triage = result.value();
    System.out.printf("严重等级=%s 置信度=%.2f 步数=%d%n",
            triage.severity(), triage.confidence(), result.stepsExecuted());
} catch (StructuredOutputException ex) {
    // 可通过 ex.rawText() 与 ex.runResult() 排查失败原因与消耗用量
    throw ex;
}

// 泛型集合同样支持 TypeReference<T>
StructuredRunResult<List<TicketTriage>> batchResult =
        session.promptStructured("批量分诊今日 3 笔高优工单", new TypeReference<>() {});
```

### 结构化输出执行机制

1. **Schema 推导与协议下发**：通过 `JsonSchemaGenerator.generate(targetType, options.strict())` 生成 JSON Schema，并构造 `ResponseFormat.jsonSchema(...)` 下发至底层驱动。对于仅支持 `json_object` 或不支持原生 Schema 的兼容方言（参见 `OpenAiCompat.StructuredOutputMode`），驱动会自动注入 Schema 提示约束兜底。
2. **多步工具调用兼容**：`promptStructured` 在运行前期允许 Agent 正常调用只读或业务工具收集上下文；当模型停止工具调用并输出最终文本时，`StructuredOutputCodec` 执行反序列化与严格校验。
3. **自动修复重试与异常语义**：若反序列化失败且未达到 `maxValidationRetries`（默认 `2` 次），`AgentLoop` 会以无工具模式向模型回传具体校验错误并要求仅输出合法 JSON；若重试耗尽或运行因预算/取消/异常提前终止，则抛出携带 `rawText()` 与 `runResult()` 的 `StructuredOutputException`。
