# RFC-033 可恢复交互与异步工具 — 接入与独立验收指南

本文档覆盖最小 Java / Spring 接入示例、V6 迁移、权限边界与 `@Tag("live")` 真实环境验收命令（对应 [RFC-033](../rfc/033-resumable-interactions-and-async-tools.md) §7–§8）。

## 1. Java 接入

原有同步工具和进程内异步工具不需要改动。只需问用户时，注册 `new AskUserTool()` 并启用交互。需要等待跨进程回调时，业务工具实现 `InteractionTool`，模型仍调用业务名称。下面的 `pickupClient` 是宿主已有的物流客户端，`submit` 须传递最后一个参数中的取消信号，并把幂等键、回调关联 ID 与载荷提交给服务。它只在收到明确受理确认时正常返回，超时或无法确认时抛出异常。下游按幂等键去重，保留期限须覆盖最长等待期和在途重试。

```java
var bookPickup = new InteractionTool() {
    public ToolSpec spec() {
        var schema = JsonNodeFactory.instance.objectNode().put("type", "object");
        schema.putObject("properties").putObject("orderId").put("type", "string");
        schema.putArray("required").add("orderId");
        return new ToolSpec("book_pickup", "为订单预约取件", schema);
    }
    public InteractionKind kind() { return InteractionKind.EXTERNAL; }
    public String adapterId() { return "pickup"; }
    public InteractionPlan prepare(ToolContext ctx, Map<String, Object> args) {
        var payload = JsonNodeFactory.instance.objectNode().put("orderId", (String) args.get("orderId"));
        return new InteractionPlan.ExternalJob(adapterId(), payload, Duration.ofMinutes(30));
    }
};
```

`prepare` 只构造计划。框架保存等待记录后才调用适配器。所有接入同一队列的节点使用相同的配置、鉴权规则与业务绑定。以下示例假定数据源已经迁移，`modelSpec`、`llmClient` 由宿主提供。

```java
var interactionConfig = InteractionConfig.builder()
        .enabled(true)
        .adapter("pickup", (request, signal) -> {
            pickupClient.submit(request.durableIdempotencyKey(), request.turnId(),
                    request.interactionId(), request.payload(), signal);
            return ExternalJobAdapter.DispatchOutcome.accepted();
        })
        .callbackPolicy((service, req) ->
                "pickup-svc".equals(service.id())
                        && "tenant-a".equals(service.tenantId())
                        && service.tenantId().equals(req.tenantId())
                        && "pickup".equals(req.adapterId()))
        .build();

var cluster = JdbcCluster.builder(dataSource).interactionsEnabled(true).build();
var runtime = AgentRuntime.builder()
        .infrastructure(cluster.durableInfrastructure())
        .model(modelSpec)
        .llmClient(llmClient)
        .approvalMode(ApprovalMode.SUSPEND)
        .permissionPolicy(PermissionPolicy.failClosed()
                .allow("ask_user")
                .requireApproval("book_pickup")
                .build())
        .interactionConfig(interactionConfig) // 仅在 AgentRuntime.Builder 注入，不进入 AgentDefinition
        .tool(new AskUserTool())
        .tool(bookPickup)
        .build();
var turns = DurableTurnRuntime.builder(runtime).build();
```

宿主以可信身份提取 `user` 和 `service`。从 `turns.pendingInteraction(user, turnId)` 取表单，调用 `turns.answer(user, turnId, interactionId, requestId, answerJson)` 回答。物流服务返回后，由宿主验证回调身份并调用 `turns.completeExternal(service, turnId, interactionId, requestId, ExternalJobResult.ok(receipt))`。重试必须复用原请求 ID 与内容。关闭应用时依次关闭 `turns`、`runtime` 和 `cluster`。

## 2. Spring Boot 配置开关（默认全部关闭）

```yaml
openhusky:
  durable:
    enabled: true
    interactions:
      enabled: true   # 默认 false；关闭时 V5 存储不访问 V6 表
  a2a:
    enabled: true
    durable-enabled: false  # 可选；开启前须执行 V6 迁移并提供 DurableTurnRuntime 与 SpringA2aPrincipalResolver
```

在已有 Durable Starter 应用中，可单独启用用户提问。业务派发需要在同一回调中再调用 `builder.interactionConfig(interactionConfig).tool(bookPickup)`，并按宿主权限策略显式授权或审批。

```java
@Bean
AgentRuntimeCustomizer questions() {
    return builder -> builder.tool(new AskUserTool());
}
```

多 Agent 场景请为每个 Agent 显式装配独立的 `DurableTurnRuntime`、独立 JDBC 表前缀、协议路由、适配器与授权策略。

## 3. V6 数据库迁移与回滚边界

脚本位置（不修改 V2/V5）：
- `cluster/openhusky-cluster-jdbc/src/main/resources/META-INF/openhusky/sql/postgresql/V6__openhusky_turn_interactions.sql`
- `cluster/openhusky-cluster-jdbc/src/main/resources/META-INF/openhusky/sql/mysql/V6__openhusky_turn_interactions.sql`
- `cluster/openhusky-cluster-jdbc/src/main/resources/META-INF/openhusky/sql/generic/V6__openhusky_turn_interactions.sql`

主要变更：
1. 新增 `openhusky_turn_interactions` 表，外键 `turn_id -> openhusky_turns(turn_id) ON DELETE CASCADE`。
2. 为 `openhusky_a2a_tasks` 增加可空列 `durable_incarnation VARCHAR(64)`（`NULL` 表示旧 Direct 任务）。

按相同数据库与表前缀部署时，先备份并评估 V6 加列和外键的锁表影响。先让所有节点以关闭配置升级，待旧 worker 全部退出，再为同一队列统一开启。单独初始化模块时，A2A Durable 还须启用 `JdbcA2aTaskStore.builder(ds).durableBindingEnabled(true)`。每个自动 worker 沿用既有 `reaperInterval`，默认 5 秒。只接收请求的节点使用 `workerEnabled(false)`。

回滚前提
- 先停止新交互入口，等待在途等待/发单/对账结束。
- 确认无 `SUSPENDED_WAITING_INTERACTION`、`WAITING` 日志、未决发单、未决对账或仍依赖 `durable_incarnation` 的 A2A 任务后方可降级。
- 禁止手工删除等待行解锁队头；保留 V6 表至审计期限结束。

## 4. 权限边界

- 匿名用户、跨用户、跨租户统一拒绝，AG-UI 交互路由将无权与不存在折叠为完全相同的 `404`。
- `POST /turns/{turnId}/interaction/answer` 先认证（401），再做 128 KiB 有界读取（413）及严格 JSON 解析（拒绝重复键与尾随内容，400）。
- 外部回调仅通过宿主 Java API `DurableTurnRuntime.completeExternal(...)` 进入，默认拒绝（`ExternalCallbackPolicy.denyAll()`）。
- A2A Durable 仅允许回答 `USER` 交互与审批，禁止提交外部结果或代操作员对账。

## 5. 独立验收入口（`@Tag("live")`）

### 5.1 真实 PostgreSQL / MySQL 跨 JVM 测试

请使用一次性独占的测试库。先设置 `PG_JAR` 和 `MYSQL_JAR` 为本地 JDBC 驱动的绝对路径，通过环境注入测试凭据。跨 JVM 对账测试使用独立表前缀，结束后随测试库销毁。

```bash
# PostgreSQL 示例
export OPENHUSKY_LIVE_JDBC_URL="jdbc:postgresql://127.0.0.1:5432/openhusky"
export OPENHUSKY_LIVE_JDBC_USER="openhusky"
export OPENHUSKY_LIVE_JDBC_PASSWORD="<password>"
./mvnw -B -ntp -Plive-tests -pl cluster/openhusky-cluster-jdbc -am \
  -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.test.additionalClasspath="$PG_JAR,$MYSQL_JAR" \
  -Dtest=InteractionCrossJvmLiveTest test

# MySQL 示例
export OPENHUSKY_LIVE_JDBC_URL="jdbc:mysql://127.0.0.1:3306/openhusky"
export OPENHUSKY_LIVE_JDBC_USER="openhusky"
export OPENHUSKY_LIVE_JDBC_PASSWORD="<password>"
./mvnw -B -ntp -Plive-tests -pl cluster/openhusky-cluster-jdbc -am \
  -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.test.additionalClasspath="$PG_JAR,$MYSQL_JAR" \
  -Dtest=InteractionCrossJvmLiveTest test
```

> 该测试使用本机回环模拟幂等 HTTP 预约服务（记录原始请求数 vs 实际幂等受理键数），并真正拉起独立子进程 JVM 作为 Node B 执行到期转 `UNCERTAIN -> UNKNOWN -> SUSPENDED_UNKNOWN_EFFECT -> 拒绝 ALLOW_RETRY -> SUPPLY_RESULT`。

### 5.2 强制退出与接管

在独占测试库上先执行 V1 至 V6。每种数据库分别使用上面的 JDBC 环境变量，设置 `REDIS_URL` 指向专用测试 Redis。确认是可丢弃的库后执行以下命令。该测试使用真实后台 worker、合成模型和本地适配器，强杀挂起后的 JVM，再从另一节点重复回答或提交回调。PG 通知场景仅适用于 PostgreSQL。

```bash
OPENHUSKY_ISOLATED_V6=true ./mvnw -B -ntp -Plive-tests -pl cluster/openhusky-cluster-redis -am \
  -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.test.additionalClasspath="$PG_JAR,$MYSQL_JAR" \
  -Dtest=InteractionFailoverLiveTest test
```

在同一独占库上运行 A2A 绑定与并发回填测试。下列命令也会使用独立前缀验证 32 条末次领取后的派发公平性和跨 JVM 对账。

```bash
OPENHUSKY_ISOLATED_V6=true ./mvnw -B -ntp -Plive-tests -pl cluster/openhusky-cluster-jdbc -am \
  -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.test.additionalClasspath="$PG_JAR,$MYSQL_JAR" \
  -Dtest=InteractionA2aLiveTest,InteractionCrossJvmLiveTest test
```

### 5.3 真实 LiteLLM 端到端链路测试

入口：`cluster/openhusky-cluster-jdbc/src/test/java/dev/openhusky/cluster/jdbc/live/InteractionLiteLlmLiveTest.java`

```bash
export LITELLM_BASE_URL="http://127.0.0.1:4000/v1"
export LITELLM_API_KEY="<key>"
export LITELLM_MODEL="gpt-4o-mini"
./mvnw -B -ntp -Plive-tests -pl cluster/openhusky-cluster-jdbc -am \
  -Dsurefire.failIfNoSpecifiedTests=false -Dtest=InteractionLiteLlmLiveTest test
```

覆盖“查单 -> 提问 -> 等待期间零推理请求 -> 用户答复 -> 审批 -> 异步预约 -> 回调 -> 总结”，仅使用合成数据。

## 6. 本次验收记录

2026-12-27，本地隔离环境。验证对象为基于 `a400afd1` 的 RFC-033 工作区。所有业务数据均为合成数据。数据库、模型与协议分组验证，未连接真实物流商或生产订单系统。

| 检查 | 结果与边界 |
|---|---|
| JDK 17.0.21.1、Temurin 21.0.13.1 | 两次全仓 `./mvnw -B -ntp clean verify` 各通过 1,606 项，失败、错误、跳过均为 0。补充动态工具撤权、文本清洗重放、HTTP 分块限流和已解决事件断言后，两个 JDK 分别重跑 core 与 AG-UI 定向用例 12 项，全通过。 |
| PostgreSQL 16.16、MySQL 8.4.13、Redis 7.4.12 | 三组 live 测试共通过 21 项，失败 0 项。MySQL 下唯一跳过的是 PostgreSQL 专用通知用例。按数据库分别执行 V1 至 V5，再执行 V6 迁移。 |
| 强制退出 | 7 个场景分别强制终止挂起后的子进程，独立运行时读取问题、重复回答或接收已受理任务的重复回调。原 toolCallId 保持不变。外部任务两库均只派发 1 次。 |
| 跨 JVM 对账与派发队列 | 每种库的本地幂等 HTTP 服务各收到 2 次同键请求，各受理 1 次。独立 JVM 处理不确定结果，拒绝 ALLOW_RETRY，接受 SUPPLY_RESULT 后重新领取。另有 32 条已用尽次数的任务，未挡住新任务，均能独立过期进入 UNCERTAIN。 |
| A2A 与并发 | 两个运行时共享 JDBC，首次任务提交后注入投影写入失败，重试沿用相同 ID。覆盖状态流、审批、回答、同租户越权和取消。每种库还验证同一回答重放、不同回答竞争、回答与取消或到期竞争。到期测试使用推进后的逻辑时钟。 |
| LiteLLM | `deepseek-v4-1-flash-1017` 实测两次，每次模型调用 4 次、查单 1 次，等待用户与等待回调时额外模型请求均为 0。经用户答复和审批后派发，最终答复包含回调生成的随机预约号。使用内存存储、合成订单、本地适配器和宿主回调，网关配置未修改。 |
| 空载开销 | 每库手动执行 3 次空维护，数据库查询日志各记录 6 次候选扫描和配套的 6 次取时。默认每 5 秒 1 轮，折算每个启用交互的空闲 worker 约 0.8 条查询/秒，未计其他后台任务和连接初始化。 |
| 回滚 | 在无在途任务及 A2A 绑定的样本库中运行 `a400afd1` 旧版 JdbcTurnStore，分别读回并清理 PostgreSQL 3 条、MySQL 2 条已完成任务。两库交互表均无孤立行。未执行生产降级。 |

一次本机强制退出实验中，从开始提交答案或回调到观察到任务终态的耗时如下。Redis 场景主动断开订阅连接，重连可能与提交同时发生。样本只用于验证能恢复，不代表生产延迟或不同通知通道的性能排序。

| 运行方式 | PostgreSQL | MySQL |
|---|---:|---:|
| 纯 JDBC 回答 | 459 ms | 267 ms |
| PG 通知回答 | 416 ms | 不适用 |
| Redis 订阅断线后回答 | 448 ms | 192 ms |
| 外部受理后回调 | 440 ms | 179 ms |

故障验证覆盖真实进程中止、订阅连接断开、数据库并发和投影失败。事务内部的每个写入点没有逐个进行真机断电，模型、数据库、A2A 和 HTTP 测试分别执行。适配器必须把幂等键传到下游，遵守超时与取消信号。没有幂等保证的业务不得启用自动重发。新状态会影响穷举枚举的 Java `switch`，升级时检查 `TurnStatus`、`JournalEntryStatus`、`InputGuardrail` 来源和协议状态映射。
