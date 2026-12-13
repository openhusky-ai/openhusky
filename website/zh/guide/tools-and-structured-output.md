# 工具与动态挂载

OpenHusky `0.7.2` 将工具视为强类型、Schema 严格校验、面向低延迟优化且内建持久契约的执行原语。你可以使用 `@Tool` 声明工具、通过 `ToolProvider` 按步动态解析可见工具、在流式期间提前并行执行只读工具（`eagerToolExecution`）、用 0-RTT 展示工具直接结束轮次（`endsTurnOnSuccess`）、通过 `promptStructured` 提取强类型 Java Record，并借助 `ToolContext.idempotencyKey()` 与 `ToolRecoveryPolicy` 保护写操作免受 `kill -9` 崩溃导致的重复副作用。

## 声明式 `@Tool` 与零依赖 Schema 校验

在任意普通 Java Bean 的 `public` 方法上标注 `@Tool` 与 `@ToolParam`，通过 `AgentRuntime.Builder#toolsFrom(...)` 即可在扫描期自动生成 JSON Schema 并完成预编译参数校验：

```java
import dev.openhusky.core.tool.Tool;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolParam;

import java.util.Optional;

public final class InventoryTools {

    @Tool(
        name = "search_catalog",
        description = "按类目与价格上限检索商品目录。",
        mode = ToolExecutionMode.PARALLEL_SAFE,
        readOnly = true,
        timeoutSeconds = 15
    )
    public String searchCatalog(
            ToolContext ctx,
            @ToolParam(name = "category", description = "商品类目", notBlank = true)
            String category,
            @ToolParam(name = "maxPrice", description = "最高美元价格", minimum = 1, maximum = 10000)
            double maxPrice,
            @ToolParam(name = "skuPrefix", pattern = "^[A-Z]{2,5}-", defaultValue = "HK-")
            String skuPrefix,
            Optional<Integer> limit
    ) {
        ctx.emitProgress("正在检索 " + category + "（<= $" + maxPrice + "）");
        return catalogService.search(ctx.principal().tenantId(), category, maxPrice, skuPrefix, limit.orElse(10));
    }
}
```

### 零依赖元数据识别与预编译校验

`JsonSchemaGenerator` 与 `OptionalAnnotationInspector` 通过反射安全识别以下标准注解与 Java 语言特性，**无需在编译期引入 Bean Validation 或 Swagger 依赖**：

- **`@ToolParam` 约束**：`required`、`defaultValue`、`pattern`（遵循 JSON Schema 非锚定搜索语义）、`minimum`、`maximum`、`minLength`、`maxLength`、`notBlank`。
- **Bean Validation（`jakarta.validation.constraints.*` / `javax.validation.constraints.*`）**：自动识别 `@NotNull`、`@NotBlank`、`@NotEmpty`、`@Size`、`@Min`、`@Max`、`@DecimalMin`、`@DecimalMax`、`@Pattern`。
- **Swagger / OpenAPI（`@Schema`）与 Jackson `@JsonProperty`**：自动读取属性名称与字段描述。
- **Java `record` 与 `sealed` 类型层次**：自动展开嵌套 Record 及 `sealed interface` / `sealed class` 的 `oneOf` 联合 Schema。

若模型传入非法参数，运行时会在调用 Java 方法**之前**拦截，并将精确校验错误作为结构化工具结果返回给模型以便下一步自纠。

## 类型安全上下文与状态：`ToolContext` & `ToolContextKey<T>`

工具方法可声明隐式 `ToolContext` 参数（不会暴露在发往 LLM 的 JSON Schema 中）以读取：

- `ctx.principal()` — 调用方身份（`tenantId`、`id`、`roles`）。
- `ctx.sessionId()`、`ctx.runId()`、`ctx.toolCallId()`、`ctx.idempotencyKey()` — 链路追踪与无冲突幂等键。
- `ctx.abortSignal()` — 用户中止或实时纠偏时的协作式取消信号。
- `ctx.emitProgress(String)` — 向 AG-UI / MCP 客户端实时推送 `AgentEvent.ToolCallProgress`。
- `ctx.state(namespace)` / `ctx.stateValue(namespace, key, type)` — 零额外查询读取当前分支投影出的 `BranchSnapshot` 状态。
- `ctx.get(key)` / `ctx.require(key)` / `ctx.getOrDefault(key, fallback)` — 通过 `ToolContextKey<T>` 类型安全读取 `RunOptions.Builder#toolAttribute(key, value)` 注入的运行期属性。

```java
public static final ToolContextKey<String> DEPLOY_REGION =
        ToolContextKey.of("deployRegion", String.class, "us-east-1");

// 调用方传入单次运行属性：
RunOptions opts = RunOptions.builder()
        .toolAttribute(DEPLOY_REGION, "eu-central-1")
        .build();

// 在工具方法或 ToolProvider 中类型安全读取：
String region = ctx.require(DEPLOY_REGION);
int planRevision = ctx.stateValue(PlanToolkit.STATE_NAMESPACE, "revision", Number.class)
        .map(Number::intValue)
        .orElse(0);
```

## 动态工具挂载：`ToolProvider` 与 `ResolvedToolCatalog`

当可用工具取决于租户套餐、当前流程阶段或实时刷新的 MCP Server 时，可在 `AgentRuntime` 注册一个或多个 `ToolProvider`：

```java
ToolProvider stageTools = (ToolResolutionContext ctx) -> {
    int rev = ctx.stateValue("plan", "revision", Number.class).map(Number::intValue).orElse(0);
    if (rev < 1) {
        return List.of();
    }
    return List.of(regionHealthCheckTool(ctx.require(DEPLOY_REGION)));
};

AgentRuntime runtime = AgentRuntime.builder()
        .llmClient(client)
        .model(model)
        .toolsFrom(new InventoryTools())
        .toolProvider(stageTools)
        .build();
```

在每个 LLM 步骤开始前，内核将静态工具、当前激活 `AgentProfile` 工具与 `ToolProvider` 结果冻结为不可变 `ResolvedToolCatalog`，提供三项保障：

1. **Prompt Cache 稳定前缀**：静态工具保持确定性排序在先，动态工具与 `RunOptions.extraTools()` 排在后方，最大化缓存命中率。
2. **Fail-Closed 重名保护**：动态工具禁止覆盖（Shadow）静态工具，跨来源同名工具冲突立即失败。
3. **只缩不扩过滤**：`RunOptions.toolFilter()` 仅允许在已解析目录上收窄可见工具集。

## 低延迟优化：流式提前执行与 0-RTT 展示工具

### 1. 流式提前执行（`eagerToolExecution(true)`）

在直连模式（`AgentSession.prompt()`）下开启 `.eagerToolExecution(true)` 后，一旦模型流式吐出完整工具调用的 `ToolCallEnd` 事件，且该工具同时满足 **`ToolExecutionMode.PARALLEL_SAFE`**、**`PermissionPolicy` 直接返回 `ALLOW`** 且**未被并行输入护栏门控阻塞**，内核便会立即在虚拟线程上启动工具 I/O，与模型后续 Token 生成重叠执行。

```java
AgentRuntime runtime = AgentRuntime.builder()
        .llmClient(client)
        .model(model)
        .eagerToolExecution(true)
        .toolsFrom(new InventoryTools())
        .build();
```

### 2. 0-RTT 展示工具（`endsTurnOnSuccess = true`）

在导购或看板场景中，调用 `show_product_cards` 向前端发射结构化 `StateDelta` 后通常无需再让模型多花一次往返去复述卡片内容。设置 `endsTurnOnSuccess = true` 后，只要批次内全部工具执行成功且均声明了该标记，运行时便直接优雅结束当前 Turn。

```java
@Tool(
    name = "show_product_cards",
    description = "直接在购物前端渲染交互式商品卡片。",
    mode = ToolExecutionMode.PARALLEL_SAFE,
    readOnly = true,
    endsTurnOnSuccess = true
)
public ToolResult showProductCards(ToolContext ctx, @ToolParam(name = "skus") List<String> skus) {
    return ToolResult.okWithState(
            "已展示 " + skus.size() + " 张商品卡片。",
            "ui",
            Map.of("cards", productRepo.findBySkus(skus))
    );
}
```

::: tip 保留 `null` 语义的状态补丁
`ToolResult.okWithState(text, namespace, patch)` 将 Map 中的 `null` 值视为**删除对应状态键**（底层使用 `Collections.unmodifiableMap(new LinkedHashMap<>(...))`，而非丢弃 null 的 `Map.copyOf`）。
:::

## 强类型结构化输出（`promptStructured`）

在直连模式下，当你需要 Agent 自由调用工具推理并在轮次结束时返回通过 JSON Schema 校验的 Java `record`、POJO 或泛型 `TypeReference<T>` 时，使用 `AgentSession#promptStructured(...)`：

```java
import dev.openhusky.core.runtime.StructuredOutputOptions;
import dev.openhusky.core.runtime.StructuredRunResult;

public record RefundDecision(
        boolean approved,
        String orderId,
        double amountUsd,
        String policyCitation
) {}

StructuredRunResult<RefundDecision> result = session.promptStructured(
        "评估订单 ORD-901 的退款资格并引用对应 SLA 条款。",
        RefundDecision.class,
        StructuredOutputOptions.builder()
                .schemaName("refund_decision")
                .strict(true)
                .maxValidationRetries(2)
                .build()
);

RefundDecision decision = result.value();
```

若模型输出 JSON 格式或约束校验失败，OpenHusky 会将精确的校验错误信息反馈给模型重试，最多达 `maxValidationRetries` 次，仍不通过则抛出 `StructuredOutputException`。

::: info 直连模式与持久模式差异说明
在 `DurableTurnRuntime`（`v1`）中，为保证每个阶段转换都具备跨 Pod 崩溃恢复的绝对确定性，`EagerToolDispatcher` 与 `submitStructured()` 暂不启用。所有 `@Tool` Bean、`ToolProvider`、`ToolContext` 与 `endsTurnOnSuccess` 在两种执行宿主下均可无缝运行。
:::

## 持久模式工具幂等与故障恢复（`ToolContext.idempotencyKey()` 与 `ToolRecoveryPolicy`）

运行在 `DurableTurnRuntime`（RFC-028/029）中时，OpenHusky 通过双重机制保护外部写操作免受网络重试与工作节点 `kill -9` 崩溃造成的重复副作用：

### 1. 步级唯一 69 字符 `ToolContext.idempotencyKey()`

每次 LLM 流式调用开始前，内核会预先分配好 `assistantMessageEntryId`。每个 `ToolContext` 按如下规范计算幂等键：

```text
"ohv1:" + lowerHex(SHA-256(utf8(sessionId + "\0" + logicalRunId + "\0" + assistantMessageEntryId + "\0" + toolCallId)))
```

在持久模式下，`logicalRunId == turnId` 与 `assistantMessageEntryId` 在所有崩溃恢复尝试中保持不变——因此同一批崩溃重放会生成完全一致的 69 字符 `ohv1:...` 幂等键，而后续新步骤即使模型复用了 `call_0` 也会得到全新键。只需将 `ctx.idempotencyKey()` 作为 `Idempotency-Key` 透传给下游支付、订单或工单系统即可实现端到端去重。

### 2. Fail-Closed 恢复策略（`ToolRecoveryPolicy`）

通过 `@Tool(recoveryPolicy = ...)`（或覆写 `AgentTool.recoveryPolicy()`）声明工具在执行中途崩溃时的恢复语义：

| `ToolRecoveryPolicy` | 默认适用工具 | 预写 `DISPATCHED` WAL？ | 执行中途崩溃恢复行为 |
| --- | --- | --- | --- |
| `AUTO_RETRY` | 受信任的 `readOnly = true` 只读工具 | 跳过（提交后仍会记忆化结果） | 健康节点接管租约后使用相同 `ToolInvocationId` 自动重跑。 |
| `SUSPEND_FOR_RECONCILIATION` | **所有非 `readOnly` 写工具（默认 Fail-Closed）** | **是**，调用前先持久化 | 日志行转入 `UNKNOWN`，整轮挂起为 `SUSPENDED_UNKNOWN_EFFECT` 等待人工核销对账。 |
| `FAIL_TO_MODEL` | 显式选择用于低风险写操作 | **是** | 日志行标记 `UNKNOWN`，并将结构化错误 `ToolResult` 交回模型决策。 |

```java
@Tool(
    name = "charge_card",
    description = "使用持久幂等键对客户银行卡发起单次扣款。",
    mode = ToolExecutionMode.SEQUENTIAL,
    readOnly = false,
    recoveryPolicy = { ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION }
)
public ToolResult chargeCard(
        ToolContext ctx,
        @ToolParam(name = "orderId", notBlank = true) String orderId,
        @ToolParam(name = "amountUsd", minimum = 1) double amountUsd
) {
    String receipt = paymentGateway.charge(orderId, amountUsd, ctx.idempotencyKey());
    return ToolResult.ok("{\"receipt\":\"" + receipt + "\"}");
}
```

## 下一步

- [人工审批与副作用对账](/zh/durable/interactions) — 了解运维人员如何查看 `UnknownEffectInfo` 并安全核销 `SUSPENDED_UNKNOWN_EFFECT` 轮次。
- [会话、状态树与控制面](/zh/guide/sessions-and-control) — 掌握树状会话、`steer`/`followUp`/`abort`、`SubagentTool` 与 `ScheduleDispatcher`。
- [产物、记忆与知识检索](/zh/guide/memory-and-knowledge) — 处理大输出溢出卸载与带引用 RAG 检索。
- [安全护栏、权限与配额](/zh/guide/security-and-multi-tenant) — 配置 Fail-Closed 权限、`ApprovalMode.SUSPEND` 与 `TurnReconciliationPolicy`。
