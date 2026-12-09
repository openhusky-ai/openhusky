import { defineConfig } from 'vitepress'

const ogTitle = 'OpenHusky — Production Agent Harness & Embeddable Runtime for Java'
const ogDescription =
  'Zero-framework Java 17+ Agent Harness & embeddable Runtime (native JDK 21+ Virtual Threads) for high-concurrency consumer apps, e-commerce copilots & enterprise systems: eager parallel & zero-round-trip presentation tools, stateless multi-pod JDBC fencing cluster, fail-closed suspend HITL, L0-L4 sandboxes, AG-UI, A2A, MCP, Skills, OTel GenAI & fail-closed trajectory replay/RL eval.'

const enGuideSidebar = [
  {
    text: 'Introduction',
    items: [
      { text: 'Overview & Architecture', link: '/guide/what-is-openhusky' },
      { text: 'Getting Started', link: '/guide/getting-started' },
      { text: 'Framework Comparison', link: '/guide/comparison' },
    ],
  },
  {
    text: 'Runtime Core',
    items: [
      { text: 'Model Gateway (openhusky-ai)', link: '/guide/providers' },
      { text: 'Tools & Structured Output', link: '/guide/tools-and-structured-output' },
      { text: 'Sessions, State & Live Control', link: '/guide/sessions-and-control' },
      { text: 'Security & Multi-Tenant Isolation', link: '/guide/security-and-multi-tenant' },
    ],
  },
  {
    text: 'Ecosystem & Reference Apps',
    items: [
      { text: 'Protocol & Extension Overview', link: '/guide/protocols-and-extensions' },
      { text: 'Showcase & Coding Harness', link: '/guide/examples-and-harness' },
    ],
  },
  {
    text: 'Next Sections',
    items: [
      { text: 'Integrations (Cluster, A2A, AG-UI, MCP, Skills, Sandbox, OTel, Eval)', link: '/integrations/cluster' },
      { text: 'Manual (Spring Boot & Production)', link: '/manual/spring-boot-integration' },
      { text: 'API & Configuration Reference', link: '/reference/api-core' },
    ],
  },
]

const enIntegrationsSidebar = [
  {
    text: 'Cluster, Protocols & Extensions',
    items: [
      { text: 'Multi-Pod Cluster & JDBC (openhusky-cluster-jdbc)', link: '/integrations/cluster' },
      { text: 'AG-UI v1.0 Streaming (openhusky-agui)', link: '/integrations/ag-ui' },
      { text: 'Agent2Agent Protocol (openhusky-a2a)', link: '/integrations/a2a' },
      { text: 'Model Context Protocol (openhusky-mcp)', link: '/integrations/mcp' },
      { text: 'Agent Skills & AGENTS.md (openhusky-skills)', link: '/integrations/skills' },
      { text: 'Execution Sandbox Plane (openhusky-sandbox)', link: '/integrations/sandbox' },
      { text: 'OpenTelemetry GenAI (openhusky-otel)', link: '/integrations/otel' },
      { text: 'Trajectory Replay & Eval (openhusky-eval)', link: '/integrations/eval' },
    ],
  },
  {
    text: 'Related Documentation',
    items: [
      { text: 'Protocol & Extension Overview', link: '/guide/protocols-and-extensions' },
      { text: 'Security & Multi-Tenant Isolation', link: '/guide/security-and-multi-tenant' },
      { text: 'Embedding in Spring Boot', link: '/manual/spring-boot-integration' },
      { text: '19-Module Matrix (16 BOM)', link: '/reference/modules' },
    ],
  },
]

const enManualSidebar = [
  {
    text: 'Practical Manual',
    items: [
      { text: 'Embedding in Spring Boot', link: '/manual/spring-boot-integration' },
      { text: 'Production Cookbook', link: '/manual/production-handbook' },
      { text: 'Testing, Errors & Troubleshooting', link: '/manual/testing-and-troubleshooting' },
    ],
  },
  {
    text: 'Related Reference',
    items: [
      { text: 'Multi-Pod Cluster & JDBC', link: '/integrations/cluster' },
      { text: 'Trajectory Replay & Eval', link: '/integrations/eval' },
      { text: 'Spring Boot Configuration Properties', link: '/reference/configuration' },
      { text: 'Core Runtime & AI API', link: '/reference/api-core' },
      { text: 'Session SPI & AG-UI HTTP API', link: '/reference/api-session-and-agui' },
    ],
  },
]

const enReferenceSidebar = [
  {
    text: 'API & Configuration Reference',
    items: [
      { text: 'Core Runtime & AI API', link: '/reference/api-core' },
      { text: 'Session SPI & AG-UI HTTP API', link: '/reference/api-session-and-agui' },
      { text: 'Spring Boot Properties (openhusky.*)', link: '/reference/configuration' },
      { text: '19-Module Matrix (16 BOM)', link: '/reference/modules' },
    ],
  },
  {
    text: 'Guides & Manual',
    items: [
      { text: 'Getting Started', link: '/guide/getting-started' },
      { text: 'Multi-Pod Cluster & JDBC', link: '/integrations/cluster' },
      { text: 'Agent2Agent Protocol (A2A)', link: '/integrations/a2a' },
      { text: 'Trajectory Replay & Eval', link: '/integrations/eval' },
      { text: 'Embedding in Spring Boot', link: '/manual/spring-boot-integration' },
      { text: 'Testing, Errors & Troubleshooting', link: '/manual/testing-and-troubleshooting' },
    ],
  },
]

const zhGuideSidebar = [
  {
    text: '入门与架构',
    items: [
      { text: '架构概览与设计原则', link: '/zh/guide/what-is-openhusky' },
      { text: '5 分钟快速开始', link: '/zh/guide/getting-started' },
      { text: '框架选型与对比', link: '/zh/guide/comparison' },
    ],
  },
  {
    text: '运行时核心',
    items: [
      { text: '模型网关 (openhusky-ai)', link: '/zh/guide/providers' },
      { text: '工具与结构化输出', link: '/zh/guide/tools-and-structured-output' },
      { text: '会话树、状态与实时控制', link: '/zh/guide/sessions-and-control' },
      { text: '安全权限与多租户隔离', link: '/zh/guide/security-and-multi-tenant' },
    ],
  },
  {
    text: '生态与参考应用',
    items: [
      { text: '协议与扩展体系总览', link: '/zh/guide/protocols-and-extensions' },
      { text: '在线演示与 Harness 工作台', link: '/zh/guide/examples-and-harness' },
    ],
  },
  {
    text: '进阶章节',
    items: [
      { text: '集群、协议与扩展 (Cluster / A2A / AG-UI / Eval)', link: '/zh/integrations/cluster' },
      { text: '实战手册 (Spring Boot 与生产指南)', link: '/zh/manual/spring-boot-integration' },
      { text: 'API 与配置参考手册', link: '/zh/reference/api-core' },
    ],
  },
]

const zhIntegrationsSidebar = [
  {
    text: '集群、协议与扩展层',
    items: [
      { text: '多 Pod 集群与 JDBC (openhusky-cluster-jdbc)', link: '/zh/integrations/cluster' },
      { text: 'AG-UI v1.0 流式协议 (openhusky-agui)', link: '/zh/integrations/ag-ui' },
      { text: 'Agent2Agent 协议 (openhusky-a2a)', link: '/zh/integrations/a2a' },
      { text: 'Model Context Protocol (openhusky-mcp)', link: '/zh/integrations/mcp' },
      { text: 'Agent Skills 与 AGENTS.md (openhusky-skills)', link: '/zh/integrations/skills' },
      { text: '沙箱执行层 (openhusky-sandbox)', link: '/zh/integrations/sandbox' },
      { text: 'OpenTelemetry GenAI 可观测性 (openhusky-otel)', link: '/zh/integrations/otel' },
      { text: '轨迹录制、回放与评测 (openhusky-eval)', link: '/zh/integrations/eval' },
    ],
  },
  {
    text: '相关文档',
    items: [
      { text: '协议与扩展体系总览', link: '/zh/guide/protocols-and-extensions' },
      { text: '安全权限与多租户隔离', link: '/zh/guide/security-and-multi-tenant' },
      { text: 'Spring Boot 集成实战', link: '/zh/manual/spring-boot-integration' },
      { text: '19 模块矩阵（16 BOM）', link: '/zh/reference/modules' },
    ],
  },
]

const zhManualSidebar = [
  {
    text: '实战手册',
    items: [
      { text: 'Spring Boot 集成实战', link: '/zh/manual/spring-boot-integration' },
      { text: '生产实战指南（Cookbook）', link: '/zh/manual/production-handbook' },
      { text: '测试、异常体系与故障排查', link: '/zh/manual/testing-and-troubleshooting' },
    ],
  },
  {
    text: '相关参考',
    items: [
      { text: '多 Pod 集群与 JDBC', link: '/zh/integrations/cluster' },
      { text: '轨迹录制、回放与评测', link: '/zh/integrations/eval' },
      { text: 'Spring Boot 配置属性参考 (openhusky.*)', link: '/zh/reference/configuration' },
      { text: '核心运行时与模型网关 API', link: '/zh/reference/api-core' },
      { text: '会话 SPI 与 AG-UI HTTP 接口', link: '/zh/reference/api-session-and-agui' },
    ],
  },
]

const zhReferenceSidebar = [
  {
    text: 'API 与配置参考手册',
    items: [
      { text: '核心运行时与模型网关 API', link: '/zh/reference/api-core' },
      { text: '会话 SPI 与 AG-UI HTTP 接口', link: '/zh/reference/api-session-and-agui' },
      { text: 'Spring Boot 配置属性参考 (openhusky.*)', link: '/zh/reference/configuration' },
      { text: '19 模块矩阵（16 BOM）', link: '/zh/reference/modules' },
    ],
  },
  {
    text: '指南与实战手册',
    items: [
      { text: '5 分钟快速开始', link: '/zh/guide/getting-started' },
      { text: '多 Pod 集群与 JDBC', link: '/zh/integrations/cluster' },
      { text: 'Agent2Agent 协议 (A2A)', link: '/zh/integrations/a2a' },
      { text: '轨迹录制、回放与评测', link: '/zh/integrations/eval' },
      { text: 'Spring Boot 集成实战', link: '/zh/manual/spring-boot-integration' },
      { text: '测试、异常体系与故障排查', link: '/zh/manual/testing-and-troubleshooting' },
    ],
  },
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
          { text: 'Guide', link: '/guide/getting-started', activeMatch: '/guide/' },
          { text: 'Integrations', link: '/integrations/ag-ui', activeMatch: '/integrations/' },
          { text: 'Manual', link: '/manual/spring-boot-integration', activeMatch: '/manual/' },
          { text: 'Reference', link: '/reference/api-core', activeMatch: '/reference/' },
          { text: 'Live Demo', link: 'https://demo.openhusky.dev' },
          {
            text: 'v0.6.0',
            items: [
              { text: 'Maven Central', link: 'https://central.sonatype.com/search?q=g:dev.openhusky' },
              { text: 'Javadoc', link: 'https://javadoc.io/doc/dev.openhusky/openhusky-core' },
              { text: 'GitHub Releases', link: 'https://github.com/openhusky-ai/openhusky/releases' },
            ],
          },
        ],
        sidebar: {
          '/guide/': enGuideSidebar,
          '/integrations/': enIntegrationsSidebar,
          '/manual/': enManualSidebar,
          '/reference/': enReferenceSidebar,
        },
        footer: {
          message: 'Released under the MIT License. Java 17+ compatible · Native JDK 21+ Virtual Threads.',
          copyright: 'Copyright © 2025-2026 OpenHusky Contributors',
        },
      },
    },

    zh: {
      label: '简体中文',
      lang: 'zh-CN',
      link: '/zh/',
      title: 'OpenHusky',
      description:
        '面向 Java 的生产级 Agent Harness 与可嵌入 Agent 运行时（JDK 17+，JDK 21+ 自动原生虚拟线程），专为高并发 ToC、电商导购与企业级 ToB 系统打造：流式提前执行与零额外轮次展示工具、无状态多 Pod JDBC Fencing 集群、挂起式 HITL、L0–L4 沙箱、AG-UI/A2A/MCP/Skills、OTel GenAI 与零副作用回放评测。',
      themeConfig: {
        nav: [
          { text: '文档指南', link: '/zh/guide/getting-started', activeMatch: '/zh/guide/' },
          { text: '协议与扩展', link: '/zh/integrations/ag-ui', activeMatch: '/zh/integrations/' },
          { text: '实战手册', link: '/zh/manual/spring-boot-integration', activeMatch: '/zh/manual/' },
          { text: '参考手册', link: '/zh/reference/api-core', activeMatch: '/zh/reference/' },
          { text: '在线演示', link: 'https://demo.openhusky.dev' },
          {
            text: 'v0.6.0',
            items: [
              { text: 'Maven Central', link: 'https://central.sonatype.com/search?q=g:dev.openhusky' },
              { text: 'Javadoc', link: 'https://javadoc.io/doc/dev.openhusky/openhusky-core' },
              { text: 'GitHub Releases', link: 'https://github.com/openhusky-ai/openhusky/releases' },
            ],
          },
        ],
        sidebar: {
          '/zh/guide/': zhGuideSidebar,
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
          message: '基于 MIT License 开源 · 兼容 Java 17+ · JDK 21+ 自动启用原生虚拟线程',
          copyright: 'Copyright © 2025-2026 OpenHusky Contributors',
        },
      },
    },
  },
})
