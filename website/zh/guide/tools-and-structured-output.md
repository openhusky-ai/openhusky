# 工具与结构化输出

OpenHusky 将声明式 Java 21 `@Tool` 注解开发体验、虚拟线程并发执行、实时状态增量同步以及强类型 `promptStructured(...)` 结合在一起。

## 声明式 `@Tool` 与 `@ToolParam`

在任意普通 Java 类方法上添加注解，并通过 `AgentRuntime.Builder.toolsFrom(beans...)` 注册即可。`AnnotatedToolScanner` 会利用 JDK 21 反射自动生成 Jackson JSON Schema。

### 支持的参数类型与运行时自动注入

- **Schema 绑定参数**（`@ToolParam`）：基本类型及其包装类、`String`、`BigDecimal`、`Enum`、`List<T>` / `Set<T>` / 数组、`Map<String, V>`、`Optional<T>` 以及支持循环引用检测的嵌套 `record` 与 POJO。
- **运行时自动注入参数**（不会暴露给 LLM 的 JSON Schema）：
  - `ToolContext` — 上报执行进度（`ctx.emitProgress(...)`），读取 `ctx.sessionId()`、`ctx.toolCallId()` 与透传属性 `ctx.attributes()`。
  - `Principal` — 鉴权后的调用方身份（`id()`、`tenantId()`）。
  - `AbortSignal` — 用于耗时 I/O 操作的协作式取消令牌。

### 并发语义：`PARALLEL_SAFE` 与 `SEQUENTIAL`

通过 `@Tool(mode = ..., readOnly = ...)` 显式声明工具的并发与读写属性：

```java
public final class ShopTools {

    @Tool(
            name = "search_catalog",
            description = "按关键词、类目和最高预算检索商品。",
            mode = ToolExecutionMode.PARALLEL_SAFE,
            readOnly = true
    )
    public ToolResult searchCatalog(
            ToolContext ctx,
            @ToolParam(name = "query", required = false) Optional<String> query,
            @ToolParam(name = "maxPrice", required = false) Optional<Double> maxPrice
    ) {
        ctx.emitProgress("正在检索商品目录...");
        List<Product> hits = store.search(query.orElse(""), maxPrice.orElse(null));
        return ToolResult.ok(toJson(hits));
    }

    @Tool(
            name = "add_to_cart",
            description = "将指定 SKU 加入用户实时购物车。",
            mode = ToolExecutionMode.SEQUENTIAL,
            readOnly = false
    )
    public ToolResult addToCart(
            @ToolParam(name = "sku") String sku,
            @ToolParam(name = "quantity", required = false) Optional<Integer> quantity
    ) {
        CartState cart = store.addToCart(sku, quantity.orElse(1));
        return ToolResult.okWithState(
                "已将 " + sku + " 加入购物车。",
                "storefront",
                Map.of("cart", cart)
        );
    }
}
```

当模型在单步内同时发起多个 `PARALLEL_SAFE` 工具调用（例如同时调用 `search_catalog`、`get_product_reviews` 和 `check_inventory`）时，`AgentLoop` 会在 Java 21 虚拟线程上并发执行它们，并按确定性顺序汇总结果；而 `SEQUENTIAL` 工具则严格逐个串行执行。

## 实时共享状态同步（`ToolResult.okWithState`）

`ToolResult.okWithState(text, namespace, stateDelta)` 一次返回同时完成两件事：

1. 将 `text` 作为工具执行结果回传给大模型。
2. 向 `SessionStore` 追加一条 `StatePatchEntry` 并广播 `AgentEvent.StateDelta`（`openhusky-agui` 会自动将其映射为 `/<namespace>/*` 下的 AG-UI RFC 6902 `STATE_DELTA` 增量操作，`null` 值表示删除对应键）。

## 工具进度推送与大输出溢写保护

- 在工具内部调用 `ctx.emitProgress("...")` 会立即发出 `AgentEvent.ToolCallProgress`（在 AG-UI SSE 中映射为 `openhusky:tool_progress` 自定义事件）。
- 注册 `OutputOffloadToolInterceptor.inMemory(32_768)`（或磁盘溢写策略），可在工具返回超大文本时自动截断头尾并保留 `ImageBlock` 与 `details` 载荷，防止撑爆上下文窗口。

## 强类型结构化输出（`promptStructured`） <VersionBadge />

::: info 已在 `0.2.0` 发布
`session.promptStructured(...)` 已包含在 Maven Central 的 `dev.openhusky:openhusky-core:0.2.0` 中。
:::

当业务后端需要直接获取可反序列化、经 Schema 校验的 Java 对象（如商品对比矩阵或工单分诊结论）而非自由文本时，只需传入任意 Java `record`、POJO 或 Jackson `TypeReference<T>`：

```java
public record TicketTriage(
        String category,
        String severity,
        String sentiment,
        double confidence,
        List<String> citedPolicies,
        boolean requiresSupervisor,
        String recommendedAction
) {}

AgentSession session = runtime.openSession("triage-884", Principal.of("agent-1", "nimbus-cloud"));
StructuredRunResult<TicketTriage> result = session.promptStructured(
        "分诊工单 #884：企业客户在轮换证书后 SSO SAML 断言验证失败。",
        TicketTriage.class
);

TicketTriage triage = result.value();
System.out.println(triage.severity() + " -> " + triage.recommendedAction());
```

### 执行机制

1. 复用 OpenHusky 的循环引用安全生成器，从 `Class<T>` 或 `TypeReference<T>` 推导 JSON Schema。
2. 通过 `ResponseFormat.jsonSchema(...)` 约束模型输出（若网关不支持原生 Schema 约束则自动退化为结构化提示兜底）。
3. 自动校验并反序列化为 `T`；若校验失败，按 `StructuredOutputOptions.maxValidationRetries()` 自动发起自修复重试，最终失败时抛出携带原始文本与 `RunResult` 的 `StructuredOutputException`。
4. 返回 `StructuredRunResult<T>`，可直接读取 `.value()`、`.stepsExecuted()`、`.totalUsage()` 与完整 `.runResult()`。
