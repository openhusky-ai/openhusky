import type { LiveToolCall } from './types';

const DEFAULT_READ_ONLY_TOOLS = new Set([
  'read_file',
  'list_files',
  'list_dir',
  'search_files',
  'find_files',
  'grep',
  'grep_files',
  'glob',
  'glob_files',
  'load_skill',
  'read_skill_resource',
  'get_order',
  'lookup_order',
  'search_orders',
  'query_knowledge_base',
  'search_kb',
  'get_customer',
  'list_tickets',
  'web_search',
  'web_fetch',
]);

export function hasInlineDiff(tc: LiveToolCall): boolean {
  if (tc.details && typeof tc.details.diff === 'string' && tc.details.diff.trim().length > 0) {
    return true;
  }
  if (tc.name === 'edit_file' && tc.resultContent) {
    const idx = tc.resultContent.indexOf('\n\n');
    return idx >= 0 && tc.resultContent.slice(idx + 2).trim().length > 0;
  }
  return false;
}

export function isToolReadOnly(tc: LiveToolCall, knownReadOnlyTools: ReadonlySet<string>): boolean {
  if (knownReadOnlyTools.has(tc.name)) return true;
  return DEFAULT_READ_ONLY_TOOLS.has(tc.name);
}

/**
 * Determines whether a tool call belongs inside a compact ProcessGroup (aligned with DSH:
 * "Stable process container; display policy changes visibility, never member parents").
 * Streaming, running, and completed non-error tools all stay inside the same ProcessGroup
 * from start to finish; only tools requiring approval or surfacing an error render standalone.
 */
export function isToolCollapsibleInCompactView(
  tc: LiveToolCall,
  _knownReadOnlyTools: ReadonlySet<string>,
): boolean {
  if (tc.status === 'waiting_approval') return false;
  if (tc.status === 'error' || Boolean(tc.isError)) return false;
  return true;
}

export type CompactProcessSegment =
  | { kind: 'group'; id: string; tools: LiveToolCall[] }
  | { kind: 'tool'; id: string; tool: LiveToolCall };

/**
 * Partitions an assistant turn's tool calls into unified ProcessGroups (>= 1 consecutive
 * collapsible tools) and standalone tool cards (waiting-approval or error).
 * Single-tool groups still use a ProcessGroup wrapper keyed by the first tool ID so
 * multi-step turns never remount or jump when a 1-tool run grows to 2+ tools.
 */
export function partitionToolCallsForCompactView(
  toolCalls: LiveToolCall[],
  knownReadOnlyTools: ReadonlySet<string>,
): CompactProcessSegment[] {
  const segments: CompactProcessSegment[] = [];
  let pendingGroup: LiveToolCall[] = [];

  const flushGroup = () => {
    if (pendingGroup.length === 0) return;
    segments.push({
      kind: 'group',
      id: `grp-${pendingGroup[0].id}`,
      tools: pendingGroup,
    });
    pendingGroup = [];
  };

  for (const tc of toolCalls) {
    if (isToolCollapsibleInCompactView(tc, knownReadOnlyTools)) {
      pendingGroup.push(tc);
    } else {
      flushGroup();
      segments.push({ kind: 'tool', id: tc.id, tool: tc });
    }
  }
  flushGroup();

  return segments;
}

export function summarizeToolNames(tools: LiveToolCall[], maxUnique = 3): string {
  const seen: string[] = [];
  for (const tc of tools) {
    if (!seen.includes(tc.name)) {
      seen.push(tc.name);
    }
  }
  if (seen.length <= maxUnique) {
    return seen.join(', ');
  }
  return `${seen.slice(0, maxUnique).join(', ')} +${seen.length - maxUnique}`;
}

const PREFERRED_ARG_KEYS = [
  'command',
  'cmd',
  'path',
  'file_path',
  'query',
  'pattern',
  'url',
  'skill',
] as const;

function truncateSingleLine(value: string, maxLen = 64): string {
  const collapsed = value.replace(/\s+/g, ' ').trim();
  if (!collapsed) return '';
  if (collapsed.length <= maxLen) return collapsed;
  return `${collapsed.slice(0, maxLen - 1).trimEnd()}…`;
}

function unescapePartialJsonString(value: string): string {
  return value
    .replace(/\\n/g, ' ')
    .replace(/\\r/g, ' ')
    .replace(/\\t/g, ' ')
    .replace(/\\"/g, '"')
    .replace(/\\\\/g, '\\')
    .replace(/\\\//g, '/');
}

/**
 * Extracts a concise single-line argument preview (<= 64 chars) from a tool call's
 * argumentsJson, supporting partial/incomplete JSON while arguments are still streaming.
 */
export function summarizeToolArgument(tc: LiveToolCall): string {
  const raw = tc.argumentsJson?.trim();
  if (!raw) return '';

  try {
    const parsed: unknown = JSON.parse(raw);
    if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
      const record = parsed as Record<string, unknown>;
      for (const key of PREFERRED_ARG_KEYS) {
        const val = record[key];
        if (typeof val === 'string') {
          const preview = truncateSingleLine(val);
          if (preview) return preview;
        }
      }
      for (const val of Object.values(record)) {
        if (typeof val === 'string') {
          const preview = truncateSingleLine(val);
          if (preview) return preview;
        } else if (typeof val === 'number' && Number.isFinite(val)) {
          return String(val);
        }
      }
      return '';
    }
    if (typeof parsed === 'string') {
      return truncateSingleLine(parsed);
    }
  } catch {
    // Fallback for partial/streaming JSON arguments.
  }

  for (const key of PREFERRED_ARG_KEYS) {
    const completeMatch = raw.match(new RegExp(`"${key}"\\s*:\\s*"((?:[^"\\\\]|\\\\.)*)"`));
    if (completeMatch?.[1]) {
      const preview = truncateSingleLine(unescapePartialJsonString(completeMatch[1]));
      if (preview) return preview;
    }
    const partialMatch = raw.match(new RegExp(`"${key}"\\s*:\\s*"((?:[^"\\\\]|\\\\.)*)$`));
    if (partialMatch?.[1]) {
      const preview = truncateSingleLine(unescapePartialJsonString(partialMatch[1]));
      if (preview) return preview;
    }
  }

  return '';
}

function cleanThinkingLine(line: string): string {
  return line.replace(/\*\*/g, '').replace(/\s+/g, ' ').trim();
}

function firstNonEmptyThinkingLine(block: string): string {
  for (const line of block.split(/\r?\n/)) {
    const cleaned = cleanThinkingLine(line);
    if (cleaned) return cleaned;
  }
  return '';
}

function latestNonEmptyThinkingLine(block: string): string {
  const lines = block.split(/\r?\n/);
  for (let i = lines.length - 1; i >= 0; i -= 1) {
    const cleaned = cleanThinkingLine(lines[i]);
    if (cleaned) return cleaned;
  }
  return '';
}

/**
 * Extracts a single-line preview summary from thinking text (aligned with DSH ReasoningRow):
 * - While streaming: first non-empty line of the latest completed paragraph, falling back to
 *   the latest non-empty line if no paragraph has completed yet.
 * - When settled: first non-empty line.
 */
export function summarizeThinkingPreview(text: string, streaming: boolean): string {
  const trimmed = text.trimStart();
  if (!trimmed) return '';

  if (!streaming) {
    return firstNonEmptyThinkingLine(trimmed);
  }

  const paragraphs = trimmed.split(/\r?\n[ \t]*\r?\n+/);
  if (paragraphs.length >= 2) {
    for (let i = paragraphs.length - 2; i >= 0; i -= 1) {
      const firstLine = firstNonEmptyThinkingLine(paragraphs[i]);
      if (firstLine) return firstLine;
    }
  }

  return latestNonEmptyThinkingLine(trimmed);
}
