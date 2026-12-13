import { defineConfig } from 'vitepress'

const ogTitle = 'OpenHusky — Embeddable Agent Runtime & Durable Harness for Java'
const ogDescription =
  'Zero-framework Java 17+ microkernel with native JDK 21 virtual threads, unifying an embeddable Agent Loop, Harness governance, and crash-resilient Durable Execution over plain JDBC.'

const zhDescription =
  '零框架 Java 17+ 微内核（JDK 21+ 原生虚拟线程），将可嵌入 Agent 循环、Harness 治理与基于纯 JDBC 的抗崩溃持久执行引擎合二为一。'

const enGuideSidebar = [
  {
    text: 'Getting Started',
    items: [
      { text: 'Introduction', link: '/guide/what-is-openhusky' },
      { text: 'Quickstart', link: '/guide/getting-started' },
      { text: 'Architecture & Design', link: '/guide/architecture' },
    ],
  },
  {
    text: 'Core Runtime',
    items: [
      { text: 'Models & Gateways', link: '/guide/providers' },
      { text: 'Tools & Schemas', link: '/guide/tools-and-structured-output' },
      { text: 'Sessions, Tree & Control', link: '/guide/sessions-and-control' },
      { text: 'Artifacts, Memory & Knowledge', link: '/guide/memory-and-knowledge' },
      { text: 'Multi-Agent & Flow', link: '/guide/multi-agent-and-flow' },
      { text: 'Guardrails, Permissions & Quotas', link: '/guide/security-and-multi-tenant' },
    ],
  },
  {
    text: 'Ecosystem',
    items: [
      { text: 'Protocols & Extensions', link: '/guide/protocols-and-extensions' },
      { text: 'Examples & Coding Harness', link: '/guide/examples-and-harness' },
    ],
  },
]

const enDurableSidebar = [
  {
    text: 'Getting Started',
    items: [
      { text: 'Overview', link: '/durable/' },
      { text: 'Quickstart', link: '/durable/quickstart' },
    ],
  },
  {
    text: 'Core Mechanics',
    items: [
      { text: 'Execution Model & Unified Loop', link: '/durable/execution-model' },
      { text: 'Queue, Steering & Turn Controls', link: '/durable/turn-controls' },
      { text: 'HITL & Unknown-Effect Reconciliation', link: '/durable/interactions' },
      { text: 'Resumable SSE & Events', link: '/durable/events' },
      { text: 'Checkpoints, Replay & Branching', link: '/durable/checkpoints' },
    ],
  },
  {
    text: 'Operations & Demo',
    items: [
      { text: 'Crash Recovery Matrix', link: '/durable/recovery' },
      { text: 'Multi-Pod Deployment & SPI', link: '/durable/deployment' },
      { text: 'End-to-End Demo', link: '/durable/demo' },
    ],
  },
]

const enIntegrationsSidebar = [
  {
    text: 'Protocols',
    items: [
      { text: 'AG-UI Streaming', link: '/integrations/ag-ui' },
      { text: 'MCP Client & Server', link: '/integrations/mcp' },
      { text: 'Agent2Agent (A2A)', link: '/integrations/a2a' },
      { text: 'Agent Skills', link: '/integrations/skills' },
    ],
  },
  {
    text: 'Scale & Execution',
    items: [
      { text: 'JDBC Multi-Pod Cluster', link: '/integrations/cluster' },
      { text: 'Execution Sandboxes', link: '/integrations/sandbox' },
      { text: 'OpenTelemetry & Metrics', link: '/integrations/otel' },
    ],
  },
  {
    text: 'Orchestration, DevUI & Eval',
    items: [
      { text: 'Flow Orchestration', link: '/integrations/flow' },
      { text: 'Embedded DevUI', link: '/integrations/devui' },
      { text: 'Evaluation & Replay', link: '/integrations/eval' },
    ],
  },
]

const enManualSidebar = [
  {
    text: 'Production Manual',
    items: [
      { text: 'Spring Boot Integration', link: '/manual/spring-boot-integration' },
      { text: 'Multi-Tenant SaaS', link: '/manual/multi-tenant-saas' },
      { text: 'End-to-End Recipes', link: '/manual/recipes' },
      { text: 'Production Operations', link: '/manual/production-handbook' },
      { text: 'Testing & Troubleshooting', link: '/manual/testing-and-troubleshooting' },
      { text: 'Examples & Harness', link: '/manual/examples-and-harness' },
      { text: 'FAQ', link: '/manual/faq' },
    ],
  },
]

const enReferenceSidebar = [
  {
    text: 'Reference',
    items: [
      { text: 'Module Matrix', link: '/reference/modules' },
      { text: 'Configuration', link: '/reference/configuration' },
      { text: 'Core, AI & Durable API', link: '/reference/api-core' },
      { text: 'Session & Protocol API', link: '/reference/api-session-and-agui' },
    ],
  },
]

const zhGuideSidebar = [
  {
    text: '快速入门',
    items: [
      { text: '什么是 OpenHusky', link: '/zh/guide/what-is-openhusky' },
      { text: '快速开始', link: '/zh/guide/getting-started' },
      { text: '架构与设计原则', link: '/zh/guide/architecture' },
    ],
  },
  {
    text: '核心运行时',
    items: [
      { text: '模型与云网关', link: '/zh/guide/providers' },
      { text: '工具与动态挂载', link: '/zh/guide/tools-and-structured-output' },
      { text: '会话、状态树与控制面', link: '/zh/guide/sessions-and-control' },
      { text: '产物、记忆与知识检索', link: '/zh/guide/memory-and-knowledge' },
      { text: '多 Agent 与编排', link: '/zh/guide/multi-agent-and-flow' },
      { text: '安全护栏、权限与配额', link: '/zh/guide/security-and-multi-tenant' },
    ],
  },
  {
    text: '生态与示例',
    items: [
      { text: '协议与扩展总览', link: '/zh/guide/protocols-and-extensions' },
      { text: '示例与编程工作台', link: '/zh/guide/examples-and-harness' },
    ],
  },
]

const zhDurableSidebar = [
  {
    text: '入门',
    items: [
      { text: '持久执行总览', link: '/zh/durable/' },
      { text: '快速上手', link: '/zh/durable/quickstart' },
    ],
  },
  {
    text: '核心机制',
    items: [
      { text: '执行模型与统一循环', link: '/zh/durable/execution-model' },
      { text: '队列、纠偏与轮次控制', link: '/zh/durable/turn-controls' },
      { text: '人工审批与副作用对账', link: '/zh/durable/interactions' },
      { text: '可续传 SSE 与事件流', link: '/zh/durable/events' },
      { text: '检查点、回放与分支', link: '/zh/durable/checkpoints' },
    ],
  },
  {
    text: '运维与示例',
    items: [
      { text: '崩溃恢复矩阵', link: '/zh/durable/recovery' },
      { text: '多节点部署与 SPI', link: '/zh/durable/deployment' },
      { text: '端到端示例', link: '/zh/durable/demo' },
    ],
  },
]

const zhIntegrationsSidebar = [
  {
    text: '开放协议',
    items: [
      { text: 'AG-UI 流式协议', link: '/zh/integrations/ag-ui' },
      { text: 'MCP 双向协议', link: '/zh/integrations/mcp' },
      { text: 'A2A 多代理协作', link: '/zh/integrations/a2a' },
      { text: 'Agent Skills', link: '/zh/integrations/skills' },
    ],
  },
  {
    text: '集群与执行',
    items: [
      { text: '多 Pod JDBC 集群', link: '/zh/integrations/cluster' },
      { text: 'L0–L4 执行沙箱', link: '/zh/integrations/sandbox' },
      { text: 'OTel 链路与指标', link: '/zh/integrations/otel' },
    ],
  },
  {
    text: '编排、调试与评测',
    items: [
      { text: '轻量编排 Flow', link: '/zh/integrations/flow' },
      { text: '嵌入式 DevUI', link: '/zh/integrations/devui' },
      { text: '离线回放与评测', link: '/zh/integrations/eval' },
    ],
  },
]

const zhManualSidebar = [
  {
    text: '生产实战手册',
    items: [
      { text: 'Spring Boot 集成手册', link: '/zh/manual/spring-boot-integration' },
      { text: '多租户 SaaS 架构', link: '/zh/manual/multi-tenant-saas' },
      { text: '端到端场景配方', link: '/zh/manual/recipes' },
      { text: '部署与运维手册', link: '/zh/manual/production-handbook' },
      { text: '测试与故障排查', link: '/zh/manual/testing-and-troubleshooting' },
      { text: '示例项目与工作台', link: '/zh/manual/examples-and-harness' },
      { text: '常见问题', link: '/zh/manual/faq' },
    ],
  },
]

const zhReferenceSidebar = [
  {
    text: '参考手册',
    items: [
      { text: '模块与 BOM 矩阵', link: '/zh/reference/modules' },
      { text: 'Spring Boot 配置全览', link: '/zh/reference/configuration' },
      { text: '核心、模型与持久执行 API', link: '/zh/reference/api-core' },
      { text: '会话与协议 API', link: '/zh/reference/api-session-and-agui' },
    ],
  },
]

const versionDropdownItems = [
  { text: 'Maven Central', link: 'https://central.sonatype.com/search?q=g:dev.openhusky' },
  { text: 'Javadoc', link: 'https://javadoc.io/doc/dev.openhusky/openhusky-core' },
  { text: 'GitHub Releases', link: 'https://github.com/openhusky-ai/openhusky/releases' },
  { text: 'llms.txt', link: 'https://openhusky.dev/llms.txt' },
]

export default defineConfig({
  title: 'OpenHusky',
  description: ogDescription,
  cleanUrls: true,
  lastUpdated: false,
  appearance: true,

  sitemap: {
    hostname: 'https://openhusky.dev',
  },

  head: [
    ['link', { rel: 'icon', type: 'image/svg+xml', href: '/favicon.svg' }],
    ['meta', { name: 'theme-color', content: '#2563eb' }],
    ['meta', { property: 'og:type', content: 'website' }],
    ['meta', { property: 'og:site_name', content: 'OpenHusky' }],
    ['meta', { property: 'og:title', content: ogTitle }],
    ['meta', { property: 'og:description', content: ogDescription }],
    ['meta', { property: 'og:url', content: 'https://openhusky.dev' }],
    ['meta', { property: 'og:image', content: 'https://openhusky.dev/social-preview.png' }],
    ['meta', { name: 'twitter:card', content: 'summary_large_image' }],
    ['meta', { name: 'twitter:title', content: ogTitle }],
    ['meta', { name: 'twitter:description', content: ogDescription }],
    ['meta', { name: 'twitter:image', content: 'https://openhusky.dev/social-preview.png' }],
  ],

  themeConfig: {
    logo: '/logo.svg',
    siteTitle: 'OpenHusky',
    outline: [2, 3],

    socialLinks: [
      { icon: 'github', link: 'https://github.com/openhusky-ai/openhusky' },
    ],

    search: {
      provider: 'local',
      options: {
        locales: {
          zh: {
            translations: {
              button: {
                buttonText: '搜索文档',
                buttonAriaLabel: '搜索文档',
              },
              modal: {
                noResultsText: '未找到相关结果',
                resetButtonTitle: '清除查询条件',
                footer: {
                  selectText: '选择',
                  navigateText: '切换',
                  closeText: '关闭',
                },
              },
            },
          },
        },
      },
    },
  },

  locales: {
    root: {
      label: 'English',
      lang: 'en-US',
      title: 'OpenHusky',
      description: ogDescription,
      themeConfig: {
        nav: [
          { text: 'Guide', link: '/guide/what-is-openhusky', activeMatch: '/guide/' },
          { text: 'Durable', link: '/durable/', activeMatch: '/durable/' },
          { text: 'Integrations', link: '/integrations/ag-ui', activeMatch: '/integrations/' },
          { text: 'Manual', link: '/manual/spring-boot-integration', activeMatch: '/manual/' },
          { text: 'Reference', link: '/reference/modules', activeMatch: '/reference/' },
          { text: 'Live Demo ↗', link: 'https://demo.openhusky.dev' },
          {
            text: 'v0.7.2',
            items: versionDropdownItems,
          },
        ],
        sidebar: {
          '/guide/': enGuideSidebar,
          '/durable/': enDurableSidebar,
          '/integrations/': enIntegrationsSidebar,
          '/manual/': enManualSidebar,
          '/reference/': enReferenceSidebar,
        },
        footer: {
          message: 'Released under the MIT License · Java 17+ · Native JDK 21+ Virtual Threads.',
          copyright: 'Copyright © 2025-2026 OpenHusky Contributors',
        },
      },
    },

    zh: {
      label: '简体中文',
      lang: 'zh-CN',
      link: '/zh/',
      title: 'OpenHusky',
      description: zhDescription,
      themeConfig: {
        nav: [
          { text: '指南', link: '/zh/guide/what-is-openhusky', activeMatch: '/zh/guide/' },
          { text: '持久执行', link: '/zh/durable/', activeMatch: '/zh/durable/' },
          { text: '生态集成', link: '/zh/integrations/ag-ui', activeMatch: '/zh/integrations/' },
          { text: '实战手册', link: '/zh/manual/spring-boot-integration', activeMatch: '/zh/manual/' },
          { text: '参考手册', link: '/zh/reference/modules', activeMatch: '/zh/reference/' },
          { text: '在线演示 ↗', link: 'https://demo.openhusky.dev' },
          {
            text: 'v0.7.2',
            items: versionDropdownItems,
          },
        ],
        sidebar: {
          '/zh/guide/': zhGuideSidebar,
          '/zh/durable/': zhDurableSidebar,
          '/zh/integrations/': zhIntegrationsSidebar,
          '/zh/manual/': zhManualSidebar,
          '/zh/reference/': zhReferenceSidebar,
        },
        outlineTitle: '本页目录',
        docFooter: {
          prev: '上一页',
          next: '下一页',
        },
        darkModeSwitchLabel: '主题切换',
        lightModeSwitchTitle: '切换至浅色模式',
        darkModeSwitchTitle: '切换至深色模式',
        sidebarMenuLabel: '菜单',
        returnToTopLabel: '回到顶部',
        langMenuLabel: '切换语言',
        footer: {
          message: '基于 MIT 协议开源 · 兼容 Java 17+ · JDK 21+ 自动启用原生虚拟线程',
          copyright: 'Copyright © 2025-2026 OpenHusky Contributors',
        },
      },
    },
  },
})
