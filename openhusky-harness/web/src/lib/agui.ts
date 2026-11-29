export interface JsonPatchOp {
  op: 'add' | 'replace' | 'remove';
  path: string;
  value?: unknown;
}

export interface AgUiBaseEvent {
  type: string;
  timestamp: number;
  metadata?: Record<string, unknown>;
}

export type AgUiEvent = AgUiBaseEvent & {
  threadId?: string;
  runId?: string;
  outcome?: string;
  usage?: Record<string, number>;
  message?: string;
  code?: string;
  stepName?: string;
  messageId?: string;
  role?: string;
  delta?: string;
  toolCallId?: string;
  toolCallName?: string;
  parentMessageId?: string;
  content?: string;
  snapshot?: Record<string, unknown>;
  deltaOps?: JsonPatchOp[];
  name?: string;
  value?: Record<string, unknown>;
};

export type AgUiMessagePart =
  | { type: 'text'; text: string }
  | { type: 'image'; mimeType: string; data: string };

export interface AgUiRunRequest {
  threadId: string;
  runId?: string;
  messages: Array<{ id?: string; role: 'user'; content: string | AgUiMessagePart[] }>;
  forwardedProps?: Record<string, unknown>;
}

/**
 * Standard AG-UI v1.0 SSE client using `fetch` + `ReadableStream`.
 */
export async function streamAgUiRun(
  request: AgUiRunRequest,
  onEvent: (event: AgUiEvent) => void,
  signal?: AbortSignal,
): Promise<void> {
  const response = await fetch('/ag-ui', {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      Accept: 'text/event-stream',
    },
    body: JSON.stringify(request),
    signal,
  });

  if (!response.ok) {
    const errText = await response.text().catch(() => '');
    throw new Error(errText || `AG-UI request failed with status ${response.status}`);
  }
  if (!response.body) {
    throw new Error('AG-UI response contained no readable body');
  }

  const reader = response.body.getReader();
  const decoder = new TextDecoder();
  let buffer = '';

  try {
    while (true) {
      const { value, done } = await reader.read();
      if (done) {
        break;
      }
      buffer += decoder.decode(value, { stream: true });
      buffer = drainSseBuffer(buffer, onEvent);
    }
    buffer += decoder.decode();
    drainSseBuffer(buffer + '\n\n', onEvent);
  } finally {
    reader.releaseLock();
  }
}

function drainSseBuffer(buffer: string, onEvent: (event: AgUiEvent) => void): string {
  const normalized = buffer.replace(/\r\n/g, '\n');
  let searchFrom = 0;
  while (true) {
    const sep = normalized.indexOf('\n\n', searchFrom);
    if (sep < 0) {
      return normalized.slice(searchFrom);
    }
    const block = normalized.slice(searchFrom, sep);
    searchFrom = sep + 2;
    if (!block.trim()) {
      continue;
    }
    const dataLines: string[] = [];
    for (const line of block.split('\n')) {
      if (line.startsWith('data:')) {
        dataLines.push(line.slice(5).trimStart());
      }
    }
    if (dataLines.length === 0) {
      continue;
    }
    const rawJson = dataLines.join('\n').trim();
    if (!rawJson || rawJson === '[DONE]') {
      continue;
    }
    try {
      const parsed = JSON.parse(rawJson) as Record<string, unknown>;
      // Note: AgUiEvent.StateDelta serializes patch list under `delta`
      if (parsed.type === 'STATE_DELTA' && Array.isArray(parsed.delta)) {
        parsed.deltaOps = parsed.delta as JsonPatchOp[];
      }
      onEvent(parsed as unknown as AgUiEvent);
    } catch {
      // Ignore malformed SSE frame gracefully
    }
  }
}

export async function steerRun(threadId: string, instruction: string): Promise<boolean> {
  const resp = await fetch('/ag-ui/steer', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ threadId, instruction }),
  });
  if (!resp.ok) {
    return false;
  }
  const data = (await resp.json()) as { accepted?: boolean };
  return Boolean(data.accepted);
}

export async function abortRun(threadId: string, reason = 'Aborted by user'): Promise<boolean> {
  const resp = await fetch('/ag-ui/abort', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ threadId, reason }),
  });
  if (!resp.ok) {
    return false;
  }
  const data = (await resp.json()) as { aborted?: boolean };
  return Boolean(data.aborted);
}

export async function approveToolCall(
  approvalId: string,
  decision: 'APPROVE_ONCE' | 'APPROVE_SESSION' | 'REJECT',
  reason?: string,
): Promise<boolean> {
  const resp = await fetch('/ag-ui/approve', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ approvalId, decision, reason }),
  });
  if (!resp.ok) {
    return false;
  }
  const data = (await resp.json()) as { resolved?: boolean };
  return Boolean(data.resolved);
}

/**
 * Applies RFC 6902 JSON Patch operations immutably to a projected state map.
 */
export function applyJsonPatch(
  state: Record<string, Record<string, unknown>>,
  ops: JsonPatchOp[],
): Record<string, Record<string, unknown>> {
  const next: Record<string, Record<string, unknown>> = {};
  for (const [k, v] of Object.entries(state)) {
    next[k] = v && typeof v === 'object' ? { ...v } : {};
  }

  for (const op of ops) {
    const segments = parsePointer(op.path);
    if (segments.length === 0) {
      continue;
    }
    const namespace = segments[0];
    if (!next[namespace]) {
      next[namespace] = {};
    }
    if (segments.length === 1) {
      if (op.op === 'remove') {
        delete next[namespace];
      } else if (op.value && typeof op.value === 'object' && !Array.isArray(op.value)) {
        next[namespace] = { ...(op.value as Record<string, unknown>) };
      }
      continue;
    }

    let cursor: Record<string, unknown> = next[namespace];
    for (let i = 1; i < segments.length - 1; i++) {
      const seg = segments[i];
      if (!cursor[seg] || typeof cursor[seg] !== 'object' || Array.isArray(cursor[seg])) {
        cursor[seg] = {};
      } else {
        cursor[seg] = { ...(cursor[seg] as Record<string, unknown>) };
      }
      cursor = cursor[seg] as Record<string, unknown>;
    }

    const leafKey = segments[segments.length - 1];
    if (op.op === 'remove') {
      delete cursor[leafKey];
    } else {
      cursor[leafKey] = op.value;
    }
  }

  return next;
}

function parsePointer(pointer: string): string[] {
  if (!pointer || !pointer.startsWith('/')) {
    return pointer ? [pointer] : [];
  }
  return pointer
    .slice(1)
    .split('/')
    .map((seg) => seg.replace(/~1/g, '/').replace(/~0/g, '~'));
}
