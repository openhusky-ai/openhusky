import React from 'react';
import {
  Loader2,
  Maximize2,
  Minimize2,
  PanelLeftClose,
  PanelLeftOpen,
  PanelRightClose,
  PanelRightOpen,
  Plus,
  Settings,
} from 'lucide-react';
import { formatCompactTokens, type TranslateFn } from '../lib/i18n';
import type { ReadingWidth } from '../lib/preferences';
import type { ModelMeta, SessionSummary, TokenUsage } from '../lib/types';

interface ConversationHeaderProps {
  session: SessionSummary | null;
  activeModel: ModelMeta | undefined;
  contextTokens: number;
  usage: TokenUsage;
  isRunning: boolean;
  compacting: boolean;
  sidebarCollapsed: boolean;
  readingWidth: ReadingWidth;
  inspectorOpen: boolean;
  t: TranslateFn;
  onToggleSidebar: () => void;
  onCreateSession: () => void;
  onCompact: () => void;
  onToggleReadingWidth: () => void;
  onOpenSettings: () => void;
  onToggleInspector: () => void;
}

const RING_RADIUS = 5.5;
const RING_CIRCUMFERENCE = 2 * Math.PI * RING_RADIUS;

export const ConversationHeader: React.FC<ConversationHeaderProps> = ({
  session,
  activeModel,
  contextTokens,
  usage,
  isRunning,
  compacting,
  sidebarCollapsed,
  readingWidth,
  inspectorOpen,
  t,
  onToggleSidebar,
  onCreateSession,
  onCompact,
  onToggleReadingWidth,
  onOpenSettings,
  onToggleInspector,
}) => {
  const contextWindow = activeModel?.contextWindow && activeModel.contextWindow > 0 ? activeModel.contextWindow : 128_000;
  const currentContext = Math.max(0, contextTokens);
  const cumulativeTotal = usage.totalTokens || usage.inputTokens + usage.outputTokens + usage.cacheReadTokens + usage.cacheWriteTokens;
  const percent = Math.min(100, Math.max(0, Math.round((currentContext / contextWindow) * 100)));
  const canCompact = Boolean(session && session.messageCount > 0 && !isRunning && !compacting);
  const isCoding = session?.profileId === 'coding-ops';

  const ringStrokeClass =
    percent >= 85
      ? 'stroke-rose-500'
      : percent >= 65
        ? 'stroke-amber-500'
        : 'stroke-[var(--accent-primary)]';

  const contextTooltip = canCompact
    ? t('header.context.title', {
        context: currentContext.toLocaleString(),
        window: contextWindow.toLocaleString(),
        percent: String(percent),
        total: cumulativeTotal.toLocaleString(),
        cached: usage.cacheReadTokens.toLocaleString(),
      })
    : t('header.context.titleNoCompact', {
        context: currentContext.toLocaleString(),
        window: contextWindow.toLocaleString(),
        percent: String(percent),
        total: cumulativeTotal.toLocaleString(),
        cached: usage.cacheReadTokens.toLocaleString(),
      });

  return (
    <header className="shrink-0 h-12 [@media(max-height:520px)]:h-10 px-2.5 sm:px-4 border-b border-[var(--border-l2)] bg-[var(--bg-base)]/90 backdrop-blur-sm flex items-center justify-between gap-2 min-w-0 max-w-full">
      {/* Left: Sidebar Toggle + Collapsed Quick Actions + Title + Profile Badge */}
      <div className="flex items-center gap-1.5 sm:gap-2 min-w-0">
        <button
          type="button"
          onClick={onToggleSidebar}
          aria-label={sidebarCollapsed ? t('sidebar.open') : t('sidebar.collapse')}
          title={sidebarCollapsed ? t('sidebar.open') : t('sidebar.collapse')}
          className="shrink-0 w-8 h-8 inline-flex items-center justify-center rounded-lg text-[var(--label-secondary)] hover:text-[var(--label-primary)] hover:bg-[var(--bg-hover)] transition-colors cursor-pointer"
        >
          {sidebarCollapsed ? (
            <PanelLeftOpen className="w-4 h-4" />
          ) : (
            <PanelLeftClose className="w-4 h-4 hidden lg:block" />
          )}
          {!sidebarCollapsed && <PanelLeftOpen className="w-4 h-4 lg:hidden" />}
        </button>

        {sidebarCollapsed && (
          <button
            type="button"
            disabled={isRunning}
            onClick={onCreateSession}
            aria-label={t('common.newSession')}
            title={t('common.newSession')}
            className="hidden lg:inline-flex shrink-0 w-8 h-8 items-center justify-center rounded-lg text-[var(--label-secondary)] hover:text-[var(--label-primary)] hover:bg-[var(--bg-hover)] disabled:opacity-40 transition-colors cursor-pointer"
          >
            <Plus className="w-4 h-4" />
          </button>
        )}

        <h1 className="text-[13.5px] sm:text-sm font-medium text-[var(--label-primary)] truncate min-w-0">
          {session?.title || t('common.newSession')}
        </h1>

        {session && (
          <span
            className={`hidden sm:inline-flex shrink-0 items-center whitespace-nowrap px-2 py-0.5 rounded-full text-[11px] font-medium border ${
              isCoding
                ? 'bg-emerald-500/10 text-emerald-700 dark:text-emerald-300 border-emerald-500/20'
                : 'bg-sky-500/10 text-sky-700 dark:text-sky-300 border-sky-500/20'
            }`}
          >
            {isCoding ? t('profile.codingOps') : t('profile.businessSupport')}
          </span>
        )}
      </div>

      {/* Right: ContextMeter Pill + Reading Width Toggle + Collapsed Settings + Inspector Toggle */}
      <div className="flex items-center gap-1 sm:gap-1.5 shrink-0">
        {/* DSH-style ContextMeter pill; clicking triggers Compact when available */}
        <button
          type="button"
          disabled={!canCompact}
          onClick={onCompact}
          title={contextTooltip}
          aria-label={compacting ? t('header.context.compacting') : contextTooltip}
          className={`inline-flex items-center gap-1.5 h-7 px-2 sm:px-2.5 rounded-full text-xs tabular-nums border transition-colors whitespace-nowrap ${
            canCompact
              ? 'border-[var(--border-l2)] bg-[var(--bg-elevated)] hover:bg-[var(--bg-active)] text-[var(--label-secondary)] hover:text-[var(--label-primary)] cursor-pointer'
              : 'border-[var(--border-l1)] bg-[var(--bg-elevated)]/70 text-[var(--label-tertiary)] cursor-default opacity-80'
          }`}
        >
          {compacting ? (
            <Loader2 className="w-3.5 h-3.5 animate-spin text-[var(--accent-primary)] shrink-0" />
          ) : (
            <svg viewBox="0 0 14 14" width="14" height="14" aria-hidden="true" className="shrink-0">
              <circle
                cx="7"
                cy="7"
                r={RING_RADIUS}
                fill="none"
                strokeWidth="2"
                className="stroke-[var(--border-l3)]"
              />
              <circle
                cx="7"
                cy="7"
                r={RING_RADIUS}
                fill="none"
                strokeWidth="2"
                strokeLinecap="round"
                strokeDasharray={`${(RING_CIRCUMFERENCE * percent) / 100} ${RING_CIRCUMFERENCE}`}
                transform="rotate(-90 7 7)"
                className={ringStrokeClass}
              />
            </svg>
          )}
          <span className="font-mono text-[11.5px] font-medium">
            {compacting
              ? t('header.context.compacting')
              : `${formatCompactTokens(currentContext)} / ${formatCompactTokens(contextWindow)}`}
          </span>
          {!compacting && currentContext > 0 && (
            <span className="hidden md:inline font-mono text-[10.5px] text-[var(--label-tertiary)]">
              {percent}%
            </span>
          )}
          {!compacting && canCompact && (
            <span className="hidden sm:inline text-[10.5px] text-[var(--label-caption)] pl-0.5 border-l border-[var(--border-l2)]">
              {t('header.context.compact')}
            </span>
          )}
        </button>

        {/* Reading Width Toggle (hidden on < md) */}
        <button
          type="button"
          onClick={onToggleReadingWidth}
          title={
            readingWidth === 'standard'
              ? t('header.readingWidth.standard')
              : t('header.readingWidth.wide')
          }
          aria-label={
            readingWidth === 'standard'
              ? t('header.readingWidth.standard')
              : t('header.readingWidth.wide')
          }
          className={`hidden md:inline-flex w-8 h-8 items-center justify-center rounded-lg transition-colors cursor-pointer ${
            readingWidth === 'wide'
              ? 'bg-[var(--bg-active)] text-[var(--label-primary)]'
              : 'text-[var(--label-secondary)] hover:text-[var(--label-primary)] hover:bg-[var(--bg-hover)]'
          }`}
        >
          {readingWidth === 'wide' ? (
            <Minimize2 className="w-3.5 h-3.5" />
          ) : (
            <Maximize2 className="w-3.5 h-3.5" />
          )}
        </button>

        {/* Quick Settings icon when desktop sidebar is collapsed */}
        {sidebarCollapsed && (
          <button
            type="button"
            onClick={onOpenSettings}
            title={t('header.settings')}
            aria-label={t('header.settings')}
            className="hidden lg:inline-flex w-8 h-8 items-center justify-center rounded-lg text-[var(--label-secondary)] hover:text-[var(--label-primary)] hover:bg-[var(--bg-hover)] transition-colors cursor-pointer"
          >
            <Settings className="w-4 h-4" />
          </button>
        )}

        {/* Inspector Toggle */}
        <button
          type="button"
          onClick={onToggleInspector}
          title={inspectorOpen ? t('header.inspector.hide') : t('header.inspector.show')}
          aria-label={inspectorOpen ? t('header.inspector.hide') : t('header.inspector.show')}
          className={`w-8 h-8 inline-flex items-center justify-center rounded-lg transition-colors cursor-pointer ${
            inspectorOpen
              ? 'bg-[var(--bg-active)] text-[var(--label-primary)]'
              : 'text-[var(--label-secondary)] hover:text-[var(--label-primary)] hover:bg-[var(--bg-hover)]'
          }`}
        >
          {inspectorOpen ? (
            <PanelRightClose className="w-4 h-4" />
          ) : (
            <PanelRightOpen className="w-4 h-4" />
          )}
        </button>
      </div>
    </header>
  );
};
