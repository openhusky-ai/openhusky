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
import type { LiveToolCall } from '../lib/types';
import { DiffViewer } from './DiffViewer';

interface ToolCallCardProps {
  toolCall: LiveToolCall;
}

export const ToolCallCard: React.FC<ToolCallCardProps> = ({ toolCall }) => {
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
        <span className="inline-flex items-center gap-1 text-[11px] text-sky-600 dark:text-sky-400">
          <Loader2 className="w-3 h-3 animate-spin" />
          Running
        </span>
      );
    }
    if (toolCall.status === 'waiting_approval') {
      return (
        <span className="inline-flex items-center gap-1 text-[11px] text-amber-600 dark:text-amber-400">
          <ShieldAlert className="w-3 h-3" />
          Awaiting approval
        </span>
      );
    }
    if (toolCall.isError || toolCall.status === 'error') {
      return (
        <span className="inline-flex items-center gap-1 text-[11px] text-rose-600 dark:text-rose-400">
          <AlertCircle className="w-3 h-3" />
          Error
        </span>
      );
    }
    return (
      <span className="inline-flex items-center gap-1 text-[11px] text-emerald-600 dark:text-emerald-400">
        <CheckCircle2 className="w-3 h-3" />
        Done
      </span>
    );
  };

  return (
    <div className="rounded-lg border border-slate-200 dark:border-[#1f2433] bg-white dark:bg-[#12151e] overflow-hidden min-w-0 max-w-full">
      <button
        type="button"
        onClick={() => setExpanded((prev) => !prev)}
        className="w-full flex items-center justify-between gap-2 sm:gap-3 px-2.5 sm:px-3 py-2 text-left hover:bg-slate-50 dark:hover:bg-[#161a26] transition-colors cursor-pointer min-w-0"
      >
        <div className="flex items-center gap-1.5 sm:gap-2 min-w-0">
          {expanded ? (
            <ChevronDown className="w-3.5 h-3.5 text-slate-400 shrink-0" />
          ) : (
            <ChevronRight className="w-3.5 h-3.5 text-slate-400 shrink-0" />
          )}
          <Wrench className="w-3.5 h-3.5 text-slate-500 dark:text-slate-400 shrink-0" />
          <span className="font-mono text-xs font-medium text-slate-900 dark:text-slate-100 truncate">
            {toolCall.name}
          </span>
          {filePathFromDetails && (
            <span className="font-mono text-[11px] text-slate-500 dark:text-slate-400 truncate">
              {filePathFromDetails}
            </span>
          )}
        </div>
        <div className="flex items-center gap-1.5 sm:gap-2.5 shrink-0">
          {toolCall.durationMs !== undefined && (
            <span className="hidden sm:inline-flex items-center gap-1 font-mono text-[11px] text-slate-500 dark:text-slate-400">
              <Clock className="w-3 h-3" />
              {toolCall.durationMs}ms
            </span>
          )}
          {statusBadge()}
        </div>
      </button>

      {toolCall.progressMessages.length > 0 && (
        <div className="px-3 py-1.5 bg-slate-50 dark:bg-[#0e1118] border-t border-slate-200 dark:border-[#1f2433] text-[11px] font-mono text-slate-600 dark:text-slate-400 break-words overflow-x-auto max-w-full">
          {toolCall.progressMessages[toolCall.progressMessages.length - 1]}
        </div>
      )}

      {expanded && (
        <div className="px-2.5 sm:px-3 py-2.5 border-t border-slate-200 dark:border-[#1f2433] space-y-2.5 bg-slate-50/50 dark:bg-[#0e1118] min-w-0 max-w-full">
          {prettyArgs && (
            <div className="min-w-0 max-w-full">
              <div className="text-[10px] font-semibold uppercase tracking-wider text-slate-500 dark:text-slate-400 mb-1">
                Arguments
              </div>
              <pre className="p-2 rounded bg-slate-100 dark:bg-[#090b10] border border-slate-200 dark:border-[#1f2433] text-[11.5px] font-mono text-slate-700 dark:text-slate-300 overflow-x-auto max-w-full max-h-48">
                {prettyArgs}
              </pre>
            </div>
          )}

          {diffFromDetails && (
            <div className="min-w-0 max-w-full">
              <div className="text-[10px] font-semibold uppercase tracking-wider text-slate-500 dark:text-slate-400 mb-1">
                Diff
              </div>
              <DiffViewer diff={diffFromDetails} filePath={filePathFromDetails} />
            </div>
          )}

          {toolCall.resultContent !== undefined && toolCall.resultContent.length > 0 && !diffFromDetails && (
            <div className="min-w-0 max-w-full">
              <div className="text-[10px] font-semibold uppercase tracking-wider text-slate-500 dark:text-slate-400 mb-1">
                Output
              </div>
              <pre
                className={`p-2 rounded border text-[11.5px] font-mono overflow-x-auto max-w-full max-h-60 whitespace-pre-wrap break-words ${
                  toolCall.isError
                    ? 'bg-rose-500/10 border-rose-500/30 text-rose-700 dark:text-rose-200'
                    : 'bg-slate-100 dark:bg-[#090b10] border-slate-200 dark:border-[#1f2433] text-slate-700 dark:text-slate-300'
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
