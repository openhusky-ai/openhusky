---
layout: home

hero:
  name: OpenHusky
  text: 面向 Java 的生产级可嵌入 Agent 运行时与持久执行工作台
  tagline: 零框架 Java 17+ 微内核（JDK 21+ 原生虚拟线程），将可嵌入 Agent 循环、Harness 治理体系与基于纯 JDBC 的抗崩溃持久执行引擎合二为一。
  image:
    src: /logo.svg
    alt: OpenHusky 徽标
  actions:
    - theme: brand
      text: 快速开始
      link: /zh/guide/getting-started
    - theme: alt
      text: 持久执行
      link: /zh/durable/
    - theme: alt
      text: 在线演示 ↗
      link: https://demo.openhusky.dev

features:
  - icon: 🛡️
    title: 抗崩溃持久执行
    details: 工具执行 WAL 日志、数据库时钟 Fencing 租约、kill -9 自动断点恢复与不确定副作用失败关闭及运维对账，基于纯 JDBC 或自定义 SPI 运行。
  - icon: ⚡
    title: 零框架微内核
    details: 纯 Java 17+ 构建并在 JDK 21+ 自动启用虚拟线程。统一 AgentLoop 同时驱动进程内直连运行与多节点持久工作节点。
  - icon: 🔒
    title: 安全护栏与租户配额
    details: 默认拒绝的工具权限策略、流式 PII 脱敏拦截、关键词黑名单与租户级并发及每日成本上限，全方位守住生产安全底线。
  - icon: 🔀
    title: 多代理与轻编排
    details: 灵活组合同会话专家交接、隔离式子代理与确定性串行、并行、路由或循环管道，让推理与业务流程各司其职。
  - icon: 🔌
    title: 开放协议与执行沙箱
    details: 原生支持可断点续传 AG-UI 流式协议、双向 MCP、A2A、Agent Skills，以及从本机隔离到 Firecracker 的 L0–L4 分层执行沙箱。
  - icon: 🧪
    title: 调试台与离线评测
    details: 一行代码启动本地嵌入式 DevUI 调试台，并基于脱敏轨迹零副作用离线回放，生成确定性 pass@k 与 pass^k 评测报告。
---

<HomeCodeShowcase lang="zh" />

<HomeLayers lang="zh" part="layers" />

<ArchitectureDiagram lang="zh" />

<HomeShowcase lang="zh" />

<HomeLayers lang="zh" part="faq" />
