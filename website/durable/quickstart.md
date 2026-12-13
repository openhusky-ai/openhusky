# Durable Quickstart

Stand up a crash-resilient durable agent runtime in pure Java 17+ over plain JDBC (H2, PostgreSQL, or MySQL), submit an idempotent turn, approve a suspended write tool, and await completion—or enable the exact same stack in Spring Boot with `openhusky.durable.enabled=true`.

::: info Prerequisites
- **JDK 17 LTS or newer** (JDK 21+ automatically runs durable workers on native Virtual Threads via `HuskyExecutors`)
- **Maven 3.9+** or **Gradle 8+**
- A JDBC `DataSource` (H2 for local quickstart, PostgreSQL 13+ / MySQL 8+ for multi-pod production)
:::

## 1. Add Dependencies (`0.7.2`)

Import `openhusky-bom` (`0.7.2`), then add `openhusky-core`, `openhusky-cluster-jdbc`, and your JDBC driver:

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
    <!-- Choose your JDBC driver (H2 shown for local quickstart; PostgreSQL/MySQL for production) -->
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

## 2. End-to-End Pure Java Example (With Suspended HITL Approval)

This complete example creates a `JdbcCluster` over H2, wires `AgentRuntime` with `ApprovalMode.SUSPEND`, starts `DurableTurnRuntime`, submits an idempotent `TurnSubmission`, waits for `SUSPENDED_WAITING_APPROVAL`, approves the sensitive write tool, and awaits `COMPLETED`:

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
            description = "Issue a refund for an order (requires human approval).",
            readOnly = false
        )
        public Map<String, Object> issueRefund(
                ToolContext ctx,
                @ToolParam(name = "orderId", notBlank = true) String orderId
        ) {
            // Pass ctx.idempotencyKey() ("ohv1:<sha256>") to your payment gateway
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
                .schemaAutoInit(true) // Use Flyway/Liquibase V1-V5 and false in production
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

            // 1. Submit an idempotent durable turn
            TurnSubmission submission = TurnSubmission.builder("sess-order-901", "Please refund order ORD-901.")
                    .idempotencyKey("req-refund-901-v1")
                    .build();
            TurnRecord submitted = durable.submit(caller, submission);

            // 2. Poll until the turn suspends for human approval (lease & thread are released!)
            TurnRecord current = submitted;
            while (current.status() == TurnStatus.QUEUED || current.status() == TurnStatus.RUNNING) {
                Thread.sleep(50);
                current = durable.getTurn(caller, submitted.turnId()).orElseThrow();
            }

            if (current.status() == TurnStatus.SUSPENDED_WAITING_APPROVAL) {
                String approvalId = current.checkpoint().activeApprovalId();
                // 3. Approve from ANY pod in the cluster
                durable.resumeApproval(caller, current.turnId(), approvalId, ApprovalDecision.approveOnce());
            }

            // 4. Await terminal completion
            TurnRecord finished = durable.awaitCompletion(caller, submitted.turnId(), Duration.ofSeconds(30));
            System.out.println("Status: " + finished.status());
            System.out.println("Reply:  " + finished.finalOutputText());
        }
    }
}
```

::: tip Notice `JdbcCluster` Alignment
`JdbcCluster` automatically wires `JdbcSessionStore` with `.fencingGuard(leaseManager.fencingGuard())`, shares the same `SqlDialect` and `tablePrefix` across `turnStore()`, `toolExecutionJournal()`, `approvalStore()`, `leaseManager()`, and `controlPlane()`, and uses the authoritative database clock by default.
:::

## 3. Spring Boot Equivalent

With `openhusky-spring-boot-starter` (`0.7.2`), `openhusky-cluster-jdbc`, and a configured Spring `DataSource`, enabling `DurableTurnRuntime` takes just a few YAML lines—`OpenHuskyClusterAutoConfiguration` and `OpenHuskyDurableAutoConfiguration` wire all stores, lifecycle draining (`SmartLifecycle`), `DurableAgUiStreamBridge`, and `OtelDurableTurnObserver` automatically:

::: code-group

```yaml [application.yml]
openhusky:
  provider:
    type: openai
    api-key: ${OPENAI_API_KEY}
    model: gpt-4.1
  cluster:
    mode: jdbc
    schema-auto-init: false          # Use Flyway V1-V5 migrations in production
    approval-mode: SUSPEND
  durable:
    enabled: true
    worker-enabled: true             # Set false on API-only ingress pods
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

## Next Steps

- [Execution Model & Unified Loop](/durable/execution-model) — Understand `Session → Turn → Attempt → Step → JournalEntry` and the 11 continuation phases.
- [Queue, Steering & Turn Controls](/durable/turn-controls) — Learn strict per-session FIFO, `steerTurn`, `injectTurn`, `cancelTurn`, and retry budgets.
- [Multi-Pod Deployment & SPI](/durable/deployment) — Apply official `V1`–`V5` SQL migrations for PostgreSQL and MySQL or plug in custom SPI backends.
