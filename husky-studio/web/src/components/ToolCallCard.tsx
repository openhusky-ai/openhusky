import React, { useEffect, useState } from 'react';
import {
  AlertCircle,
  CheckCircle2,
  ChevronDown,
  ChevronRight,
  Clock,
  Loader2,
  ShieldAlert,
  Wrench,
} from 'lucide-react';
import type { TranslateFn } from '../lib/i18n';
import type { LiveToolCall } from '../lib/types';
import { DiffViewer } from './DiffViewer';

interface ToolCallCardProps {
  toolCall: LiveToolCall;
  t: TranslateFn;
}

export const ToolCallCard: React.FC<ToolCallCardProps> = ({ toolCall, t }) => {
  const diffFromDetails =
    toolCall.details && typeof toolCall.details.diff === 'string'
      ? toolCall.details.diff
      : extractDiffFromResult(toolCall.name, toolCall.resultContent);

  const filePathFromDetails =
    toolCall.details && typeof toolCall.details.path === 'string'
      ? toolCall.details.path
      : undefined;

  const [expanded, setExpanded] = useState(() => Boolean(diffFromDetails) || Boolean(toolCall.isError));

  useEffect(() => {
    if (diffFromDetails || toolCall.isError) {
      setExpanded(true);
    }
  }, [diffFromDetails, toolCall.isError]);

  const prettyArgs = formatJsonPreview(toolCall.argumentsJson);

  const statusBadge = () => {
    if (toolCall.status === 'streaming' || toolCall.status === 'running') {
      return (
        <span className="inline-flex items-center gap-1 text-[11px] text-[var(--accent-primary)]">
          <Loader2 className="w-3 h-3 animate-spin" />
          {t('tool.status.running')}
        </span>
      );
    }
    if (toolCall.status === 'waiting_approval') {
      return (
        <span className="inline-flex items-center gap-1 text-[11px] text-amber-600 dark:text-amber-400">
          <ShieldAlert className="w-3 h-3" />
          {t('tool.status.waiting')}
        </span>
      );
    }
    if (toolCall.isError || toolCall.status === 'error') {
      return (
        <span className="inline-flex items-center gap-1 text-[11px] text-rose-600 dark:text-rose-400">
          <AlertCircle className="w-3 h-3" />
          {t('tool.status.error')}
        </span>
      );
    }
    return (
      <span className="inline-flex items-center gap-1 text-[11px] text-emerald-600 dark:text-emerald-400">
        <CheckCircle2 className="w-3 h-3" />
        {t('tool.status.done')}
      </span>
    );
  };

  return (
    <div className="rounded-xl border border-[var(--border-l2)] bg-[var(--bg-surface)] overflow-hidden min-w-0 max-w-full">
      <button
        type="button"
        onClick={() => setExpanded((prev) => !prev)}
        className="w-full flex items-center justify-between gap-2 sm:gap-3 px-2.5 sm:px-3 py-2 text-left hover:bg-[var(--bg-hover)] transition-colors cursor-pointer min-w-0"
      >
        <div className="flex items-center gap-1.5 sm:gap-2 min-w-0">
          {expanded ? (
            <ChevronDown className="w-3.5 h-3.5 text-[var(--label-caption)] shrink-0" />
          ) : (
            <ChevronRight className="w-3.5 h-3.5 text-[var(--label-caption)] shrink-0" />
          )}
          <Wrench className="w-3.5 h-3.5 text-[var(--label-tertiary)] shrink-0" />
          <span className="font-mono text-xs font-medium text-[var(--label-primary)] truncate">
            {toolCall.name}
          </span>
          {filePathFromDetails && (
            <span className="font-mono text-[11px] text-[var(--label-tertiary)] truncate">
              {filePathFromDetails}
            </span>
          )}
        </div>
        <div className="flex items-center gap-1.5 sm:gap-2.5 shrink-0">
          {toolCall.durationMs !== undefined && (
            <span className="hidden sm:inline-flex items-center gap-1 font-mono tabular-nums text-[11px] text-[var(--label-caption)]">
              <Clock className="w-3 h-3" />
              {toolCall.durationMs}ms
            </span>
          )}
          {statusBadge()}
        </div>
      </button>

      {toolCall.progressMessages.length > 0 && (
        <div className="px-3 py-1.5 bg-[var(--bg-elevated)] border-t border-[var(--border-l1)] text-[11px] font-mono text-[var(--label-tertiary)] break-words overflow-x-auto max-w-full">
          {toolCall.progressMessages[toolCall.progressMessages.length - 1]}
        </div>
      )}

      {expanded && (
        <div className="px-2.5 sm:px-3 py-2.5 border-t border-[var(--border-l1)] space-y-2.5 bg-[var(--bg-elevated)]/45 min-w-0 max-w-full">
          {prettyArgs && (
            <div className="min-w-0 max-w-full">
              <div className="text-[10px] font-semibold uppercase tracking-wider text-[var(--label-caption)] mb-1">
                {t('tool.section.arguments')}
              </div>
              <pre className="p-2.5 rounded-lg bg-[var(--bg-code)] border border-[var(--border-l1)] text-[11.5px] font-mono text-[var(--label-secondary)] overflow-x-auto max-w-full max-h-48">
                {prettyArgs}
              </pre>
            </div>
          )}

          {diffFromDetails && (
            <div className="min-w-0 max-w-full">
              <div className="text-[10px] font-semibold uppercase tracking-wider text-[var(--label-caption)] mb-1">
                {t('tool.section.diff')}
              </div>
              <DiffViewer diff={diffFromDetails} filePath={filePathFromDetails} />
            </div>
          )}

          {toolCall.resultContent !== undefined && toolCall.resultContent.length > 0 && !diffFromDetails && (
            <div className="min-w-0 max-w-full">
              <div className="text-[10px] font-semibold uppercase tracking-wider text-[var(--label-caption)] mb-1">
                {t('tool.section.output')}
              </div>
              <pre
                className={`p-2.5 rounded-lg border text-[11.5px] font-mono overflow-x-auto max-w-full max-h-60 whitespace-pre-wrap break-words ${
                  toolCall.isError
                    ? 'bg-rose-500/10 border-rose-500/30 text-rose-700 dark:text-rose-200'
                    : 'bg-[var(--bg-code)] border-[var(--border-l1)] text-[var(--label-secondary)]'
                }`}
              >
                {toolCall.resultContent}
              </pre>
            </div>
          )}
        </div>
      )}
    </div>
  );
};

function formatJsonPreview(raw: string): string {
  if (!raw || !raw.trim()) return '';
  try {
    return JSON.stringify(JSON.parse(raw), null, 2);
  } catch {
    return raw;
  }
}

function extractDiffFromResult(toolName: string, content?: string): string | undefined {
  if (toolName !== 'edit_file' || !content) return undefined;
  const idx = content.indexOf('\n\n');
  if (idx < 0) return undefined;
  const body = content.slice(idx + 2).trim();
  return body.length > 0 ? body : undefined;
}
