import type {
  DeepSeekBalanceResult,
  McpOAuthStartResult,
  McpServerDto,
  McpServerStatusDto,
  McpServerUpsertPayload,
  ProviderConfigDto,
  ProviderTestResult,
  ProviderUpsertPayload,
  SessionDetail,
  SessionSummary,
  SkillDetail,
  SkillMeta,
  HarnessMeta,
  HarnessSettingsResponse,
  WebSearchSettingsDto,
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

export function fetchMeta(): Promise<HarnessMeta> {
  return requestJson<HarnessMeta>('/api/meta');
}

export function fetchDeepSeekBalance(): Promise<DeepSeekBalanceResult> {
  return requestJson<DeepSeekBalanceResult>('/api/deepseek/balance');
}

export function fetchSettings(): Promise<HarnessSettingsResponse> {
  return requestJson<HarnessSettingsResponse>('/api/settings');
}

export function updateAgentSettings(payload: { maxStepsPerTurn: number }): Promise<HarnessSettingsResponse> {
  return requestJson<HarnessSettingsResponse>('/api/settings/agent', {
    method: 'PUT',
    body: JSON.stringify(payload),
  });
}

export function updateEnvProviderEnabled(id: string, enabled: boolean): Promise<HarnessSettingsResponse> {
  return requestJson<HarnessSettingsResponse>('/api/settings/env-providers', {
    method: 'PUT',
    body: JSON.stringify({ id, enabled }),
  });
}

export function createProvider(
  payload: ProviderUpsertPayload,
): Promise<{ provider: ProviderConfigDto; defaultModelId: string }> {
  return requestJson('/api/settings/providers', {
    method: 'POST',
    body: JSON.stringify(payload),
  });
}

export function updateProvider(
  id: string,
  payload: ProviderUpsertPayload,
): Promise<{ provider: ProviderConfigDto; defaultModelId: string }> {
  return requestJson(`/api/settings/providers/${encodeURIComponent(id)}`, {
    method: 'PUT',
    body: JSON.stringify(payload),
  });
}

export function deleteProvider(id: string): Promise<{ deleted: boolean; id: string; defaultModelId: string }> {
  return requestJson(`/api/settings/providers/${encodeURIComponent(id)}`, {
    method: 'DELETE',
  });
}

export function testProviderConnection(payload: Partial<ProviderUpsertPayload>): Promise<ProviderTestResult> {
  return requestJson<ProviderTestResult>('/api/settings/providers/test', {
    method: 'POST',
    body: JSON.stringify(payload),
  });
}

export function updateWebSearchSettings(payload: {
  enabled?: boolean | null;
  deepseekApiKey?: string;
  clearApiKey?: boolean;
  deepseekBaseUrl?: string;
}): Promise<{ webSearch: WebSearchSettingsDto; webToolsEnabled: boolean }> {
  return requestJson('/api/settings/web-search', {
    method: 'PUT',
    body: JSON.stringify(payload),
  });
}

export function createMcpServer(payload: McpServerUpsertPayload): Promise<{ server: McpServerDto }> {
  return requestJson('/api/settings/mcp', {
    method: 'POST',
    body: JSON.stringify(payload),
  });
}

export function updateMcpServer(name: string, payload: McpServerUpsertPayload): Promise<{ server: McpServerDto }> {
  return requestJson(`/api/settings/mcp/${encodeURIComponent(name)}`, {
    method: 'PUT',
    body: JSON.stringify(payload),
  });
}

export function deleteMcpServer(name: string): Promise<{ deleted: boolean; name: string }> {
  return requestJson(`/api/settings/mcp/${encodeURIComponent(name)}`, {
    method: 'DELETE',
  });
}

export function reconnectMcpServer(name: string): Promise<{ server: McpServerStatusDto }> {
  return requestJson(`/api/settings/mcp/${encodeURIComponent(name)}/reconnect`, {
    method: 'POST',
    body: '{}',
  });
}

export function importMcpServers(json: string): Promise<{ imported: number; mcpServers: McpServerDto[] }> {
  return requestJson('/api/settings/mcp/import', {
    method: 'POST',
    body: JSON.stringify({ json }),
  });
}

export function exportMcpServers(): Promise<{ mcpServers: Record<string, unknown> }> {
  return requestJson('/api/settings/mcp/export');
}

export function startMcpOAuth(name: string, origin?: string): Promise<McpOAuthStartResult> {
  return requestJson<McpOAuthStartResult>(`/api/mcp/oauth/${encodeURIComponent(name)}/start`, {
    method: 'POST',
    body: JSON.stringify(origin ? { origin } : {}),
  });
}

export function disconnectMcpOAuth(name: string): Promise<{ disconnected: boolean; name: string }> {
  return requestJson(`/api/mcp/oauth/${encodeURIComponent(name)}/disconnect`, {
    method: 'POST',
    body: '{}',
  });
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
