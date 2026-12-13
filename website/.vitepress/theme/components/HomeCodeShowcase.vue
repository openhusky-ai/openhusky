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
  file: string
  caption: string
  code: string
}

const activeTab = ref('quickstart')
const copied = ref(false)

const tabs = computed<TabItem[]>(() => {
  if (props.lang === 'zh') {
    return [
      {
        id: 'quickstart',
        title: '快速开始',
        file: 'OrderAssistant.java',
        caption: '纯 Java 17+ 声明式工具与默认拒绝权限策略，开箱即享 JDK 21+ 虚拟线程。',
        code: `public class OrderTools {
    @Tool(name = "lookup_order", description = "Fetch order status", readOnly = true)
    public ToolResult lookupOrder(@ToolParam(name = "orderId") String orderId) {
        return ToolResult.ok("Order " + orderId + ": shipped via Express.");
    }
}

try (AgentRuntime runtime = AgentRuntime.builder()
        .provider(Providers.openai(System.getenv("OPENAI_API_KEY")))
        .model(ModelCatalog.defaults().require("gpt-4.1"))
        .toolsFrom(new OrderTools())
        .permissionPolicy(PermissionPolicy.failClosed().allow("lookup_order").build())
        .build()) {
    AgentSession session = runtime.openSession("order-42", Principal.of("alice", "acme"));
    RunResult result = session.prompt("Where is my order #ORD-1024?");
    System.out.println(result.finalText());
}`,
      },
      {
        id: 'guardrails',
        title: '护栏与配额',
        file: 'GovernedRuntime.java',
        caption: '将输入/流式输出脱敏、关键词拦截、租户配额与写操作审批直接嵌入运行时。',
        code: `var quota = InMemoryTenantQuotaPolicy.builder()
        .maxConcurrentRuns(10)
        .requestsPerMinute(120)
        .maxDailyCostUsd(25.0)
        .build();

var pii = RegexPiiGuardrail.builder().mode(RegexPiiGuardrail.Mode.REDACT).build();
var blocklist = KeywordBlocklistGuardrail.builder().keywords("DROP TABLE", "sk-live").build();

AgentRuntime runtime = AgentRuntime.builder()
        .provider(Providers.anthropic(System.getenv("ANTHROPIC_API_KEY")))
        .model(ModelCatalog.defaults().require("claude-sonnet-4-5-20250929"))
        .inputGuardrail(pii).inputGuardrail(blocklist)
        .outputStreamGuardrail(pii)
        .quotaPolicy(quota)
        .permissionPolicy(PermissionPolicy.failClosed()
                .allowReadOnlyTools().requireApprovalForWrites().build())
        .build();`,
      },
      {
        id: 'flow',
        title: '多 Agent 与编排',
        file: 'SupportFlow.java',
        caption: '通过专家画像（AgentProfile）与确定性 Flow 管道组合多智能体工作流。',
        code: `var billing = AgentProfile.builder("billing")
        .description("Handles invoices and refund requests")
        .systemPrompt("Verify invoice status before issuing refunds.")
        .toolsFrom(new BillingTools())
        .build();

FlowNode pipeline = Flows.sequential("support-pipeline",
        Flows.agent("triage", triageRuntime)
                .inputTemplate("Classify ticket: {{input}}")
                .outputKey("category")
                .build(),
        Flows.agent("resolver", billingRuntime)
                .inputTemplate("Resolve [{{category}}] ticket: {{input}}")
                .outputKey("resolution")
                .build());

FlowResult result = Flows.run(pipeline, FlowContext.of("ticket-99", "Double charge on #INV-42"));
System.out.println(result.status() + " -> " + result.output());`,
      },
      {
        id: 'durable',
        title: '持久执行',
        file: 'DurableRefundWorker.java',
        caption: '通过 JdbcCluster + DurableTurnRuntime 获得防脑裂租约、工具 WAL 与跨 Pod 恢复能力。',
        code: `// 1. 从单一 DataSource 装配全套无状态集群与持久存储
JdbcCluster cluster = JdbcCluster.builder(dataSource).schemaAutoInit(true).build();

AgentRuntime runtime = AgentRuntime.builder()
        .provider(Providers.openai(System.getenv("OPENAI_API_KEY")))
        .model(ModelCatalog.defaults().require("gpt-4.1"))
        .toolsFrom(new OrderTools())
        .permissionPolicy(PermissionPolicy.failClosed()
                .allow("lookup_order").requireApproval("refund_order").build())
        .approvalMode(ApprovalMode.SUSPEND)
        .sessionStore(cluster.sessionStore())
        .leaseManager(cluster.leaseManager())
        .controlPlane(cluster.controlPlane())
        .turnStore(cluster.turnStore())
        .toolExecutionJournal(cluster.toolExecutionJournal())
        .approvalStore(cluster.approvalStore())
        .build();

// 2. 启动虚拟线程 DurableTurnRuntime 并提交幂等持久轮次
try (DurableTurnRuntime durable = DurableTurnRuntime.builder(runtime)
        .instanceId("pod-a")
        .reconciliationPolicy((op, turn, info, res) -> "ops-admin".equals(op.id()))
        .build()) {
    Principal alice = Principal.of("alice", "acme");
    TurnRecord submitted = durable.submit(alice, TurnSubmission
            .builder("order-42", "Refund #ORD-555")
            .idempotencyKey("req-2026-01")
            .build());
    TurnRecord done = durable.awaitCompletion(alice, submitted.turnId(), Duration.ofSeconds(30));
    System.out.println(done.status() + " -> " + done.finalOutputText());
}`,
      },
      {
        id: 'devui',
        title: 'DevUI 与评测',
        file: 'WorkbenchAndEval.java',
        caption: '一行启动本地 DevUI 调试台，并基于声明式 EvalSet 离线生成 HTML 评测报告。',
        code: `// 1. 一行启动本地嵌入式 DevUI（默认仅绑定 127.0.0.1）
try (OpenHuskyDevUi devUi = OpenHuskyDevUi.serve(runtime, 8089)) {
    System.out.println("DevUI ready at " + devUi.baseUrl());
}

// 2. 运行离线回归评测集并输出单文件 HTML 报告
EvalSet suite = EvalSetLoader.fromPath(Path.of("evals/support-suite.json"));
EvalSetReport report = EvalSetRunner.builder(runtime)
        .candidateLabel("v0.7.2")
        .skipLlmJudge(true)
        .build()
        .run(suite);

HtmlEvalReportRenderer.writeReport(Path.of("target/eval-report.html"), report);
System.out.printf("pass@k=%.0f%% pass^k=%.0f%%%n",
        report.summary().overallPassAtKRate() * 100,
        report.summary().overallPassPowerKRate() * 100);`,
      },
    ]
  }

  return [
    {
      id: 'quickstart',
      title: 'Quickstart',
      file: 'OrderAssistant.java',
      caption: 'Plain Java 17+ tools and fail-closed permissions with automatic JDK 21 virtual threads.',
      code: `public class OrderTools {
    @Tool(name = "lookup_order", description = "Fetch order status", readOnly = true)
    public ToolResult lookupOrder(@ToolParam(name = "orderId") String orderId) {
        return ToolResult.ok("Order " + orderId + ": shipped via Express.");
    }
}

try (AgentRuntime runtime = AgentRuntime.builder()
        .provider(Providers.openai(System.getenv("OPENAI_API_KEY")))
        .model(ModelCatalog.defaults().require("gpt-4.1"))
        .toolsFrom(new OrderTools())
        .permissionPolicy(PermissionPolicy.failClosed().allow("lookup_order").build())
        .build()) {
    AgentSession session = runtime.openSession("order-42", Principal.of("alice", "acme"));
    RunResult result = session.prompt("Where is my order #ORD-1024?");
    System.out.println(result.finalText());
}`,
    },
    {
      id: 'guardrails',
      title: 'Guardrails & Quotas',
      file: 'GovernedRuntime.java',
      caption: 'Enforce PII redaction, keyword blocklists, tenant quotas, and write approvals in-process.',
      code: `var quota = InMemoryTenantQuotaPolicy.builder()
        .maxConcurrentRuns(10)
        .requestsPerMinute(120)
        .maxDailyCostUsd(25.0)
        .build();

var pii = RegexPiiGuardrail.builder().mode(RegexPiiGuardrail.Mode.REDACT).build();
var blocklist = KeywordBlocklistGuardrail.builder().keywords("DROP TABLE", "sk-live").build();

AgentRuntime runtime = AgentRuntime.builder()
        .provider(Providers.anthropic(System.getenv("ANTHROPIC_API_KEY")))
        .model(ModelCatalog.defaults().require("claude-sonnet-4-5-20250929"))
        .inputGuardrail(pii).inputGuardrail(blocklist)
        .outputStreamGuardrail(pii)
        .quotaPolicy(quota)
        .permissionPolicy(PermissionPolicy.failClosed()
                .allowReadOnlyTools().requireApprovalForWrites().build())
        .build();`,
    },
    {
      id: 'flow',
      title: 'Handoff & Flow',
      file: 'SupportFlow.java',
      caption: 'Compose specialist AgentProfiles and deterministic Flow pipelines without graph bloat.',
      code: `var billing = AgentProfile.builder("billing")
        .description("Handles invoices and refund requests")
        .systemPrompt("Verify invoice status before issuing refunds.")
        .toolsFrom(new BillingTools())
        .build();

FlowNode pipeline = Flows.sequential("support-pipeline",
        Flows.agent("triage", triageRuntime)
                .inputTemplate("Classify ticket: {{input}}")
                .outputKey("category")
                .build(),
        Flows.agent("resolver", billingRuntime)
                .inputTemplate("Resolve [{{category}}] ticket: {{input}}")
                .outputKey("resolution")
                .build());

FlowResult result = Flows.run(pipeline, FlowContext.of("ticket-99", "Double charge on #INV-42"));
System.out.println(result.status() + " -> " + result.output());`,
    },
    {
      id: 'durable',
      title: 'Durable Turn',
      file: 'DurableRefundWorker.java',
      caption: 'Enforce fencing leases, tool WAL journaling, and cross-pod recovery via JdbcCluster + DurableTurnRuntime.',
      code: `// 1. Wire all cluster & durable stores from a single DataSource
JdbcCluster cluster = JdbcCluster.builder(dataSource).schemaAutoInit(true).build();

AgentRuntime runtime = AgentRuntime.builder()
        .provider(Providers.openai(System.getenv("OPENAI_API_KEY")))
        .model(ModelCatalog.defaults().require("gpt-4.1"))
        .toolsFrom(new OrderTools())
        .permissionPolicy(PermissionPolicy.failClosed()
                .allow("lookup_order").requireApproval("refund_order").build())
        .approvalMode(ApprovalMode.SUSPEND)
        .sessionStore(cluster.sessionStore())
        .leaseManager(cluster.leaseManager())
        .controlPlane(cluster.controlPlane())
        .turnStore(cluster.turnStore())
        .toolExecutionJournal(cluster.toolExecutionJournal())
        .approvalStore(cluster.approvalStore())
        .build();

// 2. Start virtual-thread DurableTurnRuntime & submit an idempotent turn
try (DurableTurnRuntime durable = DurableTurnRuntime.builder(runtime)
        .instanceId("pod-a")
        .reconciliationPolicy((op, turn, info, res) -> "ops-admin".equals(op.id()))
        .build()) {
    Principal alice = Principal.of("alice", "acme");
    TurnRecord submitted = durable.submit(alice, TurnSubmission
            .builder("order-42", "Refund #ORD-555")
            .idempotencyKey("req-2026-01")
            .build());
    TurnRecord done = durable.awaitCompletion(alice, submitted.turnId(), Duration.ofSeconds(30));
    System.out.println(done.status() + " -> " + done.finalOutputText());
}`,
    },
    {
      id: 'devui',
      title: 'DevUI & Eval',
      file: 'WorkbenchAndEval.java',
      caption: 'Start a local DevUI workbench in one line and generate offline HTML eval reports.',
      code: `// 1. Launch embedded DevUI workbench on 127.0.0.1:8089
try (OpenHuskyDevUi devUi = OpenHuskyDevUi.serve(runtime, 8089)) {
    System.out.println("DevUI ready at " + devUi.baseUrl());
}

// 2. Run declarative EvalSet offline & export an HTML dashboard
EvalSet suite = EvalSetLoader.fromPath(Path.of("evals/support-suite.json"));
EvalSetReport report = EvalSetRunner.builder(runtime)
        .candidateLabel("v0.7.2")
        .skipLlmJudge(true)
        .build()
        .run(suite);

HtmlEvalReportRenderer.writeReport(Path.of("target/eval-report.html"), report);
System.out.printf("pass@k=%.0f%% pass^k=%.0f%%%n",
        report.summary().overallPassAtKRate() * 100,
        report.summary().overallPassPowerKRate() * 100);`,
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

const KEYWORDS = new Set([
  'public', 'class', 'record', 'try', 'new', 'return', 'var', 'final', 'static', 'void', 'true', 'false',
])

const TYPES = new Set([
  'AgentRuntime', 'AgentSession', 'RunResult', 'ToolResult', 'Principal', 'ModelCatalog',
  'Providers', 'PermissionPolicy', 'InMemoryTenantQuotaPolicy', 'RegexPiiGuardrail',
  'KeywordBlocklistGuardrail', 'Mode', 'AgentProfile', 'FlowNode', 'Flows', 'FlowResult',
  'FlowContext', 'OpenHuskyDevUi', 'EvalSet', 'EvalSetLoader', 'EvalSetReport',
  'EvalSetRunner', 'HtmlEvalReportRenderer', 'OrderTools', 'BillingTools', 'String',
  'System', 'Path', 'JdbcCluster', 'DurableTurnRuntime', 'TurnSubmission', 'TurnRecord',
  'ApprovalMode', 'Duration',
])

const TOKEN_RE = /(\/\/.*$)|("(?:\\.|[^"\\])*")|(@[A-Za-z_][A-Za-z0-9_]*)|\b([A-Za-z_][A-Za-z0-9_]*)\b/g

function highlightLine(line: string): string {
  let out = ''
  let last = 0
  TOKEN_RE.lastIndex = 0
  let match: RegExpExecArray | null
  while ((match = TOKEN_RE.exec(line)) !== null) {
    if (match.index > last) {
      out += escapeHtml(line.slice(last, match.index))
    }
    const [full, comment, str, ann, ident] = match
    if (comment) {
      out += `<span class="tok-com">${escapeHtml(comment)}</span>`
    } else if (str) {
      out += `<span class="tok-str">${escapeHtml(str)}</span>`
    } else if (ann) {
      out += `<span class="tok-ann">${escapeHtml(ann)}</span>`
    } else if (ident) {
      if (KEYWORDS.has(ident)) {
        out += `<span class="tok-kw">${escapeHtml(ident)}</span>`
      } else if (TYPES.has(ident)) {
        out += `<span class="tok-type">${escapeHtml(ident)}</span>`
      } else {
        out += escapeHtml(ident)
      }
    } else {
      out += escapeHtml(full)
    }
    last = match.index + full.length
  }
  if (last < line.length) {
    out += escapeHtml(line.slice(last))
  }
  return out
}

const highlightedCode = computed(() =>
  current.value.code.split('\n').map(highlightLine).join('\n')
)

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
        eyebrow: '简洁的 Java API',
        heading: '写业务工具，运行时兜底其余一切',
        sub: '无需继承框架基类，零注解代理黑盒。用标准 Java 17+ Builder 构建安全、可观测、可评测的生产级智能体。',
        copy: '复制',
        copied: '已复制',
      }
    : {
        eyebrow: 'Idiomatic Java API',
        heading: 'Write your tools. Let the runtime handle the rest.',
        sub: 'Standard Java 17+ builders with zero framework inheritance or proxy magic—verified directly against the 0.7.2 codebase.',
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
        <div class="oh-code-left">
          <div class="oh-win-dots" aria-hidden="true">
            <span />
            <span />
            <span />
          </div>
          <div class="oh-code-tabs" role="tablist">
            <button
              v-for="tab in tabs"
              :key="tab.id"
              type="button"
              class="oh-code-tab"
              :class="{ active: activeTab === tab.id }"
              @click="activeTab = tab.id"
            >
              {{ tab.title }}
            </button>
          </div>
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
        <span class="oh-footer-dot" />
        <span>{{ current.caption }}</span>
      </div>
    </div>
  </section>
</template>

<style scoped>
.oh-code-shell {
  border-radius: 16px;
  border: 1px solid var(--oh-code-border);
  background: var(--oh-code-bg);
  box-shadow: var(--oh-shadow-code);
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
  border-bottom: 1px solid var(--oh-code-border);
}

.oh-code-left {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 14px;
}

.oh-win-dots {
  display: inline-flex;
  gap: 6px;
  padding-left: 2px;
}

.oh-win-dots span {
  width: 10px;
  height: 10px;
  border-radius: 50%;
  background: rgba(148, 163, 184, 0.28);
}

.oh-code-tabs {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
}

.oh-code-tab {
  border: 1px solid transparent;
  background: transparent;
  color: #94a3b8;
  font-size: 13px;
  font-weight: 600;
  padding: 6px 12px;
  border-radius: 8px;
  cursor: pointer;
  transition: color 0.15s ease, background-color 0.15s ease, border-color 0.15s ease;
}

.oh-code-tab:hover {
  color: #e2e8f0;
  background: rgba(148, 163, 184, 0.08);
}

.oh-code-tab.active {
  color: #f8fafc;
  background: rgba(37, 99, 235, 0.26);
  border-color: rgba(96, 165, 250, 0.38);
}

.oh-code-meta {
  display: flex;
  align-items: center;
  gap: 10px;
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
  background: rgba(15, 23, 42, 0.7);
  color: #e2e8f0;
  cursor: pointer;
  transition: border-color 0.15s ease, color 0.15s ease;
}

.oh-copy-mini:hover {
  border-color: #60a5fa;
  color: #93c5fd;
}

.oh-code-pre {
  margin: 0;
  padding: 22px 24px;
  overflow-x: auto;
  font-family: var(--vp-font-family-mono);
  font-size: 13px;
  line-height: 1.68;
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
  align-items: center;
  gap: 10px;
  padding: 12px 20px;
  font-size: 13px;
  color: #cbd5e1;
  background: rgba(15, 23, 42, 0.85);
  border-top: 1px solid var(--oh-code-border);
}

.oh-footer-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: #38bdf8;
  flex-shrink: 0;
}
</style>
