# 工具与动态挂载

工具（Tool）是 Agent 与业务系统交互的唯一桥梁。OpenHusky 提供零额外依赖的 `@Tool` / `@ToolParam` 声明式开发体验、预编译 JSON Schema 参数校验、按会话与租户动态裁剪的 `ToolProvider`、类型安全的上下文与状态读取，以及面向低延迟场景的流式提前执行与 0-RTT 展示工具。

## 声明式工具与零依赖 Schema 校验

在任意普通 Java Bean 的 `public` 方法上标注 `@Tool` 与 `@ToolParam`，通过 `runtime.toolsFrom(bean)` 即可自动扫描注册：

```java
import dev.openhusky.core.tool.Tool;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolParam;

public final class BillingTools {

    @Tool(
        name = "issue_credit",
        description = "为指定客户发放账单抵扣额度",
        readOnly = false,
        executionMode = ToolExecutionMode.SEQUENTIAL
    )
    public CreditReceipt issueCredit(
            ToolContext ctx, // 自动注入，不暴露给模型 Schema
            @ToolParam(description = "客户订单编号") String orderId,
            @ToolParam(description = "抵扣金额（美元）") double amountUsd,
            @ToolParam(description = "备注说明", required = false) String note
    ) {
        String tenantId = ctx.principal().tenantId();
        return billingService.credit(tenantId, orderId, amountUsd, note);
    }
}
```

### 零依赖元数据识别与预编译校验

`JsonSchemaGenerator` 在不引入任何第三方校验框架依赖的前提下，通过反射安全识别以下标准注解与 Java 语言特性，自动生成精确的 JSON Schema，并在运行期执行**预编译校验**（不合法的参数直接作为模型可自纠的错误返回，不触发业务方法）：

- **Java Records 与 `sealed interface`**：自动展开嵌套 Record 字段及 `sealed` 多态联合类型（`oneOf` / 判别字段）。
- **Jakarta / Javax Bean Validation**：当类路径存在 `@NotBlank`、`@NotEmpty`、`@Min`、`@Max`、`@Size`、`@Pattern`、`@Email`、`@DecimalMin`、`@DecimalMax` 时自动映射为 Schema 约束与运行期校验规则。
- **Swagger / OpenAPI 注解**：自动识别 `@Schema(description = ..., example = ..., defaultValue = ...)` 丰富字段说明。
- **可选参数与默认值**：支持 `@ToolParam(required = false, defaultValue = "...")` 与 `Optional<T>` 参数。

## 类型安全上下文与状态：`ToolContext` & `ToolContextKey<T>`

`ToolContext` 作为隐式参数注入工具方法（不会出现在 LLM 的工具 Schema 中），提供三类核心信息：

- **调用方身份**：`ctx.principal()`（`principalId`、`tenantId`、`roles`）与 `ctx.idempotencyKey()`（用于写操作幂等去重）。
- **类型安全属性**：使用 `ToolContextKey<T>` 替代裸 `Map<String, Object>` 字符串键，避免拼写错误与类型转换隐患。
- **只读会话状态**：使用 `ctx.state(namespace)` 或 `ctx.stateValue(namespace, key, Class)` 直接读取当前分支投影出的结构化状态，并通过 `ToolResult.withStateDelta(namespace, patch)` 写回增量补丁（`null` 值表示删除键）。

```java
import dev.openhusky.core.tool.ToolContextKey;

// 定义强类型上下文键（可带默认值）
public static final ToolContextKey<String> DEPLOY_REGION =
        ToolContextKey.of("deployRegion", String.class, "us-east-1");

// 运行时通过 RunOptions 传入
RunOptions options = RunOptions.builder()
        .toolAttribute(DEPLOY_REGION, "eu-central-1")
        .build();

// 在工具或 ToolProvider 中类型安全读取
String region = ctx.require(DEPLOY_REGION);
int planRevision = ctx.stateValue("plan", "revision", Number.class)
        .map(Number::intValue)
        .orElse(0);
```

## 动态工具挂载：`ToolProvider` 与 `ResolvedToolCatalog`

真实企业系统中，工具列表往往随租户套餐、用户角色、当前流程阶段或外部 MCP Server 状态动态变化。`ToolProvider` 允许在**每个 Agent Step 开始前**按当前 `ToolResolutionContext` 动态解析本步可见工具：

```java
import dev.openhusky.core.tool.ToolProvider;

ToolProvider dynamicTools = ctx -> {
    String region = ctx.require(DEPLOY_REGION);
    boolean isEnterprise = "enterprise".equals(ctx.principal().tenantId());
    if (!isEnterprise) {
        return List.of();
    }
    return List.of(createRegionFailoverTool(region));
};

AgentRuntime runtime = AgentRuntime.builder()
        .provider(provider)
        .model(model)
        .toolsFrom(new BaseTools())       // 静态工具
        .toolProvider(dynamicTools)       // 动态工具提供器
        .build();
```

内核在每一步开始时会冻结一份不可变的 `ResolvedToolCatalog`，提供三项关键保障：

1. **Prompt Cache 稳定前缀**：静态注册工具始终保持注册顺序排列在前，动态解析工具与 `RunOptions.extraTools()` 按字典序追加在后，最大限度保持前缀缓存命中率。
2. **Fail-Closed 重名保护**：动态工具绝对不能覆盖（Shadow）静态工具；若多个动态来源返回不同实例的同名工具，内核立即抛出异常拒绝执行。
3. **只缩不扩过滤**：`RunOptions.toolFilter()` 仅允许在已解析目录上进一步收窄工具集合。

## 结构化输出（Structured Output）

当你需要 Agent 在经历多步工具调用后最终输出严格符合 Java Record 结构的强类型对象时，使用 `session.promptStructured(...)`：

```java
import dev.openhusky.core.runtime.StructuredOutputOptions;
import dev.openhusky.core.runtime.StructuredRunResult;

public record OrderAuditReport(
        String orderId,
        String riskLevel,
        boolean refundRecommended,
        String summary
) {}

StructuredRunResult<OrderAuditReport> structured = session.promptStructured(
        "核查订单 ORD-901 的风险并给出审计结论",
        OrderAuditReport.class,
        StructuredOutputOptions.builder()
                .schemaName("order_audit_report")
                .strict(true)
                .maxValidationRetries(2)
                .build()
);

OrderAuditReport report = structured.data();
```

若模型返回的 JSON 未通过结构校验，运行时会自动将精确的校验错误反馈给模型进行自纠重试（默认最多 2 次），仍失败则抛出 `StructuredOutputException`。泛型集合可通过 Jackson `TypeReference<T>` 传入。

## 低延迟优化：流式提前执行与 0-RTT 展示工具

面向高并发导购、搜索问答等延迟敏感场景，OpenHusky 内置两项原生加速机制：

### 1. 流式提前执行（`eagerToolExecution(true)`）

常规 Agent 循环必须等整条 LLM 响应流结束后才开始执行工具调用。开启 `eagerToolExecution(true)` 后，一旦模型在流中吐出某个完整工具调用的 `ToolCallEnd` 事件，且该工具同时满足：

- `executionMode() == ToolExecutionMode.PARALLEL_SAFE`
- 当前 `PermissionPolicy` 直接返回 `ALLOW`（无需审批）
- 未被并行输入护栏门控阻塞

运行时会立即在虚拟线程上并发启动该工具，与模型后续 Token 生成重叠执行，显著压低端到端 TTFT 与总延迟。写操作工具应声明为 `ToolExecutionMode.SEQUENTIAL`，确保按序安全执行。

### 2. 0-RTT 展示工具（`endsTurnOnSuccess()`）

在电商导购或数据看板场景中，模型调用 `render_product_cards` 展示商品卡片后，往往不需要再额外发起一次 LLM 往返让模型把卡片内容复述一遍。

将展示型 `AgentTool` 的 `endsTurnOnSuccess()` 覆写为 `true`（或在 `@Tool` 中启用 `endsTurnOnSuccess = true`）：当该工具执行成功且同批次没有其他必须继续推理的工具时，运行时直接优雅结束本轮 Turn，省去一次完整的 LLM 往返耗时与 Token 开销。

## 下一步

- [会话、状态与唤醒](/zh/guide/sessions-and-control) — 探索事件溯源会话树、实时纠偏与异步唤醒机制
- [产物、记忆与检索](/zh/guide/memory-and-knowledge) — 处理超大工具输出溢出、跨会话记忆与带引用的 RAG
- [安全护栏与治理](/zh/guide/security-and-multi-tenant) — 配置 Fail-Closed 权限策略、挂起审批与输入/输出护栏
