---
layout: home

hero:
  name: OpenHusky
  text: 面向 Java 的可嵌入生产级 Agent 运行时
  tagline: 零框架 Java 17+ 微内核（JDK 21+ 原生虚拟线程）。无需绑定 Spring 或响应式栈，一站式构建、治理、调试并横向扩展生产级 AI Agent。
  image:
    src: /logo.svg
    alt: OpenHusky 徽标
  actions:
    - theme: brand
      text: 快速开始
      link: /zh/guide/getting-started
    - theme: alt
      text: 实战手册
      link: /zh/manual/spring-boot-integration
    - theme: alt
      text: 在线演示 ↗
      link: https://demo.openhusky.dev

features:
  - icon: ⚡
    title: 零框架微内核
    details: 基于纯 Java 17+ 构建并在 JDK 21+ 自动启用虚拟线程，核心模块零 Spring、Reactor 与 Netty 绑定。
  - icon: 🛡️
    title: 护栏与租户配额
    details: 默认拒绝的工具权限策略、流式 PII 脱敏拦截与租户级并发及成本上限，全方位守住生产安全底线。
  - icon: 🔀
    title: 多代理与轻编排
    details: 灵活组合同会话专家交接、隔离式子代理与确定性串行、并行或循环管道，让推理与业务流程各司其职。
  - icon: ☸️
    title: 无状态多节点集群
    details: 直接基于标准 PostgreSQL 或 MySQL 实现多节点租约防脑裂、断线续传与跨节点挂起审批，无需额外中间件。
  - icon: 🔌
    title: 开放协议与沙箱
    details: 原生支持 AG-UI 流式协议、双向 MCP、A2A、Agent Skills，以及从本机隔离到 Firecracker 的分层执行沙箱。
  - icon: 🧪
    title: 调试台与离线评测
    details: 一行代码启动本地嵌入式 DevUI 调试台，并基于脱敏轨迹零副作用离线回放，生成确定性 pass@k 评测报告。
---

<HomeCodeShowcase lang="zh" />

<ArchitectureDiagram lang="zh" />

<HomeShowcase lang="zh" />
