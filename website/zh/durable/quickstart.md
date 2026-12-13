# 快速上手

在纯 Java 17+ 环境下通过普通 JDBC（H2、PostgreSQL 或 MySQL）快速启动具备崩溃恢复能力的持久执行运行时，体验幂等提交、写工具挂起审批与等待完成；你也可以在 Spring Boot 中通过 `openhusky.durable.enabled=true` 一键开启完全相同的能力栈。

::: info 前置条件
- **JDK 17 LTS 或更高版本**（JDK 21+ 自动通过 `HuskyExecutors` 在原生虚拟线程上运行 Worker）
- **Maven 3.9+** 或 **Gradle 8+**
- 一个 JDBC `DataSource`（本地快速验证可用 H2；多 Pod 生产环境推荐使用 PostgreSQL 13+ 或 MySQL 8+）
:::

## 1. 引入依赖（`0.7.2`）

引入 `openhusky-bom`（`0.7.2`），并添加 `openhusky-core`、`openhusky-cluster-jdbc` 与对应的 JDBC 驱动：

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
        <artifactId>openhusky-core</artifactId>
    </dependency>
    <dependency>
        <groupId>dev.openhusky</groupId>
        <artifactId>openhusky-cluster-jdbc</artifactId>
    </dependency>
    <!-- 按需选择 JDBC 驱动（此处以 H2 作为本地快速示例，生产请替换为 PostgreSQL 或 MySQL 驱动） -->
    <dependency>
        <groupId>com.h2database</groupId>
        <artifactId>h2</artifactId>
        <version>2.3.232</version>
    </dependency>
</dependencies>
```

```kotlin [Gradle (Kotlin DSL)]
dependencies {
    implementation(platform("dev.openhusky:openhusky-bom:0.7.2"))
    implementation("dev.openhusky:openhusky-core")
    implementation("dev.openhusky:openhusky-cluster-jdbc")
    runtimeOnly("com.h2database:h2:2.3.232")
}
```

:::

## 2. 端到端纯 Java 示例（含挂起人工审批）

下面这段完整示例基于 H2 组装 `JdbcCluster`，启用 `ApprovalMode.SUSPEND` 配置 `AgentRuntime` 并启动 `DurableTurnRuntime`，依次完成：幂等提交 `TurnSubmission`、观察 `SUSPENDED_WAITING_APPROVAL`、批准敏感写工具并等待 `COMPLETED`：

```java
import dev.openhusky.ai.catalog.ModelCatalog;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.transport.Providers;
import dev.openhusky.cluster.jdbc.JdbcCluster;
import dev.openhusky.core.durable.DurableTurnRuntime;
import dev.openhusky.core.durable.TurnRecord;
import dev.openhusky.core.durable.TurnStatus;
import dev.openhusky.core.durable.TurnSubmission;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.ApprovalMode;
import dev.openhusky.core.runtime.SessionAccessPolicy;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.Tool;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolParam;
import org.h2.jdbcx.JdbcDataSource;

import java.time.Duration;
import java.util.Map;

public final class DurableQuickstart {

    public static final class BillingTools {
        @Tool(
            name = "issue_refund",
            description = "为指定订单发起退款（需人工审批）。",
            readOnly = false
        )
        public Map<String, Object> issueRefund(
                ToolContext ctx,
                @ToolParam(name = "orderId", notBlank = true) String orderId
        ) {
            // 将 ctx.idempotencyKey()（"ohv1:<sha256>"）透传给下游支付网关作为幂等键
            return Map.of(
                "orderId", orderId,
                "refundRef", "RF-2026-001",
                "idempotencyKey", ctx.idempotencyKey()
            );
        }
    }

    public static void main(String[] args) throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:openhusky_durable;MODE=PostgreSQL;DB_CLOSE_DELAY=-1");

        LlmClient llmClient = LlmClient.of(
                Providers.openai(System.getenv("OPENAI_API_KEY")));
        ModelSpec model = ModelCatalog.defaults().find("gpt-4.1").orElseThrow();

        PermissionPolicy permissions = new PermissionPolicy.Builder()
                .requireApproval("issue_refund")
                .build();

        try (JdbcCluster cluster = JdbcCluster.builder(ds)
                .schemaAutoInit(true) // 生产环境请设为 false，并通过 Flyway/Liquibase 执行 V1-V5 迁移脚本
                .build();
             AgentRuntime agentRuntime = AgentRuntime.builder()
                     .instanceId("pod-1")
                     .llmClient(llmClient)
                     .model(model)
                     .sessionStore(cluster.sessionStore())
                     .leaseManager(cluster.leaseManager())
                     .controlPlane(cluster.controlPlane())
                     .turnStore(cluster.turnStore())
                     .toolExecutionJournal(cluster.toolExecutionJournal())
                     .approvalStore(cluster.approvalStore())
                     .sessionAccessPolicy(SessionAccessPolicy.TENANT_ISOLATED)
                     .permissionPolicy(permissions)
                     .approvalMode(ApprovalMode.SUSPEND)
                     .toolsFrom(new BillingTools())
                     .build();
             DurableTurnRuntime durable = DurableTurnRuntime.builder(agentRuntime)
                     .instanceId("pod-1")
                     .pollInterval(Duration.ofMillis(50))
                     .leaseTtl(Duration.ofSeconds(30))
                     .autoStart(true)
                     .build()) {

            Principal caller = Principal.of("alice", "acme");

            // 1. 提交幂等持久轮次
            TurnSubmission submission = TurnSubmission.builder("sess-order-901", "请为订单 ORD-901 办理退款。")
                    .idempotencyKey("req-refund-901-v1")
                    .build();
            TurnRecord submitted = durable.submit(caller, submission);

            // 2. 观察状态直到因需要人工审批而挂起（此时租约与虚拟线程已释放！）
            TurnRecord current = submitted;
            while (current.status() == TurnStatus.QUEUED || current.status() == TurnStatus.RUNNING) {
                Thread.sleep(50);
                current = durable.getTurn(caller, submitted.turnId()).orElseThrow();
            }

            if (current.status() == TurnStatus.SUSPENDED_WAITING_APPROVAL) {
                String approvalId = current.checkpoint().activeApprovalId();
                // 3. 集群中任意 Pod 均可接收审批并恢复排队
                durable.resumeApproval(caller, current.turnId(), approvalId, ApprovalDecision.approveOnce());
            }

            // 4. 等待终态完成
            TurnRecord finished = durable.awaitCompletion(caller, submitted.turnId(), Duration.ofSeconds(30));
            System.out.println("Status: " + finished.status());
            System.out.println("Reply:  " + finished.finalOutputText());
        }
    }
}
```

::: tip `JdbcCluster` 的自动对齐机制
`JdbcCluster` 会自动将 `leaseManager.fencingGuard()` 注入 `JdbcSessionStore`，在 `turnStore()`、`toolExecutionJournal()`、`approvalStore()`、`leaseManager()` 与 `controlPlane()` 之间保持数据库方言与表前缀完全一致，并默认使用权威数据库服务器时钟。
:::

## 3. Spring Boot 自动装配等效写法

当引入 `openhusky-spring-boot-starter`（`0.7.2`）、`openhusky-cluster-jdbc` 并配置好 Spring `DataSource` 后，只需几行 YAML 配置即可开启 `DurableTurnRuntime`。`OpenHuskyClusterAutoConfiguration` 与 `OpenHuskyDurableAutoConfiguration` 会自动装配全部持久化存储、`SmartLifecycle` 优雅排空、`DurableAgUiStreamBridge` 与 `OtelDurableTurnObserver`：

::: code-group

```yaml [application.yml]
openhusky:
  provider:
    type: openai
    api-key: ${OPENAI_API_KEY}
    model: gpt-4.1
  cluster:
    mode: jdbc
    schema-auto-init: false          # 生产环境使用 Flyway V1-V5 脚本
    approval-mode: SUSPEND
  durable:
    enabled: true
    worker-enabled: true             # 仅接收入口流量的 API Pod 可设为 false
    max-concurrent-turns: 16
    poll-interval: 100ms
    graceful-shutdown-timeout: 15s
  permissions:
    mode: FAIL_CLOSED
    require-approval:
      - issue_refund
```

```java [OrderTurnController.java]
import dev.openhusky.core.durable.DurableTurnRuntime;
import dev.openhusky.core.durable.TurnRecord;
import dev.openhusky.core.durable.TurnSubmission;
import dev.openhusky.core.tool.Principal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class OrderTurnController {

    private final DurableTurnRuntime durableTurnRuntime;

    public OrderTurnController(DurableTurnRuntime durableTurnRuntime) {
        this.durableTurnRuntime = durableTurnRuntime;
    }

    @PostMapping("/api/turns")
    public TurnRecord submit(@RequestParam String sessionId, @RequestParam String prompt) {
        Principal caller = Principal.of("alice", "acme");
        return durableTurnRuntime.submit(caller, TurnSubmission.text(sessionId, prompt));
    }
}
```

:::

## 下一步

- [执行模型与统一循环](/zh/durable/execution-model) — 深入理解五层实体层级、`TurnStatus` 与 11 阶段续跑状态机。
- [队列、纠偏与轮次控制](/zh/durable/turn-controls) — 掌握按会话严格 FIFO、`steerTurn`、`injectTurn`、`cancelTurn` 与退避预算。
- [多节点部署与 SPI](/zh/durable/deployment) — 了解 PostgreSQL / MySQL 的 `V1`–`V5` 迁移、时钟校验与自定义 SPI 扩展。
