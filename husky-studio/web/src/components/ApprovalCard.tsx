import React, { useState } from 'react';
import { Check, CheckCheck, ShieldAlert, X } from 'lucide-react';
import type { TranslateFn } from '../lib/i18n';
import type { LiveApproval } from '../lib/types';

interface ApprovalCardProps {
  approval: LiveApproval;
  t: TranslateFn;
  onResolve: (
    approvalId: string,
    decision: 'APPROVE_ONCE' | 'APPROVE_SESSION' | 'REJECT',
  ) => Promise<void>;
}

export const ApprovalCard: React.FC<ApprovalCardProps> = ({ approval, t, onResolve }) => {
  const [submitting, setSubmitting] = useState(false);

  const handleDecision = async (decision: 'APPROVE_ONCE' | 'APPROVE_SESSION' | 'REJECT') => {
    setSubmitting(true);
    try {
      await onResolve(approval.approvalId, decision);
    } finally {
      setSubmitting(false);
    }
  };

  let formattedArgs = approval.argumentsJson;
  try {
    formattedArgs = JSON.stringify(JSON.parse(approval.argumentsJson || '{}'), null, 2);
  } catch {
    // keep raw string
  }

  const isPending = approval.status === 'pending';

  return (
    <div
      className={`rounded-xl border p-3 transition-colors min-w-0 max-w-full overflow-hidden ${
        isPending
          ? 'border-amber-500/45 bg-amber-500/8'
          : approval.status === 'approved'
            ? 'border-emerald-500/25 bg-emerald-500/6'
            : 'border-rose-500/25 bg-rose-500/6'
      }`}
    >
      <div className="flex flex-wrap items-start justify-between gap-2 min-w-0">
        <div className="flex items-start gap-2 min-w-0">
          <ShieldAlert
            className={`w-4 h-4 shrink-0 mt-0.5 ${
              isPending
                ? 'text-amber-500'
                : approval.status === 'approved'
                  ? 'text-emerald-500'
                  : 'text-rose-500'
            }`}
          />
          <div className="min-w-0">
            <div className="text-xs font-medium text-[var(--label-primary)] flex flex-wrap items-center gap-1.5">
              <span>{t('approval.waiting')}:</span>
              <code className="px-1.5 py-0.5 rounded bg-[var(--bg-subtle)] font-mono text-[11px] text-amber-700 dark:text-amber-300 break-all">
                {approval.toolName}
              </code>
            </div>
            <div className="text-xs text-[var(--label-tertiary)] mt-0.5 break-words">
              {approval.reason}
            </div>
          </div>
        </div>
        {!isPending && (
          <span
            className={`text-[11px] font-medium px-2 py-0.5 rounded-full shrink-0 ${
              approval.status === 'approved'
                ? 'bg-emerald-500/15 text-emerald-700 dark:text-emerald-300'
                : 'bg-rose-500/15 text-rose-700 dark:text-rose-300'
            }`}
          >
            {approval.status === 'approved' ? t('approval.approved') : t('approval.rejected')}
          </span>
        )}
      </div>

      {isPending && formattedArgs && formattedArgs !== '{}' && (
        <pre className="mt-2.5 p-2.5 rounded-lg bg-[var(--bg-code)] border border-[var(--border-l2)] text-[11.5px] font-mono text-[var(--label-secondary)] overflow-x-auto max-w-full max-h-40">
          {formattedArgs}
        </pre>
      )}

      {isPending && (
        <div className="mt-3 flex flex-wrap items-center gap-2">
          <button
            type="button"
            disabled={submitting}
            onClick={() => void handleDecision('APPROVE_ONCE')}
            className="inline-flex items-center gap-1.5 px-3 py-1.5 rounded-lg text-xs font-medium bg-[var(--accent-primary)] hover:bg-[var(--accent-primary-hover)] text-white transition-colors disabled:opacity-50 cursor-pointer"
          >
            <Check className="w-3.5 h-3.5" />
            {t('approval.approveOnce')}
          </button>
          <button
            type="button"
            disabled={submitting}
            onClick={() => void handleDecision('APPROVE_SESSION')}
            className="inline-flex items-center gap-1.5 px-3 py-1.5 rounded-lg text-xs font-medium border border-[var(--border-l3)] bg-[var(--bg-surface)] hover:bg-[var(--bg-active)] text-[var(--label-primary)] transition-colors disabled:opacity-50 cursor-pointer"
          >
            <CheckCheck className="w-3.5 h-3.5 text-emerald-500" />
            {t('approval.approveSession')}
          </button>
          <button
            type="button"
            disabled={submitting}
            onClick={() => void handleDecision('REJECT')}
            className="inline-flex items-center gap-1.5 px-3 py-1.5 rounded-lg text-xs font-medium border border-rose-500/30 bg-rose-500/10 hover:bg-rose-500/20 text-rose-600 dark:text-rose-400 transition-colors disabled:opacity-50 cursor-pointer"
          >
            <X className="w-3.5 h-3.5" />
            {t('approval.reject')}
          </button>
        </div>
      )}
    </div>
  );
};
