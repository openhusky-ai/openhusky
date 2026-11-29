import React, { useEffect, useRef, useState } from 'react';
import {
  ChevronDown,
  ChevronRight,
  Code2,
  KeyRound,
  Link2Off,
  Loader2,
  Pencil,
  Plus,
  RefreshCw,
  Trash2,
  X,
} from 'lucide-react';
import {
  createMcpServer,
  deleteMcpServer,
  disconnectMcpOAuth,
  exportMcpServers,
  importMcpServers,
  reconnectMcpServer,
  startMcpOAuth,
  updateMcpServer,
} from '../../lib/api';
import type { TranslateFn } from '../../lib/i18n';
import type { McpServerDto } from '../../lib/types';

interface McpSettingsTabProps {
  readonlyMode: boolean;
  mcpServers: McpServerDto[];
  onChanged: (toast?: string) => Promise<void>;
  t: TranslateFn;
}

interface McpEditorState {
  mode: 'create' | 'edit';
  originalName?: string;
  name: string;
  transport: 'streamable-http' | 'stdio';
  enabled: boolean;
  timeoutSeconds: number;
  trustReadOnlyHint: boolean;
  url: string;
  headers: Array<{ key: string; value: string }>;
  oauthEnabled: boolean;
  clientId: string;
  clientSecret: string;
  clearClientSecret: boolean;
  hasStoredClientSecret: boolean;
  maskedClientSecret: string | null;
  scopes: string;
  authorizationServerUrl: string;
  command: string;
  argsText: string;
  workingDirectory: string;
  env: Array<{ key: string; value: string }>;
}

export const McpSettingsTab: React.FC<McpSettingsTabProps> = ({
  readonlyMode,
  mcpServers,
  onChanged,
  t,
}) => {
  const [editor, setEditor] = useState<McpEditorState | null>(null);
  const [importOpen, setImportOpen] = useState(false);
  const [importJson, setImportJson] = useState('{\n  "mcpServers": {\n    \n  }\n}');
  const [expandedTools, setExpandedTools] = useState<Record<string, boolean>>({});
  const [busyServer, setBusyServer] = useState<string | null>(null);
  const [saving, setSaving] = useState(false);
  const [errorMsg, setErrorMsg] = useState<string | null>(null);
  const oauthListenerRef = useRef<((ev: MessageEvent) => void) | null>(null);

  useEffect(() => {
    return () => {
      if (oauthListenerRef.current) {
        window.removeEventListener('message', oauthListenerRef.current);
      }
    };
  }, []);

  const openCreate = () => {
    setErrorMsg(null);
    setImportOpen(false);
    setEditor({
      mode: 'create',
      name: '',
      transport: 'streamable-http',
      enabled: true,
      timeoutSeconds: 30,
      trustReadOnlyHint: false,
      url: '',
      headers: [],
      oauthEnabled: false,
      clientId: '',
      clientSecret: '',
      clearClientSecret: false,
      hasStoredClientSecret: false,
      maskedClientSecret: null,
      scopes: '',
      authorizationServerUrl: '',
      command: '',
      argsText: '',
      workingDirectory: '',
      env: [],
    });
  };

  const openEdit = (s: McpServerDto) => {
    setErrorMsg(null);
    setImportOpen(false);
    setEditor({
      mode: 'edit',
      originalName: s.name,
      name: s.name,
      transport: s.transport,
      enabled: s.enabled,
      timeoutSeconds: s.timeoutSeconds || 30,
      trustReadOnlyHint: s.trustReadOnlyHint,
      url: s.url ?? '',
      headers: Object.entries(s.headers ?? {}).map(([key, value]) => ({ key, value })),
      oauthEnabled: s.oauthEnabled,
      clientId: s.oauth?.clientId ?? '',
      clientSecret: '',
      clearClientSecret: false,
      hasStoredClientSecret: s.oauth?.hasClientSecret ?? false,
      maskedClientSecret: s.oauth?.maskedClientSecret ?? null,
      scopes: (s.oauth?.scopes ?? []).join(' '),
      authorizationServerUrl: s.oauth?.authorizationServerUrl ?? '',
      command: s.command ?? '',
      argsText: (s.args ?? []).join('\n'),
      workingDirectory: s.workingDirectory ?? '',
      env: Object.entries(s.env ?? {}).map(([key, value]) => ({ key, value })),
    });
  };

  const toMap = (pairs: Array<{ key: string; value: string }>): Record<string, string> => {
    const out: Record<string, string> = {};
    for (const pair of pairs) {
      const k = pair.key.trim();
      if (k.length > 0) out[k] = pair.value;
    }
    return out;
  };

  const handleSave = async () => {
    if (!editor || readonlyMode) return;
    setErrorMsg(null);
    setSaving(true);
    try {
      const scopes = editor.scopes
        .split(/[\s,]+/)
        .map((s) => s.trim())
        .filter(Boolean);
      const payload = {
        name: editor.name.trim(),
        transport: editor.transport,
        enabled: editor.enabled,
        timeoutSeconds: editor.timeoutSeconds || 30,
        trustReadOnlyHint: editor.trustReadOnlyHint,
        url: editor.transport === 'streamable-http' ? editor.url.trim() : undefined,
        headers: editor.transport === 'streamable-http' ? toMap(editor.headers) : undefined,
        oauthEnabled: editor.transport === 'streamable-http' ? editor.oauthEnabled : false,
        clearClientSecret: editor.clearClientSecret,
        oauth:
          editor.transport === 'streamable-http'
            ? {
                clientId: editor.clientId.trim() || undefined,
                clientSecret: editor.clientSecret.trim() || undefined,
                scopes,
                authorizationServerUrl: editor.authorizationServerUrl.trim() || undefined,
              }
            : undefined,
        command: editor.transport === 'stdio' ? editor.command.trim() : undefined,
        args:
          editor.transport === 'stdio'
            ? editor.argsText
                .split('\n')
                .map((s) => s.trim())
                .filter(Boolean)
            : undefined,
        workingDirectory:
          editor.transport === 'stdio' ? editor.workingDirectory.trim() || undefined : undefined,
        env: editor.transport === 'stdio' ? toMap(editor.env) : undefined,
      };
      if (editor.mode === 'create') {
        await createMcpServer(payload);
      } else {
        await updateMcpServer(editor.originalName ?? editor.name, payload);
      }
      setEditor(null);
      await onChanged(t('toast.settingsSaved'));
    } catch (err) {
      setErrorMsg(err instanceof Error ? err.message : 'Failed to save MCP server');
    } finally {
      setSaving(false);
    }
  };

  const handleOAuthLogin = async (serverName: string) => {
    if (readonlyMode) return;
    setErrorMsg(null);
    setBusyServer(serverName);
    try {
      const { authorizationUrl } = await startMcpOAuth(serverName, window.location.origin);
      if (oauthListenerRef.current) {
        window.removeEventListener('message', oauthListenerRef.current);
      }
      const onMessage = (event: MessageEvent) => {
        if (event.origin !== window.location.origin) return;
        const data = event.data as {
          type?: string;
          serverName?: string;
          ok?: boolean;
          error?: string;
        } | null;
        if (!data || data.type !== 'openhusky-mcp-oauth-complete') return;
        window.removeEventListener('message', onMessage);
        oauthListenerRef.current = null;
        setBusyServer(null);
        if (data.ok) {
          void onChanged(t('toast.oauthConnected', { name: data.serverName ?? serverName }));
        } else {
          setErrorMsg(data.error ?? 'OAuth authorization failed');
          void onChanged();
        }
      };
      oauthListenerRef.current = onMessage;
      window.addEventListener('message', onMessage);

      const popup = window.open(
        authorizationUrl,
        'openhusky-mcp-oauth',
        'width=560,height=720,menubar=no,toolbar=no',
      );
      if (!popup) {
        window.removeEventListener('message', onMessage);
        oauthListenerRef.current = null;
        setBusyServer(null);
        setErrorMsg('Popup blocked by browser. Please allow popups for OAuth login.');
      }
    } catch (err) {
      setBusyServer(null);
      setErrorMsg(err instanceof Error ? err.message : 'Failed to start OAuth');
    }
  };

  const handleDisconnectOAuth = async (serverName: string) => {
    if (readonlyMode) return;
    setBusyServer(serverName);
    setErrorMsg(null);
    try {
      await disconnectMcpOAuth(serverName);
      await onChanged(t('toast.settingsSaved'));
    } catch (err) {
      setErrorMsg(err instanceof Error ? err.message : 'Failed to disconnect OAuth');
    } finally {
      setBusyServer(null);
    }
  };

  const handleReconnect = async (serverName: string) => {
    if (readonlyMode) return;
    setBusyServer(serverName);
    setErrorMsg(null);
    try {
      await reconnectMcpServer(serverName);
      await onChanged(t('toast.settingsSaved'));
    } catch (err) {
      setErrorMsg(err instanceof Error ? err.message : 'Reconnect failed');
    } finally {
      setBusyServer(null);
    }
  };

  const handleToggleEnabled = async (s: McpServerDto) => {
    if (readonlyMode || s.readOnly) return;
    setBusyServer(s.name);
    setErrorMsg(null);
    try {
      await updateMcpServer(s.name, {
        name: s.name,
        transport: s.transport,
        enabled: !s.enabled,
        timeoutSeconds: s.timeoutSeconds,
        trustReadOnlyHint: s.trustReadOnlyHint,
        url: s.url ?? undefined,
        headers: s.headers,
        oauthEnabled: s.oauthEnabled,
        command: s.command ?? undefined,
        args: s.args,
        env: s.env,
        workingDirectory: s.workingDirectory ?? undefined,
      });
      await onChanged(t('toast.settingsSaved'));
    } catch (err) {
      setErrorMsg(err instanceof Error ? err.message : 'Failed to toggle MCP server');
    } finally {
      setBusyServer(null);
    }
  };

  const handleDelete = async (name: string) => {
    if (readonlyMode) return;
    setBusyServer(name);
    setErrorMsg(null);
    try {
      await deleteMcpServer(name);
      if (editor?.originalName === name) setEditor(null);
      await onChanged(t('toast.settingsSaved'));
    } catch (err) {
      setErrorMsg(err instanceof Error ? err.message : 'Failed to delete MCP server');
    } finally {
      setBusyServer(null);
    }
  };

  const handleImport = async () => {
    if (readonlyMode) return;
    setSaving(true);
    setErrorMsg(null);
    try {
      await importMcpServers(importJson);
      setImportOpen(false);
      await onChanged(t('toast.settingsSaved'));
    } catch (err) {
      setErrorMsg(err instanceof Error ? err.message : 'Import failed');
    } finally {
      setSaving(false);
    }
  };

  const handleLoadExport = async () => {
    setErrorMsg(null);
    try {
      const exported = await exportMcpServers();
      setImportJson(JSON.stringify(exported, null, 2));
    } catch (err) {
      setErrorMsg(err instanceof Error ? err.message : 'Export failed');
    }
  };

  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-start justify-between gap-3">
        <div>
          <div className="text-[13.5px] font-medium text-[var(--label-primary)]">
            {t('settings.mcp.heading')}
          </div>
          <div className="text-xs text-[var(--label-tertiary)] mt-0.5">
            {t('settings.mcp.desc')}
          </div>
        </div>
        <div className="flex items-center gap-2 shrink-0">
          <button
            type="button"
            onClick={() => {
              setEditor(null);
              setImportOpen((v) => !v);
            }}
            className="inline-flex items-center gap-1.5 px-2.5 py-1.5 rounded-xl text-xs font-medium border border-[var(--border-l2)] bg-[var(--bg-elevated)] hover:bg-[var(--bg-hover)] text-[var(--label-primary)] cursor-pointer"
          >
            <Code2 className="w-3.5 h-3.5" />
            <span>{t('settings.mcp.importExport')}</span>
          </button>
          <button
            type="button"
            disabled={readonlyMode}
            onClick={openCreate}
            className="inline-flex items-center gap-1.5 px-3 py-1.5 rounded-xl text-xs font-medium bg-[var(--accent-primary)] hover:bg-[var(--accent-primary-hover)] text-white disabled:opacity-40 cursor-pointer"
          >
            <Plus className="w-3.5 h-3.5" />
            <span>{t('settings.mcp.add')}</span>
          </button>
        </div>
      </div>

      {errorMsg && (
        <div className="p-2.5 rounded-xl bg-rose-500/10 border border-rose-500/30 text-xs text-rose-600 dark:text-rose-300 break-words">
          {errorMsg}
        </div>
      )}

      {/* Import / Export Panel */}
      {importOpen && (
        <div className="p-4 rounded-2xl border border-[var(--border-l2)] bg-[var(--bg-elevated)]/70 space-y-3">
          <div className="flex items-center justify-between">
            <div>
              <div className="text-xs font-semibold text-[var(--label-primary)]">
                {t('settings.mcp.importModal.title')}
              </div>
              <div className="text-[11px] text-[var(--label-tertiary)] mt-0.5">
                {t('settings.mcp.importModal.desc')}
              </div>
            </div>
            <button
              type="button"
              onClick={() => setImportOpen(false)}
              className="p-1 rounded-lg text-[var(--label-tertiary)] hover:bg-[var(--bg-hover)] cursor-pointer"
            >
              <X className="w-4 h-4" />
            </button>
          </div>
          <textarea
            rows={8}
            value={importJson}
            onChange={(e) => setImportJson(e.target.value)}
            className="w-full p-2.5 rounded-xl text-xs font-mono bg-[var(--bg-surface)] border border-[var(--border-l2)] text-[var(--label-primary)] focus:outline-none focus:border-[var(--accent-primary)]"
          />
          <div className="flex items-center justify-between gap-2">
            <button
              type="button"
              onClick={() => void handleLoadExport()}
              className="px-2.5 py-1.5 rounded-lg text-xs font-medium border border-[var(--border-l2)] bg-[var(--bg-surface)] hover:bg-[var(--bg-hover)] text-[var(--label-primary)] cursor-pointer"
            >
              {t('settings.mcp.importModal.exportBtn')}
            </button>
            <button
              type="button"
              disabled={readonlyMode || saving}
              onClick={() => void handleImport()}
              className="px-3.5 py-1.5 rounded-xl text-xs font-medium bg-[var(--accent-primary)] hover:bg-[var(--accent-primary-hover)] text-white disabled:opacity-40 cursor-pointer"
            >
              {saving ? t('common.saving') : t('settings.mcp.importModal.importBtn')}
            </button>
          </div>
        </div>
      )}

      {/* Add / Edit MCP Form */}
      {editor && (
        <div className="p-4 rounded-2xl border border-[var(--accent-primary)]/40 bg-[var(--bg-elevated)]/70 space-y-3.5">
          <div className="flex items-center justify-between">
            <h3 className="text-xs font-semibold text-[var(--label-primary)]">
              {editor.mode === 'create'
                ? t('settings.mcp.form.newTitle')
                : t('settings.mcp.form.editTitle', { name: editor.name })}
            </h3>
            <button
              type="button"
              onClick={() => setEditor(null)}
              className="p-1 rounded-lg text-[var(--label-tertiary)] hover:bg-[var(--bg-hover)] cursor-pointer"
            >
              <X className="w-4 h-4" />
            </button>
          </div>

          <div className="grid grid-cols-1 sm:grid-cols-3 gap-3">
            <label className="space-y-1">
              <span className="block text-[11px] font-medium text-[var(--label-secondary)]">
                {t('settings.mcp.form.name')}
              </span>
              <input
                type="text"
                disabled={editor.mode === 'edit'}
                value={editor.name}
                onChange={(e) => setEditor({ ...editor, name: e.target.value })}
                placeholder="github"
                className="w-full h-8 px-2.5 rounded-lg text-xs font-mono bg-[var(--bg-surface)] border border-[var(--border-l2)] text-[var(--label-primary)] disabled:opacity-60"
              />
            </label>

            <label className="space-y-1">
              <span className="block text-[11px] font-medium text-[var(--label-secondary)]">
                {t('settings.mcp.form.transport')}
              </span>
              <select
                value={editor.transport}
                onChange={(e) =>
                  setEditor({ ...editor, transport: e.target.value as 'streamable-http' | 'stdio' })
                }
                className="w-full h-8 px-2.5 rounded-lg text-xs bg-[var(--bg-surface)] border border-[var(--border-l2)] text-[var(--label-primary)]"
              >
                <option value="streamable-http">Streamable HTTP</option>
                <option value="stdio">Stdio (Local Process)</option>
              </select>
            </label>

            <label className="space-y-1">
              <span className="block text-[11px] font-medium text-[var(--label-secondary)]">
                {t('settings.mcp.form.timeout')}
              </span>
              <input
                type="number"
                min={1}
                value={editor.timeoutSeconds}
                onChange={(e) =>
                  setEditor({ ...editor, timeoutSeconds: Number(e.target.value) || 30 })
                }
                className="w-full h-8 px-2.5 rounded-lg text-xs font-mono bg-[var(--bg-surface)] border border-[var(--border-l2)] text-[var(--label-primary)]"
              />
            </label>
          </div>

          {editor.transport === 'streamable-http' ? (
            <div className="space-y-3">
              <label className="block space-y-1">
                <span className="block text-[11px] font-medium text-[var(--label-secondary)]">
                  {t('settings.mcp.form.url')}
                </span>
                <input
                  type="url"
                  value={editor.url}
                  onChange={(e) => setEditor({ ...editor, url: e.target.value })}
                  placeholder="https://mcp.example.com/mcp"
                  className="w-full h-8 px-2.5 rounded-lg text-xs font-mono bg-[var(--bg-surface)] border border-[var(--border-l2)] text-[var(--label-primary)]"
                />
              </label>

              {/* HTTP Headers */}
              <div className="space-y-1.5">
                <div className="flex items-center justify-between">
                  <span className="text-[11px] font-medium text-[var(--label-secondary)]">
                    {t('settings.providers.form.headers')}
                  </span>
                  <button
                    type="button"
                    onClick={() =>
                      setEditor({ ...editor, headers: [...editor.headers, { key: '', value: '' }] })
                    }
                    className="text-[11px] text-[var(--accent-primary)] hover:underline cursor-pointer"
                  >
                    + {t('settings.providers.form.addHeader')}
                  </button>
                </div>
                {editor.headers.map((h, idx) => (
                  <div key={idx} className="flex items-center gap-2">
                    <input
                      type="text"
                      value={h.key}
                      onChange={(e) => {
                        const next = [...editor.headers];
                        next[idx] = { ...h, key: e.target.value };
                        setEditor({ ...editor, headers: next });
                      }}
                      placeholder="Authorization"
                      className="flex-1 h-7 px-2 rounded-lg text-xs font-mono bg-[var(--bg-surface)] border border-[var(--border-l2)] text-[var(--label-primary)]"
                    />
                    <input
                      type="text"
                      value={h.value}
                      onChange={(e) => {
                        const next = [...editor.headers];
                        next[idx] = { ...h, value: e.target.value };
                        setEditor({ ...editor, headers: next });
                      }}
                      placeholder="Bearer ..."
                      className="flex-1 h-7 px-2 rounded-lg text-xs font-mono bg-[var(--bg-surface)] border border-[var(--border-l2)] text-[var(--label-primary)]"
                    />
                    <button
                      type="button"
                      onClick={() =>
                        setEditor({
                          ...editor,
                          headers: editor.headers.filter((_, i) => i !== idx),
                        })
                      }
                      className="p-1 text-[var(--label-tertiary)] hover:text-rose-500 cursor-pointer"
                    >
                      <Trash2 className="w-3.5 h-3.5" />
                    </button>
                  </div>
                ))}
              </div>

              {/* OAuth 2.1 Section */}
              <div className="p-3 rounded-xl border border-[var(--border-l2)] bg-[var(--bg-surface)] space-y-2.5">
                <label className="flex items-center gap-2 cursor-pointer">
                  <input
                    type="checkbox"
                    checked={editor.oauthEnabled}
                    onChange={(e) => setEditor({ ...editor, oauthEnabled: e.target.checked })}
                    className="rounded border-[var(--border-l3)]"
                  />
                  <span className="text-xs font-medium text-[var(--label-primary)]">
                    {t('settings.mcp.form.oauthToggle')}
                  </span>
                </label>

                {editor.oauthEnabled && (
                  <div className="space-y-2.5 pt-1">
                    <div className="text-[11px] text-[var(--label-tertiary)]">
                      {t('settings.mcp.oauth.hint')}
                    </div>
                    <div className="grid grid-cols-1 sm:grid-cols-2 gap-2.5">
                      <label className="space-y-1">
                        <span className="block text-[11px] text-[var(--label-secondary)]">
                          {t('settings.mcp.form.clientId')}
                        </span>
                        <input
                          type="text"
                          value={editor.clientId}
                          onChange={(e) => setEditor({ ...editor, clientId: e.target.value })}
                          className="w-full h-7 px-2 rounded-lg text-xs font-mono bg-[var(--bg-elevated)] border border-[var(--border-l1)] text-[var(--label-primary)]"
                        />
                      </label>
                      <label className="space-y-1">
                        <div className="flex items-center justify-between">
                          <span className="text-[11px] text-[var(--label-secondary)]">
                            {t('settings.mcp.form.clientSecret')}
                          </span>
                          {editor.hasStoredClientSecret && !editor.clearClientSecret && (
                            <button
                              type="button"
                              onClick={() =>
                                setEditor({ ...editor, clearClientSecret: true, clientSecret: '' })
                              }
                              className="text-[10.5px] text-rose-500 hover:underline cursor-pointer"
                            >
                              {t('common.clear')}
                            </button>
                          )}
                        </div>
                        <input
                          type="password"
                          value={editor.clientSecret}
                          onChange={(e) =>
                            setEditor({
                              ...editor,
                              clientSecret: e.target.value,
                              clearClientSecret: false,
                            })
                          }
                          placeholder={
                            editor.hasStoredClientSecret && !editor.clearClientSecret
                              ? editor.maskedClientSecret ?? '****'
                              : ''
                          }
                          className="w-full h-7 px-2 rounded-lg text-xs font-mono bg-[var(--bg-elevated)] border border-[var(--border-l1)] text-[var(--label-primary)]"
                        />
                      </label>
                      <label className="space-y-1">
                        <span className="block text-[11px] text-[var(--label-secondary)]">
                          {t('settings.mcp.form.scopes')}
                        </span>
                        <input
                          type="text"
                          value={editor.scopes}
                          onChange={(e) => setEditor({ ...editor, scopes: e.target.value })}
                          placeholder="mcp:tools read:user"
                          className="w-full h-7 px-2 rounded-lg text-xs font-mono bg-[var(--bg-elevated)] border border-[var(--border-l1)] text-[var(--label-primary)]"
                        />
                      </label>
                      <label className="space-y-1">
                        <span className="block text-[11px] text-[var(--label-secondary)]">
                          {t('settings.mcp.form.authServer')}
                        </span>
                        <input
                          type="url"
                          value={editor.authorizationServerUrl}
                          onChange={(e) =>
                            setEditor({ ...editor, authorizationServerUrl: e.target.value })
                          }
                          placeholder="https://auth.example.com"
                          className="w-full h-7 px-2 rounded-lg text-xs font-mono bg-[var(--bg-elevated)] border border-[var(--border-l1)] text-[var(--label-primary)]"
                        />
                      </label>
                    </div>
                  </div>
                )}
              </div>
            </div>
          ) : (
            <div className="space-y-3">
              <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
                <label className="space-y-1">
                  <span className="block text-[11px] font-medium text-[var(--label-secondary)]">
                    {t('settings.mcp.form.command')}
                  </span>
                  <input
                    type="text"
                    value={editor.command}
                    onChange={(e) => setEditor({ ...editor, command: e.target.value })}
                    placeholder="npx"
                    className="w-full h-8 px-2.5 rounded-lg text-xs font-mono bg-[var(--bg-surface)] border border-[var(--border-l2)] text-[var(--label-primary)]"
                  />
                </label>
                <label className="space-y-1">
                  <span className="block text-[11px] font-medium text-[var(--label-secondary)]">
                    {t('settings.mcp.form.cwd')}
                  </span>
                  <input
                    type="text"
                    value={editor.workingDirectory}
                    onChange={(e) => setEditor({ ...editor, workingDirectory: e.target.value })}
                    placeholder="/path/to/workdir"
                    className="w-full h-8 px-2.5 rounded-lg text-xs font-mono bg-[var(--bg-surface)] border border-[var(--border-l2)] text-[var(--label-primary)]"
                  />
                </label>
              </div>
              <label className="block space-y-1">
                <span className="block text-[11px] font-medium text-[var(--label-secondary)]">
                  {t('settings.mcp.form.args')}
                </span>
                <textarea
                  rows={3}
                  value={editor.argsText}
                  onChange={(e) => setEditor({ ...editor, argsText: e.target.value })}
                  placeholder="-y&#10;@modelcontextprotocol/server-filesystem&#10;."
                  className="w-full p-2 rounded-lg text-xs font-mono bg-[var(--bg-surface)] border border-[var(--border-l2)] text-[var(--label-primary)]"
                />
              </label>

              <div className="space-y-1.5">
                <div className="flex items-center justify-between">
                  <span className="text-[11px] font-medium text-[var(--label-secondary)]">
                    {t('settings.mcp.form.env')}
                  </span>
                  <button
                    type="button"
                    onClick={() =>
                      setEditor({ ...editor, env: [...editor.env, { key: '', value: '' }] })
                    }
                    className="text-[11px] text-[var(--accent-primary)] hover:underline cursor-pointer"
                  >
                    + {t('common.add')}
                  </button>
                </div>
                {editor.env.map((item, idx) => (
                  <div key={idx} className="flex items-center gap-2">
                    <input
                      type="text"
                      value={item.key}
                      onChange={(e) => {
                        const next = [...editor.env];
                        next[idx] = { ...item, key: e.target.value };
                        setEditor({ ...editor, env: next });
                      }}
                      placeholder="KEY"
                      className="flex-1 h-7 px-2 rounded-lg text-xs font-mono bg-[var(--bg-surface)] border border-[var(--border-l2)] text-[var(--label-primary)]"
                    />
                    <input
                      type="text"
                      value={item.value}
                      onChange={(e) => {
                        const next = [...editor.env];
                        next[idx] = { ...item, value: e.target.value };
                        setEditor({ ...editor, env: next });
                      }}
                      placeholder="VALUE"
                      className="flex-1 h-7 px-2 rounded-lg text-xs font-mono bg-[var(--bg-surface)] border border-[var(--border-l2)] text-[var(--label-primary)]"
                    />
                    <button
                      type="button"
                      onClick={() =>
                        setEditor({ ...editor, env: editor.env.filter((_, i) => i !== idx) })
                      }
                      className="p-1 text-[var(--label-tertiary)] hover:text-rose-500 cursor-pointer"
                    >
                      <Trash2 className="w-3.5 h-3.5" />
                    </button>
                  </div>
                ))}
              </div>
            </div>
          )}

          <label className="flex items-center gap-2 cursor-pointer">
            <input
              type="checkbox"
              checked={editor.trustReadOnlyHint}
              onChange={(e) => setEditor({ ...editor, trustReadOnlyHint: e.target.checked })}
              className="rounded border-[var(--border-l3)]"
            />
            <span className="text-xs text-[var(--label-secondary)]">
              {t('settings.mcp.form.trustRo')}
            </span>
          </label>

          <div className="flex items-center justify-end gap-2 pt-2 border-t border-[var(--border-l1)]">
            <button
              type="button"
              onClick={() => setEditor(null)}
              className="px-3 py-1.5 rounded-xl text-xs font-medium border border-[var(--border-l2)] bg-[var(--bg-surface)] text-[var(--label-secondary)] hover:bg-[var(--bg-hover)] cursor-pointer"
            >
              {t('common.cancel')}
            </button>
            <button
              type="button"
              disabled={saving || !editor.name.trim()}
              onClick={() => void handleSave()}
              className="px-3.5 py-1.5 rounded-xl text-xs font-medium bg-[var(--accent-primary)] hover:bg-[var(--accent-primary-hover)] text-white disabled:opacity-50 cursor-pointer"
            >
              {saving ? t('common.saving') : t('common.save')}
            </button>
          </div>
        </div>
      )}

      {/* Server List */}
      {mcpServers.length === 0 ? (
        <div className="p-3.5 rounded-xl border border-[var(--border-l2)] bg-[var(--bg-elevated)]/40 text-xs text-[var(--label-tertiary)]">
          {t('settings.mcp.empty')}
        </div>
      ) : (
        <div className="space-y-2.5">
          {mcpServers.map((s) => {
            const isBusy = busyServer === s.name;
            const toolsOpen = Boolean(expandedTools[s.name]);
            const showOAuthBtn =
              s.transport === 'streamable-http' &&
              (s.oauthEnabled || s.state === 'AUTH_REQUIRED' || s.oauthStatus !== 'none');

            const statusBadge =
              s.state === 'CONNECTED'
                ? {
                    label: t('settings.mcp.status.connected', { count: s.tools.length }),
                    cls: 'bg-emerald-500/12 text-emerald-700 dark:text-emerald-300',
                  }
                : s.state === 'AUTH_REQUIRED'
                  ? {
                      label: t('settings.mcp.status.authRequired'),
                      cls: 'bg-amber-500/15 text-amber-700 dark:text-amber-300',
                    }
                  : s.state === 'DISABLED'
                    ? {
                        label: t('settings.mcp.status.disabled'),
                        cls: 'bg-[var(--bg-active)] text-[var(--label-tertiary)]',
                      }
                    : {
                        label: t('settings.mcp.status.error'),
                        cls: 'bg-rose-500/12 text-rose-700 dark:text-rose-300',
                      };

            return (
              <div
                key={s.name}
                className="p-3.5 rounded-xl border border-[var(--border-l2)] bg-[var(--bg-elevated)]/60 space-y-2"
              >
                <div className="flex flex-wrap items-start justify-between gap-2">
                  <div className="min-w-0 space-y-1">
                    <div className="flex items-center gap-1.5 flex-wrap">
                      <span className="font-mono text-xs font-semibold text-[var(--label-primary)]">
                        {s.name}
                      </span>
                      <span className="px-1.5 py-0.5 rounded font-mono text-[10px] bg-[var(--bg-active)] text-[var(--label-secondary)]">
                        {s.transport === 'stdio' ? 'Stdio' : 'HTTP'}
                      </span>
                      <span className={`px-2 py-0.5 rounded-md text-[10.5px] font-medium ${statusBadge.cls}`}>
                        {statusBadge.label}
                      </span>
                      {s.oauthStatus === 'authorized' && (
                        <span className="px-1.5 py-0.5 rounded text-[10px] bg-sky-500/12 text-sky-700 dark:text-sky-300">
                          {t('settings.mcp.oauth.authorized')}
                        </span>
                      )}
                      {s.source === 'file' && (
                        <span className="px-1.5 py-0.5 rounded font-mono text-[10px] bg-[var(--bg-active)] text-[var(--label-caption)]">
                          mcp.json
                        </span>
                      )}
                    </div>
                    <div className="text-[11px] font-mono text-[var(--label-tertiary)] truncate">
                      {s.transport === 'stdio'
                        ? `${s.command ?? ''} ${(s.args ?? []).join(' ')}`
                        : s.url ?? ''}
                    </div>
                  </div>

                  <div className="flex items-center gap-1.5 flex-wrap shrink-0">
                    {showOAuthBtn && (
                      <button
                        type="button"
                        disabled={readonlyMode || isBusy}
                        onClick={() => void handleOAuthLogin(s.name)}
                        className="inline-flex items-center gap-1 px-2.5 py-1 rounded-lg text-[11px] font-medium bg-[var(--accent-primary)] hover:bg-[var(--accent-primary-hover)] text-white disabled:opacity-40 cursor-pointer"
                      >
                        {isBusy ? (
                          <Loader2 className="w-3 h-3 animate-spin" />
                        ) : (
                          <KeyRound className="w-3 h-3" />
                        )}
                        <span>
                          {s.oauthStatus === 'authorized'
                            ? t('settings.mcp.oauth.reconnect')
                            : t('settings.mcp.oauth.login')}
                        </span>
                      </button>
                    )}
                    {(s.oauthStatus === 'authorized' || s.oauthStatus === 'expired') && (
                      <button
                        type="button"
                        disabled={readonlyMode || isBusy}
                        onClick={() => void handleDisconnectOAuth(s.name)}
                        title={t('settings.mcp.oauth.disconnect')}
                        className="inline-flex items-center gap-1 px-2 py-1 rounded-lg text-[11px] font-medium border border-[var(--border-l2)] bg-[var(--bg-surface)] hover:bg-[var(--bg-hover)] text-[var(--label-secondary)] disabled:opacity-40 cursor-pointer"
                      >
                        <Link2Off className="w-3 h-3" />
                        <span>{t('settings.mcp.oauth.disconnect')}</span>
                      </button>
                    )}
                    <button
                      type="button"
                      disabled={readonlyMode || isBusy}
                      onClick={() => void handleReconnect(s.name)}
                      title={t('settings.mcp.reconnect')}
                      className="p-1.5 rounded-lg border border-[var(--border-l2)] bg-[var(--bg-surface)] hover:bg-[var(--bg-hover)] text-[var(--label-secondary)] disabled:opacity-40 cursor-pointer"
                    >
                      <RefreshCw className={`w-3.5 h-3.5 ${isBusy ? 'animate-spin' : ''}`} />
                    </button>
                    {!s.readOnly && (
                      <>
                        <button
                          type="button"
                          disabled={readonlyMode || isBusy}
                          onClick={() => void handleToggleEnabled(s)}
                          className={`px-2 py-1 rounded-lg text-[11px] font-medium border cursor-pointer disabled:opacity-40 ${
                            s.enabled
                              ? 'border-emerald-500/30 bg-emerald-500/12 text-emerald-700 dark:text-emerald-300'
                              : 'border-[var(--border-l2)] bg-[var(--bg-surface)] text-[var(--label-tertiary)]'
                          }`}
                        >
                          {s.enabled ? 'ON' : 'OFF'}
                        </button>
                        <button
                          type="button"
                          disabled={readonlyMode}
                          onClick={() => openEdit(s)}
                          title={t('common.edit')}
                          className="p-1.5 rounded-lg border border-[var(--border-l2)] bg-[var(--bg-surface)] hover:bg-[var(--bg-hover)] text-[var(--label-secondary)] disabled:opacity-40 cursor-pointer"
                        >
                          <Pencil className="w-3.5 h-3.5" />
                        </button>
                        <button
                          type="button"
                          disabled={readonlyMode || isBusy}
                          onClick={() => void handleDelete(s.name)}
                          title={t('common.delete')}
                          className="p-1.5 rounded-lg border border-[var(--border-l2)] bg-[var(--bg-surface)] hover:bg-rose-500/12 text-[var(--label-secondary)] hover:text-rose-500 disabled:opacity-40 cursor-pointer"
                        >
                          <Trash2 className="w-3.5 h-3.5" />
                        </button>
                      </>
                    )}
                  </div>
                </div>

                {s.error && (
                  <div className="text-[11px] text-rose-600 dark:text-rose-300 bg-rose-500/8 px-2.5 py-1.5 rounded-lg break-words">
                    {s.error}
                  </div>
                )}

                {s.tools.length > 0 && (
                  <div>
                    <button
                      type="button"
                      onClick={() =>
                        setExpandedTools((prev) => ({ ...prev, [s.name]: !toolsOpen }))
                      }
                      className="inline-flex items-center gap-1 text-[11px] font-medium text-[var(--label-secondary)] hover:text-[var(--label-primary)] cursor-pointer"
                    >
                      {toolsOpen ? (
                        <ChevronDown className="w-3.5 h-3.5" />
                      ) : (
                        <ChevronRight className="w-3.5 h-3.5" />
                      )}
                      <span>{t('settings.mcp.toolsToggle', { count: s.tools.length })}</span>
                    </button>
                    {toolsOpen && (
                      <div className="mt-1.5 flex flex-wrap gap-1.5">
                        {s.tools.map((toolName) => (
                          <span
                            key={toolName}
                            className="px-2 py-0.5 rounded-md font-mono text-[10.5px] bg-[var(--bg-surface)] border border-[var(--border-l1)] text-[var(--label-secondary)]"
                          >
                            {toolName}
                          </span>
                        ))}
                      </div>
                    )}
                  </div>
                )}
              </div>
            );
          })}
        </div>
      )}
    </div>
  );
};
