import { defineConfig } from 'vitepress'

const ogTitle = 'OpenHusky — Durable, Embeddable Agent Runtime for Java'
const ogDescription =
  'Pure Java 21 virtual-thread Agent Runtime: streaming multi-provider LLM gateway, append-only tree sessions, steerable loop, fail-closed HITL permissions, sandboxes, MCP, Skills, and AG-UI.'

const enGuideAndManualSidebar = [
  {
    text: 'Introduction',
    items: [
      { text: 'What is OpenHusky?', link: '/guide/what-is-openhusky' },
      { text: 'Getting Started', link: '/guide/getting-started' },
      { text: 'vs. Spring AI & LangChain4j', link: '/guide/comparison' },
    ],
  },
  {
    text: 'Practical Manual',
    items: [
      { text: 'Embedding in Spring Boot', link: '/manual/spring-boot-integration' },
      { text: 'Production Cookbook', link: '/manual/production-handbook' },
      { text: 'Model Gateway (openhusky-ai)', link: '/guide/providers' },
      { text: 'Tools & Structured Output', link: '/guide/tools-and-structured-output' },
      { text: 'Tree Sessions & Live Control', link: '/guide/sessions-and-control' },
      { text: 'Security & Multi-Tenant', link: '/guide/security-and-multi-tenant' },
      { text: 'AG-UI, Skills, MCP, Sandbox & OTel', link: '/guide/protocols-and-extensions' },
      { text: 'Live Showcase & Harness', link: '/guide/examples-and-harness' },
    ],
  },
  {
    text: 'API Reference',
    items: [
      { text: 'Core Runtime & AI API', link: '/reference/api-core' },
      { text: 'Session SPI & AG-UI HTTP API', link: '/reference/api-session-and-agui' },
      { text: '13-Module Matrix', link: '/reference/modules' },
    ],
  },
]

const enReferenceSidebar = [
  {
    text: 'API & Protocol Reference',
    items: [
      { text: 'Core Runtime & AI API', link: '/reference/api-core' },
      { text: 'Session SPI & AG-UI HTTP API', link: '/reference/api-session-and-agui' },
      { text: '13-Module Matrix', link: '/reference/modules' },
    ],
  },
  {
    text: 'Practical Manual',
    items: [
      { text: 'Getting Started', link: '/guide/getting-started' },
      { text: 'Embedding in Spring Boot', link: '/manual/spring-boot-integration' },
      { text: 'Production Cookbook', link: '/manual/production-handbook' },
    ],
  },
]

const zhGuideAndManualSidebar = [
  {
    text: '入门导览',
    items: [
      { text: '什么是 OpenHusky？', link: '/zh/guide/what-is-openhusky' },
      { text: '5 分钟快速开始', link: '/zh/guide/getting-started' },
      { text: '选型对比：vs. Spring AI / LangChain4j', link: '/zh/guide/comparison' },
    ],
  },
  {
    text: '使用手册',
    items: [
      { text: 'Spring Boot 集成实战', link: '/zh/manual/spring-boot-integration' },
      { text: '生产实战手册（Cookbook）', link: '/zh/manual/production-handbook' },
      { text: '模型网关 (openhusky-ai)', link: '/zh/guide/providers' },
      { text: '工具与结构化输出', link: '/zh/guide/tools-and-structured-output' },
      { text: '会话树与实时控制', link: '/zh/guide/sessions-and-control' },
      { text: '安全权限与多租户隔离', link: '/zh/guide/security-and-multi-tenant' },
      { text: 'AG-UI、Skills、MCP、沙箱与 OTel', link: '/zh/guide/protocols-and-extensions' },
      { text: '在线演示与 Harness 工作台', link: '/zh/guide/examples-and-harness' },
    ],
  },
  {
    text: '接口文档',
    items: [
      { text: '核心运行时与模型网关 API', link: '/zh/reference/api-core' },
      { text: '会话 SPI 与 AG-UI HTTP 接口', link: '/zh/reference/api-session-and-agui' },
      { text: '13 模块全景矩阵', link: '/zh/reference/modules' },
    ],
  },
]

const zhReferenceSidebar = [
  {
    text: '接口与协议文档',
    items: [
      { text: '核心运行时与模型网关 API', link: '/zh/reference/api-core' },
      { text: '会话 SPI 与 AG-UI HTTP 接口', link: '/zh/reference/api-session-and-agui' },
      { text: '13 模块全景矩阵', link: '/zh/reference/modules' },
    ],
  },
  {
    text: '实战使用手册',
    items: [
      { text: '5 分钟快速开始', link: '/zh/guide/getting-started' },
      { text: 'Spring Boot 集成实战', link: '/zh/manual/spring-boot-integration' },
      { text: '生产实战手册（Cookbook）', link: '/zh/manual/production-handbook' },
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
          { text: 'Manual', link: '/manual/spring-boot-integration', activeMatch: '/manual/' },
          { text: 'API Reference', link: '/reference/api-core', activeMatch: '/reference/' },
          { text: 'Live Demo', link: 'https://demo.openhusky.dev' },
          {
            text: 'v0.3.0',
            items: [
              { text: 'Maven Central', link: 'https://central.sonatype.com/search?q=g:dev.openhusky' },
              { text: 'Javadoc', link: 'https://javadoc.io/doc/dev.openhusky/openhusky-core' },
              { text: 'GitHub Releases', link: 'https://github.com/openhusky-ai/openhusky/releases' },
            ],
          },
        ],
        sidebar: {
          '/guide/': enGuideAndManualSidebar,
          '/manual/': enGuideAndManualSidebar,
          '/reference/': enReferenceSidebar,
        },
        footer: {
          message: 'Released under the MIT License. Built with Java 21 Virtual Threads.',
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
        '面向 Java 生态的持久化、可嵌入 AI Agent 运行时基座：多厂商流式模型网关、可分叉会话树、支持实时介入的虚拟线程执行循环、Fail-Closed 权限审批与开放协议适配。',
      themeConfig: {
        nav: [
          { text: '指南', link: '/zh/guide/getting-started', activeMatch: '/zh/guide/' },
          { text: '使用手册', link: '/zh/manual/spring-boot-integration', activeMatch: '/zh/manual/' },
          { text: '接口文档', link: '/zh/reference/api-core', activeMatch: '/zh/reference/' },
          { text: '在线演示', link: 'https://demo.openhusky.dev' },
          {
            text: 'v0.3.0',
            items: [
              { text: 'Maven Central', link: 'https://central.sonatype.com/search?q=g:dev.openhusky' },
              { text: 'Javadoc', link: 'https://javadoc.io/doc/dev.openhusky/openhusky-core' },
              { text: 'GitHub Releases', link: 'https://github.com/openhusky-ai/openhusky/releases' },
            ],
          },
        ],
        sidebar: {
          '/zh/guide/': zhGuideAndManualSidebar,
          '/zh/manual/': zhGuideAndManualSidebar,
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
          message: '基于 MIT License 开源 · 原生 Java 21 虚拟线程驱动',
          copyright: 'Copyright © 2025-2026 OpenHusky Contributors',
        },
      },
    },
  },
})
