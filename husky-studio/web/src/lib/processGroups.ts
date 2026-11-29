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
 * Determines whether a tool call can be folded into a compact ProcessGroup (aligned with DSH).
 * All completed, non-error tool calls (including shell_exec, file reads/edits, search, MCP)
 * fold into one unified chronological ProcessGroup. Only active/running, waiting-approval,
 * or errored tools remain prominently visible outside the collapsed group.
 */
export function isToolCollapsibleInCompactView(
  tc: LiveToolCall,
  _knownReadOnlyTools: ReadonlySet<string>,
): boolean {
  if (tc.status !== 'completed') return false;
  if (tc.isError) return false;
  return true;
}

export type CompactProcessSegment =
  | { kind: 'group'; id: string; tools: LiveToolCall[] }
  | { kind: 'tool'; id: string; tool: LiveToolCall };

/**
 * Partitions an assistant turn's tool calls into unified ProcessGroups (>= 2 consecutive
 * completed non-error tools) and standalone tool cards (single steps, active, waiting, or error).
 */
export function partitionToolCallsForCompactView(
  toolCalls: LiveToolCall[],
  knownReadOnlyTools: ReadonlySet<string>,
): CompactProcessSegment[] {
  const segments: CompactProcessSegment[] = [];
  let pendingGroup: LiveToolCall[] = [];

  const flushGroup = () => {
    if (pendingGroup.length === 0) return;
    if (pendingGroup.length === 1) {
      const only = pendingGroup[0];
      segments.push({ kind: 'tool', id: only.id, tool: only });
    } else {
      segments.push({
        kind: 'group',
        id: `grp-${pendingGroup[0].id}`,
        tools: pendingGroup,
      });
    }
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
