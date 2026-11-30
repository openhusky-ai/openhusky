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
        title: '嵌入运行时与 @Tool',
        file: 'OrderAgent.java',
        proves: '零 Spring / 零反射代理框架，纯 JDK 21 声明式 @Tool、SQLite 会话树与 Fail-Closed 审批一步到位。',
        code: `public class OrderTools {
    @Tool(name = "lookup_order", description = "Query order status",
          mode = ToolExecutionMode.PARALLEL_SAFE, readOnly = true)
    public ToolResult lookupOrder(
            ToolContext ctx,
            @ToolParam(name = "orderId") String orderId) {
        ctx.emitProgress("Checking warehouse ledger for " + orderId);
        return ToolResult.ok("{\"orderId\":\"" + orderId + "\",\"status\":\"SHIPPED\"}");
    }
}

try (SqliteSessionStore store = SqliteSessionStore.open(Path.of("sessions.db"));
     AgentRuntime runtime = AgentRuntime.builder()
             .llmClient(LlmClient.of(Providers.openai(System.getenv("OPENAI_API_KEY")))
                     .withInterceptor(RetryInterceptor.defaults()))
             .model(ModelCatalog.defaults().require("gpt-4.1"))
             .sessionStore(store)
             .toolsFrom(new OrderTools())
             .permissionPolicy(PermissionPolicy.failClosed()
                     .allow("lookup_order")
                     .requireApproval("refund_order")
                     .build())
             .approvalHandler((req, signal) -> ApprovalDecision.approveOnce())
             .build()) {

    AgentSession session = runtime.openSession("order-1042", Principal.of("buyer-42"));
    RunResult result = session.prompt("Check order #1042 and summarize delivery ETA.");
    System.out.println(result.finalText());
}`,
      },
      {
        id: 'structured',
        title: '强类型结构化输出',
        badge: 'v0.2 / main',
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
        id: 'guardrails',
        title: '多租户隔离与生产防护',
        badge: 'v0.2 / main',
        file: 'SupportGateway.java',
        proves: '原生多租户会话隔离（401/403）、AG-UI SSE 流式服务与 OpenTelemetry GenAI 并发虚拟线程追踪。',
        code: `AgUiApprovalBroker broker = new AgUiApprovalBroker(Duration.ofMinutes(5));

AgentRuntime.Builder builder = AgentRuntime.builder()
        .provider(Providers.anthropic(System.getenv("ANTHROPIC_API_KEY")))
        .model(ModelCatalog.defaults().require("claude-sonnet-4-5-20250929"))
        .sessionStore(sharedSqliteStore)
        .sessionAccessPolicy(SessionAccessPolicy.TENANT_ISOLATED)
        .toolsFrom(new SupportTools())
        .permissionPolicy(PermissionPolicy.failClosed()
                .allowReadOnlyTools()
                .requireApproval("issue_refund", "escalate_to_human")
                .build())
        .approvalHandler(broker)
        .eventListener((ctx, ev) -> auditLog.record(ctx.principal(), ev));

OpenHuskyOtel.install(builder, GlobalOpenTelemetry.get(),
        OpenHuskyOtelConfig.builder().agentName("support-desk").build());

AgUiRunner runner = AgUiRunner.builder(builder.build()).approvalBroker(broker).build();
HttpServer server = HttpServer.create(new InetSocketAddress(8080), 0);
server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
server.createContext("/agui", AgUiJdkHttpHandler.builder(runner)
        .principalResolver(bearerJwtToPrincipalResolver)
        .build());
server.start();`,
      },
    ]
  }

  return [
    {
      id: 'embed',
      title: 'Embed & @Tool',
      file: 'OrderAgent.java',
      proves: 'Declarative Java 21 @Tool methods, SQLite WAL+FTS5 persistence, and fail-closed HITL approvals with zero framework lock-in.',
      code: `public class OrderTools {
    @Tool(name = "lookup_order", description = "Query order status",
          mode = ToolExecutionMode.PARALLEL_SAFE, readOnly = true)
    public ToolResult lookupOrder(
            ToolContext ctx,
            @ToolParam(name = "orderId") String orderId) {
        ctx.emitProgress("Checking warehouse ledger for " + orderId);
        return ToolResult.ok("{\\"orderId\\":\\"" + orderId + "\\",\\"status\\":\\"SHIPPED\\"}");
    }
}

try (SqliteSessionStore store = SqliteSessionStore.open(Path.of("sessions.db"));
     AgentRuntime runtime = AgentRuntime.builder()
             .llmClient(LlmClient.of(Providers.openai(System.getenv("OPENAI_API_KEY")))
                     .withInterceptor(RetryInterceptor.defaults()))
             .model(ModelCatalog.defaults().require("gpt-4.1"))
             .sessionStore(store)
             .toolsFrom(new OrderTools())
             .permissionPolicy(PermissionPolicy.failClosed()
                     .allow("lookup_order")
                     .requireApproval("refund_order")
                     .build())
             .approvalHandler((req, signal) -> ApprovalDecision.approveOnce())
             .build()) {

    AgentSession session = runtime.openSession("order-1042", Principal.of("buyer-42"));
    RunResult result = session.prompt("Check order #1042 and summarize delivery ETA.");
    System.out.println(result.finalText());
}`,
    },
    {
      id: 'structured',
      title: 'Structured Output',
      badge: 'v0.2 / main',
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
      id: 'guardrails',
      title: 'Production Guardrails',
      badge: 'v0.2 / main',
      file: 'SupportGateway.java',
      proves: 'Tenant-isolated sessions (401/403), AG-UI SSE streaming over JDK HttpServer, and OpenTelemetry GenAI virtual-thread spans.',
      code: `AgUiApprovalBroker broker = new AgUiApprovalBroker(Duration.ofMinutes(5));

AgentRuntime.Builder builder = AgentRuntime.builder()
        .provider(Providers.anthropic(System.getenv("ANTHROPIC_API_KEY")))
        .model(ModelCatalog.defaults().require("claude-sonnet-4-5-20250929"))
        .sessionStore(sharedSqliteStore)
        .sessionAccessPolicy(SessionAccessPolicy.TENANT_ISOLATED)
        .toolsFrom(new SupportTools())
        .permissionPolicy(PermissionPolicy.failClosed()
                .allowReadOnlyTools()
                .requireApproval("issue_refund", "escalate_to_human")
                .build())
        .approvalHandler(broker)
        .eventListener((ctx, ev) -> auditLog.record(ctx.principal(), ev));

OpenHuskyOtel.install(builder, GlobalOpenTelemetry.get(),
        OpenHuskyOtelConfig.builder().agentName("support-desk").build());

AgUiRunner runner = AgUiRunner.builder(builder.build()).approvalBroker(broker).build();
HttpServer server = HttpServer.create(new InetSocketAddress(8080), 0);
server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
server.createContext("/agui", AgUiJdkHttpHandler.builder(runner)
        .principalResolver(bearerJwtToPrincipalResolver)
        .build());
server.start();`,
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
        /\b(AgentRuntime|AgentSession|RunResult|StructuredRunResult|SqliteSessionStore|PermissionPolicy|ApprovalDecision|ToolResult|ToolContext|ToolExecutionMode|Principal|ModelCatalog|LlmClient|Providers|RetryInterceptor|SessionAccessPolicy|AgUiApprovalBroker|AgUiRunner|AgUiJdkHttpHandler|OpenHuskyOtel|OpenHuskyOtelConfig|HttpServer|Duration|Path|List)\b/g,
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
        eyebrow: '真实可运行 Java 21 API',
        heading: '写业务工具，剩下的交给运行时',
        sub: '无需继承基类，无需 Spring 注解魔法。纯 Java 21 Builder 与注解驱动，开箱即用。',
        provesLabel: '验证能力：',
        copy: '复制代码',
        copied: '已复制',
      }
    : {
        eyebrow: 'Real Java 21 API',
        heading: 'Write your domain tools. Keep full runtime control.',
        sub: 'No framework inheritance or proxy magic. Pure JDK 21 builders, records, and virtual threads.',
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
