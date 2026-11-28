import type {
  DeepSeekBalanceResult,
  SessionDetail,
  SessionSummary,
  SkillDetail,
  SkillMeta,
  StudioMeta,
  WorkspaceFileContent,
  WorkspaceFileEntry,
} from './types';

async function requestJson<T>(url: string, init?: RequestInit): Promise<T> {
  const response = await fetch(url, {
    ...init,
    headers: {
      'Content-Type': 'application/json',
      ...(init?.headers ?? {}),
    },
  });
  const text = await response.text();
  let parsed: unknown = null;
  if (text.trim().length > 0) {
    try {
      parsed = JSON.parse(text);
    } catch {
      throw new Error(`Invalid JSON response (${response.status}): ${text.slice(0, 200)}`);
    }
  }
  if (!response.ok) {
    const errMsg =
      parsed && typeof parsed === 'object' && 'error' in parsed && typeof (parsed as { error: unknown }).error === 'string'
        ? (parsed as { error: string }).error
        : `HTTP ${response.status}`;
    throw new Error(errMsg);
  }
  return parsed as T;
}

export function fetchMeta(): Promise<StudioMeta> {
  return requestJson<StudioMeta>('/api/meta');
}

export function fetchDeepSeekBalance(): Promise<DeepSeekBalanceResult> {
  return requestJson<DeepSeekBalanceResult>('/api/deepseek/balance');
}

export async function fetchSessions(query?: string, limit = 50): Promise<SessionSummary[]> {
  const params = new URLSearchParams();
  if (query && query.trim().length > 0) {
    params.set('q', query.trim());
  }
  params.set('limit', String(limit));
  const data = await requestJson<{ sessions: SessionSummary[] }>(`/api/sessions?${params.toString()}`);
  return data.sessions;
}

export function createSession(payload: {
  title?: string;
  profileId?: string;
  modelId?: string;
  reasoningEffort?: string;
  permissionMode?: string;
}): Promise<SessionSummary> {
  return requestJson<SessionSummary>('/api/sessions', {
    method: 'POST',
    body: JSON.stringify(payload),
  });
}

export function fetchSessionDetail(sessionId: string): Promise<SessionDetail> {
  return requestJson<SessionDetail>(`/api/sessions/${encodeURIComponent(sessionId)}`);
}

export function forkSession(
  sessionId: string,
  payload: { fromEntryId?: string; title?: string } = {},
): Promise<SessionSummary> {
  return requestJson<SessionSummary>(`/api/sessions/${encodeURIComponent(sessionId)}/fork`, {
    method: 'POST',
    body: JSON.stringify(payload),
  });
}

export function rewindSession(sessionId: string, entryId: string): Promise<SessionDetail> {
  return requestJson<SessionDetail>(`/api/sessions/${encodeURIComponent(sessionId)}/rewind`, {
    method: 'POST',
    body: JSON.stringify({ entryId }),
  });
}

export function switchSessionModel(
  sessionId: string,
  payload: { modelId?: string; reasoningEffort?: string },
): Promise<SessionSummary> {
  return requestJson<SessionSummary>(`/api/sessions/${encodeURIComponent(sessionId)}/model`, {
    method: 'POST',
    body: JSON.stringify(payload),
  });
}

export function switchSessionPermission(sessionId: string, mode: string): Promise<SessionSummary> {
  return requestJson<SessionSummary>(`/api/sessions/${encodeURIComponent(sessionId)}/permission`, {
    method: 'POST',
    body: JSON.stringify({ mode }),
  });
}

export function compactSession(sessionId: string): Promise<{ compacted: boolean; session: SessionDetail }> {
  return requestJson<{ compacted: boolean; session: SessionDetail }>(
    `/api/sessions/${encodeURIComponent(sessionId)}/compact`,
    { method: 'POST', body: '{}' },
  );
}

export function deleteSession(sessionId: string): Promise<{ deleted: boolean }> {
  return requestJson<{ deleted: boolean }>(`/api/sessions/${encodeURIComponent(sessionId)}`, {
    method: 'DELETE',
  });
}

export async function fetchWorkspaceFiles(path = '.'): Promise<WorkspaceFileEntry[]> {
  const params = new URLSearchParams({ path });
  const data = await requestJson<{ files: WorkspaceFileEntry[] }>(`/api/workspace/files?${params.toString()}`);
  return data.files;
}

export function fetchWorkspaceFile(path: string): Promise<WorkspaceFileContent> {
  const params = new URLSearchParams({ path });
  return requestJson<WorkspaceFileContent>(`/api/workspace/file?${params.toString()}`);
}

export function fetchSkillDetail(profileId: string, name: string): Promise<SkillDetail> {
  return requestJson<SkillDetail>(
    `/api/skills/${encodeURIComponent(profileId)}/${encodeURIComponent(name)}`,
  );
}

export function fetchSkillResource(profileId: string, name: string, path: string): Promise<{ content: string }> {
  const params = new URLSearchParams({ path });
  return requestJson<{ content: string }>(
    `/api/skills/${encodeURIComponent(profileId)}/${encodeURIComponent(name)}/resource?${params.toString()}`,
  );
}

export function reloadSkills(): Promise<{
  reloaded: boolean;
  skills: Record<string, SkillMeta[]>;
  errors: Array<{ profileId: string; source: string; message: string }>;
}> {
  return requestJson('/api/skills/reload', { method: 'POST', body: '{}' });
}
