// Transport client for OpenHusky DevUI (strictly relative ./api/* paths for base-path agnosticism).

async function requestJson(url, options = {}) {
  const res = await fetch(url, options);
  if (!res.ok) {
    let msg = `HTTP ${res.status}`;
    try {
      const body = await res.json();
      if (body && body.error) msg = body.error;
    } catch (_) {}
    const err = new Error(msg);
    err.status = res.status;
    throw err;
  }
  return res.json();
}

export function fetchMeta() {
  return requestJson('./api/meta');
}

export function fetchSessions(agent, query = '', limit = 50, offset = 0) {
  const params = new URLSearchParams({ limit: String(limit), offset: String(offset) });
  if (query && query.trim()) params.set('q', query.trim());
  return requestJson(`./api/agents/${encodeURIComponent(agent)}/sessions?${params.toString()}`);
}

export function createSession(agent, title = '') {
  return requestJson(`./api/agents/${encodeURIComponent(agent)}/sessions`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ title })
  });
}

export function fetchSessionDetail(agent, sessionId) {
  return requestJson(`./api/agents/${encodeURIComponent(agent)}/sessions/${encodeURIComponent(sessionId)}`);
}

export function deleteSession(agent, sessionId) {
  return requestJson(`./api/agents/${encodeURIComponent(agent)}/sessions/${encodeURIComponent(sessionId)}`, {
    method: 'DELETE'
  });
}

export function rewindSession(agent, sessionId, entryId) {
  return requestJson(`./api/agents/${encodeURIComponent(agent)}/sessions/${encodeURIComponent(sessionId)}/rewind`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ entryId })
  });
}

export function forkSession(agent, sessionId, fromEntryId, title = '') {
  return requestJson(`./api/agents/${encodeURIComponent(agent)}/sessions/${encodeURIComponent(sessionId)}/fork`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ fromEntryId, title })
  });
}

export function compactSession(agent, sessionId) {
  return requestJson(`./api/agents/${encodeURIComponent(agent)}/sessions/${encodeURIComponent(sessionId)}/compact`, {
    method: 'POST'
  });
}

export function steerRun(agent, threadId, instruction) {
  return requestJson(`./api/agents/${encodeURIComponent(agent)}/agui/steer`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ threadId, instruction })
  });
}

export function abortRun(agent, threadId, reason = 'Aborted by DevUI') {
  return requestJson(`./api/agents/${encodeURIComponent(agent)}/agui/abort`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ threadId, reason })
  });
}

export async function readSsePost(url, payload, onEvent, signal) {
  const res = await fetch(url, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', 'Accept': 'text/event-stream, application/json' },
    body: JSON.stringify(payload),
    signal
  });
  const contentType = (res.headers.get('content-type') || '').toLowerCase();
  if (!res.ok) {
    let msg = `HTTP ${res.status}`;
    try {
      const errJson = await res.json();
      if (errJson && errJson.error) msg = errJson.error;
    } catch (_) {}
    const err = new Error(msg);
    err.status = res.status;
    throw err;
  }
  if (!contentType.includes('text/event-stream')) {
    return res.json();
  }
  const reader = res.body.getReader();
  const decoder = new TextDecoder();
  let buffer = '';
  while (true) {
    const { done, value } = await reader.read();
    if (done) break;
    buffer += decoder.decode(value, { stream: true });
    let idx;
    while ((idx = buffer.indexOf('\n\n')) >= 0) {
      const block = buffer.slice(0, idx);
      buffer = buffer.slice(idx + 2);
      for (const line of block.split('\n')) {
        if (line.startsWith('data:')) {
          const jsonStr = line.slice(5).trim();
          if (jsonStr && jsonStr !== '[DONE]') {
            try {
              onEvent(JSON.parse(jsonStr));
            } catch (_) {}
          }
        }
      }
    }
  }
  return null;
}

export async function submitApproval(agent, sessionId, approvalId, payload, onEvent) {
  const url = `./api/agents/${encodeURIComponent(agent)}/sessions/${encodeURIComponent(sessionId)}/approvals/${encodeURIComponent(approvalId)}`;
  return readSsePost(url, payload, onEvent);
}

export async function downloadExport(agent, sessionId, kind) {
  const url = `./api/agents/${encodeURIComponent(agent)}/sessions/${encodeURIComponent(sessionId)}/export/${kind}`;
  const res = await fetch(url);
  if (!res.ok) {
    let msg = `HTTP ${res.status}`;
    try {
      const body = await res.json();
      if (body && body.error) msg = body.error;
    } catch (_) {}
    throw new Error(msg);
  }
  const blob = await res.blob();
  const disp = res.headers.get('content-disposition') || '';
  const match = disp.match(/filename="([^"]+)"/);
  const filename = match ? match[1] : `${sessionId}-${kind}.${kind === 'evalset' ? 'json' : 'jsonl'}`;
  const objUrl = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = objUrl;
  a.download = filename;
  document.body.appendChild(a);
  a.click();
  a.remove();
  URL.revokeObjectURL(objUrl);
}
