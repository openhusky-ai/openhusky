import React, { useState } from 'react';
import { Check, Copy } from 'lucide-react';
import type { TranslateFn } from '../lib/i18n';

interface MarkdownViewProps {
  content: string;
  t?: TranslateFn;
}

export const MarkdownView: React.FC<MarkdownViewProps> = ({ content, t }) => {
  if (!content) {
    return null;
  }

  const blocks = parseBlocks(content);
  return (
    <div className="space-y-2.5 text-[14px] leading-[1.68] text-[var(--label-primary)] min-w-0 max-w-full break-words">
      {blocks.map((block, idx) => {
        if (block.type === 'code') {
          return <CodeBlock key={idx} language={block.language} code={block.code} t={t} />;
        }
        if (block.type === 'heading') {
          const Tag = block.level === 1 ? 'h1' : block.level === 2 ? 'h2' : 'h3';
          const cls =
            block.level === 1
              ? 'text-base font-semibold text-[var(--label-primary)] mt-2.5'
              : block.level === 2
                ? 'text-[15px] font-semibold text-[var(--label-primary)] mt-2'
                : 'text-[14px] font-semibold text-[var(--label-primary)] mt-1.5';
          return (
            <Tag key={idx} className={cls}>
              {renderInline(block.text)}
            </Tag>
          );
        }
        if (block.type === 'list') {
          const ListTag = block.ordered ? 'ol' : 'ul';
          return (
            <ListTag
              key={idx}
              className={
                block.ordered
                  ? 'list-decimal pl-5 space-y-1'
                  : 'list-disc pl-5 space-y-1'
              }
            >
              {block.items.map((item, i) => (
                <li key={i} className="break-words">
                  {renderInline(item)}
                </li>
              ))}
            </ListTag>
          );
        }
        if (block.type === 'blockquote') {
          return (
            <blockquote
              key={idx}
              className="border-l-2 border-[var(--accent-primary)]/60 pl-3 text-[var(--label-secondary)] italic break-words"
            >
              {renderInline(block.text)}
            </blockquote>
          );
        }
        if (block.type === 'table') {
          return (
            <div
              key={idx}
              className="overflow-x-auto max-w-full rounded-xl border border-[var(--border-l2)]"
            >
              <table className="w-full text-left text-xs border-collapse">
                <thead className="bg-[var(--bg-elevated)] text-[var(--label-secondary)]">
                  <tr>
                    {block.headers.map((h, i) => (
                      <th
                        key={i}
                        className="px-2.5 sm:px-3 py-2 font-medium border-b border-[var(--border-l2)] whitespace-nowrap"
                      >
                        {renderInline(h)}
                      </th>
                    ))}
                  </tr>
                </thead>
                <tbody className="divide-y divide-[var(--border-l1)]">
                  {block.rows.map((row, r) => (
                    <tr key={r} className="hover:bg-[var(--bg-hover)]">
                      {row.map((cell, c) => (
                        <td key={c} className="px-2.5 sm:px-3 py-2">
                          {renderInline(cell)}
                        </td>
                      ))}
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          );
        }
        return (
          <p key={idx} className="whitespace-pre-wrap break-words">
            {renderInline(block.text)}
          </p>
        );
      })}
    </div>
  );
};

const CodeBlock: React.FC<{ language: string; code: string; t?: TranslateFn }> = ({
  language,
  code,
  t,
}) => {
  const [copied, setCopied] = useState(false);

  const handleCopy = () => {
    void navigator.clipboard?.writeText(code).then(() => {
      setCopied(true);
      setTimeout(() => setCopied(false), 1500);
    });
  };

  return (
    <div className="rounded-xl border border-[var(--border-l2)] bg-[var(--bg-code)] overflow-hidden min-w-0 max-w-full">
      <div className="flex items-center justify-between gap-2 px-3 py-1.5 bg-[var(--bg-elevated)] border-b border-[var(--border-l1)] text-[11px] text-[var(--label-tertiary)]">
        <span className="font-mono uppercase tracking-wider truncate">{language || 'text'}</span>
        <button
          type="button"
          onClick={handleCopy}
          className="inline-flex items-center gap-1 hover:text-[var(--label-primary)] transition-colors cursor-pointer shrink-0"
        >
          {copied ? <Check className="w-3 h-3 text-emerald-500" /> : <Copy className="w-3 h-3" />}
          <span>{copied ? (t ? t('common.copied') : 'Copied') : (t ? t('common.copy') : 'Copy')}</span>
        </button>
      </div>
      <pre className="p-2.5 sm:p-3 overflow-x-auto max-w-full text-xs leading-5 text-[var(--label-primary)] font-mono">
        <code>{code}</code>
      </pre>
    </div>
  );
};

type MdBlock =
  | { type: 'code'; language: string; code: string }
  | { type: 'heading'; level: number; text: string }
  | { type: 'list'; ordered: boolean; items: string[] }
  | { type: 'blockquote'; text: string }
  | { type: 'table'; headers: string[]; rows: string[][] }
  | { type: 'paragraph'; text: string };

function parseBlocks(raw: string): MdBlock[] {
  const lines = raw.replace(/\r\n/g, '\n').split('\n');
  const blocks: MdBlock[] = [];
  let i = 0;

  while (i < lines.length) {
    const line = lines[i];
    if (!line.trim()) {
      i++;
      continue;
    }

    // Fenced code block
    const fence = line.match(/^```(.*)$/);
    if (fence) {
      const lang = fence[1].trim();
      const codeLines: string[] = [];
      i++;
      while (i < lines.length && !lines[i].startsWith('```')) {
        codeLines.push(lines[i]);
        i++;
      }
      if (i < lines.length) i++;
      blocks.push({ type: 'code', language: lang, code: codeLines.join('\n') });
      continue;
    }

    // Heading
    const heading = line.match(/^(#{1,3})\s+(.+)$/);
    if (heading) {
      blocks.push({ type: 'heading', level: heading[1].length, text: heading[2].trim() });
      i++;
      continue;
    }

    // Table
    if (
      line.includes('|') &&
      i + 1 < lines.length &&
      /^\s*\|?\s*[-:]+/.test(lines[i + 1])
    ) {
      const splitRow = (row: string) =>
        row
          .trim()
          .replace(/^\|/, '')
          .replace(/\|$/, '')
          .split('|')
          .map((c) => c.trim());
      const headers = splitRow(line);
      i += 2;
      const rows: string[][] = [];
      while (i < lines.length && lines[i].includes('|') && lines[i].trim().length > 0) {
        rows.push(splitRow(lines[i]));
        i++;
      }
      blocks.push({ type: 'table', headers, rows });
      continue;
    }

    // Blockquote
    if (line.startsWith('> ')) {
      const quoteLines: string[] = [];
      while (i < lines.length && lines[i].startsWith('> ')) {
        quoteLines.push(lines[i].slice(2));
        i++;
      }
      blocks.push({ type: 'blockquote', text: quoteLines.join('\n') });
      continue;
    }

    // Unordered or ordered list
    if (/^\s*[-*]\s+/.test(line) || /^\s*\d+\.\s+/.test(line)) {
      const ordered = /^\s*\d+\.\s+/.test(line);
      const items: string[] = [];
      while (
        i < lines.length &&
        (ordered ? /^\s*\d+\.\s+/.test(lines[i]) : /^\s*[-*]\s+/.test(lines[i]))
      ) {
        items.push(lines[i].replace(ordered ? /^\s*\d+\.\s+/ : /^\s*[-*]\s+/, ''));
        i++;
      }
      blocks.push({ type: 'list', ordered, items });
      continue;
    }

    // Paragraph
    const paraLines: string[] = [];
    while (
      i < lines.length &&
      lines[i].trim().length > 0 &&
      !lines[i].startsWith('```') &&
      !/^#{1,3}\s+/.test(lines[i]) &&
      !/^\s*[-*]\s+/.test(lines[i]) &&
      !/^\s*\d+\.\s+/.test(lines[i]) &&
      !lines[i].startsWith('> ')
    ) {
      paraLines.push(lines[i]);
      i++;
    }
    blocks.push({ type: 'paragraph', text: paraLines.join('\n') });
  }

  return blocks;
}

function renderInline(text: string): React.ReactNode[] {
  const tokens = text.split(/(`[^`]+`|\*\*[^*]+\*\*|\*[^*]+\*|\[[^\]]+\]\([^)]+\))/g);
  return tokens.map((tok, idx) => {
    if (!tok) return null;
    if (tok.startsWith('`') && tok.endsWith('`') && tok.length >= 2) {
      return (
        <code
          key={idx}
          className="px-1.5 py-0.5 mx-0.5 rounded-md bg-[var(--bg-elevated)] border border-[var(--border-l1)] text-[var(--accent-primary)] font-mono text-[12.5px] break-words [overflow-wrap:anywhere]"
        >
          {tok.slice(1, -1)}
        </code>
      );
    }
    if (tok.startsWith('**') && tok.endsWith('**') && tok.length >= 4) {
      return (
        <strong key={idx} className="font-semibold text-[var(--label-primary)]">
          {tok.slice(2, -2)}
        </strong>
      );
    }
    if (tok.startsWith('*') && tok.endsWith('*') && tok.length >= 2) {
      return (
        <em key={idx} className="italic">
          {tok.slice(1, -1)}
        </em>
      );
    }
    const linkMatch = tok.match(/^\[([^\]]+)\]\(([^)]+)\)$/);
    if (linkMatch) {
      return (
        <a
          key={idx}
          href={linkMatch[2]}
          target="_blank"
          rel="noreferrer"
          className="text-[var(--accent-primary)] underline underline-offset-2 hover:opacity-80 break-words [overflow-wrap:anywhere]"
        >
          {linkMatch[1]}
        </a>
      );
    }
    return <React.Fragment key={idx}>{tok}</React.Fragment>;
  });
}
