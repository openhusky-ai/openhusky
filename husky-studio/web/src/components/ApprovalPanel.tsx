import React, { useState } from 'react';
import { Check, CheckCheck, ChevronDown, ChevronRight, ShieldAlert, X } from 'lucide-react';
import type { TranslateFn } from '../lib/i18n';
import type { ReadingWidth } from '../lib/preferences';
import type { LiveApproval } from '../lib/types';

interface ApprovalPanelProps {
  approvals: LiveApproval[];
  readingWidth: ReadingWidth;
  t: TranslateFn;
  onResolve: (
    approvalId: string,
    decision: 'APPROVE_ONCE' | 'APPROVE_SESSION' | 'REJECT',
  ) => Promise<void>;
}

/**
 * DSH-style docked approval panel anchored directly above InputBar whenever any pending
 * HITL tool approval exists, so users never need to scroll to find pending approvals.
 */
export const ApprovalPanel: React.FC<ApprovalPanelProps> = ({
  approvals,
  readingWidth,
  t,
  onResolve,
}) => {
  const pending = approvals.filter((a) => a.status === 'pending');
  if (pending.length === 0) return null;

  const current = pending[0];
  const widthClass = readingWidth === 'wide' ? 'max-w-5xl' : 'max-w-3xl';

  return (
    <div className="shrink-0 px-3 sm:px-6 pt-2 pb-1 bg-[var(--bg-base)] min-w-0 max-w-full">
      <div className={`${widthClass} mx-auto min-w-0`}>
        <DockedApprovalItem
          key={current.approvalId}
          approval={current}
          pendingCount={pending.length}
          t={t}
          onResolve={onResolve}
        />
      </div>
    </div>
  );
};

const DockedApprovalItem: React.FC<{
  approval: LiveApproval;
  pendingCount: number;
  t: TranslateFn;
  onResolve: (
    approvalId: string,
    decision: 'APPROVE_ONCE' | 'APPROVE_SESSION' | 'REJECT',
  ) => Promise<void>;
}> = ({ approval, pendingCount, t, onResolve }) => {
  const [submitting, setSubmitting] = useState(false);

  let formattedArgs = approval.argumentsJson;
  try {
    formattedArgs = JSON.stringify(JSON.parse(approval.argumentsJson || '{}'), null, 2);
  } catch {
    // keep raw string
  }
  const hasArgs = Boolean(formattedArgs && formattedArgs.trim() !== '' && formattedArgs.trim() !== '{}');
  const [argsOpen, setArgsOpen] = useState(() => hasArgs && formattedArgs.length <= 280);

  const handleDecision = async (decision: 'APPROVE_ONCE' | 'APPROVE_SESSION' | 'REJECT') => {
    if (submitting) return;
    setSubmitting(true);
    try {
      await onResolve(approval.approvalId, decision);
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <div className="rounded-2xl border border-amber-500/45 bg-[var(--bg-composer)] shadow-lg overflow-hidden min-w-0 max-w-full">
      {/* Amber status strip matching DSH ApprovalPanel */}
      <div className="flex items-center justify-between gap-2 px-3.5 py-2 bg-amber-500/12 border-b border-amber-500/20 text-xs text-amber-700 dark:text-amber-300">
        <div className="flex items-center gap-2 min-w-0">
          <span className="relative flex h-2 w-2 shrink-0">
            <span className="animate-ping absolute inline-flex h-full w-full rounded-full bg-amber-400 opacity-75" />
            <span className="relative inline-flex rounded-full h-2 w-2 bg-amber-500" />
          </span>
          <ShieldAlert className="w-3.5 h-3.5 shrink-0" />
          <span className="font-medium truncate">{t('approval.waiting')}</span>
        </div>
        {pendingCount > 1 && (
          <span className="shrink-0 px-2 py-0.5 rounded-full text-[11px] font-medium bg-amber-500/20 text-amber-800 dark:text-amber-200 tabular-nums">
            {t('approval.pendingCount', { count: pendingCount })}
          </span>
        )}
      </div>

      {/* Body */}
      <div className="px-3.5 pt-2.5 pb-2 space-y-2 min-w-0">
        <div className="flex flex-wrap items-center gap-2 min-w-0">
          <code className="px-2 py-0.5 rounded-md bg-[var(--bg-subtle)] border border-[var(--border-l2)] font-mono text-xs font-semibold text-amber-700 dark:text-amber-300 break-all">
            {approval.toolName}
          </code>
          <span className="text-xs sm:text-[13px] text-[var(--label-primary)] break-words min-w-0">
            {approval.reason}
          </span>
        </div>

        {hasArgs && (
          <div className="min-w-0">
            <button
              type="button"
              onClick={() => setArgsOpen((prev) => !prev)}
              className="inline-flex items-center gap-1 text-[11.5px] font-medium text-[var(--label-tertiary)] hover:text-[var(--label-primary)] transition-colors cursor-pointer"
            >
              {argsOpen ? (
                <ChevronDown className="w-3.5 h-3.5" />
              ) : (
                <ChevronRight className="w-3.5 h-3.5" />
              )}
              <span>{argsOpen ? t('approval.hideArgs') : t('approval.showArgs')}</span>
            </button>
            {argsOpen && (
              <pre className="mt-1.5 p-2.5 rounded-xl bg-[var(--bg-code)] border border-[var(--border-l2)] text-[11.5px] font-mono text-[var(--label-secondary)] overflow-auto max-w-full max-h-36">
                {formattedArgs}
              </pre>
            )}
          </div>
        )}
      </div>

      {/* Action Row */}
      <div className="px-3.5 py-2.5 flex flex-wrap items-center justify-end gap-2 border-t border-[var(--border-l1)] bg-[var(--bg-elevated)]/45">
        <button
          type="button"
          disabled={submitting}
          onClick={() => void handleDecision('REJECT')}
          className="inline-flex items-center gap-1.5 px-3 py-1.5 rounded-lg text-xs font-medium border border-[var(--border-l3)] text-[var(--label-secondary)] hover:bg-rose-500/12 hover:text-rose-600 dark:hover:text-rose-400 hover:border-rose-500/35 disabled:opacity-45 transition-colors cursor-pointer"
        >
          <X className="w-3.5 h-3.5" />
          {t('approval.reject')}
        </button>
        <button
          type="button"
          disabled={submitting}
          onClick={() => void handleDecision('APPROVE_SESSION')}
          className="inline-flex items-center gap-1.5 px-3 py-1.5 rounded-lg text-xs font-medium border border-[var(--border-l3)] bg-[var(--bg-surface)] hover:bg-[var(--bg-active)] text-[var(--label-primary)] disabled:opacity-45 transition-colors cursor-pointer"
        >
          <CheckCheck className="w-3.5 h-3.5 text-emerald-500" />
          {t('approval.approveSession')}
        </button>
        <button
          type="button"
          disabled={submitting}
          onClick={() => void handleDecision('APPROVE_ONCE')}
          className="inline-flex items-center gap-1.5 px-3.5 py-1.5 rounded-lg text-xs font-medium bg-[var(--accent-primary)] hover:bg-[var(--accent-primary-hover)] text-white disabled:opacity-45 transition-colors cursor-pointer"
        >
          <Check className="w-3.5 h-3.5" />
          {t('approval.approveOnce')}
        </button>
      </div>
    </div>
  );
};
