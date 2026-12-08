# RFC-005: `openhusky-session` 与 `openhusky-session-sqlite` 详细设计方案与契约（精简定稿版）

> **定位**：单一核心隐喻 —— **只追加消息树（Append-only Session Tree）+ 共享状态折叠（Google ADK / AG-UI `STATE_DELTA`）+ 企业多租户隔离**。不混入 token 级事件流噪声，保持通用、极简、零框架依赖。

---

## 1. 模块拆分与依赖边界

```text
openhusky-ai  ◄──  openhusky-session (纯 Java 21 + Jackson, 零 JDBC / 零 Spring, 内置 InMemory + Jsonl)
                    ▲
                    ├── openhusky-session-sqlite (可选模块: 仅依赖 openhusky-session + sqlite-jdbc, 零 Spring)
                    └── openhusky-core
```

**ArchUnit 硬约束（同步更新 `ArchitectureGuardrailTest`）**：
- `openhusky-session` 严禁依赖 `java.sql` / `org.sqlite` / `org.springframework` / `openhusky-core`。
- `openhusky-session-sqlite` 严禁依赖 `org.springframework` / `openhusky-core`。

---

## 2. 核心领域模型（`dev.openhusky.session`）

保持扁平 `record` + `sealed interface`，**全模块只保留 `SessionStore` 一个多态接口**。

### 2.1 `SessionHeader`（通用存储级元数据，不耦合具体业务域）
```java
public record SessionHeader(
        int version,                  // CURRENT_FORMAT_VERSION = 1
        String id,                    // sessionId
        Instant createdAt,
        String tenantId,              // 默认 "default"
        String principalId,           // 默认 "anonymous"
        String agentId,               // 可选: 绑定的 Agent Profile ID
        String sessionKey,            // 可选: 外部渠道/会话路由键（如 "feishu:oc_xxx"）
        String parentSessionId,       // 可选: fork 来源或父会话 ID（非空即子/分叉会话）
        String parentEntryId,         // 可选: fork 时的源节点 entryId
        Map<String, Object> metadata  // 扩展元数据（如 Coding Agent 的 cwd、SubAgent 的 delegationDepth）
)
```

### 2.2 `SessionEntry`（只追加、不可变树节点，6 种正交变体）
所有节点均携带 `id`、`parentId`、`timestamp`：
1. **`MessageEntry(id, parentId, timestamp, Message message)`**：无损保存 `openhusky-ai` 的 `Message`（含 `ThinkingBlock(signature, redacted)`、`ImageBlock`、`ToolCallBlock(thoughtSignature)`、`ToolResultBlock`、`TokenUsage`、`StopReason`）。
2. **`CompactionEntry(id, parentId, timestamp, String summary, String firstKeptEntryId, int tokensBefore, Map<String, Object> metadata)`**：非破坏性压缩锚点；原文永久保留用于审计与压缩前分叉。
3. **`StatePatchEntry(id, parentId, timestamp, String namespace, Map<String, Object> patch)`**：持久化共享业务/UI 状态增量（对齐 AG-UI `STATE_DELTA`，如电商购物车、Todo 列表）。
4. **`ModelChangeEntry(id, parentId, timestamp, String providerId, String modelId, String reasoningEffort)`**：记录会话中模型或思考强度切换，重启后可还原活跃模型。
5. **`SessionInfoEntry(id, parentId, timestamp, String title, Map<String, Object> metadata)`**：只追加式更新会话标题与元信息（最新一条生效）。
6. **`CustomEntry(id, parentId, timestamp, String type, Map<String, Object> payload, boolean modelVisible)`**：所有插件/扩展状态及分支摘要（如 `type="branch_summary", modelVisible=true`）；`modelVisible == false`（默认）仅持久化供插件重放，`modelVisible == true` 时在投影阶段转为 `UserMessage` 注入模型上下文。保留 5 参构造器向后兼容。

### 2.3 查询与投影值对象
- **`SessionSummary`**（轻量列表投影，不加载完整消息体）：
  `id, title, tenantId, principalId, agentId, sessionKey, createdAt, updatedAt, entryCount, leafEntryId, parentSessionId`
- **`SessionQuery`**（带 Builder）：
  `tenantId, principalId, agentId, sessionKey, textQuery, includeForkedChildren (default true; false 时过滤 parentSessionId != null), limit (default 50), offset (default 0)`
- **`SessionProjection`**（由 `SessionProjector.project(List<SessionEntry>)` 单遍产出）：
  - `List<Message> messages`（从最后一条 `CompactionEntry` 起步 + `firstKeptEntryId` 保留窗口 + `modelVisible=true` 的 `CustomEntry`）
  - `Map<String, Map<String, Object>> state`（按 `namespace` 折叠 `StatePatchEntry`；同 key 后写覆盖前写，value 为 `null` 表示删除该 key）
  - `String title`（最新 `SessionInfoEntry.title`）
  - `ModelChangeEntry activeModel`（最新 `ModelChangeEntry`，可为 `null`）
  - 保留 `SessionProjector.deriveMessages(branch)` 内部委派给 `project(branch).messages()`，100% 向后兼容。

### 2.4 强类型异常（版本拒绝与损坏分离）
- `SessionException`（根运行时异常）
- `SessionFormatException`（文件/DB 格式版本高于当前 `CURRENT_FORMAT_VERSION` 或不受支持时抛出，明确提示升级 Runtime）
- `SessionCorruptionException`（JSON 损坏、缺失必需字段、非法 `sessionId` 路径穿越等）

---

## 3. `SessionStore` SPI 契约（唯一多态扩展点）

在现有方法基础上平滑扩展，**100% 向后兼容 `openhusky-core` 既有调用**：

```java
public interface SessionStore {

    SessionHeader create(SessionHeader header);

    Optional<SessionHeader> getHeader(String sessionId);

    /** 追加节点并推进活跃 leaf；若会话尚未显式 create，则自动初始化默认 Header。 */
    SessionEntry append(String sessionId, SessionEntry entry);

    Optional<String> currentLeafId(String sessionId);

    /** 会话内分支切换 / Rewind：将活跃 leaf 移至历史任意节点，不删除任何已有节点。 */
    void setLeaf(String sessionId, String leafEntryId);

    /** 返回从根到 leafEntryId（为 null 时取当前活跃 leaf）的有序分支。 */
    List<SessionEntry> getBranch(String sessionId, String leafEntryId);

    default List<SessionEntry> getActiveBranch(String sessionId) {
        return getBranch(sessionId, null);
    }

    /** 返回会话树上的全部节点（按追加顺序），供 UI 分支树渲染、导出与审计。 */
    List<SessionEntry> getAllEntries(String sessionId);

    /** 将 sourceSessionId 截至 fromEntryId 的祖先链分叉为独立新会话。 */
    String fork(String sourceSessionId, String fromEntryId, String targetSessionId);

    /** 支持自定义新会话 Header（如新的 tenantId / principalId / metadata）。 */
    String fork(String sourceSessionId, String fromEntryId, SessionHeader targetHeader);

    List<SessionSummary> list(SessionQuery query);

    boolean delete(String sessionId);
}
```

在 `openhusky-core` 的 `AgentSession` 上顺手暴露两个薄封装方法（不破坏现有 API）：
- `session.rewindTo(String entryId)` → `store.setLeaf(sessionId, entryId)`
- `session.projectedState()` → `SessionProjector.project(history()).state()`

---

## 4. 三套内置存储与编解码实现

### 4.1 `SessionJsonCodec`（`openhusky-session`，`final` 工具类）
- 使用 **Jackson MixIn**（完全不侵入 `openhusky-ai` 领域类）实现 `SessionHeader`、`SessionEntry`、`Message`、`ContentBlock`（含 `ThinkingBlock(signature, redacted)`、`ImageBlock`、`ToolCallBlock(thoughtSignature)`、`ToolResultBlock`）、`TokenUsage`、`StopReason` 的 **100% 无损 JSON 往返序列化**。
- 复用进程级静态 `ObjectMapper`（禁用 `WRITE_DATES_AS_TIMESTAMPS`，启用 `JavaTimeModule`）。

### 4.2 `InMemorySessionStore`（`openhusky-session`）
- 按会话使用 `ReentrantLock`（虚拟线程友好，不锁住跨会话操作）。
- 完整实现 `create` / `getHeader` / `append` / `setLeaf`（校验目标 `leafEntryId` 存在）/ `getBranch` / `getAllEntries` / `fork` / `list(SessionQuery)` / `delete`。

### 4.3 `JsonlSessionStore`（`openhusky-session`，纯 `java.nio.file`，零额外依赖）
- **单文件自包含布局**：`<baseDir>/<safeSessionId>.jsonl`（严格校验 `sessionId` 禁止 `/`、`\`、`..` 及控制字符，防路径穿越）。
- **每行一个 JSON 记录**（`recordType`: `"header"` | `"entry"` | `"leaf"`）：
  - 第 1 行固定为 `header`（`version: 1`）
  - 后续依次追加 `entry`；`setLeaf(...)` 追加轻量 `{"recordType":"leaf","leafId":"...","timestamp":"..."}` 记录（**零 sidecar 文件，单文件即可完整重放与拷贝**）。
- **并发与容错**：
  - 按 `sessionId` 细粒度 `ReentrantLock`；
  - `create` / `fork` 先写临时文件再原子 `Files.move(..., ATOMIC_MOVE, REPLACE_EXISTING)`（跨文件系统回退普通 `REPLACE_EXISTING`）；
  - 读取第 1 行先验 `version`：`version > 1` 抛 `SessionFormatException`；
  - 支持 `lenientTrailingLine` 选项（默认 `false` 严格抛 `SessionCorruptionException`；开启时容忍进程异常断电导致的尾部半截残行）。

### 4.4 `SqliteSessionStore`（新可选模块 `openhusky-session-sqlite`，仅依赖 `openhusky-session` + `sqlite-jdbc`，零 Spring）
- 工厂：`SqliteSessionStore.open(Path dbPath)`（WAL + `synchronous=NORMAL` + `busy_timeout=5000` + `foreign_keys=ON`）与 `SqliteSessionStore.fromDataSource(DataSource dataSource)`（供 Spring/HikariCP 用户复用连接池）；实现 `AutoCloseable`。
- `PRAGMA user_version = 1` 版本检查：`> 1` 抛 `SessionFormatException`。
- 三表结构：
  - `sessions`（`SessionHeader` 全字段 + 物化字段 `title`、`leaf_entry_id`、`entry_count`、`updated_at` + 多租户/渠道索引）
  - `session_entries`（`seq PK AUTOINCREMENT`, `session_id`, `entry_id`, `parent_id`, `entry_type`, `timestamp`, `payload_json`, `UNIQUE(session_id, entry_id)`, `ON DELETE CASCADE`）
  - `session_entries_fts`（FTS5 虚拟表 `unicode61`，事务同步维护，支撑 `SessionQuery.textQuery()` 高速中英文检索）。
- `append` / `setLeaf` / `fork` / `delete` 全部单事务原子提交。
- 同步新增 `openhusky-session/AGENTS.md`（记录只追加树、无损 MixIn、版本拒绝、零 JDBC 等模块铁律）与 `openhusky-session-sqlite/README.md`。

---

## 5. 测试验收标准（全离线、Java 21、零框架污染）

运行以下命令必须 **100% 绿灯**：
```bash
JAVA_HOME="$HOME/.jdks/temurin-21" PATH="$HOME/.jdks/temurin-21/bin:$PATH" ./mvnw -B -ntp test
```

必须通过的测试矩阵：
1. **`SessionJsonCodecTest`**：6 种 `SessionEntry` + 全部 `ContentBlock`（含 `ThinkingBlock(signature, redacted)`、`ImageBlock` base64/url、`ToolCallBlock(thoughtSignature)`、`ToolResultBlock` 多模态、`TokenUsage` 缓存字段）100% 无损往返。
2. **`SessionProjectorTest`**：非破坏性 `CompactionEntry`（含 `firstKeptEntryId` 保留尾部）、`CustomEntry(modelVisible=true/false)`、`StatePatchEntry` 多命名空间折叠与 `null` 删除 key、`SessionInfoEntry` 标题覆盖、`ModelChangeEntry` 活跃模型提取。
3. **共享契约测试 `SessionStoreContractTest`**（驱动 `InMemorySessionStore`、`JsonlSessionStore`、`SqliteSessionStore` 三套实现跑同一套断言）：
   - `create` / `getHeader` / `append` / `getActiveBranch` / `getAllEntries`
   - 树形分叉 & `setLeaf` 回溯不删旧节点
   - 跨会话 `fork`（含自定义 `SessionHeader`）
   - 多租户 `list(SessionQuery)`（`tenantId`/`principalId`/`agentId`/`sessionKey`/`includeForkedChildren`/`textQuery`/分页）
   - `delete` 级联清理
4. **`JsonlSessionStoreTest`**：重开文件恢复（含 `setLeaf` 指针）、`version=99` 抛 `SessionFormatException`、严格模式损坏抛 `SessionCorruptionException`、宽容模式忽略尾部残行、路径穿越 `../evil` 拦截、虚拟线程并发多会话写入。
5. **`SqliteSessionStoreTest`**：跑通共享契约、重开 DB 持久化恢复 + WAL、FTS5 中英文检索、`user_version=99` 抛 `SessionFormatException`、外部 `DataSource` 接入。
6. **`ArchitectureGuardrailTest`**（扩展）：强制 `openhusky-session` 零 `java.sql`/`org.sqlite`/Spring/`openhusky-core` 依赖；`openhusky-session-sqlite` 零 Spring/`openhusky-core` 依赖。
7. **既有回归**：`openhusky-ai`（42）、`openhusky-core`（8+）、`openhusky-examples`（1）全部 100% 绿灯。
