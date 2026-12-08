<script setup lang="ts">
import { computed, ref } from 'vue'

const props = withDefaults(
  defineProps<{
    lang?: 'en' | 'zh'
  }>(),
  { lang: 'en' }
)

interface TabItem {
  id: string
  title: string
  badge?: string
  file: string
  proves: string
  code: string
}

const activeTab = ref('embed')
const copied = ref(false)

const tabs = computed<TabItem[]>(() => {
  if (props.lang === 'zh') {
    return [
      {
        id: 'embed',
        title: '展示型 @Tool 与双轨 UI',
        badge: '0-RTT',
        file: 'CommerceCopilot.java',
        proves: '零框架微内核 + 流式提前执行 + endsTurnOnSuccess() 零额外轮次展示工具 + 单工具同时返回 STATE_DELTA 与 UI details。',
        code: `public class CommerceTools {
    @Tool(name = "add_to_cart", description = "Add verified SKU to cart",
          mode = ToolExecutionMode.SEQUENTIAL, readOnly = false)
    public ToolResult addToCart(ToolContext ctx, @ToolParam(name = "sku") String sku) {
        CartState cart = cartService.add(ctx.principal(), sku);
        // 单次调用同步 AG-UI STATE_DELTA 购物车状态并附带时间线 details
        return ToolResult.okWithState("Added " + sku, "storefront", Map.of("cart", cart))
                .withDetails(Map.of("action", "cart_updated", "sku", sku));
    }

    @Tool(name = "present_products", description = "Render verified product cards",
          mode = ToolExecutionMode.PARALLEL_SAFE, readOnly = true, endsTurnOnSuccess = true)
    public ToolResult presentProducts(ToolContext ctx, @ToolParam(name = "skus") List<String> skus) {
        // 模型仅传轻量 ID，服务端校验归属并回填权威事实；纯展示批直接 END_TURN 省去一轮 LLM
        List<ProductCard> cards = catalogService.verifyAndEnrich(ctx.sessionId(), skus);
        return ToolResult.okWithDetails("Presented " + cards.size() + " cards.",
                Map.of("kind", "product_cards", "cards", cards));
    }
}

try (SqliteSessionStore store = SqliteSessionStore.open(Path.of("sessions.db"));
     AgentRuntime runtime = AgentRuntime.builder()
             .llmClient(LlmClient.of(Providers.openai(System.getenv("OPENAI_API_KEY")))
                     .withInterceptor(RetryInterceptor.defaults()))
             .model(ModelCatalog.defaults().require("gpt-4.1"))
             .sessionStore(store)
             .eagerToolExecution(true)           // 流式收到 ToolCallEnd 即提前并行调度
             .toolsFrom(new CommerceTools())
             .permissionPolicy(PermissionPolicy.failClosed()
                     .allow("present_products")
                     .requireApproval("add_to_cart")
                     .build())
             .build()) {
    AgentSession session = runtime.openSession("shop-1042", Principal.of("buyer-42", "huskygear"));
    RunResult result = session.prompt("推荐 3 双防水越野鞋并用卡片展示。");
    System.out.println(result.stopReason()); // END_TURN — 省去整轮额外 LLM 往返
}`,
      },
      {
        id: 'structured',
        title: '强类型结构化输出',
        file: 'ProductCompareService.java',
        proves: '直接使用 Java record 定义 Schema，内置自动校验与失败自修复重试，返回类型安全的 StructuredRunResult<T>。',
        code: `public record ComparisonRow(
        String sku, String title, double price, double rating,
        String keyStrength, String tradeoff, String bestFor) {}

public record ProductComparison(
        String summary,
        List<String> comparedSkus,
        List<ComparisonRow> rows,
        String winnerSku,
        String winnerReason) {}

AgentSession session = runtime.openSession("compare-1", Principal.of("shopper-7"));

StructuredRunResult<ProductComparison> res = session.promptStructured(
        "Compare HG-AUD-PULSE and HG-AUD-STUDIO for daily commuting.",
        ProductComparison.class
);

ProductComparison comparison = res.value();
System.out.println("Winner: " + comparison.winnerSku() + " — " + comparison.winnerReason());
System.out.println("Tokens: " + res.totalUsage().totalTokens());`,
      },
      {
        id: 'cluster',
        title: '多 Pod 集群与 A2A',
        badge: 'v0.5.0',
        file: 'StatelessClusterGateway.java',
        proves: '基于纯 JDBC（PostgreSQL/MySQL）实现无状态多 Pod 租约、挂起恢复式 HITL、可选流式提前工具执行与远端 A2A Agent 协作。',
        code: `try (A2aToolkit a2a = A2aToolkit.builder()
        .addAgent("billing", URI.create("https://billing-agent.internal"))
        .streaming(true)
        .build();
     AgentRuntime runtime = AgentRuntime.builder()
        .provider(Providers.anthropic(System.getenv("ANTHROPIC_API_KEY")))
        .model(ModelCatalog.defaults().require("claude-sonnet-4-5-20250929"))
        .sessionStore(JdbcSessionStore.builder(dataSource).build())
        .leaseManager(JdbcSessionLeaseManager.builder(dataSource).build())
        .controlPlane(JdbcRunControlPlane.builder(dataSource).build())
        .approvalMode(ApprovalMode.SUSPEND)
        .concurrentRunPolicy(ConcurrentRunPolicy.FOLLOW_UP)
        .eagerToolExecution(true) // 流式收到 ToolCallEnd 即并行提前执行
        .tools(a2a.tools())       // 挂载远端 A2A Agent 为受控 AgentTool
        .permissionPolicy(PermissionPolicy.failClosed()
                .allow("a2a__billing")
                .requireApproval("issue_refund")
                .build())
        .build()) {

    AgentSession session = runtime.openSession("ticket-88", Principal.of("agent-1", "acme"));
    RunResult res = session.prompt("核查账单 #INV-42 并按需发起退款审批。");
    if (res.terminationReason() == RunTerminationReason.SUSPENDED_WAITING_APPROVAL) {
        // 虚拟线程与租约立即释放；数小时后可在集群任意 Pod B 上调用 resumeApproval()
    }
}`,
      },
      {
        id: 'eval',
        title: '无损回放与评测',
        badge: 'v0.5.0',
        file: 'OrderRegressionEval.java',
        proves: '默认脱敏的 JSONL 轨迹录制、Fail-Closed 零副作用离线回放、混沌故障注入与 pass@k / pass^k 确定性评测。',
        code: `// 1. 从生产轨迹文件加载脱敏后的无损 Cassette
TrajectoryCassette golden = TrajectoryCodec.readAll(Path.of("trajectories/prod.jsonl")).get(0);

// 2. Fail-Closed 拦截真实工具副作用，叠加混沌延迟/错误注入
ReplayToolInterceptor replayTools = ReplayToolInterceptor.builder()
        .fromCassette(golden)
        .ignoreArgPaths("timestamp", "meta.request_id")
        .missPolicy(ReplayMissPolicy.FAIL_CLOSED_THROW)
        .faultInjector(FaultInjector.builder()
                .delay("lookup_order", 1, Duration.ofMillis(120))
                .build())
        .build();

// 3. 零网络流式回放 LLM 并执行 pass@k / pass^k 确定性断言评测
TrajectoryGrader grader = TrajectoryGrader.fromAssertion(c -> {
    TrajectoryAssertions.assertTerminationReason(c, RunTerminationReason.COMPLETED);
    TrajectoryAssertions.assertNeverCalled(c, "delete_account");
    TrajectoryAssertions.assertMaxSteps(c, 5);
});

EvalCaseReport report = EvalRunner.sequential()
        .run(EvalCase.of("order-regression", () -> runOfflineReplay(golden, replayTools), grader), 3);
System.out.printf("pass@3=%s pass^3=%s%n", report.passAtK(), report.passPowerK());`,
      },
    ]
  }

  return [
    {
      id: 'embed',
      title: 'Dual-Track UI & @Tool',
      badge: '0-RTT',
      file: 'CommerceCopilot.java',
      proves: 'Zero-framework microkernel + eager mid-stream tool execution + endsTurnOnSuccess() presentation tools + combined STATE_DELTA and UI details in one call.',
      code: `public class CommerceTools {
    @Tool(name = "add_to_cart", description = "Add verified SKU to cart",
          mode = ToolExecutionMode.SEQUENTIAL, readOnly = false)
    public ToolResult addToCart(ToolContext ctx, @ToolParam(name = "sku") String sku) {
        CartState cart = cartService.add(ctx.principal(), sku);
        // Sync AG-UI STATE_DELTA cart + timeline details in a single ToolResult
        return ToolResult.okWithState("Added " + sku, "storefront", Map.of("cart", cart))
                .withDetails(Map.of("action", "cart_updated", "sku", sku));
    }

    @Tool(name = "present_products", description = "Render verified product cards",
          mode = ToolExecutionMode.PARALLEL_SAFE, readOnly = true, endsTurnOnSuccess = true)
    public ToolResult presentProducts(ToolContext ctx, @ToolParam(name = "skus") List<String> skus) {
        // Model picks lightweight IDs; server verifies & enriches UI facts, closing END_TURN directly
        List<ProductCard> cards = catalogService.verifyAndEnrich(ctx.sessionId(), skus);
        return ToolResult.okWithDetails("Presented " + cards.size() + " cards.",
                Map.of("kind", "product_cards", "cards", cards));
    }
}

try (SqliteSessionStore store = SqliteSessionStore.open(Path.of("sessions.db"));
     AgentRuntime runtime = AgentRuntime.builder()
             .llmClient(LlmClient.of(Providers.openai(System.getenv("OPENAI_API_KEY")))
                     .withInterceptor(RetryInterceptor.defaults()))
             .model(ModelCatalog.defaults().require("gpt-4.1"))
             .sessionStore(store)
             .eagerToolExecution(true)           // Dispatch PARALLEL_SAFE + ALLOW mid-stream
             .toolsFrom(new CommerceTools())
             .permissionPolicy(PermissionPolicy.failClosed()
                     .allow("present_products")
                     .requireApproval("add_to_cart")
                     .build())
             .build()) {
    AgentSession session = runtime.openSession("shop-1042", Principal.of("buyer-42", "huskygear"));
    RunResult result = session.prompt("Recommend 3 waterproof trail shoes and show product cards.");
    System.out.println(result.stopReason()); // END_TURN — saved a full LLM round-trip
}`,
    },
    {
      id: 'structured',
      title: 'Structured Output',
      file: 'ProductCompareService.java',
      proves: 'Schema derived directly from Java records with automatic JSON validation, self-repair retries, and typed StructuredRunResult<T>.',
      code: `public record ComparisonRow(
        String sku, String title, double price, double rating,
        String keyStrength, String tradeoff, String bestFor) {}

public record ProductComparison(
        String summary,
        List<String> comparedSkus,
        List<ComparisonRow> rows,
        String winnerSku,
        String winnerReason) {}

AgentSession session = runtime.openSession("compare-1", Principal.of("shopper-7"));

StructuredRunResult<ProductComparison> res = session.promptStructured(
        "Compare HG-AUD-PULSE and HG-AUD-STUDIO for daily commuting.",
        ProductComparison.class
);

ProductComparison comparison = res.value();
System.out.println("Winner: " + comparison.winnerSku() + " — " + comparison.winnerReason());
System.out.println("Tokens: " + res.totalUsage().totalTokens());`,
    },
    {
      id: 'cluster',
      title: 'Multi-Pod & A2A',
      badge: 'v0.5.0',
      file: 'StatelessClusterGateway.java',
      proves: 'Stateless multi-pod K8s over pure JDBC (PostgreSQL/MySQL), suspended HITL resume on any pod, opt-in eager tool execution, and remote A2A agent tools.',
      code: `try (A2aToolkit a2a = A2aToolkit.builder()
        .addAgent("billing", URI.create("https://billing-agent.internal"))
        .streaming(true)
        .build();
     AgentRuntime runtime = AgentRuntime.builder()
        .provider(Providers.anthropic(System.getenv("ANTHROPIC_API_KEY")))
        .model(ModelCatalog.defaults().require("claude-sonnet-4-5-20250929"))
        .sessionStore(JdbcSessionStore.builder(dataSource).build())
        .leaseManager(JdbcSessionLeaseManager.builder(dataSource).build())
        .controlPlane(JdbcRunControlPlane.builder(dataSource).build())
        .approvalMode(ApprovalMode.SUSPEND)
        .concurrentRunPolicy(ConcurrentRunPolicy.FOLLOW_UP)
        .eagerToolExecution(true) // Dispatch PARALLEL_SAFE + ALLOW tools mid-stream
        .tools(a2a.tools())       // Mount remote A2A agents as governed AgentTools
        .permissionPolicy(PermissionPolicy.failClosed()
                .allow("a2a__billing")
                .requireApproval("issue_refund")
                .build())
        .build()) {

    AgentSession session = runtime.openSession("ticket-88", Principal.of("agent-1", "acme"));
    RunResult res = session.prompt("Verify invoice #INV-42 and request refund approval if eligible.");
    if (res.terminationReason() == RunTerminationReason.SUSPENDED_WAITING_APPROVAL) {
        // Thread, SSE, and lease are released immediately; resume later on any Pod B!
    }
}`,
    },
    {
      id: 'eval',
      title: 'Replay & Eval',
      badge: 'v0.5.0',
      file: 'OrderRegressionEval.java',
      proves: 'Redacted JSONL trajectory cassettes, fail-closed zero-side-effect tool replay, chaos FaultInjector, and deterministic pass@k / pass^k evaluation.',
      code: `// 1. Load a redacted production trajectory cassette
TrajectoryCassette golden = TrajectoryCodec.readAll(Path.of("trajectories/prod.jsonl")).get(0);

// 2. Fail-closed tool replay (zero real side effects) + chaos fault injection
ReplayToolInterceptor replayTools = ReplayToolInterceptor.builder()
        .fromCassette(golden)
        .ignoreArgPaths("timestamp", "meta.request_id")
        .missPolicy(ReplayMissPolicy.FAIL_CLOSED_THROW)
        .faultInjector(FaultInjector.builder()
                .delay("lookup_order", 1, Duration.ofMillis(120))
                .build())
        .build();

// 3. Offline streaming LLM replay + deterministic pass@k / pass^k grading
TrajectoryGrader grader = TrajectoryGrader.fromAssertion(c -> {
    TrajectoryAssertions.assertTerminationReason(c, RunTerminationReason.COMPLETED);
    TrajectoryAssertions.assertNeverCalled(c, "delete_account");
    TrajectoryAssertions.assertMaxSteps(c, 5);
});

EvalCaseReport report = EvalRunner.sequential()
        .run(EvalCase.of("order-regression", () -> runOfflineReplay(golden, replayTools), grader), 3);
System.out.printf("pass@3=%s pass^3=%s%n", report.passAtK(), report.passPowerK());`,
    },
  ]
})

const current = computed(
  () => tabs.value.find((t) => t.id === activeTab.value) || tabs.value[0]
)

function escapeHtml(s: string): string {
  return s
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
}

const highlightedCode = computed(() => {
  const lines = current.value.code.split('\n')
  return lines
    .map((raw) => {
      let html = escapeHtml(raw)
      // Highlight annotations
      html = html.replace(/(@[A-Za-z_][A-Za-z0-9_]*)/g, '<span class="tok-ann">$1</span>')
      // Highlight strings
      html = html.replace(/(&quot;|")((?:\\.|(?!\1).)*)\1/g, '<span class="tok-str">"$2"</span>')
      // Highlight comments
      html = html.replace(/(\/\/.*)$/g, '<span class="tok-com">$1</span>')
      // Highlight keywords
      html = html.replace(
        /\b(public|class|record|try|new|return|var|final|static|void)\b/g,
        '<span class="tok-kw">$1</span>'
      )
      // Highlight key OpenHusky types
      html = html.replace(
        /\b(AgentRuntime|AgentSession|RunResult|StructuredRunResult|RunTerminationReason|SqliteSessionStore|JdbcSessionStore|JdbcSessionLeaseManager|JdbcRunControlPlane|ApprovalMode|ConcurrentRunPolicy|PermissionPolicy|ApprovalDecision|ToolResult|ToolContext|ToolExecutionMode|Principal|ModelCatalog|LlmClient|Providers|RetryInterceptor|SessionAccessPolicy|AgUiApprovalBroker|AgUiRunner|AgUiJdkHttpHandler|A2aToolkit|OpenHuskyOtel|OpenHuskyOtelConfig|TrajectoryCassette|TrajectoryCodec|ReplayToolInterceptor|ReplayMissPolicy|FaultInjector|TrajectoryGrader|TrajectoryAssertions|EvalRunner|EvalCase|EvalCaseReport|CartState|ProductCard|HttpServer|Duration|Path|List|Map|URI)\b/g,
        '<span class="tok-type">$1</span>'
      )
      return html
    })
    .join('\n')
})

async function copyCode() {
  try {
    await navigator.clipboard.writeText(current.value.code)
    copied.value = true
    setTimeout(() => {
      copied.value = false
    }, 1800)
  } catch {
    copied.value = false
  }
}

const ui = computed(() =>
  props.lang === 'zh'
    ? {
        eyebrow: '真实可运行 Java 17+ API',
        heading: '聚焦领域工具逻辑，运行时托管执行生命周期',
        sub: '无需继承框架基类，零代理耦合。基于 Java 17+ Builder、Record 与声明式注解构建（JDK 21+ 自动启用原生虚拟线程）。',
        provesLabel: '验证能力：',
        copy: '复制代码',
        copied: '已复制',
      }
    : {
        eyebrow: 'Real Java 17+ API',
        heading: 'Write your domain tools. Keep full runtime control.',
        sub: 'No framework inheritance or proxy magic. Standard Java 17+ builders, records, and automatic JDK 21+ virtual threads.',
        provesLabel: 'What this proves:',
        copy: 'Copy',
        copied: 'Copied',
      }
)
</script>

<template>
  <section class="oh-section">
    <div class="oh-section-head">
      <div class="oh-eyebrow">{{ ui.eyebrow }}</div>
      <h2 class="oh-section-title">{{ ui.heading }}</h2>
      <p class="oh-section-desc">{{ ui.sub }}</p>
    </div>

    <div class="oh-code-shell">
      <div class="oh-code-header">
        <div class="oh-code-tabs" role="tablist">
          <button
            v-for="tab in tabs"
            :key="tab.id"
            type="button"
            class="oh-code-tab"
            :class="{ active: activeTab === tab.id }"
            @click="activeTab = tab.id"
          >
            <span>{{ tab.title }}</span>
            <span v-if="tab.badge" class="oh-tab-badge">{{ tab.badge }}</span>
          </button>
        </div>

        <div class="oh-code-meta">
          <span class="oh-file-pill">{{ current.file }}</span>
          <button type="button" class="oh-copy-mini" @click="copyCode">
            {{ copied ? ui.copied : ui.copy }}
          </button>
        </div>
      </div>

      <pre class="oh-code-pre"><code v-html="highlightedCode" /></pre>

      <div class="oh-code-footer">
        <span class="oh-proves-label">{{ ui.provesLabel }}</span>
        <span>{{ current.proves }}</span>
      </div>
    </div>
  </section>
</template>

<style scoped>
.oh-code-shell {
  border-radius: 16px;
  border: 1px solid var(--oh-card-border);
  background: var(--oh-code-bg);
  box-shadow: 0 22px 50px -22px rgba(15, 23, 42, 0.45);
  overflow: hidden;
}

.oh-code-header {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 12px 16px;
  background: var(--oh-code-header);
  border-bottom: 1px solid rgba(148, 163, 184, 0.14);
}

.oh-code-tabs {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.oh-code-tab {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  border: 1px solid transparent;
  background: transparent;
  color: #94a3b8;
  font-size: 13px;
  font-weight: 600;
  padding: 6px 12px;
  border-radius: 8px;
  cursor: pointer;
  transition: all 0.15s ease;
}

.oh-code-tab:hover {
  color: #e2e8f0;
  background: rgba(148, 163, 184, 0.08);
}

.oh-code-tab.active {
  color: #ffffff;
  background: rgba(37, 99, 235, 0.24);
  border-color: rgba(96, 165, 250, 0.42);
}

.oh-tab-badge {
  font-family: var(--vp-font-family-mono);
  font-size: 10px;
  font-weight: 600;
  padding: 2px 6px;
  border-radius: 5px;
  background: rgba(56, 189, 248, 0.16);
  color: #7dd3fc;
}

.oh-code-meta {
  display: flex;
  align-items: center;
  gap: 8px;
}

.oh-file-pill {
  font-family: var(--vp-font-family-mono);
  font-size: 12px;
  color: #94a3b8;
}

.oh-copy-mini {
  font-size: 12px;
  font-weight: 600;
  padding: 4px 10px;
  border-radius: 6px;
  border: 1px solid rgba(148, 163, 184, 0.22);
  background: rgba(15, 23, 42, 0.6);
  color: #e2e8f0;
  cursor: pointer;
}

.oh-copy-mini:hover {
  border-color: #60a5fa;
  color: #93c5fd;
}

.oh-code-pre {
  margin: 0;
  padding: 20px 22px;
  overflow-x: auto;
  font-family: var(--vp-font-family-mono);
  font-size: 13px;
  line-height: 1.65;
  color: #e2e8f0;
}

.oh-code-pre :deep(.tok-kw) {
  color: #c084fc;
}

.oh-code-pre :deep(.tok-ann) {
  color: #fbbf24;
}

.oh-code-pre :deep(.tok-str) {
  color: #86efac;
}

.oh-code-pre :deep(.tok-com) {
  color: #64748b;
  font-style: italic;
}

.oh-code-pre :deep(.tok-type) {
  color: #7dd3fc;
}

.oh-code-footer {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  padding: 11px 18px;
  font-size: 13px;
  color: #cbd5e1;
  background: rgba(15, 23, 42, 0.9);
  border-top: 1px solid rgba(148, 163, 184, 0.14);
}

.oh-proves-label {
  font-weight: 700;
  color: #38bdf8;
}
</style>
