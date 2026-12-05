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
        eyebrow: '运行时内核与执行面解耦 · 严守 ArchUnit 边界',
        heading: '四层模块化微内核架构',
        sub: '所有底层模块均独立发布至 Maven Central，可按需组合引入。上层应用不会反向污染核心运行时。',
        appsTitle: 'L4 · 参考应用（第一方示例与工作台）',
        outerTitle: 'L3 · 协议、沙箱、评测与框架适配层（protocols/ · sandbox/ · extensions/ · integrations/）',
        coreTitle: 'L2 · Agent 运行时微内核（core/openhusky-core）',
        foundTitle: 'L1 · 底层底座与分布式集群（core/ · cluster/）',
        apps: [
          {
            name: 'openhusky-harness',
            desc: '编程智能体工作台 (JDK HTTP + React 19)',
            anchor: '#openhusky-harness',
          },
          {
            name: 'openhusky-examples',
            desc: '电商导购 + 多租户企业客服 Showcase',
            anchor: '#openhusky-examples',
          },
        ],
        outer: [
          { name: 'openhusky-agui', desc: 'AG-UI v1.0 可续传 SSE', anchor: '#openhusky-agui' },
          { name: 'openhusky-a2a', desc: 'A2A 客户端与服务端', badge: 'v0.5.0', anchor: '#openhusky-a2a' },
          { name: 'openhusky-mcp', desc: 'MCP 2025-11-25 客户端', anchor: '#openhusky-mcp' },
          { name: 'openhusky-skills', desc: 'Skills & AGENTS.md', anchor: '#openhusky-skills' },
          { name: 'openhusky-sandbox', desc: '执行沙箱 (L0–L3 + L4 SPI)', anchor: '#openhusky-sandbox' },
          { name: 'openhusky-sandbox-instabox', desc: 'L4 Firecracker 远端沙箱', badge: 'v0.5.0', anchor: '#openhusky-sandbox-instabox' },
          { name: 'openhusky-otel', desc: 'OTel GenAI 2025–2026 追踪', anchor: '#openhusky-otel' },
          { name: 'openhusky-eval', desc: '轨迹录制、防副作用回放与评测', badge: 'v0.5.0', anchor: '#openhusky-eval' },
          {
            name: 'openhusky-spring-boot-starter',
            desc: 'Spring Boot 3.4+ 薄自动装配',
            anchor: '#openhusky-spring-boot-starter',
          },
        ],
        core: {
          name: 'openhusky-core',
          desc: 'Virtual-Thread AgentLoop · 可选流式提前工具执行 · 双队列 steer/followUp · 租约/控制面/挂起审批 SPI · Fail-Closed 权限 & HITL · 拦截器 · 切点安全压缩 · promptStructured · SubagentTool',
          anchor: '#openhusky-core',
        },
        foundation: [
          {
            name: 'openhusky-ai',
            desc: '4 协议流式网关 (OpenAI / Anthropic / Gemini / 兼容) · 重试/降级/缓存记账',
            anchor: '#openhusky-ai',
          },
          {
            name: 'openhusky-session',
            desc: '只追加可分叉会话树 (fork / rewind / Fenced CAS) · SessionStore SPI (内存 & JSONL)',
            anchor: '#openhusky-session',
          },
          {
            name: 'openhusky-session-sqlite',
            desc: '单机 SQLite WAL + FTS5 中英文全文检索插件',
            anchor: '#openhusky-session-sqlite',
          },
          {
            name: 'openhusky-session-jdbc',
            desc: 'PostgreSQL / MySQL / H2 分布式会话存储（行锁 CAS + Fencing Epoch）',
            badge: 'v0.5.0',
            anchor: '#openhusky-session-jdbc',
          },
          {
            name: 'openhusky-cluster-jdbc',
            desc: '无状态多 Pod 租约 · 控制面收件箱 · 可续传 SSE · A2A 任务存储',
            badge: 'v0.5.0',
            anchor: '#openhusky-cluster-jdbc',
          },
        ],
      }
    : {
        eyebrow: 'Control Plane & Execution Plane Separation · ArchUnit Enforced',
        heading: 'Layered Microkernel Architecture',
        sub: 'Every layer below the reference apps is independently consumable from Maven Central (16 BOM-managed artifacts, 19 reactor modules). Click any module to inspect its coordinates and APIs.',
        appsTitle: 'L4 · Reference Applications (First-Party Consumers)',
        outerTitle: 'L3 · Protocols, Sandboxes, Eval & Framework Adapters (protocols/ · sandbox/ · extensions/ · integrations/)',
        coreTitle: 'L2 · Agent Runtime Microkernel (core/openhusky-core)',
        foundTitle: 'L1 · Foundation & Multi-Pod Cluster (core/ · cluster/)',
        apps: [
          {
            name: 'openhusky-harness',
            desc: 'Coding Harness Workbench (JDK HTTP + React 19)',
            anchor: '#openhusky-harness',
          },
          {
            name: 'openhusky-examples',
            desc: 'HuskyGear Copilot + Multi-Tenant Support Desk',
            anchor: '#openhusky-examples',
          },
        ],
        outer: [
          { name: 'openhusky-agui', desc: 'AG-UI v1.0 Resumable SSE', anchor: '#openhusky-agui' },
          { name: 'openhusky-a2a', desc: 'A2A Client & Server', badge: 'v0.5.0', anchor: '#openhusky-a2a' },
          { name: 'openhusky-mcp', desc: 'MCP 2025-11-25 Client', anchor: '#openhusky-mcp' },
          { name: 'openhusky-skills', desc: 'Skills & AGENTS.md', anchor: '#openhusky-skills' },
          { name: 'openhusky-sandbox', desc: 'Sandbox Plane (L0–L3 + L4 SPI)', anchor: '#openhusky-sandbox' },
          { name: 'openhusky-sandbox-instabox', desc: 'L4 Firecracker Remote Sandbox', badge: 'v0.5.0', anchor: '#openhusky-sandbox-instabox' },
          { name: 'openhusky-otel', desc: 'OTel GenAI 2025–2026 Tracing', anchor: '#openhusky-otel' },
          { name: 'openhusky-eval', desc: 'Trajectory Record, Replay & Eval', badge: 'v0.5.0', anchor: '#openhusky-eval' },
          {
            name: 'openhusky-spring-boot-starter',
            desc: 'Thin Spring Boot 3.4+ Starter',
            anchor: '#openhusky-spring-boot-starter',
          },
        ],
        core: {
          name: 'openhusky-core',
          desc: 'Virtual-Thread AgentLoop · Opt-in Eager Tool Execution · Dual-Queue steer/followUp · Lease / ControlPlane / Suspend HITL SPI · Fail-Closed Permissions · Interceptors · Cut-Point Compaction · promptStructured · SubagentTool',
          anchor: '#openhusky-core',
        },
        foundation: [
          {
            name: 'openhusky-ai',
            desc: '4-Protocol Streaming Gateway (OpenAI / Anthropic / Gemini / Compat) · Retries · Fallback · Cost',
            anchor: '#openhusky-ai',
          },
          {
            name: 'openhusky-session',
            desc: 'Append-Only Tree Sessions (fork / rewind / Fenced CAS) · SessionStore SPI (In-Memory & JSONL)',
            anchor: '#openhusky-session',
          },
          {
            name: 'openhusky-session-sqlite',
            desc: 'Single-Node SQLite WAL + FTS5 Full-Text Search Plugin',
            anchor: '#openhusky-session-sqlite',
          },
          {
            name: 'openhusky-session-jdbc',
            desc: 'PostgreSQL / MySQL / H2 SessionStore (Row-Locked CAS + Fencing Epoch)',
            badge: 'v0.5.0',
            anchor: '#openhusky-session-jdbc',
          },
          {
            name: 'openhusky-cluster-jdbc',
            desc: 'Stateless Multi-Pod Leases · ControlPlane · Resumable SSE · A2A TaskStore',
            badge: 'v0.5.0',
            anchor: '#openhusky-cluster-jdbc',
          },
        ],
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
      <!-- L4: Reference Apps -->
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

      <!-- L3: Outer Ring -->
      <div class="oh-layer">
        <div class="oh-layer-label">{{ copy.outerTitle }}</div>
        <div class="oh-grid-5">
          <a
            v-for="item in copy.outer"
            :key="item.name"
            :href="baseRef + item.anchor"
            class="oh-mod-card oh-mod-outer"
          >
            <div class="oh-mod-top">
              <span class="oh-mod-name">{{ item.name }}</span>
              <span v-if="item.badge" class="oh-mini-badge">{{ item.badge }}</span>
            </div>
            <div class="oh-mod-desc">{{ item.desc }}</div>
          </a>
        </div>
      </div>

      <div class="oh-arrow-row" aria-hidden="true">↓</div>

      <!-- L2: Kernel -->
      <div class="oh-layer">
        <div class="oh-layer-label">{{ copy.coreTitle }}</div>
        <a :href="baseRef + copy.core.anchor" class="oh-mod-card oh-mod-core">
          <div class="oh-mod-name">{{ copy.core.name }}</div>
          <div class="oh-mod-desc">{{ copy.core.desc }}</div>
        </a>
      </div>

      <div class="oh-arrow-row" aria-hidden="true">↓</div>

      <!-- L1: Foundation -->
      <div class="oh-layer">
        <div class="oh-layer-label">{{ copy.foundTitle }}</div>
        <div class="oh-grid-3">
          <a
            v-for="item in copy.foundation"
            :key="item.name"
            :href="baseRef + item.anchor"
            class="oh-mod-card oh-mod-found"
          >
            <div class="oh-mod-top">
              <span class="oh-mod-name">{{ item.name }}</span>
              <span v-if="item.badge" class="oh-mini-badge">{{ item.badge }}</span>
            </div>
            <div class="oh-mod-desc">{{ item.desc }}</div>
          </a>
        </div>
      </div>
    </div>
  </section>
</template>

<style scoped>
.oh-arch-board {
  border-radius: 18px;
  border: 1px solid var(--oh-card-border);
  background: var(--oh-card-bg);
  backdrop-filter: blur(12px);
  padding: 22px;
  box-shadow: 0 18px 40px -24px rgba(15, 23, 42, 0.25);
}

.oh-layer-label {
  font-size: 11.5px;
  font-weight: 700;
  letter-spacing: 0.05em;
  text-transform: uppercase;
  color: var(--vp-c-text-2);
  margin-bottom: 10px;
}

.oh-grid-2 {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(240px, 1fr));
  gap: 12px;
}

.oh-grid-3 {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(220px, 1fr));
  gap: 12px;
}

.oh-grid-5 {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(170px, 1fr));
  gap: 10px;
}

.oh-mod-card {
  display: block;
  text-decoration: none !important;
  border-radius: 12px;
  padding: 14px 16px;
  border: 1px solid var(--oh-card-border);
  background: var(--vp-c-bg);
  transition: transform 0.16s ease, border-color 0.16s ease, box-shadow 0.16s ease;
}

.oh-mod-card:hover {
  transform: translateY(-2px);
  border-color: var(--vp-c-brand-1);
  box-shadow: 0 10px 24px -14px rgba(37, 99, 235, 0.35);
}

.oh-mod-core {
  background: linear-gradient(135deg, rgba(37, 99, 235, 0.11) 0%, rgba(14, 165, 233, 0.09) 100%);
  border-color: rgba(37, 99, 235, 0.32);
}

.dark .oh-mod-core {
  background: linear-gradient(135deg, rgba(37, 99, 235, 0.22) 0%, rgba(14, 165, 233, 0.15) 100%);
  border-color: rgba(96, 165, 250, 0.38);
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

.oh-mod-top {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
}

.oh-mod-name {
  font-family: var(--vp-font-family-mono);
  font-size: 13px;
  font-weight: 700;
  color: var(--vp-c-text-1);
}

.oh-mod-desc {
  margin-top: 5px;
  font-size: 12.5px;
  line-height: 1.45;
  color: var(--vp-c-text-2);
}

.oh-mini-badge {
  font-family: var(--vp-font-family-mono);
  font-size: 10px;
  font-weight: 600;
  padding: 2px 6px;
  border-radius: 5px;
  background: var(--oh-badge-bg);
  border: 1px solid var(--oh-badge-border);
  color: var(--oh-badge-text);
}

.oh-arrow-row {
  text-align: center;
  font-size: 15px;
  font-weight: 700;
  color: var(--vp-c-brand-1);
  opacity: 0.7;
  padding: 6px 0;
}
</style>
