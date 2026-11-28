import React from 'react';

interface DiffViewerProps {
  diff: string;
  filePath?: string;
}

interface ParsedDiffLine {
  kind: 'added' | 'removed' | 'context' | 'ellipsis' | 'header';
  lineNumber: string;
  text: string;
}

export const DiffViewer: React.FC<DiffViewerProps> = ({ diff, filePath }) => {
  if (!diff || !diff.trim()) {
    return null;
  }

  const lines = parseDiffLines(diff);

  return (
    <div className="rounded-lg border border-slate-200 dark:border-[#1f2433] overflow-hidden bg-slate-50 dark:bg-[#090b10] min-w-0 max-w-full">
      {filePath && (
        <div className="px-3 py-1.5 text-[11px] font-mono text-slate-600 dark:text-slate-400 bg-slate-100 dark:bg-[#12151e] border-b border-slate-200 dark:border-[#1f2433] truncate">
          {filePath}
        </div>
      )}
      <div className="overflow-x-auto max-w-full text-[11px] sm:text-[12px] font-mono leading-5">
        {lines.map((line, idx) => {
          const rowClass =
            line.kind === 'added'
              ? 'bg-emerald-500/12 text-emerald-800 dark:text-emerald-200'
              : line.kind === 'removed'
                ? 'bg-rose-500/12 text-rose-800 dark:text-rose-200'
                : line.kind === 'header'
                  ? 'bg-sky-500/10 text-sky-700 dark:text-sky-300'
                  : 'text-slate-600 dark:text-slate-400';

          const gutterClass =
            line.kind === 'added'
              ? 'text-emerald-600 dark:text-emerald-400 border-r border-emerald-500/20'
              : line.kind === 'removed'
                ? 'text-rose-600 dark:text-rose-400 border-r border-rose-500/20'
                : 'text-slate-400 dark:text-slate-600 border-r border-slate-200 dark:border-[#1f2433]';

          const marker =
            line.kind === 'added' ? '+' : line.kind === 'removed' ? '-' : ' ';

          return (
            <div key={idx} className={`flex items-stretch min-w-max ${rowClass}`}>
              <span
                className={`select-none w-9 sm:w-11 shrink-0 px-1.5 sm:px-2 text-right text-[11px] py-0.5 ${gutterClass}`}
              >
                {line.lineNumber}
              </span>
              <span className="select-none w-5 shrink-0 text-center py-0.5 opacity-80">
                {marker}
              </span>
              <span className="flex-1 whitespace-pre py-0.5 pr-3">{line.text}</span>
            </div>
          );
        })}
      </div>
    </div>
  );
};

function parseDiffLines(diff: string): ParsedDiffLine[] {
  const rawLines = diff.replace(/\r\n/g, '\n').split('\n');
  return rawLines.map((raw) => {
    if (raw.startsWith('@@') || raw.startsWith('--- ') || raw.startsWith('+++ ')) {
      return { kind: 'header', lineNumber: '', text: raw };
    }
    // EditEngine format: "+ 12 text", "- 12 text", "  12 text", "     ..."
    const engineMatch = raw.match(/^([+\- ])\s*(\d+)\s?(.*)$/);
    if (engineMatch) {
      const sign = engineMatch[1];
      const num = engineMatch[2];
      const content = engineMatch[3] ?? '';
      return {
        kind: sign === '+' ? 'added' : sign === '-' ? 'removed' : 'context',
        lineNumber: num,
        text: content,
      };
    }
    if (raw.trim() === '...') {
      return { kind: 'ellipsis', lineNumber: '···', text: '...' };
    }
    if (raw.startsWith('+')) {
      return { kind: 'added', lineNumber: '', text: raw.slice(1) };
    }
    if (raw.startsWith('-')) {
      return { kind: 'removed', lineNumber: '', text: raw.slice(1) };
    }
    return { kind: 'context', lineNumber: '', text: raw.startsWith(' ') ? raw.slice(1) : raw };
  });
}
