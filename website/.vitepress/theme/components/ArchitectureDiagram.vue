<script setup lang="ts">
import { computed } from 'vue'

const props = withDefaults(
  defineProps<{
    lang?: 'en' | 'zh'
  }>(),
  { lang: 'en' }
)

const baseRef = computed(() =>
  props.lang === 'zh' ? '/zh/reference/modules' : '/reference/modules'
)

const copy = computed(() =>
  props.lang === 'zh'
    ? {
        eyebrow: '模块化架构 · ArchUnit 依赖守卫',
        heading: '四层微内核，按需组合',
        sub: '21 个 Reactor 模块中共有 18 个独立发布至 Maven Central（由 openhusky-bom 统一管理版本）。点击任意模块查看坐标与边界。',
        appsTitle: 'L4 · 参考应用与工作台',
        outerTitle: 'L3 · 协议、编排、调试与框架适配',
        coreTitle: 'L2 · Agent 运行时微内核',
        foundTitle: 'L1 · 模型网关、会话与集群底座',
        apps: [
          {
            name: 'openhusky-harness',
            desc: '全栈编程 Agent 工作台',
            anchor: '#openhusky-harness',
          },
          {
            name: 'openhusky-examples',
            desc: '电商导购与多租户客服示例',
            anchor: '#openhusky-examples',
          },
        ],
        outer: [
          { name: 'openhusky-agui', desc: 'AG-UI 可续传流式协议', anchor: '#openhusky-agui' },
          { name: 'openhusky-mcp', desc: 'MCP 双向客户端与服务端', anchor: '#openhusky-mcp' },
          { name: 'openhusky-a2a', desc: 'Agent2Agent 协作协议', anchor: '#openhusky-a2a' },
          { name: 'openhusky-skills', desc: 'Agent Skills 与渐进披露', anchor: '#openhusky-skills' },
          { name: 'openhusky-flow', desc: '轻量级确定性工作流编排', anchor: '#openhusky-flow' },
          { name: 'openhusky-devui', desc: '一行启动的嵌入式 DevUI', anchor: '#openhusky-devui' },
          { name: 'openhusky-eval', desc: '脱敏录制、离线回放与评测', anchor: '#openhusky-eval' },
          { name: 'openhusky-otel', desc: 'OpenTelemetry GenAI 追踪', anchor: '#openhusky-otel' },
          { name: 'openhusky-sandbox', desc: 'L0–L3 本地与容器沙箱 + L4 SPI', anchor: '#openhusky-sandbox' },
          { name: 'openhusky-sandbox-instabox', desc: 'L4 Firecracker 远端沙箱适配', anchor: '#openhusky-sandbox-instabox' },
          { name: 'openhusky-spring-boot-starter', desc: 'Spring Boot 3.x 薄自动装配', anchor: '#openhusky-spring-boot-starter' },
        ],
        core: {
          name: 'openhusky-core',
          desc: '统一 AgentLoop + TurnExecutionHost · DurableTurnRuntime / DurableTurnHost · 工具与 WAL 日志 · 护栏与配额 · 交接与子代理 · 产物/记忆/RAG · 挂起式 HITL',
          anchor: '#openhusky-core',
        },
        foundation: [
          { name: 'openhusky-ai', desc: '多协议流式模型网关与重试降级', anchor: '#openhusky-ai' },
          { name: 'openhusky-session', desc: '只追加可分叉会话树与核心 SPI', anchor: '#openhusky-session' },
          { name: 'openhusky-session-sqlite', desc: '单机 SQLite WAL 与全文检索', anchor: '#openhusky-session-sqlite' },
          { name: 'openhusky-session-jdbc', desc: 'PostgreSQL / MySQL 分布式会话', anchor: '#openhusky-session-jdbc' },
          { name: 'openhusky-cluster-jdbc', desc: '持久轮次存储、Fencing 租约与事件日志', anchor: '#openhusky-cluster-jdbc' },
        ],
        bomNote: '全部 17 个库模块 + openhusky-bom = 18 个 Maven Central 发布构件',
      }
    : {
        eyebrow: 'Modular Architecture · ArchUnit Enforced',
        heading: 'Four Clean Layers. Zero Bloat.',
        sub: '18 published artifacts managed by openhusky-bom across 21 reactor modules. Adopt only the layers your system needs.',
        appsTitle: 'L4 · Reference Applications',
        outerTitle: 'L3 · Protocols, Extensions & Adapters',
        coreTitle: 'L2 · Agent Runtime Microkernel',
        foundTitle: 'L1 · Foundation & Multi-Pod Cluster',
        apps: [
          {
            name: 'openhusky-harness',
            desc: 'Coding Agent Workbench',
            anchor: '#openhusky-harness',
          },
          {
            name: 'openhusky-examples',
            desc: 'E-Commerce & Support Showcases',
            anchor: '#openhusky-examples',
          },
        ],
        outer: [
          { name: 'openhusky-agui', desc: 'Resumable AG-UI SSE', anchor: '#openhusky-agui' },
          { name: 'openhusky-mcp', desc: 'MCP Client & Server', anchor: '#openhusky-mcp' },
          { name: 'openhusky-a2a', desc: 'Agent2Agent Protocol', anchor: '#openhusky-a2a' },
          { name: 'openhusky-skills', desc: 'Progressive Agent Skills', anchor: '#openhusky-skills' },
          { name: 'openhusky-flow', desc: 'Lightweight Flow Pipelines', anchor: '#openhusky-flow' },
          { name: 'openhusky-devui', desc: 'Embedded DevUI Workbench', anchor: '#openhusky-devui' },
          { name: 'openhusky-eval', desc: 'Offline Replay & Eval', anchor: '#openhusky-eval' },
          { name: 'openhusky-otel', desc: 'OTel GenAI Telemetry', anchor: '#openhusky-otel' },
          { name: 'openhusky-sandbox', desc: 'L0–L3 Sandboxes & L4 SPI', anchor: '#openhusky-sandbox' },
          { name: 'openhusky-sandbox-instabox', desc: 'Firecracker L4 Adapter', anchor: '#openhusky-sandbox-instabox' },
          { name: 'openhusky-spring-boot-starter', desc: 'Spring Boot 3.x Adapter', anchor: '#openhusky-spring-boot-starter' },
        ],
        core: {
          name: 'openhusky-core',
          desc: 'Unified AgentLoop + TurnExecutionHost · DurableTurnRuntime / DurableTurnHost · Tools & WAL · Guardrails & Quotas · Handoffs · Artifacts, Memory & RAG',
          anchor: '#openhusky-core',
        },
        foundation: [
          { name: 'openhusky-ai', desc: 'Multi-Protocol Model Gateway', anchor: '#openhusky-ai' },
          { name: 'openhusky-session', desc: 'Append-Only Tree Sessions', anchor: '#openhusky-session' },
          { name: 'openhusky-session-sqlite', desc: 'SQLite WAL + FTS5 Store', anchor: '#openhusky-session-sqlite' },
          { name: 'openhusky-session-jdbc', desc: 'PostgreSQL / MySQL Store', anchor: '#openhusky-session-jdbc' },
          { name: 'openhusky-cluster-jdbc', desc: 'Durable Turn Store, Fencing Leases & Event Log', anchor: '#openhusky-cluster-jdbc' },
        ],
        bomNote: '17 library modules + openhusky-bom = 18 Maven Central artifacts',
      }
)
</script>

<template>
  <section class="oh-section">
    <div class="oh-section-head">
      <div class="oh-eyebrow">{{ copy.eyebrow }}</div>
      <h2 class="oh-section-title">{{ copy.heading }}</h2>
      <p class="oh-section-desc">{{ copy.sub }}</p>
    </div>

    <div class="oh-arch-board">
      <div class="oh-layer">
        <div class="oh-layer-label">{{ copy.appsTitle }}</div>
        <div class="oh-grid-2">
          <a
            v-for="item in copy.apps"
            :key="item.name"
            :href="baseRef + item.anchor"
            class="oh-mod-card oh-mod-app"
          >
            <div class="oh-mod-name">{{ item.name }}</div>
            <div class="oh-mod-desc">{{ item.desc }}</div>
          </a>
        </div>
      </div>

      <div class="oh-arrow-row" aria-hidden="true">↓</div>

      <div class="oh-layer">
        <div class="oh-layer-label">{{ copy.outerTitle }}</div>
        <div class="oh-grid-4">
          <a
            v-for="item in copy.outer"
            :key="item.name"
            :href="baseRef + item.anchor"
            class="oh-mod-card oh-mod-outer"
          >
            <div class="oh-mod-name">{{ item.name }}</div>
            <div class="oh-mod-desc">{{ item.desc }}</div>
          </a>
        </div>
      </div>

      <div class="oh-arrow-row" aria-hidden="true">↓</div>

      <div class="oh-layer">
        <div class="oh-layer-label">{{ copy.coreTitle }}</div>
        <a :href="baseRef + copy.core.anchor" class="oh-mod-card oh-mod-core">
          <div class="oh-mod-name">{{ copy.core.name }}</div>
          <div class="oh-mod-desc">{{ copy.core.desc }}</div>
        </a>
      </div>

      <div class="oh-arrow-row" aria-hidden="true">↓</div>

      <div class="oh-layer">
        <div class="oh-layer-label">{{ copy.foundTitle }}</div>
        <div class="oh-grid-5">
          <a
            v-for="item in copy.foundation"
            :key="item.name"
            :href="baseRef + item.anchor"
            class="oh-mod-card oh-mod-found"
          >
            <div class="oh-mod-name">{{ item.name }}</div>
            <div class="oh-mod-desc">{{ item.desc }}</div>
          </a>
        </div>
      </div>

      <div class="oh-bom-strip">
        <a :href="baseRef + '#openhusky-bom'" class="oh-bom-link">
          <code>openhusky-bom</code>
          <span>{{ copy.bomNote }}</span>
        </a>
      </div>
    </div>
  </section>
</template>

<style scoped>
.oh-arch-board {
  border-radius: 18px;
  border: 1px solid var(--oh-card-border);
  background: var(--oh-card-elevated);
  padding: 24px;
  box-shadow: var(--oh-shadow-md);
}

.oh-layer-label {
  font-size: 11px;
  font-weight: 700;
  letter-spacing: 0.06em;
  text-transform: uppercase;
  color: var(--vp-c-text-3);
  margin-bottom: 10px;
}

.oh-grid-2 {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(240px, 1fr));
  gap: 10px;
}

.oh-grid-4 {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(210px, 1fr));
  gap: 10px;
}

.oh-grid-5 {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(180px, 1fr));
  gap: 10px;
}

.oh-mod-card {
  display: block;
  text-decoration: none !important;
  border-radius: 11px;
  padding: 13px 15px;
  border: 1px solid var(--oh-card-border);
  background: var(--vp-c-bg);
  transition: transform 0.16s ease, border-color 0.16s ease, box-shadow 0.16s ease;
}

.oh-mod-card:hover {
  transform: translateY(-2px);
  border-color: var(--vp-c-brand-1);
  box-shadow: var(--oh-shadow-sm);
}

.oh-mod-core {
  background: linear-gradient(135deg, rgba(37, 99, 235, 0.08) 0%, rgba(14, 165, 233, 0.06) 100%);
  border-color: rgba(37, 99, 235, 0.28);
}

.dark .oh-mod-core {
  background: linear-gradient(135deg, rgba(37, 99, 235, 0.18) 0%, rgba(14, 165, 233, 0.12) 100%);
  border-color: rgba(96, 165, 250, 0.34);
}

.oh-mod-outer {
  border-top: 2px solid var(--oh-accent-cyan);
}

.oh-mod-found {
  border-top: 2px solid var(--oh-accent-indigo);
}

.oh-mod-app {
  border-style: dashed;
}

.oh-mod-name {
  font-family: var(--vp-font-family-mono);
  font-size: 12.5px;
  font-weight: 650;
  color: var(--vp-c-text-1);
}

.oh-mod-desc {
  margin-top: 4px;
  font-size: 12.5px;
  line-height: 1.45;
  color: var(--vp-c-text-2);
}

.oh-arrow-row {
  text-align: center;
  font-size: 14px;
  font-weight: 700;
  color: var(--vp-c-brand-1);
  opacity: 0.55;
  padding: 6px 0;
}

.oh-bom-strip {
  margin-top: 16px;
  padding-top: 14px;
  border-top: 1px solid var(--oh-card-border);
  text-align: center;
}

.oh-bom-link {
  display: inline-flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: center;
  gap: 8px;
  font-size: 12.5px;
  color: var(--vp-c-text-2);
  text-decoration: none !important;
  transition: color 0.15s ease;
}

.oh-bom-link:hover {
  color: var(--vp-c-brand-1);
}

.oh-bom-link code {
  font-family: var(--vp-font-family-mono);
  font-size: 12px;
  font-weight: 600;
  padding: 2px 8px;
  border-radius: 6px;
  background: var(--vp-c-brand-soft);
  color: var(--vp-c-brand-1);
}
</style>
