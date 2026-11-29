import React, { useState } from 'react';
import {
  CheckCircle2,
  Copy,
  Eye,
  EyeOff,
  Loader2,
  Pencil,
  Plus,
  Power,
  Sparkles,
  Trash2,
  X,
  XCircle,
} from 'lucide-react';
import {
  createProvider,
  deleteProvider,
  testProviderConnection,
  updateEnvProviderEnabled,
  updateProvider,
} from '../../lib/api';
import { formatCompactTokens, type TranslateFn } from '../../lib/i18n';
import type {
  EnvProviderSummaryDto,
  ModelEntryDto,
  ProviderConfigDto,
  ProviderProtocol,
  ProviderTestResult,
} from '../../lib/types';

interface ProvidersSettingsTabProps {
  readonlyMode: boolean;
  envProviders: EnvProviderSummaryDto[];
  uiProviders: ProviderConfigDto[];
  onChanged: (toast?: string) => Promise<void>;
  t: TranslateFn;
}

interface ProviderPreset {
  key: string;
  label: string;
  name: string;
  id: string;
  protocol: ProviderProtocol;
  baseUrl: string;
  sampleModels: ModelEntryDto[];
}

const PROTOCOLS: Array<{ value: ProviderProtocol; label: string }> = [
  { value: 'OPENAI_CHAT_COMPLETIONS', label: 'OpenAI Chat Completions (/v1/chat/completions)' },
  { value: 'OPENAI_RESPONSES', label: 'OpenAI Responses (/v1/responses)' },
  { value: 'ANTHROPIC_MESSAGES', label: 'Anthropic Messages (/v1/messages)' },
  { value: 'GOOGLE_GEMINI', label: 'Google Gemini (v1beta)' },
  { value: 'LITELLM_PROXY', label: 'LiteLLM / OpenAI-Compatible Proxy' },
];

const CONTEXT_WINDOW_PRESETS: Array<{ label: string; value: number }> = [
  { label: '32K', value: 32_768 },
  { label: '64K', value: 65_536 },
  { label: '100K', value: 100_000 },
  { label: '128K', value: 128_000 },
  { label: '200K', value: 200_000 },
  { label: '1M', value: 1_048_576 },
];

const defaultModelEntry = (
  id = '',
  overrides: Partial<ModelEntryDto> = {},
): ModelEntryDto => ({
  id,
  modelId: overrides.modelId ?? id,
  displayName: overrides.displayName ?? id,
  contextWindow: overrides.contextWindow ?? 128000,
  maxOutputTokens: overrides.maxOutputTokens ?? 16384,
  vision: overrides.vision ?? false,
  reasoning: overrides.reasoning ?? false,
  toolCalling: overrides.toolCalling ?? true,
  promptCaching: overrides.promptCaching ?? false,
  enabled: overrides.enabled ?? true,
});

const PRESETS: ProviderPreset[] = [
  {
    key: 'openai',
    label: 'OpenAI',
    name: 'OpenAI',
    id: 'openai',
    protocol: 'OPENAI_CHAT_COMPLETIONS',
    baseUrl: 'https://api.openai.com',
    sampleModels: [
      defaultModelEntry('gpt-4o', { displayName: 'GPT-4o', vision: true, promptCaching: true }),
      defaultModelEntry('gpt-4o-mini', { displayName: 'GPT-4o mini', vision: true, promptCaching: true }),
    ],
  },
  {
    key: 'anthropic',
    label: 'Anthropic',
    name: 'Anthropic',
    id: 'anthropic',
    protocol: 'ANTHROPIC_MESSAGES',
    baseUrl: 'https://api.anthropic.com',
    sampleModels: [
      defaultModelEntry('claude-sonnet-4-5', {
        displayName: 'Claude Sonnet 4.5',
        contextWindow: 200000,
        maxOutputTokens: 64000,
        vision: true,
        reasoning: true,
        promptCaching: true,
      }),
    ],
  },
  {
    key: 'gemini',
    label: 'Google Gemini',
    name: 'Google Gemini',
    id: 'google-gemini',
    protocol: 'GOOGLE_GEMINI',
    baseUrl: 'https://generativelanguage.googleapis.com',
    sampleModels: [
      defaultModelEntry('gemini-2.5-flash', {
        displayName: 'Gemini 2.5 Flash',
        contextWindow: 1048576,
        maxOutputTokens: 65536,
        vision: true,
        reasoning: true,
      }),
    ],
  },
  {
    key: 'deepseek',
    label: 'DeepSeek',
    name: 'DeepSeek',
    id: 'deepseek',
    protocol: 'OPENAI_CHAT_COMPLETIONS',
    baseUrl: 'https://api.deepseek.com',
    sampleModels: [
      defaultModelEntry('deepseek-chat', { displayName: 'DeepSeek Chat', contextWindow: 128000, maxOutputTokens: 8192 }),
      defaultModelEntry('deepseek-reasoner', {
        displayName: 'DeepSeek Reasoner',
        contextWindow: 128000,
        maxOutputTokens: 32768,
        reasoning: true,
      }),
    ],
  },
  {
    key: 'openrouter',
    label: 'OpenRouter',
    name: 'OpenRouter',
    id: 'openrouter',
    protocol: 'OPENAI_CHAT_COMPLETIONS',
    baseUrl: 'https://openrouter.ai/api/v1',
    sampleModels: [defaultModelEntry('openai/gpt-4o-mini', { displayName: 'GPT-4o mini (OpenRouter)', vision: true })],
  },
  {
    key: 'ollama',
    label: 'Ollama',
    name: 'Ollama (Local)',
    id: 'ollama',
    protocol: 'OPENAI_CHAT_COMPLETIONS',
    baseUrl: 'http://localhost:11434',
    sampleModels: [defaultModelEntry('qwen2.5-coder:14b', { displayName: 'Qwen 2.5 Coder 14B', contextWindow: 32768 })],
  },
  {
    key: 'litellm',
    label: 'LiteLLM / Custom',
    name: 'LiteLLM Gateway',
    id: 'litellm-custom',
    protocol: 'LITELLM_PROXY',
    baseUrl: 'http://localhost:4000',
    sampleModels: [],
  },
];

interface EditorState {
  mode: 'create' | 'edit';
  originalId?: string;
  id: string;
  name: string;
  protocol: ProviderProtocol;
  baseUrl: string;
  apiKey: string;
  clearApiKey: boolean;
  hasStoredKey: boolean;
  maskedStoredKey: string | null;
  headers: Array<{ key: string; value: string }>;
  enabled: boolean;
  models: ModelEntryDto[];
}

export const ProvidersSettingsTab: React.FC<ProvidersSettingsTabProps> = ({
  readonlyMode,
  envProviders,
  uiProviders,
  onChanged,
  t,
}) => {
  const [editor, setEditor] = useState<EditorState | null>(null);
  const [showKey, setShowKey] = useState(false);
  const [saving, setSaving] = useState(false);
  const [testingId, setTestingId] = useState<string | null>(null);
  const [testResult, setTestResult] = useState<ProviderTestResult | null>(null);
  const [cardTestResults, setCardTestResults] = useState<Record<string, ProviderTestResult>>({});
  const [errorMsg, setErrorMsg] = useState<string | null>(null);

  const openCreate = (preset?: ProviderPreset) => {
    setErrorMsg(null);
    setTestResult(null);
    setShowKey(false);
    const existingIds = new Set(uiProviders.map((p) => p.id));
    let candidateId = preset?.id ?? 'custom-provider';
    if (existingIds.has(candidateId)) {
      let n = 2;
      while (existingIds.has(`${candidateId}-${n}`)) n += 1;
      candidateId = `${candidateId}-${n}`;
    }
    setEditor({
      mode: 'create',
      id: candidateId,
      name: preset?.name ?? '',
      protocol: preset?.protocol ?? 'OPENAI_CHAT_COMPLETIONS',
      baseUrl: preset?.baseUrl ?? 'https://api.openai.com',
      apiKey: '',
      clearApiKey: false,
      hasStoredKey: false,
      maskedStoredKey: null,
      headers: [],
      enabled: true,
      models: preset ? preset.sampleModels.map((m) => ({ ...m })) : [defaultModelEntry('')],
    });
  };

  const openEdit = (p: ProviderConfigDto) => {
    setErrorMsg(null);
    setTestResult(null);
    setShowKey(false);
    setEditor({
      mode: 'edit',
      originalId: p.id,
      id: p.id,
      name: p.name,
      protocol: p.protocol,
      baseUrl: p.baseUrl,
      apiKey: '',
      clearApiKey: false,
      hasStoredKey: p.hasApiKey,
      maskedStoredKey: p.maskedApiKey,
      headers: Object.entries(p.defaultHeaders ?? {}).map(([key, value]) => ({ key, value })),
      enabled: p.enabled,
      models: p.models.length > 0 ? p.models.map((m) => ({ ...m })) : [],
    });
  };

  const buildHeadersMap = (pairs: Array<{ key: string; value: string }>): Record<string, string> => {
    const out: Record<string, string> = {};
    for (const pair of pairs) {
      const k = pair.key.trim();
      if (k.length > 0) {
        out[k] = pair.value;
      }
    }
    return out;
  };

  const handleSave = async () => {
    if (!editor || readonlyMode) return;
    setErrorMsg(null);
    setSaving(true);
    try {
      const cleanModels = editor.models
        .filter((m) => m.id.trim().length > 0)
        .map((m) => ({
          ...m,
          id: m.id.trim(),
          modelId: (m.modelId || m.id).trim(),
          displayName: (m.displayName || m.id).trim(),
        }));
      const payload = {
        id: editor.id.trim() || undefined,
        name: editor.name.trim() || editor.id.trim(),
        protocol: editor.protocol,
        baseUrl: editor.baseUrl.trim(),
        apiKey: editor.apiKey.trim() || undefined,
        clearApiKey: editor.clearApiKey,
        defaultHeaders: buildHeadersMap(editor.headers),
        enabled: editor.enabled,
        models: cleanModels,
      };
      if (editor.mode === 'create') {
        await createProvider(payload);
      } else {
        await updateProvider(editor.originalId ?? editor.id, payload);
      }
      setEditor(null);
      await onChanged(t('toast.settingsSaved'));
    } catch (err) {
      setErrorMsg(err instanceof Error ? err.message : 'Failed to save provider');
    } finally {
      setSaving(false);
    }
  };

  const handleTestInEditor = async () => {
    if (!editor || readonlyMode) return;
    setTestingId('__editor__');
    setTestResult(null);
    setErrorMsg(null);
    try {
      const res = await testProviderConnection({
        id: editor.mode === 'edit' ? editor.originalId : undefined,
        protocol: editor.protocol,
        baseUrl: editor.baseUrl.trim(),
        apiKey: editor.clearApiKey ? '' : editor.apiKey.trim() || undefined,
        defaultHeaders: buildHeadersMap(editor.headers),
      });
      setTestResult(res);
    } catch (err) {
      setTestResult({
        ok: false,
        latencyMs: 0,
        discoveredModels: [],
        error: err instanceof Error ? err.message : 'Connection test failed',
      });
    } finally {
      setTestingId(null);
    }
  };

  const handleTestCard = async (p: ProviderConfigDto) => {
    if (readonlyMode) return;
    setTestingId(p.id);
    try {
      const res = await testProviderConnection({
        id: p.id,
        protocol: p.protocol,
        baseUrl: p.baseUrl,
      });
      setCardTestResults((prev) => ({ ...prev, [p.id]: res }));
    } catch (err) {
      setCardTestResults((prev) => ({
        ...prev,
        [p.id]: {
          ok: false,
          latencyMs: 0,
          discoveredModels: [],
          error: err instanceof Error ? err.message : 'Test failed',
        },
      }));
    } finally {
      setTestingId(null);
    }
  };

  const handleToggleEnabled = async (p: ProviderConfigDto) => {
    if (readonlyMode) return;
    try {
      await updateProvider(p.id, {
        id: p.id,
        name: p.name,
        protocol: p.protocol,
        baseUrl: p.baseUrl,
        defaultHeaders: p.defaultHeaders,
        enabled: !p.enabled,
        models: p.models,
      });
      await onChanged(t('toast.settingsSaved'));
    } catch (err) {
      setErrorMsg(err instanceof Error ? err.message : 'Failed to update provider');
    }
  };

  const handleDelete = async (p: ProviderConfigDto) => {
    if (readonlyMode) return;
    try {
      await deleteProvider(p.id);
      if (editor?.originalId === p.id) {
        setEditor(null);
      }
      await onChanged(t('toast.settingsSaved'));
    } catch (err) {
      setErrorMsg(err instanceof Error ? err.message : 'Failed to delete provider');
    }
  };

  const addDiscoveredModelToEditor = (dm: {
    id: string;
    displayName: string;
    contextWindow?: number | null;
    maxOutputTokens?: number | null;
  }) => {
    if (!editor) return;
    const cleanedModels = editor.models.filter((m) => m.id.trim().length > 0);
    if (cleanedModels.some((m) => m.id === dm.id || m.modelId === dm.id)) return;
    const isVision = /vision|4o|gemini|claude-3|claude-sonnet|claude-opus|vl/i.test(dm.id);
    const isReasoning = /reasoner|r1|o1|o3|o4|thinking|sonnet-4|opus-4|gemini-2\.5|gemini-4/i.test(dm.id);
    const ctxWin = typeof dm.contextWindow === 'number' && dm.contextWindow > 0 ? dm.contextWindow : 128000;
    const maxOut = typeof dm.maxOutputTokens === 'number' && dm.maxOutputTokens > 0 ? dm.maxOutputTokens : 16384;
    setEditor({
      ...editor,
      models: [
        ...cleanedModels,
        defaultModelEntry(dm.id, {
          displayName: dm.displayName || dm.id,
          contextWindow: ctxWin,
          maxOutputTokens: maxOut,
          vision: isVision,
          reasoning: isReasoning,
        }),
      ],
    });
  };

  const handleToggleEnvProvider = async (ep: EnvProviderSummaryDto) => {
    if (readonlyMode) return;
    setErrorMsg(null);
    try {
      await updateEnvProviderEnabled(ep.id, !ep.enabled);
      await onChanged(t('toast.settingsSaved'));
    } catch (err) {
      setErrorMsg(err instanceof Error ? err.message : 'Failed to update environment provider');
    }
  };

  const cloneEnvToEditable = (ep: EnvProviderSummaryDto) => {
    if (readonlyMode) return;
    setErrorMsg(null);
    setTestResult(null);
    setShowKey(false);
    const protocol: ProviderProtocol = PROTOCOLS.some((p) => p.value === ep.protocol)
      ? (ep.protocol as ProviderProtocol)
      : 'OPENAI_CHAT_COMPLETIONS';
    const defaultBaseUrl =
      protocol === 'LITELLM_PROXY'
        ? 'http://localhost:4000'
        : protocol === 'ANTHROPIC_MESSAGES'
          ? 'https://api.anthropic.com'
          : protocol === 'GOOGLE_GEMINI'
            ? 'https://generativelanguage.googleapis.com'
            : 'https://api.openai.com';
    const existingIds = new Set(uiProviders.map((p) => p.id));
    const baseSlug = `${ep.id.replace(/^env-/, '')}-custom`;
    let candidateId = baseSlug;
    if (existingIds.has(candidateId)) {
      let n = 2;
      while (existingIds.has(`${baseSlug}-${n}`)) n += 1;
      candidateId = `${baseSlug}-${n}`;
    }
    setEditor({
      mode: 'create',
      id: candidateId,
      name: `${ep.name} (Custom)`,
      protocol,
      baseUrl: defaultBaseUrl,
      apiKey: '',
      clearApiKey: false,
      hasStoredKey: false,
      maskedStoredKey: null,
      headers: [],
      enabled: true,
      models:
        ep.models.length > 0
          ? ep.models.map((m) =>
              defaultModelEntry(m.id, {
                modelId: m.id,
                displayName: m.displayName || m.id,
                contextWindow: m.contextWindow > 0 ? m.contextWindow : 128000,
                maxOutputTokens: m.maxOutputTokens > 0 ? m.maxOutputTokens : 16384,
                vision: Boolean(m.capabilities?.vision),
                reasoning: Boolean(m.capabilities?.thinking),
                toolCalling: m.capabilities?.toolCalling ?? true,
                promptCaching: Boolean(m.capabilities?.promptCaching),
              }),
            )
          : [defaultModelEntry('')],
    });
  };

  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-start justify-between gap-3">
        <div>
          <div className="text-[13.5px] font-medium text-[var(--label-primary)]">
            {t('settings.providers.heading')}
          </div>
          <div className="text-xs text-[var(--label-tertiary)] mt-0.5">
            {t('settings.providers.desc')}
          </div>
        </div>
        <button
          type="button"
          disabled={readonlyMode}
          onClick={() => openCreate()}
          className="inline-flex items-center gap-1.5 px-3 py-1.5 rounded-xl text-xs font-medium bg-[var(--accent-primary)] hover:bg-[var(--accent-primary-hover)] text-white transition-colors cursor-pointer disabled:opacity-40 disabled:cursor-not-allowed shrink-0"
        >
          <Plus className="w-3.5 h-3.5" />
          <span>{t('settings.providers.addCustom')}</span>
        </button>
      </div>

      {/* Quick Presets Bar */}
      <div className="p-3 rounded-xl border border-[var(--border-l1)] bg-[var(--bg-elevated)]/60 space-y-2">
        <div className="text-[11px] font-medium text-[var(--label-tertiary)] flex items-center gap-1.5">
          <Sparkles className="w-3.5 h-3.5 text-[var(--accent-primary)]" />
          <span>{t('settings.providers.quickAdd')}</span>
        </div>
        <div className="flex flex-wrap gap-1.5">
          {PRESETS.map((preset) => (
            <button
              key={preset.key}
              type="button"
              disabled={readonlyMode}
              onClick={() => openCreate(preset)}
              className="px-2.5 py-1 rounded-lg text-xs font-medium border border-[var(--border-l2)] bg-[var(--bg-surface)] hover:bg-[var(--bg-hover)] text-[var(--label-primary)] transition-colors cursor-pointer disabled:opacity-40 disabled:cursor-not-allowed"
            >
              + {preset.label}
            </button>
          ))}
        </div>
      </div>

      {errorMsg && (
        <div className="p-2.5 rounded-xl bg-rose-500/10 border border-rose-500/30 text-xs text-rose-600 dark:text-rose-300 break-words">
          {errorMsg}
        </div>
      )}

      {/* Provider Editor Panel */}
      {editor && (
        <div className="p-4 rounded-2xl border border-[var(--accent-primary)]/40 bg-[var(--bg-elevated)]/70 space-y-4">
          <div className="flex items-center justify-between gap-2">
            <h3 className="text-xs font-semibold text-[var(--label-primary)]">
              {editor.mode === 'create'
                ? t('settings.providers.form.newTitle')
                : t('settings.providers.form.editTitle', { name: editor.name || editor.id })}
            </h3>
            <button
              type="button"
              onClick={() => setEditor(null)}
              className="p-1 rounded-lg text-[var(--label-tertiary)] hover:bg-[var(--bg-hover)] cursor-pointer"
            >
              <X className="w-4 h-4" />
            </button>
          </div>

          <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
            <label className="space-y-1">
              <span className="block text-[11px] font-medium text-[var(--label-secondary)]">
                {t('settings.providers.form.name')}
              </span>
              <input
                type="text"
                value={editor.name}
                onChange={(e) => setEditor({ ...editor, name: e.target.value })}
                placeholder="OpenAI / DeepSeek"
                className="w-full h-8 px-2.5 rounded-lg text-xs bg-[var(--bg-surface)] border border-[var(--border-l2)] text-[var(--label-primary)] focus:outline-none focus:border-[var(--accent-primary)]"
              />
            </label>

            <label className="space-y-1">
              <span className="block text-[11px] font-medium text-[var(--label-secondary)]">
                {t('settings.providers.form.id')}
              </span>
              <input
                type="text"
                disabled={editor.mode === 'edit'}
                value={editor.id}
                onChange={(e) => setEditor({ ...editor, id: e.target.value })}
                placeholder="openai"
                className="w-full h-8 px-2.5 rounded-lg text-xs font-mono bg-[var(--bg-surface)] border border-[var(--border-l2)] text-[var(--label-primary)] disabled:opacity-60 focus:outline-none focus:border-[var(--accent-primary)]"
              />
            </label>

            <label className="space-y-1 sm:col-span-2">
              <span className="block text-[11px] font-medium text-[var(--label-secondary)]">
                {t('settings.providers.form.protocol')}
              </span>
              <select
                value={editor.protocol}
                onChange={(e) => setEditor({ ...editor, protocol: e.target.value as ProviderProtocol })}
                className="w-full h-8 px-2.5 rounded-lg text-xs bg-[var(--bg-surface)] border border-[var(--border-l2)] text-[var(--label-primary)] focus:outline-none focus:border-[var(--accent-primary)]"
              >
                {PROTOCOLS.map((p) => (
                  <option key={p.value} value={p.value}>
                    {p.label}
                  </option>
                ))}
              </select>
            </label>

            <label className="space-y-1 sm:col-span-2">
              <span className="block text-[11px] font-medium text-[var(--label-secondary)]">
                {t('settings.providers.form.baseUrl')}
              </span>
              <input
                type="url"
                value={editor.baseUrl}
                onChange={(e) => setEditor({ ...editor, baseUrl: e.target.value })}
                placeholder="https://api.openai.com"
                className="w-full h-8 px-2.5 rounded-lg text-xs font-mono bg-[var(--bg-surface)] border border-[var(--border-l2)] text-[var(--label-primary)] focus:outline-none focus:border-[var(--accent-primary)]"
              />
            </label>

            <div className="space-y-1 sm:col-span-2">
              <div className="flex items-center justify-between">
                <span className="text-[11px] font-medium text-[var(--label-secondary)]">
                  {t('settings.providers.form.apiKey')}
                </span>
                {editor.hasStoredKey && !editor.clearApiKey && (
                  <button
                    type="button"
                    onClick={() => setEditor({ ...editor, clearApiKey: true, apiKey: '' })}
                    className="text-[11px] text-rose-500 hover:underline cursor-pointer"
                  >
                    {t('common.clear')}
                  </button>
                )}
              </div>
              <div className="flex items-center gap-1.5">
                <div className="relative flex-1">
                  <input
                    type={showKey ? 'text' : 'password'}
                    value={editor.apiKey}
                    onChange={(e) => setEditor({ ...editor, apiKey: e.target.value, clearApiKey: false })}
                    placeholder={
                      editor.hasStoredKey && !editor.clearApiKey
                        ? t('settings.providers.form.apiKeyKeepHint', {
                            masked: editor.maskedStoredKey ?? '****',
                          })
                        : 'sk-...'
                    }
                    className="w-full h-8 pl-2.5 pr-8 rounded-lg text-xs font-mono bg-[var(--bg-surface)] border border-[var(--border-l2)] text-[var(--label-primary)] focus:outline-none focus:border-[var(--accent-primary)]"
                  />
                  <button
                    type="button"
                    onClick={() => setShowKey((s) => !s)}
                    className="absolute right-2 top-1/2 -translate-y-1/2 text-[var(--label-tertiary)] hover:text-[var(--label-primary)] cursor-pointer"
                  >
                    {showKey ? <EyeOff className="w-3.5 h-3.5" /> : <Eye className="w-3.5 h-3.5" />}
                  </button>
                </div>
                <button
                  type="button"
                  disabled={testingId === '__editor__'}
                  onClick={() => void handleTestInEditor()}
                  className="inline-flex items-center gap-1.5 h-8 px-3 rounded-lg text-xs font-medium border border-[var(--border-l2)] bg-[var(--bg-surface)] hover:bg-[var(--bg-hover)] text-[var(--label-primary)] transition-colors cursor-pointer shrink-0 disabled:opacity-50"
                >
                  {testingId === '__editor__' && <Loader2 className="w-3.5 h-3.5 animate-spin" />}
                  <span>
                    {testingId === '__editor__'
                      ? t('settings.providers.testing')
                      : t('settings.providers.testAndFetch')}
                  </span>
                </button>
              </div>
            </div>
          </div>

          {/* Test Connection Result & Discovered Models */}
          {testResult && (
            <div
              className={`p-3 rounded-xl border text-xs space-y-2 ${
                testResult.ok
                  ? 'border-emerald-500/30 bg-emerald-500/8 text-emerald-700 dark:text-emerald-300'
                  : 'border-rose-500/30 bg-rose-500/8 text-rose-700 dark:text-rose-300'
              }`}
            >
              <div className="flex items-center gap-1.5 font-medium">
                {testResult.ok ? (
                  <CheckCircle2 className="w-4 h-4 shrink-0" />
                ) : (
                  <XCircle className="w-4 h-4 shrink-0" />
                )}
                <span>
                  {testResult.ok
                    ? t('settings.providers.testOk', {
                        ms: testResult.latencyMs,
                        count: testResult.discoveredModels.length,
                      })
                    : testResult.error ?? 'Connection failed'}
                </span>
              </div>
              {testResult.ok && testResult.discoveredModels.length > 0 && (
                <div className="space-y-1.5 pt-1 border-t border-emerald-500/20">
                  <div className="text-[11px] opacity-90">{t('settings.providers.discoveredHint')}</div>
                  <div className="flex flex-wrap gap-1.5 max-h-32 overflow-y-auto">
                    {testResult.discoveredModels.map((dm) => (
                      <button
                        key={dm.id}
                        type="button"
                        onClick={() => addDiscoveredModelToEditor(dm)}
                        className="px-2 py-0.5 rounded-md font-mono text-[11px] bg-[var(--bg-surface)] text-[var(--label-primary)] border border-[var(--border-l2)] hover:border-[var(--accent-primary)] cursor-pointer"
                      >
                        + {dm.id}
                        {typeof dm.contextWindow === 'number' && dm.contextWindow > 0
                          ? ` (${formatCompactTokens(dm.contextWindow)})`
                          : ''}
                      </button>
                    ))}
                  </div>
                </div>
              )}
            </div>
          )}

          {/* Custom Headers */}
          <div className="space-y-2">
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
                  placeholder="Header-Name"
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
                  placeholder="Value"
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

          {/* Configured Models */}
          <div className="space-y-2">
            <div className="flex items-center justify-between">
              <span className="text-[11px] font-medium text-[var(--label-secondary)]">
                {t('settings.providers.form.models')} ({editor.models.length})
              </span>
              <button
                type="button"
                onClick={() =>
                  setEditor({ ...editor, models: [...editor.models, defaultModelEntry('')] })
                }
                className="text-[11px] text-[var(--accent-primary)] hover:underline cursor-pointer"
              >
                + {t('settings.providers.form.addModel')}
              </button>
            </div>
            <div className="space-y-2">
              {editor.models.map((m, idx) => (
                <div
                  key={idx}
                  className="p-2.5 rounded-xl border border-[var(--border-l2)] bg-[var(--bg-surface)] space-y-2"
                >
                  <div className="grid grid-cols-1 sm:grid-cols-3 gap-2">
                    <input
                      type="text"
                      value={m.id}
                      onChange={(e) => {
                        const next = [...editor.models];
                        const val = e.target.value;
                        next[idx] = {
                          ...m,
                          id: val,
                          modelId: m.modelId === m.id ? val : m.modelId,
                          displayName: m.displayName === m.id ? val : m.displayName,
                        };
                        setEditor({ ...editor, models: next });
                      }}
                      placeholder={t('settings.providers.form.modelId')}
                      className="h-7 px-2 rounded-lg text-xs font-mono bg-[var(--bg-elevated)] border border-[var(--border-l1)] text-[var(--label-primary)]"
                    />
                    <input
                      type="text"
                      value={m.modelId}
                      onChange={(e) => {
                        const next = [...editor.models];
                        next[idx] = { ...m, modelId: e.target.value };
                        setEditor({ ...editor, models: next });
                      }}
                      placeholder={t('settings.providers.form.upstreamModelId')}
                      className="h-7 px-2 rounded-lg text-xs font-mono bg-[var(--bg-elevated)] border border-[var(--border-l1)] text-[var(--label-primary)]"
                    />
                    <div className="flex items-center gap-1.5">
                      <input
                        type="text"
                        value={m.displayName}
                        onChange={(e) => {
                          const next = [...editor.models];
                          next[idx] = { ...m, displayName: e.target.value };
                          setEditor({ ...editor, models: next });
                        }}
                        placeholder={t('settings.providers.form.displayName')}
                        className="flex-1 min-w-0 h-7 px-2 rounded-lg text-xs bg-[var(--bg-elevated)] border border-[var(--border-l1)] text-[var(--label-primary)]"
                      />
                      <button
                        type="button"
                        onClick={() =>
                          setEditor({
                            ...editor,
                            models: editor.models.filter((_, i) => i !== idx),
                          })
                        }
                        className="p-1 text-[var(--label-tertiary)] hover:text-rose-500 cursor-pointer shrink-0"
                      >
                        <Trash2 className="w-3.5 h-3.5" />
                      </button>
                    </div>
                  </div>

                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <div className="flex flex-wrap items-center gap-1.5">
                      {(
                        [
                          ['vision', t('settings.providers.cap.vision')],
                          ['reasoning', t('settings.providers.cap.reasoning')],
                          ['toolCalling', t('settings.providers.cap.toolCalling')],
                          ['promptCaching', t('settings.providers.cap.promptCaching')],
                        ] as const
                      ).map(([capKey, label]) => {
                        const active = m[capKey];
                        return (
                          <button
                            key={capKey}
                            type="button"
                            onClick={() => {
                              const next = [...editor.models];
                              next[idx] = { ...m, [capKey]: !active };
                              setEditor({ ...editor, models: next });
                            }}
                            className={`px-2 py-0.5 rounded-md text-[11px] font-medium border transition-colors cursor-pointer ${
                              active
                                ? 'border-[var(--accent-primary)] bg-[var(--accent-soft)] text-[var(--accent-primary)]'
                                : 'border-[var(--border-l2)] text-[var(--label-tertiary)] hover:text-[var(--label-primary)]'
                            }`}
                          >
                            {label}
                          </button>
                        );
                      })}
                    </div>
                    <div className="flex flex-wrap items-center gap-1.5 text-[11px] text-[var(--label-tertiary)]">
                      <span>Ctx:</span>
                      <input
                        type="number"
                        min={1024}
                        step={1}
                        value={m.contextWindow}
                        onChange={(e) => {
                          const next = [...editor.models];
                          next[idx] = { ...m, contextWindow: Math.max(1024, Number(e.target.value) || 128000) };
                          setEditor({ ...editor, models: next });
                        }}
                        className="w-20 h-6 px-1.5 rounded bg-[var(--bg-elevated)] border border-[var(--border-l1)] font-mono text-[11px] text-[var(--label-primary)]"
                      />
                      <div className="inline-flex flex-wrap items-center gap-1">
                        {CONTEXT_WINDOW_PRESETS.map((preset) => {
                          const active = m.contextWindow === preset.value;
                          return (
                            <button
                              key={preset.label}
                              type="button"
                              onClick={() => {
                                const next = [...editor.models];
                                next[idx] = { ...m, contextWindow: preset.value };
                                setEditor({ ...editor, models: next });
                              }}
                              className={`px-1.5 py-0.5 rounded text-[10px] font-mono border transition-colors cursor-pointer ${
                                active
                                  ? 'border-[var(--accent-primary)] bg-[var(--accent-soft)] text-[var(--accent-primary)]'
                                  : 'border-[var(--border-l2)] text-[var(--label-tertiary)] hover:text-[var(--label-primary)]'
                              }`}
                            >
                              {preset.label}
                            </button>
                          );
                        })}
                      </div>
                      <span>Out:</span>
                      <input
                        type="number"
                        min={256}
                        step={512}
                        value={m.maxOutputTokens}
                        onChange={(e) => {
                          const next = [...editor.models];
                          next[idx] = { ...m, maxOutputTokens: Math.max(256, Number(e.target.value) || 16384) };
                          setEditor({ ...editor, models: next });
                        }}
                        className="w-16 h-6 px-1.5 rounded bg-[var(--bg-elevated)] border border-[var(--border-l1)] font-mono text-[11px] text-[var(--label-primary)]"
                      />
                    </div>
                  </div>
                </div>
              ))}
            </div>
          </div>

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
              disabled={saving || !editor.baseUrl.trim()}
              onClick={() => void handleSave()}
              className="px-3.5 py-1.5 rounded-xl text-xs font-medium bg-[var(--accent-primary)] hover:bg-[var(--accent-primary-hover)] text-white disabled:opacity-50 cursor-pointer"
            >
              {saving ? t('common.saving') : t('common.save')}
            </button>
          </div>
        </div>
      )}

      {/* Configured UI Provider Cards */}
      {uiProviders.length === 0 ? (
        <div className="p-3.5 rounded-xl border border-[var(--border-l2)] bg-[var(--bg-elevated)]/40 text-xs text-[var(--label-tertiary)]">
          {t('settings.providers.empty')}
        </div>
      ) : (
        <div className="space-y-2.5">
          {uiProviders.map((p) => {
            const cardTest = cardTestResults[p.id];
            return (
              <div
                key={p.id}
                className="p-3.5 rounded-xl border border-[var(--border-l2)] bg-[var(--bg-elevated)]/60 space-y-2"
              >
                <div className="flex flex-wrap items-start justify-between gap-2">
                  <div className="min-w-0 space-y-0.5">
                    <div className="flex items-center gap-2 flex-wrap">
                      <span className="text-xs font-semibold text-[var(--label-primary)]">
                        {p.name}
                      </span>
                      <span className="px-1.5 py-0.5 rounded font-mono text-[10px] bg-[var(--bg-active)] text-[var(--label-secondary)]">
                        {p.protocol}
                      </span>
                      <span className="px-1.5 py-0.5 rounded text-[10px] bg-[var(--accent-soft)] text-[var(--accent-primary)]">
                        {t('settings.providers.modelsCount', { count: p.models.length })}
                      </span>
                    </div>
                    <div className="text-[11px] font-mono text-[var(--label-tertiary)] truncate">
                      {p.baseUrl}
                    </div>
                    <div className="text-[11px] text-[var(--label-caption)]">
                      {p.hasApiKey
                        ? t('settings.providers.keySet', { masked: p.maskedApiKey ?? '****' })
                        : t('settings.providers.keyMissing')}
                    </div>
                  </div>

                  <div className="flex items-center gap-1.5 shrink-0">
                    <button
                      type="button"
                      disabled={readonlyMode || testingId === p.id}
                      onClick={() => void handleTestCard(p)}
                      className="px-2 py-1 rounded-lg text-[11px] font-medium border border-[var(--border-l2)] bg-[var(--bg-surface)] hover:bg-[var(--bg-hover)] text-[var(--label-primary)] disabled:opacity-40 cursor-pointer"
                    >
                      {testingId === p.id ? t('settings.providers.testing') : t('settings.providers.test')}
                    </button>
                    <button
                      type="button"
                      disabled={readonlyMode}
                      onClick={() => void handleToggleEnabled(p)}
                      className={`px-2 py-1 rounded-lg text-[11px] font-medium border transition-colors cursor-pointer disabled:opacity-40 ${
                        p.enabled
                          ? 'border-emerald-500/30 bg-emerald-500/12 text-emerald-700 dark:text-emerald-300'
                          : 'border-[var(--border-l2)] bg-[var(--bg-surface)] text-[var(--label-tertiary)]'
                      }`}
                    >
                      {p.enabled ? 'ON' : 'OFF'}
                    </button>
                    <button
                      type="button"
                      disabled={readonlyMode}
                      onClick={() => openEdit(p)}
                      title={t('common.edit')}
                      className="p-1.5 rounded-lg border border-[var(--border-l2)] bg-[var(--bg-surface)] hover:bg-[var(--bg-hover)] text-[var(--label-secondary)] disabled:opacity-40 cursor-pointer"
                    >
                      <Pencil className="w-3.5 h-3.5" />
                    </button>
                    <button
                      type="button"
                      disabled={readonlyMode}
                      onClick={() => void handleDelete(p)}
                      title={t('common.delete')}
                      className="p-1.5 rounded-lg border border-[var(--border-l2)] bg-[var(--bg-surface)] hover:bg-rose-500/12 text-[var(--label-secondary)] hover:text-rose-500 disabled:opacity-40 cursor-pointer"
                    >
                      <Trash2 className="w-3.5 h-3.5" />
                    </button>
                  </div>
                </div>

                {cardTest && (
                  <div
                    className={`text-[11px] px-2.5 py-1.5 rounded-lg ${
                      cardTest.ok
                        ? 'bg-emerald-500/10 text-emerald-700 dark:text-emerald-300'
                        : 'bg-rose-500/10 text-rose-700 dark:text-rose-300'
                    }`}
                  >
                    {cardTest.ok
                      ? t('settings.providers.testOk', {
                          ms: cardTest.latencyMs,
                          count: cardTest.discoveredModels.length,
                        })
                      : cardTest.error}
                  </div>
                )}
              </div>
            );
          })}
        </div>
      )}

      {/* Environment Providers */}
      {envProviders.length > 0 && (
        <div className="pt-3 border-t border-[var(--border-l1)] space-y-2">
          <div className="text-xs font-medium text-[var(--label-secondary)]">
            {t('settings.providers.envHeading')}
          </div>
          <div className="space-y-2">
            {envProviders.map((ep) => (
              <div
                key={ep.id}
                className={`p-3 rounded-xl border border-[var(--border-l1)] bg-[var(--bg-elevated)]/40 flex flex-wrap items-center justify-between gap-3 ${
                  !ep.enabled ? 'opacity-65' : ''
                }`}
              >
                <div className="min-w-0 flex-1">
                  <div className="flex items-center gap-2 flex-wrap">
                    <span className="text-xs font-semibold text-[var(--label-primary)]">{ep.name}</span>
                    <span className="px-1.5 py-0.5 rounded font-mono text-[10px] bg-[var(--bg-active)] text-[var(--label-tertiary)]">
                      {ep.source}
                    </span>
                    <span className="text-[10.5px] font-mono text-[var(--label-caption)]">
                      {t('settings.providers.modelsCount', { count: ep.models.length })}
                    </span>
                    {!ep.enabled && (
                      <span className="px-1.5 py-0.5 rounded text-[10px] font-medium bg-amber-500/15 text-amber-700 dark:text-amber-300">
                        {t('settings.providers.envDisabled')}
                      </span>
                    )}
                  </div>
                  <div className="text-[11px] text-[var(--label-tertiary)] mt-0.5 truncate">
                    {ep.models.map((m) => m.id).join(', ')}
                  </div>
                </div>
                {!readonlyMode && (
                  <div className="flex items-center gap-1.5 shrink-0">
                    <button
                      type="button"
                      onClick={() => cloneEnvToEditable(ep)}
                      className="inline-flex items-center gap-1 px-2 py-1 rounded-lg text-[11px] font-medium border border-[var(--border-l2)] bg-[var(--bg-surface)] hover:bg-[var(--bg-hover)] text-[var(--label-primary)] cursor-pointer"
                    >
                      <Copy className="w-3 h-3" />
                      <span>{t('settings.providers.envClone')}</span>
                    </button>
                    <button
                      type="button"
                      onClick={() => void handleToggleEnvProvider(ep)}
                      className={`inline-flex items-center gap-1 px-2 py-1 rounded-lg text-[11px] font-medium border transition-colors cursor-pointer ${
                        ep.enabled
                          ? 'border-[var(--border-l2)] bg-[var(--bg-surface)] hover:bg-rose-500/10 text-[var(--label-secondary)] hover:text-rose-500'
                          : 'border-emerald-500/30 bg-emerald-500/12 text-emerald-700 dark:text-emerald-300 hover:bg-emerald-500/20'
                      }`}
                    >
                      {ep.enabled ? <EyeOff className="w-3 h-3" /> : <Power className="w-3 h-3" />}
                      <span>
                        {ep.enabled ? t('settings.providers.envDisable') : t('settings.providers.envEnable')}
                      </span>
                    </button>
                  </div>
                )}
              </div>
            ))}
          </div>
        </div>
      )}
    </div>
  );
};
