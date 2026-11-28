import type { Locale } from './preferences';

const en = {
  // Brand & common
  'brand.title': 'Husky Studio',
  'brand.subtitle': 'Pure JDK 21 Workbench',
  'common.newSession': 'New Session',
  'common.close': 'Close',
  'common.dismiss': 'Dismiss',
  'common.refresh': 'Refresh',
  'common.copy': 'Copy',
  'common.copied': 'Copied',
  'common.loading': 'Loading...',
  'common.none': 'None',

  // Profiles
  'profile.label': 'Agent Profile',
  'profile.codingOps': 'Coding & Ops',
  'profile.businessSupport': 'Business Support',
  'profile.codingShort': 'Coding',
  'profile.supportShort': 'Support',

  // Sidebar
  'sidebar.open': 'Expand sidebar',
  'sidebar.collapse': 'Collapse sidebar',
  'sidebar.close': 'Close sidebar',
  'sidebar.searchPlaceholder': 'Search sessions (FTS5)...',
  'sidebar.clearSearch': 'Clear search',
  'sidebar.emptySearch': 'No matching sessions found.',
  'sidebar.emptySessions': 'No sessions yet. Start a new one above.',
  'sidebar.deleteSession': 'Delete session',
  'sidebar.settings': 'Settings',
  'sidebar.group.today': 'Today',
  'sidebar.group.yesterday': 'Yesterday',
  'sidebar.group.previous7Days': 'Previous 7 Days',
  'sidebar.group.older': 'Older',
  'sidebar.badge.fork': 'fork',
  'sidebar.badge.approval': 'Approval',
  'sidebar.status.running': 'Running',
  'sidebar.status.waitingApproval': 'Waiting for approval',
  'sidebar.status.idle': 'Idle',

  // Header & Context Meter
  'header.readingWidth.standard': 'Switch to wide reading width',
  'header.readingWidth.wide': 'Switch to standard reading width',
  'header.inspector.show': 'Show inspector (Workspace / Skills / State)',
  'header.inspector.hide': 'Hide inspector',
  'header.context.title': 'Context usage: {total} tokens ({cached} cached). Click to compact.',
  'header.context.titleNoCompact': 'Context usage: {total} tokens ({cached} cached)',
  'header.context.compacting': 'Compacting...',
  'header.context.compact': 'Compact',
  'header.context.cached': '{count} cached',
  'header.settings': 'Open settings',

  // Empty Hero
  'hero.subtitle.coding':
    'Inspect files, edit code with unified diffs, run sandboxed tools, and stream every step live via AG-UI v1.0.',
  'hero.subtitle.support':
    'Manage customer inquiries, inspect order state projections, and execute policy-guarded tools with live HITL approvals.',
  'hero.subtitle.default':
    'Start a conversation below or pick a starter prompt. Tool calls, reasoning traces, diffs, approvals, and state updates stream live.',
  'hero.startersHeading': 'Try asking',

  // Input Bar (Composer)
  'composer.placeholder.idle': 'Ask Husky Studio to inspect files, edit code, run tools, or manage workflows...',
  'composer.placeholder.running': 'Send a mid-run steering instruction (injected at the next tool boundary)...',
  'composer.send': 'Send',
  'composer.steer': 'Steer',
  'composer.stop': 'Stop',
  'composer.steerSent': 'Steering instruction queued',
  'composer.hint.enter': 'Enter to send · Shift+Enter for newline',
  'composer.hint.modEnter': 'Ctrl/⌘+Enter to send · Enter for newline',
  'composer.model': 'Model',
  'composer.effort': 'Effort',
  'composer.effort.NONE': 'Off',
  'composer.effort.LOW': 'Low',
  'composer.effort.MEDIUM': 'Med',
  'composer.effort.HIGH': 'High',
  'composer.effort.full.NONE': 'Off',
  'composer.effort.full.LOW': 'Low',
  'composer.effort.full.MEDIUM': 'Medium',
  'composer.effort.full.HIGH': 'High',
  'composer.permission': 'Permission',
  'composer.permission.read-only': 'Read-Only',
  'composer.permission.approval-required': 'Approval',
  'composer.permission.auto-accept-edits': 'Auto-Edits',
  'composer.permission.full-access': 'Full Access',
  'composer.model.live': 'Live',
  'composer.model.mock': 'Mock',

  // Approvals
  'approval.waiting': 'Approval Required',
  'approval.pendingCount': '{count} pending',
  'approval.approveOnce': 'Approve Once',
  'approval.approveSession': 'Approve Session',
  'approval.reject': 'Reject',
  'approval.approved': 'Approved',
  'approval.rejected': 'Rejected',
  'approval.showArgs': 'Show arguments',
  'approval.hideArgs': 'Hide arguments',

  // Trajectory & Process Group
  'trajectory.you': 'You',
  'trajectory.steering': 'Steering',
  'trajectory.thinking': 'Thinking...',
  'trajectory.thoughtProcess': 'Thought Process',
  'trajectory.compacted': 'Context Compacted ({tokens} tokens summarized)',
  'trajectory.jumpBottom': 'Jump to bottom',
  'trajectory.followLive': 'Follow live',
  'trajectory.action.copy': 'Copy',
  'trajectory.action.copied': 'Copied',
  'trajectory.action.fork': 'Fork',
  'trajectory.action.forkTitle': 'Fork a new branch from this turn',
  'trajectory.action.rewind': 'Rewind',
  'trajectory.action.rewindTitle': 'Rewind active branch to this turn',
  'trajectory.usage': '{in} in · {out} out',
  'trajectory.usageCached': ' · {cached} cached',
  'process.summary': 'Process · {count} steps',
  'process.summaryOne': 'Process · 1 step',
  'process.thinkingAndSteps': 'Thought & {count} steps',
  'process.thoughtOnly': 'Thought Process',

  // Tool Call Card
  'tool.status.running': 'Running',
  'tool.status.waiting': 'Awaiting approval',
  'tool.status.error': 'Error',
  'tool.status.done': 'Done',
  'tool.section.arguments': 'Arguments',
  'tool.section.diff': 'Diff',
  'tool.section.output': 'Output',

  // Inspector Panel
  'inspector.tab.workspace': 'Workspace',
  'inspector.tab.skills': 'Skills',
  'inspector.tab.state': 'State',
  'inspector.close': 'Close inspector',
  'inspector.sandboxFiles': 'Sandbox Files ({count})',
  'inspector.workspaceEmpty': 'Workspace is empty.',
  'inspector.loadingFile': 'Loading file...',
  'inspector.businessNotice':
    'The business-support profile has no shell or filesystem tools. Files shown belong to the coding-ops sandbox.',
  'inspector.osSandbox': 'OS Sandbox',
  'inspector.availableSkills': '<available_skills> ({count})',
  'inspector.reloadSkills': 'Reload Skills',
  'inspector.resources': 'Resources',
  'inspector.mcpTools': 'MCP Tools ({count})',
  'inspector.mcpEmpty': 'No MCP servers configured. Pass --mcp-config mcp.json to attach external tools.',
  'inspector.tokenUsage': 'Session Token Usage',
  'inspector.metric.input': 'Input Tokens',
  'inspector.metric.output': 'Output Tokens',
  'inspector.metric.cacheRead': 'Cache Read',
  'inspector.metric.cacheWrite': 'Cache Write',
  'inspector.projectedState': 'Projected State (RFC 6902)',

  // Settings Modal
  'settings.title': 'Settings',
  'settings.tab.general': 'General',
  'settings.tab.runtime': 'Runtime & Permissions',
  'settings.tab.skills': 'Skills & MCP',
  'settings.general.appearance': 'Appearance',
  'settings.general.appearanceDesc': 'Choose light, dark, or follow your system theme.',
  'settings.general.theme.system': 'System',
  'settings.general.theme.light': 'Light',
  'settings.general.theme.dark': 'Dark',
  'settings.general.language': 'Language',
  'settings.general.languageDesc': 'Switch interface language immediately.',
  'settings.general.lang.zh': '简体中文',
  'settings.general.lang.en': 'English',
  'settings.general.shortcut': 'Send Message Shortcut',
  'settings.general.shortcutDesc': 'Key combination used to submit prompts in the composer.',
  'settings.general.shortcut.enter': 'Enter',
  'settings.general.shortcut.modEnter': 'Ctrl / ⌘ + Enter',
  'settings.general.width': 'Reading Width',
  'settings.general.widthDesc': 'Maximum column width for conversation messages and composer.',
  'settings.general.width.standard': 'Standard',
  'settings.general.width.wide': 'Wide',
  'settings.general.transcript': 'Transcript View',
  'settings.general.transcriptDesc': 'Group completed read-only tool steps or show every block expanded.',
  'settings.general.transcript.compact': 'Compact',
  'settings.general.transcript.detailed': 'Detailed',
  'settings.runtime.model': 'Active Model',
  'settings.runtime.modelDesc': 'Model serving the current session.',
  'settings.runtime.effort': 'Reasoning Effort',
  'settings.runtime.effortDesc': 'Controls thinking depth for models supporting reasoning effort.',
  'settings.runtime.permission': 'Permission Policy',
  'settings.runtime.permissionDesc': 'Controls how write, shell, and state-mutating tools are authorized.',
  'settings.runtime.sandbox': 'OS Sandbox Status',
  'settings.runtime.sandboxDesc': 'Kernel-level isolation reported by the local Husky runtime.',
  'settings.runtime.sandboxEnabled': 'Active',
  'settings.runtime.sandboxHost': 'Host Mode',
  'settings.skills.heading': 'Loaded Skills',
  'settings.skills.desc': 'Skills discovered for the active profile ({profile}).',
  'settings.skills.empty': 'No skills loaded for this profile.',
  'settings.skills.mcpHeading': 'Connected MCP Tools',
  'settings.skills.mcpDesc': 'External tools registered through Model Context Protocol servers.',
} as const;

export type MessageKey = keyof typeof en;

const zh: Record<MessageKey, string> = {
  // Brand & common
  'brand.title': 'Husky Studio',
  'brand.subtitle': '纯 JDK 21 智能体工作台',
  'common.newSession': '新建会话',
  'common.close': '关闭',
  'common.dismiss': '关闭',
  'common.refresh': '刷新',
  'common.copy': '复制',
  'common.copied': '已复制',
  'common.loading': '加载中...',
  'common.none': '无',

  // Profiles
  'profile.label': '智能体角色',
  'profile.codingOps': '开发与运维',
  'profile.businessSupport': '业务支持',
  'profile.codingShort': '开发运维',
  'profile.supportShort': '业务支持',

  // Sidebar
  'sidebar.open': '展开侧边栏',
  'sidebar.collapse': '收起侧边栏',
  'sidebar.close': '关闭侧边栏',
  'sidebar.searchPlaceholder': '搜索会话 (FTS5)...',
  'sidebar.clearSearch': '清空搜索',
  'sidebar.emptySearch': '未找到匹配的会话。',
  'sidebar.emptySessions': '暂无会话，点击上方新建开始。',
  'sidebar.deleteSession': '删除会话',
  'sidebar.settings': '设置',
  'sidebar.group.today': '今天',
  'sidebar.group.yesterday': '昨天',
  'sidebar.group.previous7Days': '过去 7 天',
  'sidebar.group.older': '更早',
  'sidebar.badge.fork': '分支',
  'sidebar.badge.approval': '待审批',
  'sidebar.status.running': '运行中',
  'sidebar.status.waitingApproval': '等待审批',
  'sidebar.status.idle': '空闲',

  // Header & Context Meter
  'header.readingWidth.standard': '切换为宽屏阅读宽度',
  'header.readingWidth.wide': '切换为标准阅读宽度',
  'header.inspector.show': '显示检查器（工作区 / 技能 / 状态）',
  'header.inspector.hide': '隐藏检查器',
  'header.context.title': '上下文用量：{total} tokens（缓存 {cached}）。点击压缩上下文。',
  'header.context.titleNoCompact': '上下文用量：{total} tokens（缓存 {cached}）',
  'header.context.compacting': '压缩中...',
  'header.context.compact': '压缩',
  'header.context.cached': '{count} 缓存',
  'header.settings': '打开设置',

  // Empty Hero
  'hero.subtitle.coding':
    '浏览沙箱文件、查看彩色代码 Diff、运行受控工具，并通过 AG-UI v1.0 实时流式呈现每一步推理。',
  'hero.subtitle.support':
    '处理客户工单与订单状态投影，在权限策略与人工审批（HITL）保护下安全执行业务工具。',
  'hero.subtitle.default':
    '在下方开始对话，或选择一个快捷示例。所有工具调用、思考过程、Diff、审批和状态更新均实时流式呈现。',
  'hero.startersHeading': '快速开始',

  // Input Bar (Composer)
  'composer.placeholder.idle': '向 Husky Studio 提问：检查代码、编辑文件、运行工具或处理业务流程...',
  'composer.placeholder.running': '发送运行中引导指令（将在下一个工具边界注入）...',
  'composer.send': '发送',
  'composer.steer': '引导',
  'composer.stop': '停止',
  'composer.steerSent': '已排队引导指令',
  'composer.hint.enter': 'Enter 发送 · Shift+Enter 换行',
  'composer.hint.modEnter': 'Ctrl/⌘+Enter 发送 · Enter 换行',
  'composer.model': '模型',
  'composer.effort': '推理强度',
  'composer.effort.NONE': '关闭',
  'composer.effort.LOW': '低',
  'composer.effort.MEDIUM': '中',
  'composer.effort.HIGH': '高',
  'composer.effort.full.NONE': '关闭',
  'composer.effort.full.LOW': '低',
  'composer.effort.full.MEDIUM': '中',
  'composer.effort.full.HIGH': '高',
  'composer.permission': '权限模式',
  'composer.permission.read-only': '只读',
  'composer.permission.approval-required': '需审批',
  'composer.permission.auto-accept-edits': '自动编辑',
  'composer.permission.full-access': '完全权限',
  'composer.model.live': '实时',
  'composer.model.mock': '模拟',

  // Approvals
  'approval.waiting': '需要人工审批',
  'approval.pendingCount': '{count} 项待处理',
  'approval.approveOnce': '批准本次',
  'approval.approveSession': '本会话批准',
  'approval.reject': '拒绝',
  'approval.approved': '已批准',
  'approval.rejected': '已拒绝',
  'approval.showArgs': '展开参数',
  'approval.hideArgs': '收起参数',

  // Trajectory & Process Group
  'trajectory.you': '我',
  'trajectory.steering': '引导指令',
  'trajectory.thinking': '思考中...',
  'trajectory.thoughtProcess': '思考过程',
  'trajectory.compacted': '上下文已压缩（已摘要 {tokens} tokens）',
  'trajectory.jumpBottom': '回到底部',
  'trajectory.followLive': '跟随实时输出',
  'trajectory.action.copy': '复制',
  'trajectory.action.copied': '已复制',
  'trajectory.action.fork': '分支',
  'trajectory.action.forkTitle': '从此轮次创建新分支',
  'trajectory.action.rewind': '回退',
  'trajectory.action.rewindTitle': '将当前分支回退到此轮次',
  'trajectory.usage': '输入 {in} · 输出 {out}',
  'trajectory.usageCached': ' · 缓存 {cached}',
  'process.summary': '执行过程 · {count} 步',
  'process.summaryOne': '执行过程 · 1 步',
  'process.thinkingAndSteps': '思考与 {count} 步工具调用',
  'process.thoughtOnly': '思考过程',

  // Tool Call Card
  'tool.status.running': '执行中',
  'tool.status.waiting': '等待审批',
  'tool.status.error': '出错',
  'tool.status.done': '完成',
  'tool.section.arguments': '调用参数',
  'tool.section.diff': '变更对比',
  'tool.section.output': '输出结果',

  // Inspector Panel
  'inspector.tab.workspace': '工作区',
  'inspector.tab.skills': '技能',
  'inspector.tab.state': '状态',
  'inspector.close': '关闭检查器',
  'inspector.sandboxFiles': '沙箱文件 ({count})',
  'inspector.workspaceEmpty': '工作区为空。',
  'inspector.loadingFile': '正在加载文件...',
  'inspector.businessNotice': 'business-support 角色不包含 Shell 与文件工具，当前显示的是 coding-ops 沙箱目录。',
  'inspector.osSandbox': '系统沙箱',
  'inspector.availableSkills': '<available_skills> ({count})',
  'inspector.reloadSkills': '重载技能',
  'inspector.resources': '附带资源',
  'inspector.mcpTools': 'MCP 工具 ({count})',
  'inspector.mcpEmpty': '未配置 MCP 服务器。可通过 --mcp-config mcp.json 挂载外部工具。',
  'inspector.tokenUsage': '会话 Token 统计',
  'inspector.metric.input': '输入 Tokens',
  'inspector.metric.output': '输出 Tokens',
  'inspector.metric.cacheRead': '缓存命中',
  'inspector.metric.cacheWrite': '缓存写入',
  'inspector.projectedState': '投影状态 (RFC 6902)',

  // Settings Modal
  'settings.title': '设置',
  'settings.tab.general': '通用',
  'settings.tab.runtime': '运行与权限',
  'settings.tab.skills': '技能与 MCP',
  'settings.general.appearance': '外观主题',
  'settings.general.appearanceDesc': '选择浅色、深色或自动跟随系统主题。',
  'settings.general.theme.system': '跟随系统',
  'settings.general.theme.light': '浅色',
  'settings.general.theme.dark': '深色',
  'settings.general.language': '界面语言',
  'settings.general.languageDesc': '实时切换界面显示语言。',
  'settings.general.lang.zh': '简体中文',
  'settings.general.lang.en': 'English',
  'settings.general.shortcut': '发送消息快捷键',
  'settings.general.shortcutDesc': '在输入框中提交消息的按键组合。',
  'settings.general.shortcut.enter': 'Enter',
  'settings.general.shortcut.modEnter': 'Ctrl / ⌘ + Enter',
  'settings.general.width': '阅读宽度',
  'settings.general.widthDesc': '控制对话流与输入区的最大列宽。',
  'settings.general.width.standard': '标准',
  'settings.general.width.wide': '宽屏',
  'settings.general.transcript': '过程展示模式',
  'settings.general.transcriptDesc': '精简模式将已完成的只读工具链折叠为单行摘要，详细模式逐条展开。',
  'settings.general.transcript.compact': '精简（过程分组）',
  'settings.general.transcript.detailed': '详细',
  'settings.runtime.model': '当前模型',
  'settings.runtime.modelDesc': '当前会话所使用的推理模型。',
  'settings.runtime.effort': '推理强度',
  'settings.runtime.effortDesc': '控制支持推理强度模型的思考深度。',
  'settings.runtime.permission': '权限策略',
  'settings.runtime.permissionDesc': '控制文件写入、Shell 执行与状态变更工具的授权方式。',
  'settings.runtime.sandbox': '操作系统沙箱状态',
  'settings.runtime.sandboxDesc': '本地 Husky 运行时检测到的内核级隔离能力。',
  'settings.runtime.sandboxEnabled': '已启用',
  'settings.runtime.sandboxHost': '宿主机模式',
  'settings.skills.heading': '已加载技能',
  'settings.skills.desc': '当前角色 ({profile}) 下发现的可用技能列表。',
  'settings.skills.empty': '当前角色暂无可用技能。',
  'settings.skills.mcpHeading': '已挂载 MCP 工具',
  'settings.skills.mcpDesc': '通过 Model Context Protocol 服务器接入的外部工具。',
};

const DICTIONARIES: Record<Locale, Record<MessageKey, string>> = { en, zh };

export type TranslateFn = (key: MessageKey, params?: Record<string, string | number>) => string;

export function createTranslator(locale: Locale): TranslateFn {
  const dict = DICTIONARIES[locale] ?? en;
  return (key, params) => {
    let text = dict[key] ?? en[key] ?? key;
    if (params) {
      for (const [k, v] of Object.entries(params)) {
        text = text.replaceAll(`{${k}}`, String(v));
      }
    }
    return text;
  };
}

export function formatCompactTokens(value: number): string {
  if (!Number.isFinite(value) || value <= 0) return '0';
  if (value < 1_000) return String(Math.round(value));
  if (value < 1_000_000) {
    const k = value / 1_000;
    return `${k >= 100 ? Math.round(k) : Math.round(k * 10) / 10}K`;
  }
  const m = value / 1_000_000;
  return `${m >= 100 ? Math.round(m) : Math.round(m * 10) / 10}M`;
}
