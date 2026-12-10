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
        eyebrow: '在线参考应用',
        heading: '开箱体验两个生产级场景',
        sub: '基于纯 JDK HTTP 服务运行。无需 API Key 即可体验确定性演示模式，也支持在浏览器中配置 BYOK 直连生产模型。',
        shop: {
          tag: 'Demo 01 · 消费级电商导购',
          title: 'HuskyGear 电商导购助手',
          desc: '演示并行商品检索、零额外轮次商品卡片展示、实时购物车状态同步、运行中纠偏与结账人工审批。',
          chips: ['双轨 AG-UI 状态同步', '实时纠偏', '结账人工审批'],
        },
        support: {
          tag: 'Demo 02 · 多租户企业客服',
          title: '企业级多租户客服分诊台',
          desc: '一键切换两个隔离租户，直观验证跨租户 403 拦截、按需加载业务规范、主管退款审批与链路追踪瀑布。',
          chips: ['多租户隔离', '渐进式 Skills', 'OTel 追踪瀑布'],
        },
        ctaTitle: '准备好在 Java 应用中嵌入生产级 Agent 了吗？',
        ctaSub: '五分钟跑通首个本地智能体，或直接查阅 Spring Boot 与多租户生产实战手册。',
        primaryText: '快速开始',
        primaryLink: '/zh/guide/getting-started',
        secondaryText: '生产实战手册',
        secondaryLink: '/zh/manual/spring-boot-integration',
        demoText: '在线演示 ↗',
      }
    : {
        eyebrow: 'Live Reference Apps',
        heading: 'See OpenHusky Running Live',
        sub: 'Served on a pure JDK HTTP server. Explore deterministic offline mode with zero API key, or bring your own key in the browser.',
        shop: {
          tag: 'Demo 01 · Storefront Copilot',
          title: 'HuskyGear E-Commerce Copilot',
          desc: 'Showcases parallel catalog lookup, zero-round-trip product cards, live cart state sync, mid-run steering, and checkout approval.',
          chips: ['Dual-Track AG-UI', 'Mid-Run Steering', 'HITL Checkout'],
        },
        support: {
          tag: 'Demo 02 · Multi-Tenant Support',
          title: 'Enterprise Support Desk',
          desc: 'Switch between isolated tenants live to verify 403 boundaries, progressive Skills SOPs, refund approvals, and trace waterfalls.',
          chips: ['Tenant Isolation', 'Agent Skills', 'OTel Trace Waterfall'],
        },
        ctaTitle: 'Ready to embed production agents in Java?',
        ctaSub: 'Run your first agent in five minutes, or jump straight into the Spring Boot and multi-tenant production manual.',
        primaryText: 'Get Started',
        primaryLink: '/guide/getting-started',
        secondaryText: 'Production Manual',
        secondaryLink: '/manual/spring-boot-integration',
        demoText: 'Live Demo ↗',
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
      <article class="oh-showcase-card">
        <div class="oh-card-tag">{{ copy.shop.tag }}</div>
        <h3 class="oh-card-title">{{ copy.shop.title }}</h3>
        <p class="oh-card-desc">{{ copy.shop.desc }}</p>

        <div class="oh-mini-ui">
          <div class="oh-sku-row">
            <div class="oh-sku-item">
              <img src="/images/hg-run-pace.webp" alt="HuskyGear Pace Runner" />
              <div>
                <div class="oh-sku-name">Pace Carbon</div>
                <div class="oh-sku-meta">$149</div>
              </div>
            </div>
            <div class="oh-sku-item">
              <img src="/images/hg-aud-studio.webp" alt="HuskyGear Studio ANC" />
              <div>
                <div class="oh-sku-name">Studio ANC Pro</div>
                <div class="oh-sku-meta">$229</div>
              </div>
            </div>
            <div class="oh-sku-item">
              <img src="/images/hg-dsk-key80.webp" alt="HuskyGear Key80" />
              <div>
                <div class="oh-sku-name">Key80 Tactile</div>
                <div class="oh-sku-meta">$139</div>
              </div>
            </div>
          </div>
          <div class="oh-delta-bar">
            <span class="oh-delta-pill">STATE_DELTA</span>
            <code>/storefront/cart → items: 2 · $378.00</code>
          </div>
        </div>

        <div class="oh-chip-list">
          <span v-for="c in copy.shop.chips" :key="c" class="oh-chip">{{ c }}</span>
        </div>
      </article>

      <article class="oh-showcase-card">
        <div class="oh-card-tag">{{ copy.support.tag }}</div>
        <h3 class="oh-card-title">{{ copy.support.title }}</h3>
        <p class="oh-card-desc">{{ copy.support.desc }}</p>

        <div class="oh-mini-ui">
          <div class="oh-tenant-bar">
            <span class="oh-tenant-pill active">nimbus-cloud:alice</span>
            <span class="oh-tenant-pill">trail-peak:bob</span>
            <span class="oh-http-403">Cross-Tenant → 403</span>
          </div>
          <div class="oh-trace-bars">
            <div class="oh-trace-row">
              <span class="oh-span-name">invoke_agent support</span>
              <span class="oh-span-bar w-100" />
            </div>
            <div class="oh-trace-row">
              <span class="oh-span-name">execute_tool load_skill</span>
              <span class="oh-span-bar w-45 cyan" />
            </div>
            <div class="oh-trace-row">
              <span class="oh-span-name">execute_tool refund [HITL]</span>
              <span class="oh-span-bar w-60 amber" />
            </div>
          </div>
        </div>

        <div class="oh-chip-list">
          <span v-for="c in copy.support.chips" :key="c" class="oh-chip">{{ c }}</span>
        </div>
      </article>
    </div>

    <div class="oh-cta-banner">
      <div class="oh-cta-text">
        <h3 class="oh-cta-title">{{ copy.ctaTitle }}</h3>
        <p class="oh-cta-sub">{{ copy.ctaSub }}</p>
      </div>
      <div class="oh-cta-actions">
        <a :href="copy.primaryLink" class="oh-btn-primary">
          {{ copy.primaryText }}
        </a>
        <a :href="copy.secondaryLink" class="oh-btn-secondary">
          {{ copy.secondaryText }}
        </a>
        <a
          href="https://demo.openhusky.dev"
          target="_blank"
          rel="noopener noreferrer"
          class="oh-btn-secondary"
        >
          {{ copy.demoText }}
        </a>
      </div>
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
  padding: 24px;
  border: 1px solid var(--oh-card-border);
  background: var(--oh-card-elevated);
  box-shadow: var(--oh-shadow-sm);
  transition: border-color 0.18s ease, box-shadow 0.18s ease;
}

.oh-showcase-card:hover {
  border-color: var(--oh-card-hover-border);
  box-shadow: var(--oh-shadow-md);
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
  font-size: 1.18rem;
  font-weight: 700;
  letter-spacing: -0.015em;
  color: var(--vp-c-text-1);
}

.oh-card-desc {
  margin: 0 0 18px;
  font-size: 14px;
  line-height: 1.6;
  color: var(--vp-c-text-2);
}

.oh-mini-ui {
  border-radius: 12px;
  padding: 12px;
  border: 1px solid var(--oh-card-border);
  background: var(--oh-surface-subtle);
  margin-bottom: 16px;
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
  grid-template-columns: 168px 1fr;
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
  font-size: 12px;
  font-weight: 500;
  padding: 3px 10px;
  border-radius: 999px;
  border: 1px solid var(--oh-card-border);
  color: var(--vp-c-text-2);
}

/* Bottom CTA Strip */
.oh-cta-banner {
  margin-top: 36px;
  padding: 28px 32px;
  border-radius: 18px;
  border: 1px solid var(--oh-card-border);
  background: linear-gradient(135deg, rgba(37, 99, 235, 0.06) 0%, rgba(14, 165, 233, 0.05) 100%);
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 20px;
}

.dark .oh-cta-banner {
  background: linear-gradient(135deg, rgba(37, 99, 235, 0.14) 0%, rgba(14, 165, 233, 0.09) 100%);
}

.oh-cta-text {
  max-width: 540px;
}

.oh-cta-title {
  margin: 0 0 6px;
  font-size: 1.2rem;
  font-weight: 700;
  letter-spacing: -0.018em;
  color: var(--vp-c-text-1);
}

.oh-cta-sub {
  margin: 0;
  font-size: 14px;
  line-height: 1.6;
  color: var(--vp-c-text-2);
}

.oh-cta-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 10px;
}

.oh-btn-primary {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  padding: 9px 20px;
  border-radius: 999px;
  font-size: 14px;
  font-weight: 600;
  text-decoration: none !important;
  color: #ffffff !important;
  background: linear-gradient(135deg, #2563eb 0%, #0ea5e9 100%);
  box-shadow: 0 8px 20px -10px rgba(37, 99, 235, 0.7);
  transition: transform 0.15s ease, filter 0.15s ease;
}

.oh-btn-primary:hover {
  transform: translateY(-1px);
  filter: brightness(1.05);
}

.oh-btn-secondary {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  padding: 9px 18px;
  border-radius: 999px;
  font-size: 14px;
  font-weight: 600;
  text-decoration: none !important;
  color: var(--vp-c-text-1) !important;
  border: 1px solid var(--oh-card-border);
  background: var(--vp-c-bg);
  transition: border-color 0.15s ease, color 0.15s ease, transform 0.15s ease;
}

.oh-btn-secondary:hover {
  transform: translateY(-1px);
  border-color: var(--vp-c-brand-1);
  color: var(--vp-c-brand-1) !important;
}
</style>
