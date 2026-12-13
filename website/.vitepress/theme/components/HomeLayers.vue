<script setup lang="ts">
import { computed, ref } from 'vue'

const props = withDefaults(
  defineProps<{
    lang?: 'en' | 'zh'
    part?: 'layers' | 'faq' | 'all'
  }>(),
  { lang: 'en', part: 'all' }
)

const activeLayerId = ref<'durable' | 'harness' | 'loop'>('durable')

const copy = computed(() =>
  props.lang === 'zh'
    ? {
        eyebrow: '三层渐进式架构 · 0.7.2',
        heading: '一套微内核，从单机进程平滑演进至抗崩溃集群',
        sub: '无需在进程内与分布式之间重写智能体代码。按需开启治理与持久执行能力，底层始终由统一的虚拟线程推理循环驱动。',
        layers: [
          {
            id: 'durable' as const,
            badge: 'L3 · 持久执行层',
            title: 'Durable Execution（DurableTurnRuntime & DurableTurnHost）',
            summary:
              '基于纯 JDBC 或自定义 SPI 的持久轮次队列、防脑裂租约（Fencing Leases）、工具执行 WAL 日志、不确定副作用失败关闭与人工对账、跨节点 HITL 审批以及支持 Last-Event-ID 的可续传 SSE 流。',
            chips: [
              'FIFO 持久轮次队列',
              'DB 时钟 Fencing Leases',
              'WAL 工具日志与对账',
              '跨 Pod HITL',
              'Last-Event-ID SSE',
            ],
            linkText: '探索持久执行文档 →',
            link: '/zh/durable/',
            accent: 'indigo',
          },
          {
            id: 'harness' as const,
            badge: 'L2 · 治理与工作台层',
            title: 'Agent Harness & Governance',
            summary:
              '只追加树状会话、上下文自动压缩、产物（Artifacts）/ 记忆 / RAG 检索、渐进式 Skills、同会话交接 / 子代理 / Flow 编排、L0–L4 分层执行沙箱，以及默认拒绝权限与租户配额护栏。',
            chips: [
              '树状会话与压缩',
              'Artifacts / Memory / RAG',
              'Skills & Flow 编排',
              'L0–L4 执行沙箱',
              '护栏与租户配额',
            ],
            linkText: '查看架构与设计原则 →',
            link: '/zh/guide/architecture',
            accent: 'cyan',
          },
          {
            id: 'loop' as const,
            badge: 'L1 · 统一执行内核',
            title: 'Unified Agent Loop（AgentLoop + TurnExecutionHost）',
            summary:
              '零框架依赖的 Java 17+ / JDK 21+ 原生虚拟线程推理内核，同时驱动进程内直连运行与持久工作节点：统一流式 LLM 网关、并发安全工具预判、及早并行 @Tool 执行与精确状态投影。',
            chips: [
              '零框架 Java 17+ / JDK 21+',
              '统一 AgentLoop 内核',
              '多协议流式网关',
              '及早并行 @Tool',
            ],
            linkText: '五分钟快速开始 →',
            link: '/zh/guide/getting-started',
            accent: 'blue',
          },
        ],
        faqEyebrow: '开始前，你可能想了解',
        faqHeading: '核心设计决策与生产边界',
        faqSub: '快速厘清单机嵌入式运行、崩溃恢复与多节点部署之间的选型边界。',
        faqs: [
          {
            q: '进程内直连（Direct）与持久执行（Durable）有什么区别，如何选择？',
            a: '进程内直连通过 AgentSession.prompt() 在调用方虚拟线程上就地运行，不涉及持久队列，适合低延迟对话、CLI 工具和本地任务；当你要求服务重启或 Pod 缩容后未完成任务能自动断点恢复、支持跨节点挂起审批或按会话严格排队时，只需将 TurnStore、ToolExecutionJournal 和 ApprovalStore 装配给 DurableTurnRuntime 即可切换，Agent 定义与工具代码无需重写。',
          },
          {
            q: '工具执行到一半发生 kill -9 进程崩溃，OpenHusky 如何恢复？',
            a: '每个工具调用都携带基于会话、逻辑轮次与预分配消息 ID 计算的稳定 69 字符 ToolContext.idempotencyKey()，并遵循 ToolRecoveryPolicy：已提交结果的工具直接从 ToolExecutionJournal 命中记忆化返回，绝不重复执行；中断的只读工具（AUTO_RETRY）在健康节点接管租约并递增 fencing_token 后自动重试；而中断的写操作工具默认失败关闭并进入 SUSPENDED_UNKNOWN_EFFECT，防止模型换个调用 ID 重复扣款或写入，交由具备 TurnReconciliationPolicy 权限的运维人员核销对账后恢复。',
          },
          {
            q: '单机 SQLite 开发与多节点 PostgreSQL / MySQL 部署有什么差异？',
            a: 'openhusky-session-sqlite 面向桌面端、CLI 与单节点应用提供零运维本地 WAL + FTS5 树状会话存储；openhusky-session-jdbc 与 openhusky-cluster-jdbc 则面向多副本无状态 Pod 提供基于 PostgreSQL / MySQL / H2 数据库服务器时钟的分布式租约、两阶段控制面、持久轮次队列与可续传事件流。',
          },
          {
            q: '如果团队不使用 JDBC，能否接入自研或现有分布式存储？',
            a: '可以。openhusky-core 中没有任何 java.sql.* 依赖，持久执行完全由纯 Java SPI 驱动。你可以实现 TurnStore、ToolExecutionJournal、ApprovalStore、SessionLeaseManager、RunControlPlane 与 EventStreamLog 对接 Redis、MongoDB 等存储，或者直接通过 DurableExecutionBridge 将单轮执行桥接到外部任务调度框架中。',
          },
        ],
        faqLinkText: '阅读完整常见问题（FAQ）→',
        faqLink: '/zh/manual/faq',
      }
    : {
        eyebrow: 'Three-Layer Progressive Architecture · 0.7.2',
        heading: 'One Microkernel. From Embedded Loop to Crash-Resilient Cluster.',
        sub: 'Keep one Agent definition and tool codebase. Adopt governance and durable execution incrementally over the same virtual-thread reasoning loop.',
        layers: [
          {
            id: 'durable' as const,
            badge: 'L3 · Durable Execution',
            title: 'Durable Execution (DurableTurnRuntime & DurableTurnHost)',
            summary:
              'Persistent per-session FIFO turn queue, DB-clock fencing leases, WAL tool execution journaling, fail-closed unknown-effect protection & operator reconciliation, cross-pod HITL approvals, and Last-Event-ID resumable SSE.',
            chips: [
              'Persistent Turn Queue',
              'Fencing Leases',
              'Tool WAL & Reconciliation',
              'Cross-Pod HITL',
              'Last-Event-ID SSE',
            ],
            linkText: 'Explore Durable Execution →',
            link: '/durable/',
            accent: 'indigo',
          },
          {
            id: 'harness' as const,
            badge: 'L2 · Harness & Governance',
            title: 'Agent Harness & Governance',
            summary:
              'Append-only tree sessions, automatic context compaction, Artifacts / Memory / RAG, progressive Agent Skills, same-session handoffs / subagents / Flow pipelines, L0–L4 sandboxes, and fail-closed guardrails & tenant quotas.',
            chips: [
              'Tree Sessions & Compaction',
              'Artifacts, Memory & RAG',
              'Skills & Flow Pipelines',
              'L0–L4 Sandboxes',
              'Guardrails & Quotas',
            ],
            linkText: 'Read Architecture & Design →',
            link: '/guide/architecture',
            accent: 'cyan',
          },
          {
            id: 'loop' as const,
            badge: 'L1 · Unified Execution Core',
            title: 'Unified Agent Loop (AgentLoop + TurnExecutionHost)',
            summary:
              'Single zero-framework Java 17+ / JDK 21+ Virtual Thread engine powering both in-process direct runs and durable workers: multi-protocol streaming LLM gateway, eager parallel @Tool execution, and deterministic projections.',
            chips: [
              'Zero-Framework Java 17+ / 21+',
              'Unified AgentLoop',
              'Streaming LLM Gateway',
              'Eager Parallel @Tool',
            ],
            linkText: 'Jump to Quickstart →',
            link: '/guide/getting-started',
            accent: 'blue',
          },
        ],
        faqEyebrow: 'Before You Start',
        faqHeading: 'Practical Architecture & Recovery Questions',
        faqSub: 'Clear operational answers on direct runs vs. durable turns, crash boundaries, and pluggable storage.',
        faqs: [
          {
            q: 'When should I use In-Process Direct mode vs. Durable Execution?',
            a: 'Use Direct mode (AgentSession.prompt()) when you want lowest-latency inline execution on the caller virtual thread with zero queue overhead—ideal for interactive local tools, CLIs, and short request/response flows. Enable Durable Execution (DurableTurnRuntime) when turns must survive pod restarts or kill -9 crashes, queue strictly per session across pods, or suspend for long-lived human approvals without holding a thread.',
          },
          {
            q: 'What happens if a worker pod receives kill -9 mid-tool execution?',
            a: 'Every tool invocation carries a stable 69-character ToolContext.idempotencyKey() and a ToolRecoveryPolicy. Journal-committed tool results are memoized on recovery and never re-executed. Interrupted read-only tools (AUTO_RETRY) re-run safely once a healthy worker reclaims the expired lease and advances fencing_token. Interrupted mutating tools fail closed into SUSPENDED_UNKNOWN_EFFECT so the model cannot blindly issue duplicate mutations—an operator authorizes resolution via TurnReconciliationPolicy.',
          },
          {
            q: 'How does local SQLite development compare to Multi-Pod PostgreSQL/MySQL?',
            a: 'openhusky-session-sqlite gives local CLIs, desktop apps, and single-node services zero-ops WAL + FTS5 tree persistence. For multi-pod Kubernetes deployments, openhusky-session-jdbc and openhusky-cluster-jdbc coordinate distributed leases, two-phase control commands, durable turn queues, and resumable event logs directly over standard PostgreSQL, MySQL, or H2 with database-clock authority.',
          },
          {
            q: 'Can I bring a non-JDBC store or an external workflow orchestrator?',
            a: 'Yes. openhusky-core has zero java.sql.* imports—every durable contract is a pure-Java SPI (TurnStore, ToolExecutionJournal, ApprovalStore, SessionLeaseManager, RunControlPlane, EventStreamLog). You can back those interfaces with Redis, MongoDB, or custom enterprise stores, or invoke DurableExecutionBridge directly from an external orchestrator or message-queue worker.',
          },
        ],
        faqLinkText: 'Read the full FAQ →',
        faqLink: '/manual/faq',
      }
)

const activeLayer = computed(
  () => copy.value.layers.find((l) => l.id === activeLayerId.value) || copy.value.layers[0]
)
</script>

<template>
  <section v-if="part === 'layers' || part === 'all'" class="oh-section">
    <div class="oh-section-head">
      <div class="oh-eyebrow">{{ copy.eyebrow }}</div>
      <h2 class="oh-section-title">{{ copy.heading }}</h2>
      <p class="oh-section-desc">{{ copy.sub }}</p>
    </div>

    <div class="oh-layers-shell">
      <div class="oh-layers-stack">
        <button
          v-for="(layer, idx) in copy.layers"
          :key="layer.id"
          type="button"
          class="oh-layer-card"
          :class="[`accent-${layer.accent}`, { active: activeLayerId === layer.id }]"
          @click="activeLayerId = layer.id"
        >
          <div class="oh-layer-top">
            <span class="oh-layer-badge">{{ layer.badge }}</span>
            <span class="oh-layer-step">0{{ 3 - idx }}</span>
          </div>
          <div class="oh-layer-title">{{ layer.title }}</div>
          <div class="oh-layer-chips">
            <span v-for="chip in layer.chips" :key="chip" class="oh-layer-chip">{{ chip }}</span>
          </div>
        </button>
      </div>

      <div class="oh-layer-detail">
        <div class="oh-detail-svg-wrap" aria-hidden="true">
          <svg viewBox="0 0 360 156" class="oh-stack-svg">
            <defs>
              <linearGradient id="ohGradIndigo" x1="0" y1="0" x2="1" y2="1">
                <stop offset="0%" stop-color="#4f46e5" stop-opacity="0.28" />
                <stop offset="100%" stop-color="#2563eb" stop-opacity="0.16" />
              </linearGradient>
              <linearGradient id="ohGradCyan" x1="0" y1="0" x2="1" y2="1">
                <stop offset="0%" stop-color="#0ea5e9" stop-opacity="0.24" />
                <stop offset="100%" stop-color="#06b6d4" stop-opacity="0.12" />
              </linearGradient>
              <linearGradient id="ohGradBlue" x1="0" y1="0" x2="1" y2="1">
                <stop offset="0%" stop-color="#2563eb" stop-opacity="0.28" />
                <stop offset="100%" stop-color="#1d4ed8" stop-opacity="0.14" />
              </linearGradient>
            </defs>

            <!-- L3 Durable -->
            <g :class="{ dim: activeLayerId !== 'durable' }">
              <rect
                x="16" y="10" width="328" height="36" rx="10"
                :fill="activeLayerId === 'durable' ? 'url(#ohGradIndigo)' : 'transparent'"
                stroke="#6366f1"
                :stroke-width="activeLayerId === 'durable' ? 2 : 1"
                :stroke-opacity="activeLayerId === 'durable' ? 0.9 : 0.35"
              />
              <text x="32" y="32" class="oh-svg-label">DurableTurnRuntime · Leases · Tool WAL · SSE</text>
            </g>

            <!-- Connector 1 -->
            <path d="M180 46 L180 58" stroke="#64748b" stroke-opacity="0.45" stroke-width="1.5" stroke-dasharray="3 3" />

            <!-- L2 Harness -->
            <g :class="{ dim: activeLayerId !== 'harness' }">
              <rect
                x="16" y="58" width="328" height="36" rx="10"
                :fill="activeLayerId === 'harness' ? 'url(#ohGradCyan)' : 'transparent'"
                stroke="#0ea5e9"
                :stroke-width="activeLayerId === 'harness' ? 2 : 1"
                :stroke-opacity="activeLayerId === 'harness' ? 0.9 : 0.35"
              />
              <text x="32" y="80" class="oh-svg-label">Tree Sessions · Skills · Flow · Sandboxes · Quotas</text>
            </g>

            <!-- Connector 2 -->
            <path d="M180 94 L180 106" stroke="#64748b" stroke-opacity="0.45" stroke-width="1.5" stroke-dasharray="3 3" />

            <!-- L1 Core Loop -->
            <g :class="{ dim: activeLayerId !== 'loop' }">
              <rect
                x="16" y="106" width="328" height="36" rx="10"
                :fill="activeLayerId === 'loop' ? 'url(#ohGradBlue)' : 'transparent'"
                stroke="#2563eb"
                :stroke-width="activeLayerId === 'loop' ? 2 : 1"
                :stroke-opacity="activeLayerId === 'loop' ? 0.9 : 0.35"
              />
              <text x="32" y="128" class="oh-svg-label">AgentLoop + TurnExecutionHost (JDK 21+ VThreads)</text>
            </g>
          </svg>
        </div>

        <div class="oh-detail-body">
          <div class="oh-detail-badge">{{ activeLayer.badge }}</div>
          <h3 class="oh-detail-title">{{ activeLayer.title }}</h3>
          <p class="oh-detail-summary">{{ activeLayer.summary }}</p>
          <a :href="activeLayer.link" class="oh-detail-link">{{ activeLayer.linkText }}</a>
        </div>
      </div>
    </div>
  </section>

  <section v-if="part === 'faq' || part === 'all'" class="oh-section oh-faq-section">
    <div class="oh-section-head">
      <div class="oh-eyebrow">{{ copy.faqEyebrow }}</div>
      <h2 class="oh-section-title">{{ copy.faqHeading }}</h2>
      <p class="oh-section-desc">{{ copy.faqSub }}</p>
    </div>

    <div class="oh-faq-list">
      <details
        v-for="(item, idx) in copy.faqs"
        :key="item.q"
        class="oh-faq-item"
        :open="idx === 0"
      >
        <summary class="oh-faq-summary">
          <span>{{ item.q }}</span>
          <span class="oh-faq-chevron" aria-hidden="true">+</span>
        </summary>
        <div class="oh-faq-answer">
          <p>{{ item.a }}</p>
        </div>
      </details>
    </div>

    <div class="oh-faq-footer">
      <a :href="copy.faqLink" class="oh-detail-link">{{ copy.faqLinkText }}</a>
    </div>
  </section>
</template>

<style scoped>
.oh-layers-shell {
  display: grid;
  grid-template-columns: minmax(0, 1.15fr) minmax(0, 1fr);
  gap: 20px;
  align-items: stretch;
}

@media (max-width: 860px) {
  .oh-layers-shell {
    grid-template-columns: 1fr;
  }
}

.oh-layers-stack {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.oh-layer-card {
  text-align: left;
  width: 100%;
  border-radius: 14px;
  padding: 16px 18px;
  border: 1px solid var(--oh-card-border);
  background: var(--oh-card-elevated);
  box-shadow: var(--oh-shadow-sm);
  cursor: pointer;
  transition: transform 0.16s ease, border-color 0.16s ease, box-shadow 0.16s ease, background-color 0.16s ease;
}

.oh-layer-card:hover {
  transform: translateY(-1px);
  border-color: var(--oh-card-hover-border);
}

.oh-layer-card.active.accent-indigo {
  border-color: rgba(99, 102, 241, 0.55);
  background: linear-gradient(135deg, rgba(79, 70, 229, 0.08) 0%, rgba(37, 99, 235, 0.04) 100%);
  box-shadow: var(--oh-shadow-md);
}

.oh-layer-card.active.accent-cyan {
  border-color: rgba(14, 165, 233, 0.55);
  background: linear-gradient(135deg, rgba(14, 165, 233, 0.08) 0%, rgba(6, 182, 212, 0.04) 100%);
  box-shadow: var(--oh-shadow-md);
}

.oh-layer-card.active.accent-blue {
  border-color: rgba(37, 99, 235, 0.55);
  background: linear-gradient(135deg, rgba(37, 99, 235, 0.08) 0%, rgba(29, 78, 216, 0.04) 100%);
  box-shadow: var(--oh-shadow-md);
}

.dark .oh-layer-card.active.accent-indigo {
  background: linear-gradient(135deg, rgba(79, 70, 229, 0.2) 0%, rgba(37, 99, 235, 0.12) 100%);
}

.dark .oh-layer-card.active.accent-cyan {
  background: linear-gradient(135deg, rgba(14, 165, 233, 0.18) 0%, rgba(6, 182, 212, 0.1) 100%);
}

.dark .oh-layer-card.active.accent-blue {
  background: linear-gradient(135deg, rgba(37, 99, 235, 0.2) 0%, rgba(29, 78, 216, 0.12) 100%);
}

.oh-layer-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 6px;
}

.oh-layer-badge {
  font-family: var(--vp-font-family-mono);
  font-size: 11px;
  font-weight: 700;
  color: var(--vp-c-brand-1);
}

.oh-layer-step {
  font-family: var(--vp-font-family-mono);
  font-size: 11px;
  color: var(--vp-c-text-3);
}

.oh-layer-title {
  font-size: 15px;
  font-weight: 700;
  letter-spacing: -0.015em;
  color: var(--vp-c-text-1);
  margin-bottom: 10px;
}

.oh-layer-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.oh-layer-chip {
  font-size: 11.5px;
  padding: 2px 9px;
  border-radius: 999px;
  border: 1px solid var(--oh-card-border);
  background: var(--vp-c-bg);
  color: var(--vp-c-text-2);
}

.oh-layer-detail {
  display: flex;
  flex-direction: column;
  justify-content: space-between;
  border-radius: 16px;
  padding: 22px;
  border: 1px solid var(--oh-card-border);
  background: var(--oh-card-elevated);
  box-shadow: var(--oh-shadow-md);
}

.oh-detail-svg-wrap {
  border-radius: 12px;
  border: 1px solid var(--oh-card-border);
  background: var(--oh-surface-subtle);
  padding: 10px;
  margin-bottom: 18px;
}

.oh-stack-svg {
  width: 100%;
  height: auto;
  display: block;
}

.oh-stack-svg g {
  transition: opacity 0.2s ease;
}

.oh-stack-svg g.dim {
  opacity: 0.45;
}

.oh-svg-label {
  font-family: var(--vp-font-family-mono);
  font-size: 10.5px;
  font-weight: 600;
  fill: var(--vp-c-text-1);
}

.oh-detail-badge {
  font-family: var(--vp-font-family-mono);
  font-size: 11.5px;
  font-weight: 700;
  color: var(--vp-c-brand-1);
  margin-bottom: 6px;
}

.oh-detail-title {
  margin: 0 0 10px;
  font-size: 1.15rem;
  font-weight: 700;
  letter-spacing: -0.015em;
  color: var(--vp-c-text-1);
}

.oh-detail-summary {
  margin: 0 0 16px;
  font-size: 14px;
  line-height: 1.65;
  color: var(--vp-c-text-2);
}

.oh-detail-link {
  display: inline-flex;
  align-items: center;
  font-size: 13.5px;
  font-weight: 600;
  color: var(--vp-c-brand-1) !important;
  text-decoration: none !important;
}

.oh-detail-link:hover {
  text-decoration: underline !important;
}

/* FAQ Accordion */
.oh-faq-section {
  padding-top: 28px;
}

.oh-faq-list {
  max-width: 860px;
  margin: 0 auto;
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.oh-faq-item {
  border-radius: 14px;
  border: 1px solid var(--oh-card-border);
  background: var(--oh-card-elevated);
  box-shadow: var(--oh-shadow-sm);
  overflow: hidden;
  transition: border-color 0.16s ease;
}

.oh-faq-item[open] {
  border-color: var(--oh-card-hover-border);
}

.oh-faq-summary {
  list-style: none;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  padding: 16px 20px;
  font-size: 15px;
  font-weight: 650;
  color: var(--vp-c-text-1);
  cursor: pointer;
  user-select: none;
}

.oh-faq-summary::-webkit-details-marker {
  display: none;
}

.oh-faq-chevron {
  font-family: var(--vp-font-family-mono);
  font-size: 18px;
  font-weight: 500;
  color: var(--vp-c-brand-1);
  transition: transform 0.18s ease;
  flex-shrink: 0;
}

.oh-faq-item[open] .oh-faq-chevron {
  transform: rotate(45deg);
}

.oh-faq-answer {
  padding: 0 20px 18px;
  font-size: 14px;
  line-height: 1.68;
  color: var(--vp-c-text-2);
}

.oh-faq-answer p {
  margin: 0;
}

.oh-faq-footer {
  margin-top: 18px;
  text-align: center;
}
</style>
