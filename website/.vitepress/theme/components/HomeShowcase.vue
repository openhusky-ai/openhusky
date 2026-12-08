<script setup lang="ts">
import { computed } from 'vue'

const props = withDefaults(
  defineProps<{
    lang?: 'en' | 'zh'
  }>(),
  { lang: 'en' }
)

const copy = computed(() =>
  props.lang === 'zh'
    ? {
        eyebrow: '交互式全栈参考应用 · 支持离线与 BYOK 模式',
        heading: '交互式双场景参考应用',
        sub: '基于标准 JDK 17+ HTTP 服务运行（JDK 21+ 自动启用虚拟线程），支持零 API Key 确定性离线回放，也支持在浏览器中配置 BYOK 密钥直连生产模型。',
        cta: '启动在线演示 ↗',
        guideLink: '/zh/guide/examples-and-harness',
        guideLabel: '查看架构解析',
        shop: {
          tag: 'Demo 01 · 双轨 AG-UI 状态与展示卡片',
          title: 'HuskyGear 电商导购 Copilot',
          desc: '10 款 SKU 实时商店，演示并行工具查询、endsTurnOnSuccess() 零额外轮次商品展示卡片（ToolResult.details）与 RFC 6902 STATE_DELTA 购物车双轨同步、运行中实时纠偏（steer）、HITL 结账审批与强类型商品对比矩阵。',
          chips: ['PARALLEL_SAFE 并行工具', 'endsTurnOnSuccess() 卡片', 'STATE_DELTA + details 双轨 UI', 'steer() 实时纠偏', 'HITL 下单审批'],
        },
        support: {
          tag: 'Demo 02 · 多租户隔离与可观测性',
          title: '多租户企业客服与分诊台',
          desc: '一键切换 NimbusCloud B2B 与 TrailPeak 户外零售租户，验证 401/403 会话隔离、渐进式 Skills SOP、主管审批队列、跨会话记忆与实时 OTel 瀑布追踪。',
          chips: ['SessionAccessPolicy 租户隔离', '401/403 Auth SPI', 'Skills 渐进式披露', 'CustomerMemorySidecar', 'OpenTelemetry GenAI Trace'],
        },
      }
    : {
        eyebrow: 'Live Interactive Portal · Zero-Key Offline & BYOK',
        heading: 'Two Flagship Agents Running Live',
        sub: 'Hosted on a pure JDK 17+ HTTP server (auto-enabling JDK 21+ Virtual Threads). Runs deterministically offline with zero API key, or switch to live LLM execution via in-browser BYOK.',
        cta: 'Launch Live Demo ↗',
        guideLink: '/guide/examples-and-harness',
        guideLabel: 'Read Showcase Guide',
        shop: {
          tag: 'Demo 01 · Dual-Track AG-UI & Presentation Cards',
          title: 'HuskyGear E-Commerce Copilot',
          desc: '10-SKU storefront pairing endsTurnOnSuccess() zero-round-trip presentation cards (ToolResult.details) with real-time RFC 6902 STATE_DELTA cart sync, parallel catalog lookups, mid-run steering, HITL checkout, and typed ProductComparison matrices.',
          chips: ['PARALLEL_SAFE Tools', 'endsTurnOnSuccess() Cards', 'STATE_DELTA + details Dual-Track', 'Mid-Run steer()', 'HITL Checkout'],
        },
        support: {
          tag: 'Demo 02 · Multi-Tenant & Observability',
          title: 'Enterprise Support Desk',
          desc: 'Switch live between NimbusCloud B2B and TrailPeak Retail tenants with strict 401/403 isolation, progressive Skills SOPs, supervisor HITL queue, cross-session memory, and OTel waterfalls.',
          chips: ['TENANT_ISOLATED Sessions', '401/403 Principal SPI', 'Progressive Skills', 'Memory Sidecar', 'OTel GenAI Waterfall'],
        },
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

    <div class="oh-showcase-grid">
      <!-- Card 1: HuskyGear Shop -->
      <article class="oh-showcase-card">
        <div class="oh-card-tag">{{ copy.shop.tag }}</div>
        <h3 class="oh-card-title">{{ copy.shop.title }}</h3>
        <p class="oh-card-desc">{{ copy.shop.desc }}</p>

        <div class="oh-mini-ui">
          <div class="oh-sku-row">
            <div class="oh-sku-item">
              <img src="/images/hg-run-pace.webp" alt="HuskyGear Pace Runner" />
              <div>
                <div class="oh-sku-name">Pace Carbon Runner</div>
                <div class="oh-sku-meta">HG-RUN-PACE · $149</div>
              </div>
            </div>
            <div class="oh-sku-item">
              <img src="/images/hg-aud-studio.webp" alt="HuskyGear Studio ANC" />
              <div>
                <div class="oh-sku-name">Studio ANC Pro</div>
                <div class="oh-sku-meta">HG-AUD-STUDIO · $229</div>
              </div>
            </div>
            <div class="oh-sku-item">
              <img src="/images/hg-dsk-key80.webp" alt="HuskyGear Key80" />
              <div>
                <div class="oh-sku-name">Key80 Tactile</div>
                <div class="oh-sku-meta">HG-DSK-KEY80 · $139</div>
              </div>
            </div>
          </div>
          <div class="oh-delta-bar">
            <span class="oh-delta-pill">STATE_DELTA</span>
            <code>/storefront/cart → items: 2 · total: $378.00</code>
          </div>
        </div>

        <div class="oh-chip-list">
          <span v-for="c in copy.shop.chips" :key="c" class="oh-chip">{{ c }}</span>
        </div>
      </article>

      <!-- Card 2: Support Desk -->
      <article class="oh-showcase-card">
        <div class="oh-card-tag">{{ copy.support.tag }}</div>
        <h3 class="oh-card-title">{{ copy.support.title }}</h3>
        <p class="oh-card-desc">{{ copy.support.desc }}</p>

        <div class="oh-mini-ui">
          <div class="oh-tenant-bar">
            <span class="oh-tenant-pill active">Bearer nimbus-cloud:alice</span>
            <span class="oh-tenant-pill">Bearer trail-peak:bob</span>
            <span class="oh-http-403">Cross-Tenant → 403</span>
          </div>
          <div class="oh-trace-bars">
            <div class="oh-trace-row">
              <span class="oh-span-name">invoke_agent support-desk</span>
              <span class="oh-span-bar w-100" />
            </div>
            <div class="oh-trace-row">
              <span class="oh-span-name">execute_tool load_skill</span>
              <span class="oh-span-bar w-45 cyan" />
            </div>
            <div class="oh-trace-row">
              <span class="oh-span-name">execute_tool issue_refund [HITL]</span>
              <span class="oh-span-bar w-60 amber" />
            </div>
          </div>
        </div>

        <div class="oh-chip-list">
          <span v-for="c in copy.support.chips" :key="c" class="oh-chip">{{ c }}</span>
        </div>
      </article>
    </div>

    <div class="oh-showcase-actions">
      <a
        href="https://demo.openhusky.dev"
        target="_blank"
        rel="noopener noreferrer"
        class="oh-btn-primary"
      >
        {{ copy.cta }}
      </a>
      <a :href="copy.guideLink" class="oh-btn-secondary">
        {{ copy.guideLabel }}
      </a>
    </div>
  </section>
</template>

<style scoped>
.oh-showcase-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(310px, 1fr));
  gap: 20px;
}

.oh-showcase-card {
  display: flex;
  flex-direction: column;
  border-radius: 16px;
  padding: 22px;
  border: 1px solid var(--oh-card-border);
  background: var(--oh-card-bg);
  backdrop-filter: blur(12px);
}

.oh-card-tag {
  font-family: var(--vp-font-family-mono);
  font-size: 11.5px;
  font-weight: 600;
  color: var(--vp-c-brand-1);
  margin-bottom: 6px;
}

.oh-card-title {
  margin: 0 0 8px;
  font-size: 1.2rem;
  font-weight: 700;
  color: var(--vp-c-text-1);
}

.oh-card-desc {
  margin: 0 0 16px;
  font-size: 14px;
  line-height: 1.55;
  color: var(--vp-c-text-2);
}

.oh-mini-ui {
  border-radius: 12px;
  padding: 12px;
  border: 1px solid var(--oh-card-border);
  background: var(--oh-surface-subtle);
  margin-bottom: 14px;
}

.oh-sku-row {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 8px;
  margin-bottom: 10px;
}

.oh-sku-item {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 6px;
  border-radius: 8px;
  border: 1px solid var(--oh-card-border);
  background: var(--vp-c-bg);
}

.oh-sku-item img {
  width: 100%;
  height: 58px;
  object-fit: cover;
  border-radius: 6px;
}

.oh-sku-name {
  font-size: 11.5px;
  font-weight: 600;
  color: var(--vp-c-text-1);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.oh-sku-meta {
  font-family: var(--vp-font-family-mono);
  font-size: 10.5px;
  color: var(--vp-c-text-2);
}

.oh-delta-bar {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 11.5px;
  color: var(--vp-c-text-2);
  overflow-x: auto;
}

.oh-delta-pill {
  font-family: var(--vp-font-family-mono);
  font-size: 10px;
  font-weight: 700;
  padding: 2px 6px;
  border-radius: 5px;
  background: rgba(16, 185, 129, 0.14);
  color: #10b981;
  flex-shrink: 0;
}

.oh-tenant-bar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  margin-bottom: 10px;
}

.oh-tenant-pill {
  font-family: var(--vp-font-family-mono);
  font-size: 10.5px;
  padding: 3px 8px;
  border-radius: 6px;
  border: 1px solid var(--oh-card-border);
  background: var(--vp-c-bg);
  color: var(--vp-c-text-2);
}

.oh-tenant-pill.active {
  border-color: var(--vp-c-brand-1);
  color: var(--vp-c-brand-1);
  font-weight: 600;
}

.oh-http-403 {
  margin-left: auto;
  font-family: var(--vp-font-family-mono);
  font-size: 10.5px;
  font-weight: 700;
  color: #ef4444;
  background: rgba(239, 68, 68, 0.12);
  padding: 2px 7px;
  border-radius: 6px;
}

.oh-trace-bars {
  display: flex;
  flex-direction: column;
  gap: 7px;
}

.oh-trace-row {
  display: grid;
  grid-template-columns: 185px 1fr;
  align-items: center;
  gap: 10px;
}

.oh-span-name {
  font-family: var(--vp-font-family-mono);
  font-size: 11px;
  color: var(--vp-c-text-2);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.oh-span-bar {
  height: 7px;
  border-radius: 999px;
  background: var(--vp-c-brand-1);
}

.oh-span-bar.w-100 {
  width: 100%;
}

.oh-span-bar.w-45 {
  width: 48%;
  margin-left: 14%;
}

.oh-span-bar.w-60 {
  width: 56%;
  margin-left: 36%;
}

.oh-span-bar.cyan {
  background: #0ea5e9;
}

.oh-span-bar.amber {
  background: #f59e0b;
}

.oh-chip-list {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-top: auto;
}

.oh-chip {
  font-size: 11.5px;
  font-weight: 500;
  padding: 3px 9px;
  border-radius: 999px;
  border: 1px solid var(--oh-card-border);
  color: var(--vp-c-text-2);
}

.oh-showcase-actions {
  display: flex;
  flex-wrap: wrap;
  justify-content: center;
  gap: 12px;
  margin-top: 26px;
}

.oh-btn-primary {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  padding: 10px 22px;
  border-radius: 999px;
  font-size: 14px;
  font-weight: 600;
  text-decoration: none !important;
  color: #ffffff !important;
  background: linear-gradient(135deg, #2563eb 0%, #0ea5e9 100%);
  box-shadow: 0 10px 24px -10px rgba(37, 99, 235, 0.65);
  transition: transform 0.15s ease, filter 0.15s ease;
}

.oh-btn-primary:hover {
  transform: translateY(-1px);
  filter: brightness(1.06);
}

.oh-btn-secondary {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  padding: 10px 20px;
  border-radius: 999px;
  font-size: 14px;
  font-weight: 600;
  text-decoration: none !important;
  color: var(--vp-c-text-1) !important;
  border: 1px solid var(--oh-card-border);
  background: var(--vp-c-bg);
}

.oh-btn-secondary:hover {
  border-color: var(--vp-c-brand-1);
  color: var(--vp-c-brand-1) !important;
}
</style>
