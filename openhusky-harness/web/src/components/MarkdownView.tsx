import React, { useMemo, useState } from 'react';
import ReactMarkdown, { type Components } from 'react-markdown';
import remarkGfm from 'remark-gfm';
import { Check, Copy } from 'lucide-react';
import type { TranslateFn } from '../lib/i18n';

interface MarkdownViewProps {
  content: string;
  t?: TranslateFn;
}

const REMARK_PLUGINS: NonNullable<React.ComponentProps<typeof ReactMarkdown>['remarkPlugins']> = [
  [remarkGfm, { singleTilde: false }],
];

export const MarkdownView: React.FC<MarkdownViewProps> = React.memo(({ content, t }) => {
  const components = useMemo<Components>(
    () => ({
      h1: ({ children }) => (
        <h1 className="text-[18px] font-semibold leading-snug text-[var(--label-primary)] mt-5 mb-2 first:mt-0 pb-1.5 border-b border-[var(--border-l1)]">
          {children}
        </h1>
      ),
      h2: ({ children }) => (
        <h2 className="text-[16px] font-semibold leading-snug text-[var(--label-primary)] mt-4 mb-2 first:mt-0">
          {children}
        </h2>
      ),
      h3: ({ children }) => (
        <h3 className="text-[15px] font-semibold leading-snug text-[var(--label-primary)] mt-3.5 mb-1.5 first:mt-0">
          {children}
        </h3>
      ),
      h4: ({ children }) => (
        <h4 className="text-[14px] font-semibold leading-snug text-[var(--label-primary)] mt-3 mb-1 first:mt-0">
          {children}
        </h4>
      ),
      h5: ({ children }) => (
        <h5 className="text-[13.5px] font-semibold leading-snug text-[var(--label-secondary)] mt-2.5 mb-1 first:mt-0">
          {children}
        </h5>
      ),
      h6: ({ children }) => (
        <h6 className="text-[13px] font-semibold leading-snug text-[var(--label-secondary)] mt-2 mb-1 first:mt-0">
          {children}
        </h6>
      ),
      p: ({ children }) => (
        <p className="my-2.5 first:mt-0 last:mb-0 leading-[1.72] break-words">
          {children}
        </p>
      ),
      hr: () => <hr className="my-4 border-0 border-t border-[var(--border-l2)]" />,
      ul: ({ children, className }) => {
        const isTaskList = className?.includes('contains-task-list');
        return (
          <ul
            className={
              isTaskList
                ? 'my-2.5 pl-1 list-none space-y-1.5'
                : 'my-2.5 pl-5 list-disc space-y-1.5 marker:text-[var(--label-tertiary)]'
            }
          >
            {children}
          </ul>
        );
      },
      ol: ({ children, start }) => (
        <ol
          start={start}
          className="my-2.5 pl-5 list-decimal space-y-1.5 marker:text-[var(--label-tertiary)] marker:tabular-nums"
        >
          {children}
        </ol>
      ),
      li: ({ children, className }) => {
        const isTaskItem = className?.includes('task-list-item');
        return (
          <li
            className={`break-words leading-[1.68] [&>ul]:my-1.5 [&>ol]:my-1.5 [&>p]:my-1 ${
              isTaskItem ? 'list-none flex items-start gap-2' : ''
            }`}
          >
            {children}
          </li>
        );
      },
      input: ({ type, checked, ...rest }) => {
        if (type === 'checkbox') {
          return (
            <input
              type="checkbox"
              checked={Boolean(checked)}
              readOnly
              disabled
              className="mt-1 h-3.5 w-3.5 rounded border-[var(--border-l3)] accent-[var(--accent-primary)] shrink-0"
            />
          );
        }
        return <input type={type} {...rest} />;
      },
      blockquote: ({ children }) => (
        <blockquote className="my-3 border-l-[3px] border-[var(--accent-primary)]/50 bg-[var(--bg-elevated)]/60 rounded-r-lg pl-3.5 pr-3 py-2 text-[var(--label-secondary)] [&>p]:my-1 break-words">
          {children}
        </blockquote>
      ),
      table: ({ children }) => (
        <div className="my-3 overflow-x-auto max-w-full rounded-xl border border-[var(--border-l2)]">
          <table className="w-full text-left text-[13px] border-collapse">
            {children}
          </table>
        </div>
      ),
      thead: ({ children }) => (
        <thead className="bg-[var(--bg-elevated)] text-[var(--label-secondary)]">
          {children}
        </thead>
      ),
      tbody: ({ children }) => (
        <tbody className="divide-y divide-[var(--border-l1)]">{children}</tbody>
      ),
      tr: ({ children }) => (
        <tr className="hover:bg-[var(--bg-hover)] transition-colors">{children}</tr>
      ),
      th: ({ children, style }) => (
        <th
          style={style}
          className="px-3 py-2 font-semibold border-b border-[var(--border-l2)] whitespace-nowrap"
        >
          {children}
        </th>
      ),
      td: ({ children, style }) => (
        <td style={style} className="px-3 py-2 align-top text-[var(--label-primary)]">
          {children}
        </td>
      ),
      pre: ({ children }) => {
        const extracted = extractCodeFromPre(children);
        if (extracted) {
          return <CodeBlock language={extracted.language} code={extracted.code} t={t} />;
        }
        return (
          <pre className="my-3 p-3 rounded-xl border border-[var(--border-l2)] bg-[var(--bg-code)] overflow-x-auto max-w-full text-xs leading-5 font-mono">
            {children}
          </pre>
        );
      },
      code: ({ children, className }) => {
        if (className?.includes('language-')) {
          return <code className={className}>{children}</code>;
        }
        return (
          <code className="px-1.5 py-0.5 mx-0.5 rounded-md bg-[var(--bg-elevated)] border border-[var(--border-l1)] text-[var(--accent-primary)] font-mono text-[12.5px] break-words [overflow-wrap:anywhere]">
            {children}
          </code>
        );
      },
      a: ({ href, children }) => (
        <a
          href={href}
          target="_blank"
          rel="noopener noreferrer"
          className="text-[var(--accent-primary)] underline decoration-[var(--accent-primary)]/40 underline-offset-[3px] hover:decoration-[var(--accent-primary)] transition-colors break-words [overflow-wrap:anywhere]"
        >
          {children}
        </a>
      ),
      strong: ({ children }) => (
        <strong className="font-semibold text-[var(--label-primary)]">{children}</strong>
      ),
      em: ({ children }) => <em className="italic">{children}</em>,
      del: ({ children }) => (
        <del className="line-through text-[var(--label-tertiary)]">{children}</del>
      ),
      img: ({ src, alt }) => (
        <img
          src={src}
          alt={alt ?? ''}
          loading="lazy"
          className="max-w-full rounded-xl border border-[var(--border-l2)] my-2.5"
        />
      ),
    }),
    [t],
  );

  if (!content) {
    return null;
  }

  return (
    <div className="text-[14px] leading-[1.72] text-[var(--label-primary)] min-w-0 max-w-full break-words">
      <ReactMarkdown remarkPlugins={REMARK_PLUGINS} components={components}>
        {content}
      </ReactMarkdown>
    </div>
  );
});

MarkdownView.displayName = 'MarkdownView';

function extractCodeFromPre(
  children: React.ReactNode,
): { language: string; code: string } | null {
  const childArray = React.Children.toArray(children);
  if (childArray.length !== 1) {
    return null;
  }
  const only = childArray[0];
  if (!React.isValidElement<{ className?: string; children?: React.ReactNode }>(only)) {
    return null;
  }
  const className = typeof only.props.className === 'string' ? only.props.className : '';
  const langMatch = className.match(/language-([^\s]+)/);
  const raw = flattenText(only.props.children);
  const code = raw.endsWith('\n') ? raw.slice(0, -1) : raw;
  return {
    language: langMatch ? langMatch[1] : '',
    code,
  };
}

function flattenText(node: React.ReactNode): string {
  if (typeof node === 'string' || typeof node === 'number') {
    return String(node);
  }
  if (Array.isArray(node)) {
    return node.map(flattenText).join('');
  }
  if (React.isValidElement<{ children?: React.ReactNode }>(node)) {
    return flattenText(node.props.children);
  }
  return '';
}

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
    <div className="my-3 rounded-xl border border-[var(--border-l2)] bg-[var(--bg-code)] overflow-hidden min-w-0 max-w-full">
      <div className="flex items-center justify-between gap-2 px-3 py-1.5 bg-[var(--bg-elevated)] border-b border-[var(--border-l1)] text-[11px] text-[var(--label-tertiary)]">
        <span className="font-mono uppercase tracking-wider truncate">{language || 'text'}</span>
        <button
          type="button"
          onClick={handleCopy}
          className="inline-flex items-center gap-1 hover:text-[var(--label-primary)] transition-colors cursor-pointer shrink-0"
        >
          {copied ? <Check className="w-3 h-3 text-emerald-500" /> : <Copy className="w-3 h-3" />}
          <span>
            {copied ? (t ? t('common.copied') : 'Copied') : t ? t('common.copy') : 'Copy'}
          </span>
        </button>
      </div>
      <pre className="p-2.5 sm:p-3 overflow-x-auto max-w-full text-xs leading-5 text-[var(--label-primary)] font-mono">
        <code>{code}</code>
      </pre>
    </div>
  );
};
