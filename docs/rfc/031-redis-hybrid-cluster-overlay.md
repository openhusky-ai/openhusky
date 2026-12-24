# RFC-031: PostgreSQL / MySQL 与 Redis 混合集群加速

- **状态**　已实现，尚未发布。§3.3.1 定时任务扩展的独立验收见 §6.2。基线为 RFC-030（`23c397e9`），目标版本候选为 `0.8.0` / `0.9.0`。
- **依赖**　[RFC-014 分布式运行时](014-distributed-stateless-runtime.md)、[RFC-022 租户配额](022-guardrails-and-tenant-quotas.md)、[RFC-028 Durable Turn](028-lightweight-durable-turn-runtime.md)、[RFC-030 唤醒与 JDBC 降压](030-durable-wakeup-seam-and-jdbc-polling-optimization.md)。
- **适用范围**　已有 JDBC 集群，压测显示大量并发 SSE、频繁跨 Pod 通知或租户配额共享成为瓶颈。小规模部署可以继续用 RFC-030。默认关闭 Redis，保留纯 JDBC 路径。

## 1. 解决什么问题

RFC-030 已经合并文本、批量查流、降低空闲轮询频率。但每次落流仍需要数据库事务，每个有订阅的 Pod 仍需周期性查流。MySQL 集群也需要低延迟通知，单进程配额无法限制多个副本的总并发。

| 路径 | Redis 承担的工作 | 正确性依据与故障边界 |
|---|---|---|
| AG-UI 事件流 | Streams 保留有限回放历史，Pub/Sub 提醒读取 | Session 与 Turn 留在 JDBC。日志丢失时只能恢复已提交的会话快照，不能还原每一帧 |
| 控制指令 | 通知目标 Session 所在的 Pod | 先提交 JDBC 命令，再发通知。健康时也低频补查 |
| Durable Turn 唤醒 | 通知 Worker 领任务，唤醒等待结果的调用方 | 仍通过 TurnStore 领取、校验所有权和确认终态，沿用 RFC-030 退避轮询 |
| 定时任务 | 提醒调度器重算最近可领取时间，也可使用 PostgreSQL 通知 | JDBC 决定到期、租约和领取权。丢通知由定时复查发现 |
| 租户配额 | 多 Pod 共享并发租约、RPM、TPM、日费用计数 | Redis 是共享计数的唯一在线存储。独立续租，默认故障拒绝；不作为结算账本 |

Session、执行租约、Turn、Checkpoint、工具日志、审批、调度、后台任务、产物和记忆继续使用原有存储。Redis 事件写入不得改变 Turn 的业务结果。配额拒绝可以阻止新的执行。Redis 与 JDBC 之间没有分布式事务。

### 1.1 纯 Java 接入

下例使用已配置的数据源、AgentDefinition 和 LlmClient，假定已引入 JDBC、AG-UI 和 Redis 三个适配器。已按 §3.4 完成共享配额初始化。组合 JDBC 与 Redis 的入口是 `dev.openhusky.cluster.redis.jdbc.JdbcRedisOverlay.wrap`。先注册事件桥接器再启动 Worker，关闭时先停止接入并排空 Worker。

```java
try (JdbcCluster jdbc = JdbcCluster.builder(dataSource).build();
     RedisClusterOverlay overlay = JdbcRedisOverlay.wrap(jdbc, RedisClientConfig.uri("redis://localhost:6379"))
             .keyPrefix("billing-prod:")
             .quotaLimits(InMemoryTenantQuotaPolicy.TenantLimits.builder()
                     .maxConcurrentRuns(50).requestsPerMinute(300)
                     .tokensPerMinute(500_000).maxDailyCostUsd(200.0).build())
             .build();
     AgentRuntime runtime = AgentRuntime.builder(billingAgent)
             .llmClient(llmClient).infrastructure(overlay.durableInfrastructure())
             .quotaPolicy(overlay.quotaPolicy()).approvalMode(ApprovalMode.SUSPEND).build();
     DurableTurnRuntime worker = DurableTurnRuntime.builder(runtime)
             .autoStart(false).maxPollInterval(Duration.ofSeconds(5)).build();
     RedisEventStreamLog log = RedisEventStreamLog.from(overlay);
     AgUiRunner agui = AgUiRunner.builder(runtime).durableTurnRuntime(worker).eventStreamLog(log).build()) {
    try {
        worker.start();
        serveUntilStopped(agui); // 宿主提供，返回前停止接收新请求
    } finally {
        worker.shutdownGracefully(Duration.ofSeconds(30));
    }
}
```

### 1.2 Spring Boot 接入

在已有 JDBC Durable 配置上新增 `dev.openhusky:openhusky-cluster-redis`。以下示例使用独立 Redis，生产环境通过外部配置提供连接参数。下例开启配额，须先按 §3.4 预置配额标记。启用前确认所有写入端、消费端和 API 使用同一配置。

```yaml
openhusky:
  cluster:
    mode: jdbc
    redis:
      enabled: true
      uri: ${OPENHUSKY_REDIS_URI}
      key-prefix: "billing-prod:"
      quota:
        enabled: true
        max-concurrent-runs: 50
        requests-per-minute: 300
        tokens-per-minute: 500000
        max-daily-cost-usd: 200.0
  durable:
    enabled: true
    max-poll-interval: 5s
```

## 2. 模块边界和连接

### 2.1 依赖与兼容性

- 新增 `cluster/openhusky-cluster-redis`，加入根 POM 和 BOM（22 个 Reactor 模块、19 个发布制品）。模块锁定 `redis.clients:jedis:5.2.0`。运行目标 Redis 7+。
- Redis 模块只硬依赖 Core 和 Jedis 及必要传递依赖。`openhusky-cluster-jdbc` 和 `openhusky-agui` 均为 optional，仅 `.redis.jdbc`、`.redis.agui` 子包分别引用。禁止 Spring、Servlet、Reactor、Netty、Lettuce、Redisson、JPA、TTL 和直接 JDBC。所有异步执行通过 `HuskyExecutors`，不在 synchronized 内做阻塞 I/O。
- Starter 可选依赖新增模块。AI、Session 沿用基线接口，不改 V1–V5 表结构。§3.3.1 允许兼容扩展 Core 调度接口和 JDBC 适配器，Core 不引用 JDBC、PG、Redis 或 Spring。**允许修改 AG-UI 的回放和终态协调**，见 §3.1。新增接口方法须有兼容默认实现，原有内存和 JDBC 实现的行为必须通过回归。
- AG-UI 协议模块只认识通用事件日志能力，不引入 Redis 类型。更新模块架构守卫、发布清单、README 和配置元数据。接入及运维步骤见[模块说明](../../cluster/openhusky-cluster-redis/README.md)。

### 2.2 连接、所有权和隔离

| 配置模式 | 命令客户端 | 订阅与切换 |
|---|---|---|
| standalone | 自建或借用 `JedisPool` | 单独建立长连接 |
| sentinel | `JedisSentinelPool`，需要 master 名称和 Sentinel 地址 | 发现当前主节点，切主后重建订阅并补查 |
| cluster | `JedisCluster`，需要种子节点；按 Key 路由并处理 MOVED/ASK | 使用普通集群 Pub/Sub，选择可达节点建立专用连接，故障后换节点重新订阅 |

`RedisConnectionProvider` 区分命令客户端和独立订阅连接工厂。借用普通池仅适用于 standalone，仍须提供与池匹配的订阅连接配置或工厂。不能从外部池永久借走一个名额，也不能悄悄连到默认地址。连接、借用等待、读写、重试均有上限。[Jedis 5.2 的 ClusterCommandExecutor](https://github.com/redis/jedis/blob/v5.2.0/src/main/java/redis/clients/jedis/executors/ClusterCommandExecutor.java#L82-L127) 可在连接异常时重试。写脚本必须禁用结果未知时的透明重放，或在脚本内用相同操作标识去重。仅对明确未执行的 MOVED、ASK、NOSCRIPT 做有界重定向或按节点重载；无法判断结果时按含糊写入处理。真实联调须在服务端执行后、客户端收到应答前断开连接。

每个 overlay 共享一个 `RedisPubSubHub`。按频道引用计数，首订阅等待 ACK 后补读，末订阅才退订。断线按 100ms 至 2s 带抖动退避，恢复全部活跃频道并逐批补查后才恢复健康。监听线程只解析并投递有界通知，回调可能访问数据库，不能在该线程执行。同一订阅的补读串行，队列满合并为一次补查。超时或订阅不完整进入降级。各功能关闭时释放订阅，自建资源由创建方关闭，外部基础设施与借用池仍归调用方。

### 2.3 Key、分槽与生命周期

前缀 `P` 在环境、应用和数据源之间唯一，禁止花括号。Java 与 Starter 显式配置相同前缀，默认 `openhusky:` 只适合独占命名空间。ID 使用 UTF-8 的无填充 Base64URL 编码，空 ID 不合法。下表 `R`、`S`、`T` 分别为编码后的 runId、sessionId 和归一化 tenantId。tenantId 为 null 或空白时使用 default，其余 trim，与 RFC-022 一致。频道也使用前缀，不能依赖 Redis DB 编号隔离。

流按固定 256 桶分布，`B = CRC32(UTF8(runId)) % 256`，十进制无前导零。每个桶有自己的活跃索引。这样终态和清理可以在同一个 [Redis Cluster 哈希槽](https://redis.io/docs/latest/operate/oss_and_stack/reference/cluster-spec/)内更新流与索引。桶数与编码属于持久化格式，改变须切换命名空间。

| Key 或频道 | 内容 |
|---|---|
| `Pstream:{bB}:R:meta` | Hash，含 session、incarnation、writer_gen、attempt_gen、flushed_gen、last_seq、trimmed_seq、is_terminal、terminal_at_ms、updated_at_ms、open_spans_json |
| `Pstream:{bB}:R:events` | Stream，ID 为 `<seq>-0`，保存事件类型和 JSON。与 meta 同生命周期 |
| `Pstream:{bB}:active_index` | 本桶 ZSET，成员 R，分数为最后更新时间。新建与更新写入，终态与清理移除 |
| `Pthread:{sS}:active_run` | 独立提示，值含 runId 和 incarnation，单 Key 比较后删除。读时复核流身份及活跃状态，Durable 以 TurnStore 为准 |
| `Pch:stream:R`、`Pch:ctrl:S`、`Pch:turn:work`、`Pch:turn:term:R` | 只发送唤醒信号或带流身份的最新序号和终态位，频道内不发正文 |
| `Pch:schedule:changed` | 每个部署前缀一个频道，仅提示重新检查，无任务 ID、租户或正文 |
| `Pquota:{tT}:main`、`:sub` | 租约 ZSET，成员 leaseId，分数为到期毫秒 |
| `Pquota:{tT}:rpm`、`:tpm` | 60s 滑窗 ZSET，分数为发生毫秒，成员使用唯一请求 ID，TPM 附实际 token 数，TTL 120s |
| `Pquota:{tT}:cost:YYYY-MM-DD` | 整数微美元，按配置时区划日，TTL 48h |
| `Pquota:{tT}:usage_seen` | ZSET，实际调用 ID → 记账毫秒。48h 去重窗口和空闲 TTL |
| `Pquota:ready` | 独立 String，运维预置版本 `1`，无 TTL。准入时单独读取，不放入租户脚本 |

示例桶 7 的三个 Key 为 `openhusky:stream:{b7}:R:meta`、`openhusky:stream:{b7}:R:events`、`openhusky:stream:{b7}:active_index`。所有脚本显式传入同槽 KEYS，不跨桶操作。跨槽批查按桶拆分，会话活跃 Run 提示独立更新，不能用于授权或写入判定。

## 3. 运行契约

### 3.1 AG-UI 事件流

`RedisEventStreamLog` 实现 [EventStreamLog](../../protocols/openhusky-agui/src/main/java/dev/openhusky/agui/EventStreamLog.java)，保留 RFC-030 的默认 30ms 合并和提交前刷写。Redis 是有限事件历史，业务成功和流完整性分开判断。

#### 3.1.1 写入、交接与清理

`EventStreamLog` 提供默认方法 `Optional<DurableStreamAccess> durableStreamAccess()`，默认返回空。原 JDBC、内存日志继续走原有绑定及修复流程。Redis 实现返回该能力，Bridge 和 Runner 按下表调用。所有操作均携带 runId、sessionId 和 incarnation。

| 入口 | 允许的操作 |
|---|---|
| `DurableAgUiStreamBridge.onTurnSubmitted` | 从 TurnStore 重读同一实例，仅 `isGenuinelyUnstarted()` 时可 `initializeIfAbsent`。幂等重提已执行任务只能 `attachExisting` |
| `onTurnAttemptStarted` | 重读确认 RUNNING 且完整 ownership 匹配。仅第 1 代首次执行允许初始化并取得写权，后续执行调用 `claimExistingWriter`。在同一脚本登记本次执行代 |
| `AgUiRunner.reconcileDurableStream`、读取触发的 `registerCurrentTurn`、`finishTerminalStream` | 只能 `attachExisting` 或 `claimExistingWriter`，即使收口使用的写代为 1 也禁止初始化。收口接管不登记新的执行代 |
| `onBeforeTurnOutcomeCommit` | 刷写成功后调用 `confirmFlushed`，仅更新同一执行代的已有流 |

1. 新 Direct Run 在绑定时初始化。Durable 初始化幂等，不能覆盖其他实例或重置已有流。所有仅访问已有流的操作在 Lua 内同时检查存在性和身份。缺失返回独立结果 `MISSING`，停止本次流写入或收口，记录指标，读取端按 §3.1.2 处理。不得进入 `bindStream` 的冲突重试、误报失锁或创建空历史。旧实例延迟请求不能覆盖新实例。
2. `claimExistingWriter` 原子核对 session、incarnation、generation 和终态。低代拒绝，同代幂等，高代接管，返回已提交的 lastSeq、openSpans 和 terminal。旧 claimWriterGeneration 重载也不得隐式建流。所有写操作都在脚本内核对身份。Direct 带 expectedThreadId 的 append 和 markTerminal 必须在同一脚本内完成归属检查与写入。普通 append 和 markTerminal 不能绕过 Durable 写入权限。失锁抛 `StaleStreamWriteException`，归属冲突拒绝访问。
3. `appendFenced` 先校验类型、序号、元数据与流尾，再用下一序号 XADD，精确 XTRIM MINID，更新 last_seq、trimmed_seq、时间、非空 openSpans 和桶索引，成功才返回 seq。默认保留最近 2000 帧。Lua 运行错误不能假设自动回滚，序号不一致按历史损坏处理。结果未知不重发文本，按 RFC-030 标记不完整。
4. 明确实现 `loadOpenSpans`、带 incarnation 的 `updateOpenSpans` 和旧重载。后者核对写代并保留已提交的开放 span 与粘性的 `streamIncomplete`。保留旧 JSON 兼容性。写代撤销用比较后递增。交接、审批恢复和远端收口都继承损坏标记。按 RFC-030 幂等补齐缺失的 CUSTOM 和 RUN_ERROR，禁止在不完整流之后追加成功。
5. `markTerminalFenced` 比较写代、封闭流、清空 openSpans，meta 和 events 同时设定终态保留期（默认 30m），移除桶索引。仅在提交之后通知。重复终态操作不能追加帧。按 incarnation 清理时在同一脚本比较后删 meta、events 和索引。
6. **Durable 非终态流不设固定过期时间**，包括等待审批、未知副作用、重排和恢复。24h 只是清理候选年龄。

`RedisEventStreamLog` 自行用 `HuskyExecutors` 调度清理，默认每 5min 轮转各桶，分批扫描，每页至多 200 条，保存进度以绕过受保护的老记录。关闭日志时停止调度。纯 Java 从 overlay 取得 TurnStore 和 SessionLeaseManager，Spring 经 ObjectProvider 延迟解析，单例初始化完成后启动。清理器不调用 Bridge 或 Runner。

- Durable 先查 TurnStore。同一实例未终态一律保留。业务已终态而流未封闭，仅在 completedAt 加终态保留期已过后才可清理。确认 Turn 已删除或换代时可清理旧实例。
- Direct 仅在闲置超期且 `SessionLeaseManager.isLeased(sessionId)` 为假时清理。缺少相应依赖、查询失败或归属不明均跳过。
- 删除脚本复核身份、更新时间和状态。孤立索引须再次确认 meta 缺失才移除。监控积压、字节数和最老等待时长，单流帧数上限不能限制集群总内存。

**部分写入也可能丢失。** 例如 Redis 仅保留了前几帧，随后 Worker 写入和损坏标记均失败，JDBC 却成功提交了结果。不能只靠日志是否存在判断成功。Redis 的可选能力在执行开始时记录实际 attempt_gen，在 `onBeforeTurnOutcomeCommit` 确认全部帧已刷出后按身份和写代记录 flushed_gen。写代接管只推进 writer_gen，不能充当新执行或刷写证明。新 attempt 接手时若上一代未确认或跳过了执行代，保留 streamIncomplete。对已执行的终态，若这两个字段不等于 JDBC 最终 executionGeneration，或已有损坏标记，即使最后几帧尚存也不得补写成功。已有可验证的终态按幂等规则读取。未经执行即取消按实际取消状态处理。验收覆盖 Redis 间歇故障后 API Pod 先于 Worker 收口。

#### 3.1.2 丢失历史与断线回放

[RFC-030 的回放流程](../../protocols/openhusky-agui/src/main/java/dev/openhusky/agui/AgUiRunStreamTailer.java) 会先协调终态再判断游标。用 JDBC 保存正文、切换空日志模拟丢失后，游标 0 只收到 RUN_FINISHED，1 收不到事件，3 才收到快照。必须在任何可能创建日志的协调之前判断历史是否存在。

- 在 `DurableStreamAccess` 中提供 `inspectReplay` 回放检查，旧实现沿用既有流程。Redis 支持原子检查身份、流尾、裁剪边界和历史完整性。区分无记录、空流、可回放、已裁剪、损坏、身份冲突与后端不可用。身份和载荷必须由同次 Lua 读取，禁止先取身份再单独 XRANGE。检查与写入之间发生删除时，写脚本也必须拒绝重建。
- [JDK HTTP](../../protocols/openhusky-agui/src/main/java/dev/openhusky/agui/AgUiJdkHttpHandler.java) 与 [Spring MVC](../../integrations/openhusky-spring-boot-starter/src/main/java/dev/openhusky/spring/OpenHuskyAgUiMvcController.java) 的提交、审批和回放入口统一使用 `AgUiHttpProtocol.verifyStreamAccess`。`AgUiRunner.authorizeStream` 对 Durable 先用 JDBC Turn、Session 与调用者鉴权，绑定 sessionId 和 executionIncarnation。禁止在此前读取流元数据。已解析的 Durable 请求直接交给 Tailer。仅在 `resolvedThreadId == null` 时才探测 `!hasCursor && !isTerminal`，探测也须放进 HTTP 异常映射范围。
- 未找到或无权访问沿用 404/403。Direct 依赖事件日志确认归属，后端不可用且无法确认身份时在发送响应头前将 `DurableInfrastructureException` 映射为 503。即使会话策略允许公开访问，也不能把请求携带的 threadId 当作已确认的流归属。Direct 缺少日志绑定时返回 404，已开始 SSE 后丢失绑定则结束连接，禁止从其他会话恢复快照。
- 首次排队且尚无事件，游标 0 等待真实首帧，订阅确认后复查。同身份空流仅在 Turn 尚未终态且确实等待首帧时允许等待。第 1 代启动中最多等待一次健康补查间隔，重读后仍缺失或已经终态且无历史则走快照。正常历史仅在 `trimmed_seq <= afterSeq <= last_seq` 时按序回放；不得把活跃流游标 0 一概视为首次排队。
- 已执行的 Turn 缺失历史、流尾与 meta 不符、游标失效或历史裁剪，按授权后的当前 Session 投影发送序号 0 的 STATE_SNAPSHOT 和 MESSAGES_SNAPSHOT，再发送明确的 `RUN_ERROR(STREAM_INCOMPLETE)` 错误与重同步提示并结束本次 SSE。错误沿用 RFC-030 的 resyncFromSession=true 和 turnStatus，在响应中注明是否附带快照。客户端收到后关闭当前订阅，清除 Last-Event-ID 与 afterSeq，以快照替换本地内容，通过 Turn 状态查询跟进未完成任务。[AgUiSseCodec](../../protocols/openhusky-agui/src/main/java/dev/openhusky/agui/AgUiSseCodec.java) 对序号 0 不写 id 字段，不能依赖它自动清空旧游标。无可用快照时明确说明，不伪造空成功。快照只含已提交内容，不把旧增量叠加到快照。已过终态 TTL 的重连也走这条路径。
- Tailer 在订阅、通知回调、超时补查、终态协调和溢出补读时都要区分 `ABORTED` 与 `RESYNC_REQUIRED`。客户端断开、撤权或实例变化立即停止。缺失、损坏、序号回退或后端不可用时通知主循环执行重同步，不能以 `markAborted` 静默退出。发快照前重新核对 JDBC 身份与权限，核对失败不发任何内容。
- 已授权的 Durable 请求在 Redis 暂时不可用时仍可进入 Tailer，使用相同的快照流程，错误改为 `RUN_ERROR(STREAM_BACKEND_UNAVAILABLE)`，附 `retryable=true`。已开始 SSE 后不改 HTTP 状态。以上应急帧只发送给本次连接，禁止另写 JDBC 事件表或在同一游标下接续两套日志。Redis 异步复制可能丢失已确认写入，无法检测的整段回退不在逐帧保障范围内。

#### 3.1.3 通知、追帧和终态

- 先订阅并等待确认，再按身份核对元数据并拉取历史。提交后本机可直接投递，远端按通知中最高序号合并补读。每个订阅者分别记录已交付和回调已完成的序号。每批最多 500 帧，补读至目标，忽略重复、乱序通知与旧实例，遇到缺口先补齐，不能跳号。终态只有在最后回调完成后才能通知。
- [Redis Pub/Sub](https://redis.io/docs/latest/develop/pubsub/) 可能丢失最后一次通知。即使连接健康，每 5s 对本 Pod 有订阅的流分批核对 Redis 元数据，异常期间每 500ms 尝试恢复，恢复后立即补查。终态订阅和没有后续帧的审批暂停也必须覆盖。不得依赖下一帧或重连才查缺口。保留现有 Tailer 对 JDBC 终态的低频存活检查。
- 数据流不能被单个慢客户端阻塞。沿用有界缓存，溢出后按最后已交付序号补读。回放期间再次裁剪或身份变化，按 §3.1.2 处理。关闭时取消定时任务、退订并释放资源。

### 3.2 控制指令

`RedisAcceleratedRunControlPlane` 装饰 [RunControlPlane](../../core/openhusky-core/src/main/java/dev/openhusky/core/cluster/RunControlPlane.java)。完整转发所有命令、审批、认领、提交、释放、取消以及带 incarnation 的重载，避免接口默认方法丢失语义。只增强发布与订阅。

1. `publish`、`publishIdempotent` 先委托 JDBC。成功提交后尝试发布通知，网络超时不能把已提交改报失败。重复 commandId 维持原返回值。数据库失败不发送成功信号。 本机有订阅时也向同一有界调度器异步投递一次提示，与 Redis 回送合并，不在提交线程同步查库。
2. `subscribeNudge` 在本机按 Session 复用订阅，不再启动底层 JDBC 的 200ms 订阅轮询。首次订阅确认、重连、恢复健康前各补查，通知触发原回调。回调只负责唤醒或检查，指令的消费仍受执行阶段、版本和幂等规则约束。
3. 即使订阅端健康也按 5s 周期触发活跃订阅的兜底回调；不健康时改为 500ms。按 Session 合并并错峰，单 Session 不重入，最后一次退订即释放。没有订阅就不轮询。覆盖 JDBC 已提交但进程在 PUBLISH 前退出、发送端单侧故障及订阅 ACK 前出现指令。周期是检查间隔，实际送达还取决于 JDBC 可用性和执行安全点。
4. [DurableTurnRuntime](../../core/openhusky-core/src/main/java/dev/openhusky/core/durable/DurableTurnRuntime.java) 在执行主体前调用 subscribeNudge。Redis 不可用或订阅 ACK 超时必须返回可关闭的本地订阅并启动兜底，不能将连接异常抛给已领取任务的 Worker。现有 Durable 回调直接查询 `pollAbort`，STEER/INJECT 仍在主循环安全点消费。不能把唤醒等同于立即中断正在运行的外部工具。纯 Java 包装既有 JdbcCluster 时保留宿主显式配置的 PostgreSQL NOTIFY，可能有重复提示。默认示例不启用 PG 推送。Spring 按 §4.2 选择通道。

### 3.3 Durable 唤醒

`RedisTurnWakeupChannel` 实现 [TurnWakeupChannel](../../core/openhusky-core/src/main/java/dev/openhusky/core/durable/TurnWakeupChannel.java)。工作通知在发布进程按 10ms 合并，终态通知按 turnId 路由，不套用全局节流。沿用 RFC-030 的提交后通知点、同机唤醒、跨 Pod 订阅和退避兜底。收到提示仍查授权的同一 Turn；丢失、重复、乱序均不改变领任务和提交的结果。Worker 的最大空闲间隔和 awaitCompletion 的 500ms 上限独立。

#### 3.3.1 定时任务按到期时间等待

[RFC-019](019-durable-scheduled-wakeup.md) 的定时任务与可立即执行的 Turn 分开唤醒。RFC-030 的调度器在自然超时后直接尝试 `claimDue()`。即使表为空或下一次执行在明天，默认也每 5s 进入一次领取流程。目标是让调度器等到最近可领取时间，在计划提前时打断等待，同时减少空载查询。

**等待和领取**

1. 启动时先注册监听，再读计划。循环等待最近可领取时间与本轮兜底期限中较早的一个。空表只等兜底或通知。收到通知、订阅状态变化或到达复查期限时重新读计划。合并重复提示，查询和进入等待之间收到的提示不能丢。监听线程只发信号，关闭时打断等待并退订。
2. 内置 JDBC 存储用一次查询返回数据库时间与最近可领取时间。先用 `(status, next_run_at)` 索引找到最早计划，以其可领取时间为上界，排除之后才到期的候选，再计算范围内最早的可领取时间。沿用显式测试时钟。对每条 ACTIVE 记录同时考虑 `next_run_at` 与尚未到期的 `claim_expires_at`，避免已领取的任务让其他节点持续短轮询。保留 `nextDueAt()` 原有语义与第三方存储兼容性。缺少可靠时钟或新查询能力的实现保留原有有界检查，不得因本机时钟落后而无限推迟领取。
3. 空表和远期复查不调用 `claimDue()`。到期再按原事务、数据库时钟、租约和批量规则竞争领取。保留手动 `pollOnce()` 语义。遇到空抢、锁竞争或查询失败时按原短间隔重试，避免忙等。保留 RFC-019 重试、错过触发合并、取消和去重规则。无需选主、建表或迁移任务。
4. 同机写入成功后直接唤醒。本次不为内存存储或自定义存储推断“只存在一个写入者”，默认保留有界等待。不得因接入通知改变 Worker 的抢 Turn、等待终态或控制指令的通知频率。

**跨节点通知**

- Core 定义可选的 `ScheduleWakeupChannel`，包含变更提示、可关闭订阅以及健康状态变化。纯 Java 入口和 Starter 均应能给写入端与调度端接入同一通道。绑定到存储写入路径，覆盖没有启动调度线程的 API 节点。创建成功、周期推进、失败重试、提前释放领取权等可能产生更早可领取时间的操作，提交后才通知。取消只会移除候选，允许在原截止时刻重查，领取前仍由数据库排除已取消任务。
- Redis 复用已有 Hub 和前缀。PG 复用已有 LISTEN 连接和独立的消息类型，保证与 Session、Turn 互不误唤醒。发布失败不得改变已提交结果，事务失败不发布。通知可合并、重复或丢失，不能直接触发业务执行。
- 只有本频道完成订阅确认、首次补查后才允许延长休眠。检测到断连即打断原有长等待，重查并恢复普通间隔。重新订阅后立即补查。连接看似健康时，写端在提交后崩溃、单条消息丢失或未被检测的断网仍可能使新任务等到下一次健康复查。60s 仅为复查间隔，不能承诺 5s 内发现，也不构成执行延迟上界。

**配置与接入**

| Spring 属性 | 默认值 | 行为 |
|---|---|---|
| `openhusky.wakeup.schedule-notify-enabled` | `true` | 自动选择，优先宿主通道，其次启用的 Redis，再其次已配置 `openhusky.cluster.pg-notify-channel` 的 PostgreSQL。无通道或显式关闭时保持普通复查。此开关不自动启动调度器或启用 Redis |
| `openhusky.wakeup.schedule-notified-max-poll-interval` | `60s` | 仅用于已确认健康的订阅。未设置时取 60s 与普通上限的较大值以兼容已有自定义配置。显式值为正且启用时不得小于普通上限。设为普通上限可只使用即时通知 |
| `openhusky.wakeup.schedule-max-poll-interval` | 沿用 RFC-030，通常为 `5s` | 未启用、无通道、订阅未就绪或已检测异常时生效。保留现有显式配置和短间隔兼容规则 |

纯 Java 接入 PostgreSQL 时，配置了通知频道的 `JdbcCluster.scheduleStore()` 已包含该通道。接入 Redis 时，写入端和调度端均使用 `JdbcRedisOverlay.scheduleStore(jdbc, overlay)`。调度端向 `ScheduleDispatcher.builder(runtime).scheduleStore(store)` 传入该存储，按需设置 `notifiedMaxPollInterval`。纯 Java 的 `scheduleNotifyEnabled(false)` 在调度器上关闭监听。写入端如需同时停发，可使用 `jdbc.newScheduleStore(null)` 或在 Redis 门面上关闭调度通知。启用与否、实际通道和有效等待上限可观测。复用既有资源，宿主对象由宿主关闭。通知链路故障期间使用普通复查，不另建备用监听连接。

### 3.4 分布式租户配额

`RedisTenantQuotaPolicy` 实现 [QuotaPolicy](../../core/openhusky-core/src/main/java/dev/openhusky/core/quota/QuotaPolicy.java)。复用 TenantLimits、按租户解析器、StepRateLimitBehavior 和 RFC-022 口径。租户来自可信 Principal。计数单位为一次真实 acquire 到 release 的执行，Durable 挂起退出时释放，恢复后重新申请。子任务默认只受独立子并发限制，显式合并时主并发按 main 与 sub 总数校验。RPM、TPM 和日费用始终按租户汇总。

**租约以 Redis 时间为准**，默认 5min。每次 `acquireRun` 生成新 UUID 作为 leaseId，仅同一次准入内部的网络重试复用。Durable 重领同一 turnId 也须生成新 ID，旧执行迟到的 release 不能释放新租约。准入先单独读取命名空间标记，租户检查与修改在同槽脚本内完成。

| 操作 | 原子规则 |
|---|---|
| acquireRun | 清理到期租约与过期滑窗项，检查并发、RPM、已用 TPM 和当日费用。成功后按主/子类别登记到期时间。相同请求重试只认原有效租约。拒绝返回维度及可计算的等待时间 |
| 独立续租 | 每个 policy 一个调度器，跟踪本机未释放租约，最迟每 TTL/3 发起一次有界批量续租，模型调用、工具阻塞、限流等待期间均运行。脚本先比较成员和过期时间，再更新到期分数。成员缺失或已过期返回 LOST，禁止重新插入。单靠 [ZADD XX](https://redis.io/docs/latest/commands/zadd/) 无法验证是否已过期 |
| checkBeforeStep | 校验租约仍有效，移除窗口外成员，比较 RPM、已结算 TPM 加预估输入和当日费用。允许才写入唯一 RPM 记录。拒绝或等待均不占 RPM。等待时间按释放足够额度的成员计算，单请求已超上限直接拒绝 |
| recordStepUsage | 按每次实际模型调用记入实际或估算 token 和微美元（单次四舍五入），使用同一调用 ID 对用量与费用联合去重，防止响应丢失重复计费。已发生用量即使租约丢失仍尝试记账，不复活租约 |
| releaseRun | 先从本机续租集合移除，再按 leaseId ZREM。重复释放、迟到续租和关闭不复活成员。释放不抛异常，失败发指标并等待到期清理 |

- 以每次准入的 UUID 加调用序号标识一次实际调用，重试同一记账操作沿用 ID。在同槽 ZSET `Pquota:{tT}:usage_seen` 按调用 ID 和记账时间去重，滚动清理 48h 前的记录，空闲 TTL 48h，按峰值 RPM 评估两天的记录量，禁止窗口外自动重试。费用日期按实际用量发生时间和 resetZone（默认 UTC）固定，跨日重试仍写原日。滑窗精确到毫秒，边界为 `(now-60s, now]`。并发集合的 Key 过期时间不得早于集合内最晚到期租约，空集合可删除。
- 默认 DENY，可选择 THROTTLE。RPM 和并发在准入时原子检查，TPM 和日费用采用与单机相同的事后计量，多个在途请求可能超预算，**不承诺硬费用上限**。需要严格财务约束的场景不能仅依赖此策略。
- 续租失败在剩余有效期内有限重试，不能因超时自行延长本地有效期。确认 LOST 后停止续租并在下次模型步骤拒绝。现有 SPI 不能强制中断已发出的模型请求或工具调用，长时间网络分区可能短暂超并发。此租约不授予工具执行权，Durable 写入仍依赖 JDBC fencing。
- 默认 FAIL_CLOSED。后端不可用时 `acquireRun` 抛 `QuotaExceededException`，类型 `QUOTA_BACKEND_UNAVAILABLE`。`checkBeforeStep` 在不可用或确认失锁时分别返回同类型或 `QUOTA_LEASE_LOST` 的 Deny。以上暂时性拒绝均携带 `retryAfter=1s`。Direct 在响应头前按现有协议返回 429 和 Retry-After，SSE 已开始则发送 `openhusky:quota_exceeded` 事件。DurableTurnHost 据非空 retryAfter 进入临时失败路径，受既有重试次数和退避约束。不可留空使其被判为永久失败。
- FAIL_OPEN 须显式开启，故障放行必须可度量，恢复后无租约的执行在下一步重新准入。已知配额超限、明确失锁不适用故障放行。用量写入失败记录未确认指标，不自动重放业务调用。
- 配额所在 Redis 实例须开启持久化并禁止淘汰，若与事件共用实例，按两者总容量规划。用预置命名空间标记区分全库清空和正常零计数，标记由运维在初次启用或核对后显式建立（仅启用共享配额时，设置 `Pquota:ready` 为格式版本 `1`，无 TTL），运行时不自动重建；每个租户脚本只操作本槽，标记检查独立于脚本。标记丢失时按后端不可用处理。局部数据回退不能由标记证明完整，故障切换后须核对计数，无法核对时不能宣称历史用量已恢复。

## 4. 组合与自动装配

### 4.1 统一门面

- `RedisClusterOverlay.builder(base, config)` 接受 RuntimeInfrastructure 或 DurableInfrastructure，亦可显式传 RedisConnectionProvider。核心门面签名不暴露 JDBC、AG-UI 类型。`JdbcRedisOverlay.wrap(JdbcCluster, RedisClientConfig)` 返回同一 Builder，以 `jdbc.durableInfrastructure()` 为基础。可选事件适配器提供 `RedisEventStreamLog.from(overlay)` 与 builder。
- `infrastructure()` 只装饰 controlPlane，其余基础设施保持同一实例。`durableInfrastructure()` 还使用 WakeupTurnStore 转发所有方法和重载，只覆写 wakeupChannel，保留原 journal。仅有 RuntimeInfrastructure 时调用 durableInfrastructure 须立即报错。AgentRuntime 和 DurableTurnRuntime 必须绑定同一套组件，不向后者另传裸 TurnStore。
- 暴露 controlPlane、turnWakeupChannel、quotaPolicy、keyPrefix 和 connectionProvider。未配置限额时返回 QuotaPolicy.unlimited()，不得隐式替换宿主既有策略。关闭顺序为停止接入、排空 Worker、关闭 Runner/Bridge 与日志、停止续租和补查、关闭 Hub 与自有命令池，最后由宿主关闭 JDBC。关闭可重复，不得关闭外借资源。

### 4.2 Spring Boot

`OpenHuskyRedisClusterAutoConfiguration` 在 DataSource、OpenHuskyJdbcSessionAutoConfiguration 之后，OpenHuskyClusterAutoConfiguration、OpenHuskyAutoConfiguration、OpenHuskyDurableAutoConfiguration、OpenHuskyAgUiAutoConfiguration 之前运行。主开关默认关闭，关闭时不初始化 Redis 类或连接。

在 Starter 启用时，只以 `openhusky.cluster.redis.enabled=true` 为条件启用独立配置校验，检查 cluster.mode=jdbc、唯一可解析的数据源、所需依赖、拓扑参数和配置冲突。出错时报告配置项并终止启动，不能让 ConditionalOnClass 静默跳过。可选类型只在嵌套配置引用。`OpenHuskyProperties` 用自身枚举绑定模式与策略，不依赖可选模块。扩展 `SpringStarterArchitectureGuardrailTest`，限制 `dev.openhusky.cluster.redis..` 和 `redis.clients..` 只能出现在隔离配置中。

| Bean | 处理规则 |
|---|---|
| RedisConnectionProvider / Hub | 优先宿主 provider，其次唯一且配置匹配的外借池，最后按配置创建。外借池须另有匹配的 URI 或订阅连接工厂，否则启动失败。多个候选无法消歧时失败。共享一套订阅与补查生命周期 |
| EventStreamLog | 有 AG-UI、事件开关开启且无用户 Bean 时注册 Redis 实现，JDBC 默认日志退让。关闭此项保留原事件日志 |
| TurnWakeupChannel | 开启且无用户 Bean 时注入 Redis 通道，使用现有 JdbcTurnStore 和 Durable 自动装配。不在 Spring 中替换 JdbcTurnStore 类型，保留 JdbcToolExecutionJournal 的具体类型依赖 |
| ScheduleWakeupChannel | 按 §3.3.1 装配。PG 作为调度通道时保留 JDBC delegate 的监听能力。仅写入的节点无需启动调度器。关闭或无可选依赖时兼容原配置 |
| RunControlPlane | 控制通知开启且无用户 Bean 时只注册装饰后的 Bean，关闭时释放自建 JDBC delegate。沿用 JDBC 方言、表前缀、建表、轮询和默认数据库时钟设置，通过 `ObjectProvider<JdbcApprovalStore>.getIfUnique()` 复用审批存储。Redis 同时负责控制和 Turn 通知且调度不需要 PG 时不向内部 delegate 设置 pg-notify-channel。Redis 唤醒关闭且配置了 PG 时保留 PG 连接和兜底参数，显式暴露 delegate 的唤醒通道，避免按具体类型查找失效 |
| QuotaPolicy | quota.enabled=true 且无用户 Bean 时注册 Redis 策略。不得把显式启用但配置错误的配额静默替换成 unlimited |

按接口使用 ConditionalOnMissingBean。输出启动时实际启用的路径和资源归属，用户 Bean 优先。新建的调度器、监听和池必须随应用启动失败或关闭释放。

### 4.3 配置项

以下均以 `openhusky.cluster.redis.` 为前缀。与现有 JDBC 配置共存。

| 属性 | 默认值 | 约束 |
|---|---|---|
| enabled / mode | false / standalone | 拓扑限 standalone、sentinel、cluster |
| uri / nodes / sentinel-master | 无 | standalone 使用 URI，其他模式使用节点列表，sentinel 另需主名称。支持 TLS、认证及独立 Sentinel 凭据，禁止打印 URI 用户信息 |
| key-prefix | openhusky: | 生产显式隔离，禁止花括号 |
| connect-timeout / socket-timeout / pool-wait-timeout | 2s / 2s / 2s | 正值，独立限制命令借用和网络等待 |
| max-pool-size / max-idle | 32 / 16 | cluster 按节点计算，订阅连接独立 |
| event-stream-enabled / event-stream-max-events-per-run | true / 2000 | 条数为正 |
| event-stream-retention-ttl / stale-stream-age | 30m / 24h | 终态 TTL 和非终态清理候选年龄分离 |
| stale-stream-scan-interval | 5min | 正值，日志关闭时停止扫描 |
| event-stream-check-interval / event-stream-fallback-poll-interval | 5s / 500ms | 仅活跃订阅，健康补查 / 断线恢复 |
| control-plane-nudge-enabled / turn-wakeup-enabled | true / true | 独立控制 |
| control-plane-check-interval / control-plane-fallback-poll-interval | 5s / 500ms | 同上，健康时不允许禁用补查 |
| quota.enabled / quota.failure-mode | false / FAIL_CLOSED | FAIL_OPEN 须显式选择 |
| quota.lease-ttl / quota.reset-zone | 5m / UTC | 续租周期由 TTL 派生，连接等待与重试预算必须小于续租安全余量 |
| quota.max-concurrent-runs / quota.max-concurrent-subagent-runs | 0 / 0 | 非正数不限 |
| quota.requests-per-minute / quota.tokens-per-minute / quota.max-daily-cost-usd | 0 / 0 / 0 | 非正数不限；显式启用且所有限额为空时启动失败 |
| quota.count-subagents-toward-concurrency / quota.step-rate-limit-behavior | false / DENY | 可选合并并发、THROTTLE |

## 5. 发布、回滚和可观测性

1. 以 RFC-030 同负载采集基线。按环境检查网络、TLS、ACL、时钟、容量、持久化和淘汰策略。禁用危险管理命令，限制访问指定 Key 和频道。指标标签禁止使用原始租户、Session、Turn ID 或凭据。
2. 先部署具备新能力但关闭开关的版本。在隔离的业务分区验证唤醒、控制面、事件流、配额。切换事件后端时由宿主按既有分区入口及 Session、Turn 归属路由，API 和 Worker 一起切换。数值游标不含后端身份。同一 Run 只写一套日志，其重提、审批、恢复、重试和回放始终留在原分区。
3. 限额切换不能让旧的本地计数与新的分布式计数各自放行。选新预算周期、无在途执行且旧滑窗已过期时启用，或先核对并迁移计数。预置配额标记，检查失败策略和平台告警。损坏或清库后由运维核对、恢复再启用。
4. 回滚时停止旧分区的新任务接入，保留能识别原日志的 API 和 Worker。Redis 故障期间，旧 Durable 回放按 §3.1.2 返回授权快照与明确错误。仍有旧任务时，新任务只能在已隔离队列和 Worker 的 JDBC 分区恢复 RFC-030 默认 Bean，例如使用独立表前缀和入口。无法隔离就暂停新任务。共享配额不可用时维持默认拒绝，直至宿主确认替代准入策略。无需回滚数据库 DDL。
5. 原分区就地切换须同时满足执行与挂起任务全部排空、旧回放保留期结束、旧 ID 不再可访问。仅等待 TTL 不够，仍可查询的 JDBC Turn 可能触发空日志收口。须按保留策略清理旧记录且不复用 ID，或在入口持续拦截已退役 ID 并返回 404/410。在此之前保留旧读取路径。正向迁移也遵守此条件。
6. 监控补查次数和积压、订阅重连、最后帧延迟、快照恢复原因、损坏与失锁、清理扫描和跳过数、Redis 内存、连接池等待、续租失败及丢失、拒绝和故障放行、未确认用量。上线验收必须能区分业务失败与事件缺失。退役旧前缀前核对无活跃任务、游标保留期和账期结束，按命名空间清理残留索引与标记，禁止全库清空。
7. 定时任务扩展独立发布。自动启用会影响已有 PG 通知或 Redis 部署的复查上限。滚动升级时显式将健康间隔设为普通上限，在所有写入端和调度端部署兼容版本，核对相同表前缀与通知命名空间。先以普通上限验证跨节点通知，再按可接受的漏通知延迟延长健康间隔。混合版本、外部直写或未接入通知的写入者仍可能漏发。监控实际通道、健康切换、复查次数、空领取和到期至领取延迟。回滚前先恢复普通上限并关闭调度通知，再回退代码。无需更改事件后端、迁移数据或清空 Redis。

## 6. 验收标准

| 层次 | 必测行为 |
|---|---|
| 默认离线 | JDK 17/21，纯 Java 回环 RESP2 测试桩跑真实 Jedis TCP、订阅 ACK、乱序与断线。验证脚本输入输出、状态迁移和 Key 分槽。桩不能证明 Lua 语义，禁止用复制生产算法的测试代替真实 Redis 验收 |
| 架构及装配 | ClusterRedisArchitectureGuardrailTest、Starter 守卫、缺少可选类时反射扫描、显式启用但缺依赖时启动失败、PG 通知与 Redis 唤醒组合、用户自定义 Bean、四开关组合、共享 provider、外借池不被关闭、错误配置、生命周期和线程回收 |
| 定时任务离线 | JDK 17/21。验证空表、远期和已领取任务不空抢，到点领取，本地提前插入、取消、周期推进、重试、释放与租约到期，竞争不忙等。覆盖时钟偏差、重复通知、断线打断长等待、重连补查、关闭释放、自动启用、显式关闭、宿主覆盖、PG 与 Redis 混合装配以及旧存储兼容 |
| 定时任务实测 | 用真实 PG LISTEN/NOTIFY、PG + Redis、MySQL + Redis、MySQL 纯 JDBC，隔离写入端和调度端。先让调度器等待远期任务，再从无调度线程的写入端插入近期任务。证明通知能早于普通复查唤醒，双调度器竞争仅一方领取。模拟漏发、断连和恢复，测量发现延迟、空载 SQL 与领取次数。验证关闭开关回退并清理临时资源。实测记录单列，不沿用 §6.1 原结果 |
| 事件流 | 复用 RFC-030 交接和故障测试。跨 Pod 读写、首次排队、现存空流、撤权、同 ID 换代、保留边界、已完成 Turn 清空日志后游标 0/1/3、最后通知丢失、审批暂停 72h、终态接管和清理并发、已提交部分帧但未写入刷写证明、SSE 客户端清除失效游标。验证快照内容、明确结束、无误报成功、无跨身份投递 |
| 创建与接管 | 排队提交与第 1 代执行可初始化。已启动重提、后续执行、读取协调、第 1 代终态接管均不得重建缺失流。断言无冲突重试和错误失锁计数。原 JDBC、内存实现的 ID 复用修复测试保持通过 |
| HTTP 与 SSE | JDK 与 MVC 分别覆盖提交、审批、回放前 Redis 不可用、首帧后断网、权限变化与错配身份。断言 Durable 快照和错误类型、Direct 503、无未授权快照、无静默断流。清理覆盖长期审批、活跃 Direct 租约、查询失败、跨页推进和停止调度 |
| 控制与唤醒 | H2 上验证写前失败、提交后发布失败但订阅端仍健康、重连、单侧断网、丢失最后通知、慢订阅者、重复 commandId、租约换代、无订阅零轮询、关闭并释放全部资源 |
| 配额 | 并发上限 1 时模拟 8min 工具、5min TTL，另一 Pod 始终不能在正常续租时拿到槽位；崩溃后到期释放，过期不能复活，迟到续租与释放并发、跨日重复记账、子任务、限流等待、TPM 已满时准入拒绝、同一 Turn 重领后旧租约迟到释放、两种故障模式与清库保护。验证 Direct 429 与 Retry-After，Durable 暂时拒绝触发有界重试 |
| 真实联调 | 实现合入前必须跑带 live 标签和环境变量守卫的 Redis 7+ 测试。Standalone、Sentinel 切主、至少三个主节点的 Cluster，覆盖真实 Lua、重分片、断网重连、TTL、配额与清理。分别联调 PostgreSQL、MySQL；验证所有脚本 KEYS 同槽、无跨槽报错和错误重放 |
| 迁移演练 | 同一分区的完整切换与回滚、挂起审批保护、Redis 故障中旧游标 0/1/3 重连、保留期已过但 Turn 仍可访问、隔离新旧 Worker、旧 ID 不在 JDBC 创建事件、账期切换、无双写和残留线程。记录回滚耗时和无法还原的事件范围 |

真实测试分别使用 REDIS_URL、Sentinel 或 Cluster 节点配置，未提供时跳过并在报告中列出，默认 Maven 测试禁止依赖外部服务、Docker 或本机 redis-server。

**性能目标待验证。** 同机型、相同事件速率、相同 RFC-030 合并窗口与连接池，分别测试 200 和 1000 并发流、空闲与持续输出、单 Pod 与跨 Pod、各开关单独及组合开启。记录总 SQL/s、事件路径 SQL/s、Redis 命令和流量、端到端 p50/p95/p99、错误率和恢复时间。原提议的 90%–98% 降幅只作为事件路径 SQL/s 的实验目标，2ms 仅作为同机房通知传递延迟的实验目标。分开报告通知、补读和前端可见延迟；不得据此推导整个数据库或业务吞吐的提升。未完成压测前不做生产容量承诺。

### 6.1 本地验收记录（2026-12-24）

本次采用隔离的 Redis 7.4、PostgreSQL 16 和 MySQL 8.4 实例。常规回归与带环境变量守卫的联调测试可按[模块说明](../../cluster/openhusky-cluster-redis/README.md)运行。切主、迁槽、链路故障、回滚和短测使用临时环境单独执行，默认测试不会操作集群。

- **跨实例**。两个独立连接池与 overlay 共用同一数据库及 Redis 前缀。两种数据库各自搭配单机、Sentinel 和三主节点 Cluster，验证指令去重、工作及终态通知、租户隔离、并发租约、TPM 和连续事件投递。Sentinel 在两帧间切主，Cluster 在两帧间迁移流所在的槽。切换后第二帧和后续通知均送达。
- **应答丢失**。在回环代理上转发一次写脚本，收到 Redis 自增结果后断开客户端连接。调用方收到 RedisAmbiguousWriteException，直接查询计数为 1。
- **回滚**。在两种数据库上分别通过旧分区执行一次 Durable Turn，关闭旧 Redis 命令客户端，再以独立 JDBC 表前缀执行新任务。旧任务按游标 0、1、3 重连均获得会话快照及后端不可用提示。新分区查不到旧 Turn 和事件日志。路由隔离由宿主提供。
- **清理与配额**。以 72h 前的元数据和索引时间验证非终态保护和孤儿清理。以 900ms 租约和 1550ms 步骤间隔验证调度器自动续租，第二个策略实例无法抢占。这里使用缩短的时长验证续租行为。

短测使用 JDK 21 和同机 Docker，两个事件日志实例分别负责写入和订阅。每条流发 5 帧，最多同时写入 24 帧，每轮写完后等待 30ms。下表计时从调用 append 到订阅回调，单位为毫秒。每组先以 20 条流预热一次。各组均未观察到缺帧或乱序。

| 订阅流数 | 帧数 | 事件日志 | p50 | p95 | p99 |
|---|---|---|---|---|---|
| 200 | 1000 | PostgreSQL JDBC | 34.8 | 54.0 | 56.3 |
| 200 | 1000 | Redis，第一轮 | 3.9 | 6.1 | 7.1 |
| 1000 | 5000 | PostgreSQL JDBC | 119.7 | 316.0 | 340.5 |
| 1000 | 5000 | Redis，第一轮 | 4.4 | 8.1 | 10.7 |
| 200 | 1000 | MySQL JDBC | 58.4 | 111.5 | 127.8 |
| 200 | 1000 | Redis，第二轮 | 4.2 | 7.0 | 7.9 |
| 1000 | 5000 | MySQL JDBC | 93.4 | 205.0 | 221.5 |
| 1000 | 5000 | Redis，第二轮 | 3.4 | 6.2 | 8.1 |

Redis 路径使用独立的 Redis 日志实例，未在每帧访问关系数据库。该短测未包含模型调用、HTTP 传输、前端渲染、真实跨 Pod 网络或长期稳定性，未单独测量 SQL/s 和纯通知延迟。生产容量与 §6 的两项性能目标仍需在部署环境验证。

### 6.2 定时任务独立验收（2026-12-24）

在同一台机器的临时 Docker 实例上验证 PostgreSQL 16.16、MySQL 8.4.13 与 Redis 7.4.12。调度开启时使用默认普通上限 5s、健康上限 60s。真实库测试的环境变量和驱动加载命令见[模块说明](../../cluster/openhusky-cluster-redis/README.md#scheduled-wakeups)。

JDK 17 全仓离线回归通过 1525 项，JDK 21 调度、唤醒、装配与架构守卫定向回归通过 151 项。两个 JDK 分别通过 5 项真实库调度联调，均无跳过。测试结束后核对两库均未遗留联调用例创建的临时表。

**跨进程调度**。一个 JVM 只写入，另外两个 JVM 竞争领取。先写入一小时后到期的计划，等两个调度器进入等待，再写入 600ms 后到期的任务。每组各观测一次，计时从计划到期到调度结果回调，含领取和本机投递。结果如下。

| 组合 | 到期至回调 | 结果 |
|---|---:|---|
| PostgreSQL，配置 LISTEN/NOTIFY | 76ms | 1 次回调，数据库记录完成 1 次 |
| PostgreSQL + Redis | 55ms | 1 次回调，数据库记录完成 1 次 |
| MySQL + Redis | 32ms | 1 次回调，数据库记录完成 1 次 |
| MySQL 纯 JDBC | 3225ms | 1 次回调，数据库记录完成 1 次 |

扩展前相同方式测得 PG 3390ms、MySQL 3383ms。轮询延迟随写入时机变化。这些数字是单次本机样本，不能推断生产分位延迟或故障下恰好一次交付。两种数据库另测了最早计划已被领取、另一计划早于租约到期、提前释放原租约三种状态，均能找到正确的下一项。

**空载**。单个调度器、无通知通道，按 JDBC 语句计数。两种数据库结果相同。启动后空表观察 10.8s，含首次读取，查询从 7 条降至 3 条。写入远期任务并待本地唤醒处理完毕后再观察 10.4s，查询从 6 条降至 2 条。两个窗口各自的领取查询都从 2 次降至 0 次。

**故障注入**。写入端绕开通知创建任务，待其到期后再主动切断订阅。终止 PG LISTEN 后端及断开 Redis Pub/Sub 客户端后，从发起断连到补查并投递分别为 57ms 和 72ms。停止 Redis 服务后，调度器切回 5s 上限，停机期间插入的新任务在 4438ms 后收到回调。重启 Redis 后自动恢复到 60s。恢复后另测连接保持健康但写入端漏发通知，PG 和 MySQL + Redis 从写入到回调分别为 59632ms、59613ms，期间观察到连续 58s 无调度 SQL。需要保留旧发现时效的环境应把健康上限设为普通上限。
