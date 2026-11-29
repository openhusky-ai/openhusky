import React, { useCallback, useEffect, useLayoutEffect, useRef, useState } from 'react';
import { createPortal } from 'react-dom';
import { Database } from 'lucide-react';
import type { TranslateFn } from '../lib/i18n';
import {
  billedInputTokens,
  formatCacheHitPercent,
  formatCompactTokenCount,
  totalUsageTokens,
} from '../lib/tokenFormat';
import type { TokenUsage } from '../lib/types';

interface TurnUsagePopoverProps {
  usage: TokenUsage;
  stepCount?: number;
  tps?: string | null;
  t: TranslateFn;
}

interface PopoverCoords {
  top: number;
  left: number;
  placement: 'above' | 'below';
}

const POPOVER_WIDTH = 272;
const VIEWPORT_MARGIN = 12;
const VERTICAL_GAP = 8;
const ESTIMATED_HEIGHT = 230;

/**
 * DSH-inspired completed-turn usage pill with a click-open accounting breakdown card.
 * Keeps the inline message footer compact (`Usage 1.5M tok · Cache hit 93.4% · 312 tok/s`)
 * while clearly separating uncached input, cache read, cache write, and output on click.
 */
export const TurnUsagePopover: React.FC<TurnUsagePopoverProps> = ({
  usage,
  stepCount,
  tps,
  t,
}) => {
  const [open, setOpen] = useState(false);
  const [coords, setCoords] = useState<PopoverCoords | null>(null);
  const triggerRef = useRef<HTMLButtonElement>(null);
  const panelRef = useRef<HTMLDivElement>(null);

  const updatePosition = useCallback(() => {
    const trigger = triggerRef.current;
    if (!trigger) return;
    const rect = trigger.getBoundingClientRect();
    const panelHeight = panelRef.current?.offsetHeight || ESTIMATED_HEIGHT;
    const panelWidth = Math.min(POPOVER_WIDTH, window.innerWidth - VIEWPORT_MARGIN * 2);

    const spaceAbove = rect.top - VIEWPORT_MARGIN;
    const placement: 'above' | 'below' =
      spaceAbove >= panelHeight + VERTICAL_GAP || rect.bottom + panelHeight + VERTICAL_GAP > window.innerHeight
        ? 'above'
        : 'below';

    const top =
      placement === 'above'
        ? Math.max(VIEWPORT_MARGIN, rect.top - panelHeight - VERTICAL_GAP)
        : Math.min(window.innerHeight - panelHeight - VIEWPORT_MARGIN, rect.bottom + VERTICAL_GAP);

    const maxLeft = Math.max(VIEWPORT_MARGIN, window.innerWidth - panelWidth - VIEWPORT_MARGIN);
    const left = Math.min(Math.max(VIEWPORT_MARGIN, rect.left), maxLeft);

    setCoords({ top, left, placement });
  }, []);

  useLayoutEffect(() => {
    if (!open) return;
    updatePosition();
  }, [open, updatePosition]);

  useEffect(() => {
    if (!open) return;
    const handlePointerDown = (event: PointerEvent) => {
      const target = event.target as Node;
      if (triggerRef.current?.contains(target) || panelRef.current?.contains(target)) {
        return;
      }
      setOpen(false);
    };
    const handleKeyDown = (event: KeyboardEvent) => {
      if (event.key === 'Escape') {
        setOpen(false);
      }
    };
    const handleReposition = () => updatePosition();

    document.addEventListener('pointerdown', handlePointerDown);
    document.addEventListener('keydown', handleKeyDown);
    window.addEventListener('resize', handleReposition);
    window.addEventListener('scroll', handleReposition, true);
    return () => {
      document.removeEventListener('pointerdown', handlePointerDown);
      document.removeEventListener('keydown', handleKeyDown);
      window.removeEventListener('resize', handleReposition);
      window.removeEventListener('scroll', handleReposition, true);
    };
  }, [open, updatePosition]);

  const total = totalUsageTokens(usage);
  if (total <= 0) return null;

  const promptTotal = billedInputTokens(usage);
  const cacheHit = formatCacheHitPercent(usage.cacheReadTokens, promptTotal, 1);
  const compactTotal = t('trajectory.usage.count', { count: formatCompactTokenCount(total) });
  const exactCount = (value: number) =>
    t('trajectory.usage.count', { count: Math.max(0, value).toLocaleString() });

  return (
    <div className="inline-flex items-center flex-wrap gap-x-1.5 gap-y-0.5">
      <button
        ref={triggerRef}
        type="button"
        aria-haspopup="dialog"
        aria-expanded={open}
        onClick={() => setOpen((prev) => !prev)}
        className={`inline-flex items-center gap-1.5 px-1.5 py-0.5 -ml-1.5 rounded-md text-[11px] font-mono tabular-nums transition-colors cursor-pointer ${
          open
            ? 'bg-[var(--bg-hover)] text-[var(--label-primary)]'
            : 'text-[var(--label-caption)] hover:bg-[var(--bg-hover)] hover:text-[var(--label-secondary)]'
        }`}
      >
        <Database className="w-3 h-3 shrink-0 opacity-75" />
        <span>{t('trajectory.usage.consumed', { total: compactTotal })}</span>
        {cacheHit !== null && (
          <>
            <span className="opacity-50" aria-hidden="true">·</span>
            <span className="text-emerald-600 dark:text-emerald-400">
              {t('trajectory.usage.cacheHitShort', { percent: cacheHit })}
            </span>
          </>
        )}
        {tps && (
          <>
            <span className="opacity-50" aria-hidden="true">·</span>
            <span>{t('trajectory.usage.speed', { tps })}</span>
          </>
        )}
      </button>

      {open &&
        createPortal(
          <div
            ref={panelRef}
            role="dialog"
            aria-label={t('trajectory.usage.title')}
            style={
              coords
                ? { top: `${coords.top}px`, left: `${coords.left}px`, width: `min(${POPOVER_WIDTH}px, calc(100vw - 24px))` }
                : { visibility: 'hidden', top: 0, left: 0, width: `${POPOVER_WIDTH}px` }
            }
            className="fixed z-50 rounded-xl border border-[var(--border-l2)] bg-[var(--bg-surface)] shadow-xl p-3 text-xs"
          >
            <div className="flex items-center justify-between gap-2 pb-2 border-b border-[var(--border-l1)]">
              <span className="inline-flex items-center gap-1.5 font-medium text-[var(--label-primary)]">
                <Database className="w-3.5 h-3.5 text-[var(--label-tertiary)] shrink-0" />
                {t('trajectory.usage.title')}
              </span>
              <span className="font-mono font-semibold tabular-nums text-[var(--label-primary)]">
                {exactCount(total)}
              </span>
            </div>

            <dl className="grid grid-cols-[auto_1fr] items-baseline gap-x-3 gap-y-1.5 pt-2 text-[11.5px]">
              {stepCount !== undefined && stepCount > 1 && (
                <>
                  <dt className="text-[var(--label-tertiary)]">{t('trajectory.usage.steps')}</dt>
                  <dd className="text-right font-mono tabular-nums text-[var(--label-primary)]">
                    {t('trajectory.usage.stepsValue', { count: stepCount })}
                  </dd>
                </>
              )}

              {cacheHit !== null && (
                <>
                  <dt className="text-[var(--label-tertiary)]">{t('trajectory.usage.cacheHit')}</dt>
                  <dd className="text-right font-mono font-medium tabular-nums text-emerald-600 dark:text-emerald-400">
                    {cacheHit}%
                  </dd>
                </>
              )}

              <dt className="text-[var(--label-tertiary)]">{t('trajectory.usage.uncachedInput')}</dt>
              <dd className="text-right font-mono tabular-nums text-[var(--label-primary)]">
                {exactCount(usage.inputTokens)}
              </dd>

              {usage.cacheReadTokens > 0 && (
                <>
                  <dt className="text-[var(--label-tertiary)]">{t('trajectory.usage.cacheRead')}</dt>
                  <dd className="text-right font-mono tabular-nums text-emerald-600 dark:text-emerald-400">
                    {exactCount(usage.cacheReadTokens)}
                  </dd>
                </>
              )}

              {usage.cacheWriteTokens > 0 && (
                <>
                  <dt className="text-[var(--label-tertiary)]">{t('trajectory.usage.cacheWrite')}</dt>
                  <dd className="text-right font-mono tabular-nums text-[var(--label-primary)]">
                    {exactCount(usage.cacheWriteTokens)}
                  </dd>
                </>
              )}

              <dt className="text-[var(--label-tertiary)]">{t('trajectory.usage.output')}</dt>
              <dd className="text-right font-mono tabular-nums text-[var(--label-primary)]">
                {exactCount(usage.outputTokens)}
              </dd>
            </dl>

            <p className="mt-2.5 pt-2 border-t border-[var(--border-l1)] text-[10.5px] leading-snug text-[var(--label-caption)]">
              {t('trajectory.usage.footnote')}
            </p>
          </div>,
          document.body,
        )}
    </div>
  );
};
