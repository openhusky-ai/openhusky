# RFC-034 工具参数级权限与条件审批 — 接入与独立验收指南

本文档提供 [RFC-034](../rfc/034-tool-argument-policies-and-conditional-approval.md) 的最小接入示例、Profile/RunOptions 组合语义、审批与恢复边界、监控指标、回滚步骤以及 `@Tag("live")` 真实数据库验收命令。

## 1. Java 接入示例

```java
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.ApprovalMode;
import static dev.openhusky.core.policy.PermissionPolicy.Decision.ALLOW;
import static dev.openhusky.core.policy.PermissionPolicy.Decision.DENY;
import static dev.openhusky.core.policy.PermissionPolicy.Decision.REQUIRE_APPROVAL;

var policy = PermissionPolicy.failClosed()
        .allow("refund")
        .argumentPolicy("refund", "refund-v1", request -> {
            long cents = request.requireLong("amountInCents");
            if (cents <= 0 || cents > 1_000_000L) {
                return DENY;
            }
            return cents > 10_000L ? REQUIRE_APPROVAL : ALLOW;
        })
        .build();

var runtime = AgentRuntime.builder()
        .model(modelSpec)
        .llmClient(llmClient)
        .permissionPolicy(policy)
        .approvalMode(ApprovalMode.SUSPEND) // 或 BLOCKING + approvalHandler(...)
        .tool(refundTool)
        .build();
```

`AgentDefinition.Builder.permissionPolicy(policy)` 使用相同入口。`ToolArgumentPolicy` 必须线程安全、纯计算、无外部 I/O。

### 1.1 版本责任

- `ruleId` 是可披露的稳定规则版本号，限定 ASCII 字母、数字、`.`、`_`、`-`，长度 1–64。
- **规则语义或捕获配置变更必须升级 `ruleId`**，集群所有节点须保持配置一致。
- 策略指纹确定性纳入规则的 `(ruleId, pattern)` 有序编码，不序列化 lambda，不使用对象身份。无参数规则时指纹逐字节不变。
- 规则版本变化后，旧待审批请求无法跨版本消费，会以可重新发起的错误结束。

### 1.2 Profile 替换与 RunOptions 组合

- `AgentProfile.permissionPolicy(...)` 替换根/会话默认策略。为每个实际使用的 Profile 显式配置所需参数规则。
- `RunOptions.permissionPolicy(...)` 在存在 Active Profile 时通过 `PermissionPolicy.strictest(profilePolicy, runOverride)` 组合。无 Active Profile 时替换默认策略。
- `PermissionPolicy.strictest` 对含参数规则的两侧策略仅在同一对象实例时去重。不同实例即使指纹相同也会执行两侧规则并取最严格值（`DENY > REQUIRE_APPROVAL > ALLOW`）。
- Durable 跨节点仅持久化主体 ID 与租户 ID，不依赖 `attributes` 自动恢复。涉及角色/授权快照时，须在 `RunOptionsResolver` 等可信入口按原身份重载。

## 2. 审批范围与安全边界

- 命中参数规则的调用统一走**顺序路径**，禁用提前执行（eager）与并行预执行。
- 命中参数规则的所有需要审批的调用均按**一次审批**处理。`APPROVE_SESSION` 显式按本次批准处理，不读写按工具名的会话放行，不写入 `ApprovalGrantEntry`。
- 审批人可通过 `approveOnceWithModifiedArgs(...)` 显式修改整份参数。重判为 `DENY` 则阻断，`REQUIRE_APPROVAL` 可由当次明确批准满足。
- `ToolInterceptor` 链终点在写前日志和 RFC-033 `prepare` 前严格规范化并固定隔离快照与摘要（禁止 `{}` 回退）。已批准受控调用若变更工具、身份或参数即阻断。未批准调用若改参触发新审批即阻断，禁止链内嵌套审批。
- 目录过滤、`toolFilter`、BM25、原生加载仍仅做名称级判断，不使用虚构参数探测。合成 `search_tools` 命中审批时按拒绝处理。
- Direct 跨主体恢复受控待审批会在消费审批前拒绝，原用户仍可继续。
- 业务系统仍负责资源归属校验、事务内额度校验、沙箱隔离及工具内部产生的额外操作。

## 3. 监控与性能影响

- 未注册参数规则的工具保留原有纯名称快速路径，无额外序列化或指纹变化。
- 受控调用在审批前、拦截器链末端及恢复复核时会固定参数快照并计算摘要。规则可能多次运行，不能在规则内执行付款、扣减配额等副作用。
- 通过 `AgentRuntime.Builder.argumentPolicyObserver(...)` 可选观察决策、阶段、耗时与稳定原因。
- `openhusky-otel` 在 `OpenHuskyOtel.install(AgentRuntime.Builder, ...)` 自动注册以下指标。
  - `openhusky.policy.argument.decisions` (`{decision}`)
  - `openhusky.policy.argument.evaluation.duration` (`s`)
  - 枚举标签包括 `openhusky.policy.decision`、`openhusky.policy.stage`、`openhusky.policy.reason`（及可选 `gen_ai.agent.name`）。**禁止**将 `ruleId`、业务参数、身份、状态或异常正文作为指标维度。
- 客户端可从以下位置读取审批提示。
  - AG-UI `openhusky:approval_requested`、`ThreadStatus.PendingApprovalSummary` 与 `buildSuspendApprovePayload` 复用安全 `reason`（含稳定 `ruleId` 与一次性提示，不含业务参数与异常正文）。
  - A2A Durable 仅在已授权 Turn、`executionIncarnation`、`activeApprovalId` 且包含受控标记时，在现有 approval `DataPart` 中增加可选 `reason`，绝不暴露内部 `metadata`。

## 4. 发布与回滚步骤

1. 复用现有 `PendingApprovalEntry`、会话策略指纹、工具日志与交互表。
2. 先升级所有 worker 到支持 RFC-034 的版本，再统一启用新规则。禁止旧节点处理受控调用。
3. 变更规则或回滚时，先暂停相关提交，排空或取消在途受控待审批与等待任务，核对已发单外部结果后再变更/移除规则或回滚，防止旧策略授权重新生效。
4. 未注册任何参数规则时不影响既有部署行为。

## 5. 复现验收

### 5.1 离线回归

分别在 JDK 17 和 21 下运行。第一条命令覆盖全仓和架构守卫，第二条覆盖审批、故障恢复、提前执行和协议接线。

```bash
./mvnw -B -ntp clean verify
./mvnw -B -ntp -pl integrations/openhusky-spring-boot-starter -am \
  -Dtest='*ArgumentPolicy*,EagerToolExecutionTest,ResumableInteractionCoreTest,DurableTurnEngineFaultInjectionTest' \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

### 5.2 PostgreSQL 和 MySQL

使用隔离测试库。分别把 `OPENHUSKY_LIVE_JDBC_URL` 指向 PostgreSQL 或 MySQL，由运行环境注入 `OPENHUSKY_LIVE_JDBC_USER` 和 `OPENHUSKY_LIVE_JDBC_PASSWORD`。将 `PG_JAR` 和 `MYSQL_JAR` 指向本地 JDBC 驱动文件。默认使用随机表前缀，测试后销毁隔离库。这个测试会建表，不能指向业务库。

```bash
./mvnw -B -ntp -pl cluster/openhusky-cluster-jdbc -am -Plive-tests \
  -Dsurefire.failIfNoSpecifiedTests=false \
  -Dmaven.test.additionalClasspath="$PG_JAR,$MYSQL_JAR" \
  -Dtest=ArgumentPolicyCrossWorkerLiveTest test
```

检查 Surefire 报告中该类确实执行 1 项且跳过 0 项。缺少环境变量时，live 测试会跳过。

## 6. 2026-12-27 实测记录

| 验收项 | 结果 |
|---|---|
| OpenJDK 17.0.21.1 全仓 clean verify | 1,635 项通过，0 失败、错误或跳过 |
| Temurin 21.0.13.1 全仓 clean verify | 1,635 项通过，0 失败、错误或跳过 |
| 收紧重试测试等待条件后的定向回归 | JDK 17、21 各 87 项通过，0 跳过 |
| PostgreSQL 16，JDBC 42.7.5 | JDK 17，双 worker 实测 1 项通过，0 跳过 |
| MySQL 8.4，Connector/J 9.1.0 | JDK 17，双 worker 实测 1 项通过，0 跳过 |

- **退款边界**　独立脚本通过 AgentRuntime 在同一会话发起 11 次合成退款，触发 6 次人工审批处理器，最终执行 5 次。验证超限、浮点、整数溢出、审批改参、拦截器更换收款人和对象键顺序变化。
- **恢复与撤权**　两个独立运行时位于同一 JVM，共享实际 JDBC 库。A 挂起并受理会话批准，B 接手只执行一次，下一笔再次要求审批。首次外调前撤权时，HTTP 请求为 0。另一次由本地 HTTP 服务返回 503，等到实际重试到期，确认数据库中尝试次数为 1、撤权原因已写入、下次派发时间已清空。两次相同回调返回相同回执，原调用只写入一条拒绝披露结果。
- **回归修复**　拦截器替换成同名实现时禁止执行。恢复已派发的受控审批时禁止补写会话授权。读取问题和提交答案分别计入 INTERACTION_READ 和 INTERACTION_ANSWER。提前执行后、合并前收紧权限会丢弃旧结果。
- **范围**　使用可控的模型响应和本地 HTTP 服务，未调用真实支付系统或外部模型。进程故障通过执行日志和检查点注入，本轮没有执行跨主机断电演练。临时数据库容器及卷已销毁。
