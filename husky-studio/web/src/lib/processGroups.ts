import type { LiveToolCall } from './types';

const DEFAULT_READ_ONLY_TOOLS = new Set([
  'read_file',
  'list_files',
  'list_dir',
  'search_files',
  'find_files',
  'grep',
  'glob',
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
 * Determines whether a tool call can be folded into a compact ProcessGroup.
 * Active/running tools, waiting-approval tools, errored tools, or tools with a colored diff
 * are ALWAYS kept immediately visible outside the collapsed group.
 */
export function isToolCollapsibleInCompactView(
  tc: LiveToolCall,
  knownReadOnlyTools: ReadonlySet<string>,
): boolean {
  if (tc.status !== 'completed') return false;
  if (tc.isError) return false;
  if (hasInlineDiff(tc)) return false;
  return isToolReadOnly(tc, knownReadOnlyTools);
}

export type CompactProcessSegment =
  | { kind: 'group'; id: string; tools: LiveToolCall[] }
  | { kind: 'tool'; id: string; tool: LiveToolCall };

/**
 * Partitions an assistant turn's tool calls into contiguous collapsible read-only chains
 * and prominently visible standalone tool cards (active, error, write/diff).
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
