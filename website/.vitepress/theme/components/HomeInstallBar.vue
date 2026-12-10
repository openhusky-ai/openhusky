<script setup lang="ts">
import { computed, ref } from 'vue'

const props = withDefaults(
  defineProps<{
    lang?: 'en' | 'zh'
  }>(),
  { lang: 'en' }
)

const VERSION = '0.7.0'

const modules = [
  { id: 'openhusky-core', label: 'openhusky-core', isBom: false },
  { id: 'openhusky-bom', label: 'openhusky-bom (BOM)', isBom: true },
  { id: 'openhusky-spring-boot-starter', label: 'openhusky-spring-boot-starter', isBom: false },
  { id: 'openhusky-ai', label: 'openhusky-ai', isBom: false },
  { id: 'openhusky-session', label: 'openhusky-session', isBom: false },
  { id: 'openhusky-session-sqlite', label: 'openhusky-session-sqlite', isBom: false },
  { id: 'openhusky-session-jdbc', label: 'openhusky-session-jdbc', isBom: false },
  { id: 'openhusky-cluster-jdbc', label: 'openhusky-cluster-jdbc', isBom: false },
  { id: 'openhusky-flow', label: 'openhusky-flow', isBom: false },
  { id: 'openhusky-devui', label: 'openhusky-devui', isBom: false },
  { id: 'openhusky-eval', label: 'openhusky-eval', isBom: false },
  { id: 'openhusky-agui', label: 'openhusky-agui', isBom: false },
  { id: 'openhusky-mcp', label: 'openhusky-mcp', isBom: false },
  { id: 'openhusky-a2a', label: 'openhusky-a2a', isBom: false },
  { id: 'openhusky-skills', label: 'openhusky-skills', isBom: false },
  { id: 'openhusky-otel', label: 'openhusky-otel', isBom: false },
  { id: 'openhusky-sandbox', label: 'openhusky-sandbox', isBom: false },
  { id: 'openhusky-sandbox-instabox', label: 'openhusky-sandbox-instabox', isBom: false },
]

const buildTool = ref<'maven' | 'gradle'>('maven')
const selectedModule = ref(modules[0].id)
const copied = ref(false)

const currentModule = computed(
  () => modules.find((m) => m.id === selectedModule.value) || modules[0]
)

const snippet = computed(() => {
  const art = currentModule.value.id
  if (currentModule.value.isBom) {
    if (buildTool.value === 'maven') {
      return `<dependencyManagement>\n  <dependencies>\n    <dependency>\n      <groupId>dev.openhusky</groupId>\n      <artifactId>openhusky-bom</artifactId>\n      <version>${VERSION}</version>\n      <type>pom</type>\n      <scope>import</scope>\n    </dependency>\n  </dependencies>\n</dependencyManagement>`
    }
    return `implementation(platform("dev.openhusky:openhusky-bom:${VERSION}"))`
  }
  if (buildTool.value === 'maven') {
    return `<dependency>\n  <groupId>dev.openhusky</groupId>\n  <artifactId>${art}</artifactId>\n  <version>${VERSION}</version>\n</dependency>`
  }
  return `implementation("dev.openhusky:${art}:${VERSION}")`
})

async function copySnippet() {
  try {
    await navigator.clipboard.writeText(snippet.value)
    copied.value = true
    setTimeout(() => {
      copied.value = false
    }, 1800)
  } catch {
    copied.value = false
  }
}

const labels = computed(() =>
  props.lang === 'zh'
    ? {
        maven: 'Maven',
        gradle: 'Gradle',
        copy: '复制',
        copied: '已复制',
        selectAria: '选择 OpenHusky 模块',
        meta: `Maven Central · v${VERSION} · 18 个发布模块 · Java 17+ / JDK 21+ 虚拟线程`,
      }
    : {
        maven: 'Maven',
        gradle: 'Gradle',
        copy: 'Copy',
        copied: 'Copied',
        selectAria: 'Select OpenHusky artifact',
        meta: `Maven Central · v${VERSION} · 18 published artifacts · Java 17+ / JDK 21+ Virtual Threads`,
      }
)
</script>

<template>
  <div class="oh-install-wrap">
    <div class="oh-install-card">
      <div class="oh-install-top">
        <div class="oh-install-tabs" role="tablist">
          <button
            type="button"
            class="oh-tab-btn"
            :class="{ active: buildTool === 'maven' }"
            @click="buildTool = 'maven'"
          >
            {{ labels.maven }}
          </button>
          <button
            type="button"
            class="oh-tab-btn"
            :class="{ active: buildTool === 'gradle' }"
            @click="buildTool = 'gradle'"
          >
            {{ labels.gradle }}
          </button>
        </div>

        <div class="oh-install-controls">
          <select
            v-model="selectedModule"
            class="oh-module-select"
            :aria-label="labels.selectAria"
          >
            <option v-for="m in modules" :key="m.id" :value="m.id">
              {{ m.label }}
            </option>
          </select>
          <button type="button" class="oh-copy-btn" @click="copySnippet">
            <svg v-if="!copied" width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
              <rect x="9" y="9" width="13" height="13" rx="2" ry="2" />
              <path d="M5 15H4a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2h9a2 2 0 0 1 2 2v1" />
            </svg>
            <svg v-else width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="#10b981" stroke-width="2.5">
              <polyline points="20 6 9 17 4 12" />
            </svg>
            <span>{{ copied ? labels.copied : labels.copy }}</span>
          </button>
        </div>
      </div>

      <pre class="oh-install-code"><code>{{ snippet }}</code></pre>

      <div class="oh-install-foot">
        <span class="oh-dot" />
        <span>{{ labels.meta }}</span>
      </div>
    </div>
  </div>
</template>

<style scoped>
.oh-install-wrap {
  max-width: 760px;
  margin: 4px auto 32px;
  padding: 0 24px;
}

.oh-install-card {
  border-radius: 14px;
  border: 1px solid var(--oh-card-border);
  background: var(--oh-card-elevated);
  box-shadow: var(--oh-shadow-md);
  overflow: hidden;
}

.oh-install-top {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 10px 14px;
  border-bottom: 1px solid var(--oh-card-border);
  background: var(--oh-surface-subtle);
}

.oh-install-tabs {
  display: inline-flex;
  gap: 3px;
  padding: 3px;
  border-radius: 8px;
  background: rgba(148, 163, 184, 0.14);
}

.oh-tab-btn {
  border: none;
  background: transparent;
  color: var(--vp-c-text-2);
  font-size: 12.5px;
  font-weight: 600;
  padding: 5px 12px;
  border-radius: 6px;
  cursor: pointer;
  transition: background-color 0.15s ease, color 0.15s ease, box-shadow 0.15s ease;
}

.oh-tab-btn.active {
  background: var(--vp-c-bg);
  color: var(--vp-c-brand-1);
  box-shadow: 0 1px 2px rgba(15, 23, 42, 0.08);
}

.oh-install-controls {
  display: flex;
  align-items: center;
  gap: 8px;
}

.oh-module-select {
  font-family: var(--vp-font-family-mono);
  font-size: 12px;
  padding: 5px 10px;
  border-radius: 7px;
  border: 1px solid var(--oh-card-border);
  background: var(--vp-c-bg);
  color: var(--vp-c-text-1);
  cursor: pointer;
  max-width: 240px;
}

.oh-copy-btn {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 12px;
  font-weight: 600;
  padding: 5px 11px;
  border-radius: 7px;
  border: 1px solid var(--oh-card-border);
  background: var(--vp-c-bg);
  color: var(--vp-c-text-1);
  cursor: pointer;
  transition: border-color 0.15s ease, color 0.15s ease;
}

.oh-copy-btn:hover {
  border-color: var(--vp-c-brand-1);
  color: var(--vp-c-brand-1);
}

.oh-install-code {
  margin: 0;
  padding: 16px 20px;
  background: var(--oh-code-bg);
  color: #e2e8f0;
  font-family: var(--vp-font-family-mono);
  font-size: 13px;
  line-height: 1.6;
  overflow-x: auto;
}

.oh-install-foot {
  display: flex;
  align-items: center;
  gap: 9px;
  padding: 9px 16px;
  font-size: 12px;
  color: var(--vp-c-text-2);
  border-top: 1px solid var(--oh-card-border);
}

.oh-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--oh-accent-emerald);
  box-shadow: 0 0 0 3px rgba(16, 185, 129, 0.18);
  flex-shrink: 0;
}
</style>
