import React, { useState } from 'react';
import { Check, CheckCheck, ShieldAlert, X } from 'lucide-react';
import type { LiveApproval } from '../lib/types';

interface ApprovalCardProps {
  approval: LiveApproval;
  onResolve: (approvalId: string, decision: 'APPROVE_ONCE' | 'APPROVE_SESSION' | 'REJECT') => Promise<void>;
}

export const ApprovalCard: React.FC<ApprovalCardProps> = ({ approval, onResolve }) => {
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
      className={`rounded-xl border p-3 sm:p-3.5 transition-colors min-w-0 max-w-full overflow-hidden ${
        isPending
          ? 'border-amber-500/50 bg-amber-500/8 dark:bg-amber-500/10'
          : approval.status === 'approved'
            ? 'border-emerald-500/30 bg-emerald-500/5'
            : 'border-rose-500/30 bg-rose-500/5'
      }`}
    >
      <div className="flex flex-wrap items-start justify-between gap-2 sm:gap-3 min-w-0">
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
            <div className="text-xs font-semibold text-slate-900 dark:text-white flex flex-wrap items-center gap-1.5 sm:gap-2">
              <span>Approval Required:</span>
              <code className="px-1.5 py-0.5 rounded bg-slate-200 dark:bg-[#1b2030] font-mono text-[11px] text-amber-700 dark:text-amber-300 break-all">
                {approval.toolName}
              </code>
            </div>
            <div className="text-xs text-slate-600 dark:text-slate-400 mt-0.5 break-words">{approval.reason}</div>
          </div>
        </div>
        {!isPending && (
          <span
            className={`text-[11px] font-medium px-2 py-0.5 rounded-full shrink-0 ${
              approval.status === 'approved'
                ? 'bg-emerald-500/15 text-emerald-600 dark:text-emerald-400'
                : 'bg-rose-500/15 text-rose-600 dark:text-rose-400'
            }`}
          >
            {approval.status === 'approved' ? 'Approved' : 'Rejected'}
          </span>
        )}
      </div>

      {formattedArgs && formattedArgs !== '{}' && (
        <pre className="mt-2.5 p-2.5 rounded-lg bg-slate-900 dark:bg-[#090b10] border border-slate-200 dark:border-[#1f2433] text-[11.5px] font-mono text-slate-200 overflow-x-auto max-w-full max-h-40">
          {formattedArgs}
        </pre>
      )}

      {isPending && (
        <div className="mt-3 flex flex-wrap items-center gap-2">
          <button
            type="button"
            disabled={submitting}
            onClick={() => void handleDecision('APPROVE_ONCE')}
            className="inline-flex items-center gap-1.5 px-3 py-1.5 rounded-lg text-xs font-medium bg-emerald-600 hover:bg-emerald-500 text-white transition-colors disabled:opacity-50 cursor-pointer"
          >
            <Check className="w-3.5 h-3.5" />
            Approve Once
          </button>
          <button
            type="button"
            disabled={submitting}
            onClick={() => void handleDecision('APPROVE_SESSION')}
            className="inline-flex items-center gap-1.5 px-3 py-1.5 rounded-lg text-xs font-medium bg-slate-200 dark:bg-[#1f2433] hover:bg-slate-300 dark:hover:bg-[#2a3146] text-slate-900 dark:text-slate-100 transition-colors disabled:opacity-50 cursor-pointer"
          >
            <CheckCheck className="w-3.5 h-3.5 text-emerald-500" />
            Approve Session
          </button>
          <button
            type="button"
            disabled={submitting}
            onClick={() => void handleDecision('REJECT')}
            className="inline-flex items-center gap-1.5 px-3 py-1.5 rounded-lg text-xs font-medium bg-rose-500/15 hover:bg-rose-500/25 text-rose-600 dark:text-rose-400 border border-rose-500/30 transition-colors disabled:opacity-50 cursor-pointer"
          >
            <X className="w-3.5 h-3.5" />
            Reject
          </button>
        </div>
      )}
    </div>
  );
};
