import React, { useCallback, useEffect, useState } from 'react';
import { createPortal } from 'react-dom';
import {
  BookOpen,
  Boxes,
  Check,
  Cpu,
  Eye,
  EyeOff,
  Globe,
  Lock,
  Monitor,
  Moon,
  Plug,
  RefreshCw,
  Settings,
  ShieldCheck,
  Sun,
  Wallet,
  X,
} from 'lucide-react';
import {
  fetchDeepSeekBalance,
  fetchSettings,
  updateAgentSettings,
  updateWebSearchSettings,
} from '../lib/api';
import type { MessageKey, TranslateFn } from '../lib/i18n';
import type {
  Locale,
  ReadingWidth,
  SendShortcut,
  HarnessPreferences,
  ThemeMode,
  TranscriptView,
} from '../lib/preferences';
import type {
  ConfigMode,
  DeepSeekBalanceResult,
  ModelMeta,
  PermissionModeMeta,
  ReasoningEffort,
  SkillMeta,
  HarnessSettingsResponse,
} from '../lib/types';
import { PermissionShieldIcon } from './InputBar';
import { McpSettingsTab } from './settings/McpSettingsTab';
import { ProvidersSettingsTab } from './settings/ProvidersSettingsTab';

export type SettingsTab = 'general' | 'providers' | 'runtime' | 'mcp' | 'skills';

interface SettingsModalProps {
  open: boolean;
  initialTab?: SettingsTab;
  onClose: () => void;
  configMode: ConfigMode;
  preferences: HarnessPreferences;
  onUpdatePreferences: (patch: Partial<HarnessPreferences>) => void;
  models: ModelMeta[];
  permissionModes: PermissionModeMeta[];
  activeModelId: string;
  activeEffort: ReasoningEffort;
  activePermissionMode: string;
  onChangeModel: (modelId: string) => void;
  onChangeEffort: (effort: ReasoningEffort) => void;
  onChangePermission: (mode: string) => void;
  osSandboxEnabled: boolean;
  osSandboxCapability: string;
  webToolsEnabled: boolean;
  activeProfileName: string;
  skills: SkillMeta[];
  onReloadSkills: () => Promise<void>;
  onSettingsChanged: (toast?: string) => Promise<void>;
  t: TranslateFn;
}

const EFFORTS: ReasoningEffort[] = ['NONE', 'LOW', 'MEDIUM', 'HIGH'];

export const SettingsModal: React.FC<SettingsModalProps> = ({
  open,
  initialTab,
  onClose,
  configMode,
  preferences,
  onUpdatePreferences,
  models,
  permissionModes,
  activeModelId,
  activeEffort,
  activePermissionMode,
  onChangeModel,
  onChangeEffort,
  onChangePermission,
  osSandboxEnabled,
  osSandboxCapability,
  webToolsEnabled,
  activeProfileName,
  skills,
  onReloadSkills,
  onSettingsChanged,
  t,
}) => {
  const [activeTab, setActiveTab] = useState<SettingsTab>(initialTab ?? 'general');
  const [reloadingSkills, setReloadingSkills] = useState(false);
  const [settingsData, setSettingsData] = useState<HarnessSettingsResponse | null>(null);
  const [settingsLoading, setSettingsLoading] = useState(false);
  const [settingsError, setSettingsError] = useState<string | null>(null);

  // Max steps per turn state
  const [maxStepsInput, setMaxStepsInput] = useState('128');
  const [maxStepsSaving, setMaxStepsSaving] = useState(false);
  const [maxStepsError, setMaxStepsError] = useState<string | null>(null);

  // Web search form state
  const [wsEnabled, setWsEnabled] = useState(webToolsEnabled);
  const [wsApiKey, setWsApiKey] = useState('');
  const [wsBaseUrl, setWsBaseUrl] = useState('https://api.deepseek.com/v1/tools');
  const [wsShowKey, setWsShowKey] = useState(false);
  const [wsClearKey, setWsClearKey] = useState(false);
  const [wsSaving, setWsSaving] = useState(false);
  const [wsError, setWsError] = useState<string | null>(null);

  const [balance, setBalance] = useState<DeepSeekBalanceResult | null>(null);
  const [balanceLoading, setBalanceLoading] = useState(false);

  const effectiveConfigMode = settingsData?.configMode ?? configMode;
  const readonlyMode = effectiveConfigMode === 'readonly';

  const loadSettings = useCallback(async () => {
    setSettingsLoading(true);
    setSettingsError(null);
    try {
      const data = await fetchSettings();
      setSettingsData(data);
      setMaxStepsInput(String(data.maxStepsPerTurn ?? 128));
      setMaxStepsError(null);
      setWsEnabled(data.webSearch.enabled);
      setWsBaseUrl(data.webSearch.deepseekBaseUrl || 'https://api.deepseek.com/v1/tools');
      setWsApiKey('');
      setWsClearKey(false);
    } catch (err) {
      setSettingsError(err instanceof Error ? err.message : 'Failed to load settings');
    } finally {
      setSettingsLoading(false);
    }
  }, []);

  const loadBalance = useCallback(async () => {
    setBalanceLoading(true);
    try {
      const res = await fetchDeepSeekBalance();
      setBalance(res);
    } catch (err) {
      setBalance({
        configured: webToolsEnabled,
        available: false,
        balances: [],
        error: err instanceof Error ? err.message : 'Failed to load balance',
      });
    } finally {
      setBalanceLoading(false);
    }
  }, [webToolsEnabled]);

  useEffect(() => {
    if (open && initialTab) {
      setActiveTab(initialTab);
    }
  }, [open, initialTab]);

  useEffect(() => {
    if (!open) return;
    void loadSettings();
  }, [open, loadSettings]);

  useEffect(() => {
    if (!open || activeTab !== 'runtime') return;
    void loadBalance();
  }, [open, activeTab, loadBalance]);

  useEffect(() => {
    if (!open) return;
    const handleKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') {
        e.stopPropagation();
        onClose();
      }
    };
    window.addEventListener('keydown', handleKeyDown);
    return () => window.removeEventListener('keydown', handleKeyDown);
  }, [open, onClose]);

  if (!open) return null;

  const handleChanged = async (toast?: string) => {
    await onSettingsChanged(toast);
    await loadSettings();
  };

  const handleSaveMaxSteps = async () => {
    if (readonlyMode) return;
    const parsed = Number(maxStepsInput.trim());
    if (!Number.isInteger(parsed) || parsed < 1 || parsed > 500) {
      setMaxStepsError(t('settings.general.maxStepsInvalid'));
      return;
    }
    setMaxStepsSaving(true);
    setMaxStepsError(null);
    try {
      await updateAgentSettings({ maxStepsPerTurn: parsed });
      await handleChanged(t('toast.settingsSaved'));
    } catch (err) {
      setMaxStepsError(err instanceof Error ? err.message : 'Failed to save max steps');
    } finally {
      setMaxStepsSaving(false);
    }
  };

  const handleSaveWebSearch = async () => {
    if (readonlyMode) return;
    setWsSaving(true);
    setWsError(null);
    try {
      await updateWebSearchSettings({
        enabled: wsEnabled,
        deepseekApiKey: wsApiKey.trim() || undefined,
        clearApiKey: wsClearKey,
        deepseekBaseUrl: wsBaseUrl.trim() || undefined,
      });
      await handleChanged(t('toast.settingsSaved'));
      await loadBalance();
    } catch (err) {
      setWsError(err instanceof Error ? err.message : 'Failed to save web search settings');
    } finally {
      setWsSaving(false);
    }
  };

  const handleReload = async () => {
    setReloadingSkills(true);
    try {
      await onReloadSkills();
    } finally {
      setReloadingSkills(false);
    }
  };

  const tabs: Array<{ id: SettingsTab; label: string; icon: React.ReactNode }> = [
    { id: 'general', label: t('settings.tab.general'), icon: <Settings className="w-4 h-4 shrink-0" /> },
    { id: 'providers', label: t('settings.tab.providers'), icon: <Boxes className="w-4 h-4 shrink-0" /> },
    { id: 'runtime', label: t('settings.tab.runtime'), icon: <Cpu className="w-4 h-4 shrink-0" /> },
    { id: 'mcp', label: t('settings.tab.mcp'), icon: <Plug className="w-4 h-4 shrink-0" /> },
    { id: 'skills', label: t('settings.tab.skills'), icon: <BookOpen className="w-4 h-4 shrink-0" /> },
  ];

  const permissionLabel = (modeId: string, fallback: string): string => {
    const key = `composer.permission.${modeId}` as MessageKey;
    const translated = t(key);
    return translated !== key ? translated : fallback;
  };

  const wsMeta = settingsData?.webSearch;
  const wsSourceBadge =
    wsMeta?.source === 'ui'
      ? t('settings.runtime.webToolsSourceUi')
      : wsMeta?.source === 'env'
        ? t('settings.runtime.webToolsSourceEnv')
        : t('settings.runtime.webToolsSourceNone');

  return createPortal(
    <div
      className="fixed inset-0 z-50 flex items-center justify-center sm:p-4"
      role="presentation"
    >
      <div
        className="absolute inset-0 bg-black/45 backdrop-blur-[2px]"
        onClick={onClose}
        aria-hidden="true"
      />

      <div
        role="dialog"
        aria-modal="true"
        aria-label={t('settings.title')}
        className="relative z-10 modal-surface w-full h-full sm:h-[min(680px,calc(100dvh-2.5rem))] sm:max-w-3xl sm:rounded-2xl overflow-hidden flex flex-col sm:grid sm:grid-cols-[196px_minmax(0,1fr)] sm:grid-rows-[auto_minmax(0,1fr)]"
      >
        {/* Top Row */}
        <div className="flex items-center justify-between px-4 sm:px-5 pt-4 pb-2 sm:pb-3 sm:col-span-2 border-b border-[var(--border-l1)] shrink-0">
          <div className="flex items-center gap-2">
            <h2 className="text-base font-semibold text-[var(--label-primary)]">
              {t('settings.title')}
            </h2>
            {readonlyMode && (
              <span className="inline-flex items-center gap-1 px-2 py-0.5 rounded-full text-[10.5px] font-medium bg-amber-500/15 text-amber-700 dark:text-amber-300">
                <Lock className="w-3 h-3" />
                <span>Read-Only</span>
              </span>
            )}
          </div>
          <button
            type="button"
            onClick={onClose}
            aria-label={t('common.close')}
            className="w-7 h-7 inline-flex items-center justify-center rounded-lg text-[var(--label-secondary)] hover:text-[var(--label-primary)] hover:bg-[var(--bg-hover)] transition-colors cursor-pointer"
          >
            <X className="w-4 h-4" />
          </button>
        </div>

        {/* Left Navigation */}
        <nav className="shrink-0 sm:border-r border-b sm:border-b-0 border-[var(--border-l1)] px-3 py-2 sm:py-3 overflow-x-auto sm:overflow-y-auto no-scrollbar">
          <div className="flex sm:flex-col gap-1 min-w-max sm:min-w-0">
            {tabs.map((tab) => {
              const active = activeTab === tab.id;
              return (
                <button
                  key={tab.id}
                  type="button"
                  onClick={() => setActiveTab(tab.id)}
                  className={`flex items-center gap-2 px-3 py-2 rounded-xl text-[13px] font-medium whitespace-nowrap transition-colors cursor-pointer text-left ${
                    active
                      ? 'bg-[var(--bg-active)] text-[var(--label-primary)]'
                      : 'text-[var(--label-secondary)] hover:bg-[var(--bg-hover)] hover:text-[var(--label-primary)]'
                  }`}
                >
                  <span className={active ? 'text-[var(--label-primary)]' : 'text-[var(--label-tertiary)]'}>
                    {tab.icon}
                  </span>
                  <span>{tab.label}</span>
                </button>
              );
            })}
          </div>
        </nav>

        {/* Body */}
        <div className="flex-1 min-h-0 overflow-y-auto px-4 sm:px-6 py-4 space-y-5">
          {readonlyMode && activeTab !== 'general' && activeTab !== 'skills' && (
            <div className="p-2.5 rounded-xl border border-amber-500/30 bg-amber-500/10 text-xs text-amber-800 dark:text-amber-300 flex items-center gap-2">
              <Lock className="w-4 h-4 shrink-0" />
              <span>{t('settings.readonlyBanner')}</span>
            </div>
          )}

          {settingsError && (
            <div className="p-2.5 rounded-xl border border-rose-500/30 bg-rose-500/10 text-xs text-rose-700 dark:text-rose-300">
              {settingsError}
            </div>
          )}

          {activeTab === 'general' && (
            <>
              <SettingRow
                title={t('settings.general.appearance')}
                description={t('settings.general.appearanceDesc')}
              >
                <SegmentedControl<ThemeMode>
                  value={preferences.theme}
                  onChange={(theme) => onUpdatePreferences({ theme })}
                  options={[
                    { value: 'system', label: t('settings.general.theme.system'), icon: <Monitor className="w-3.5 h-3.5" /> },
                    { value: 'light', label: t('settings.general.theme.light'), icon: <Sun className="w-3.5 h-3.5" /> },
                    { value: 'dark', label: t('settings.general.theme.dark'), icon: <Moon className="w-3.5 h-3.5" /> },
                  ]}
                />
              </SettingRow>

              <SettingRow
                title={t('settings.general.language')}
                description={t('settings.general.languageDesc')}
              >
                <SegmentedControl<Locale>
                  value={preferences.locale}
                  onChange={(locale) => onUpdatePreferences({ locale })}
                  options={[
                    { value: 'zh', label: t('settings.general.lang.zh') },
                    { value: 'en', label: t('settings.general.lang.en') },
                  ]}
                />
              </SettingRow>

              <SettingRow
                title={t('settings.general.shortcut')}
                description={t('settings.general.shortcutDesc')}
              >
                <SegmentedControl<SendShortcut>
                  value={preferences.sendShortcut}
                  onChange={(sendShortcut) => onUpdatePreferences({ sendShortcut })}
                  options={[
                    { value: 'enter', label: t('settings.general.shortcut.enter') },
                    { value: 'mod+enter', label: t('settings.general.shortcut.modEnter') },
                  ]}
                />
              </SettingRow>

              <SettingRow
                title={t('settings.general.width')}
                description={t('settings.general.widthDesc')}
              >
                <SegmentedControl<ReadingWidth>
                  value={preferences.readingWidth}
                  onChange={(readingWidth) => onUpdatePreferences({ readingWidth })}
                  options={[
                    { value: 'standard', label: t('settings.general.width.standard') },
                    { value: 'wide', label: t('settings.general.width.wide') },
                  ]}
                />
              </SettingRow>

              <SettingRow
                title={t('settings.general.transcript')}
                description={t('settings.general.transcriptDesc')}
              >
                <SegmentedControl<TranscriptView>
                  value={preferences.transcriptView}
                  onChange={(transcriptView) => onUpdatePreferences({ transcriptView })}
                  options={[
                    { value: 'compact', label: t('settings.general.transcript.compact') },
                    { value: 'detailed', label: t('settings.general.transcript.detailed') },
                  ]}
                />
              </SettingRow>

              <div className="pt-1 space-y-2.5">
                <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-2.5 sm:gap-4">
                  <div className="min-w-0">
                    <div className="text-[13.5px] font-medium text-[var(--label-primary)]">
                      {t('settings.general.maxSteps')}
                    </div>
                    <div className="text-xs text-[var(--label-tertiary)] mt-0.5 leading-snug">
                      {t('settings.general.maxStepsDesc')}
                    </div>
                  </div>
                  <div className="flex flex-wrap items-center gap-1.5 shrink-0">
                    <div className="inline-flex items-center gap-1 p-0.5 rounded-xl bg-[var(--bg-elevated)] border border-[var(--border-l1)]">
                      {[32, 64, 128, 256].map((preset) => {
                        const active = Number(maxStepsInput) === preset;
                        return (
                          <button
                            key={preset}
                            type="button"
                            disabled={readonlyMode}
                            onClick={() => {
                              setMaxStepsInput(String(preset));
                              setMaxStepsError(null);
                            }}
                            className={`px-2 py-1 rounded-lg font-mono text-[11px] font-medium transition-colors cursor-pointer disabled:opacity-40 disabled:cursor-not-allowed ${
                              active
                                ? 'bg-[var(--bg-surface)] text-[var(--label-primary)] shadow-xs'
                                : 'text-[var(--label-tertiary)] hover:text-[var(--label-primary)]'
                            }`}
                          >
                            {preset}
                          </button>
                        );
                      })}
                    </div>
                    <input
                      type="number"
                      min={1}
                      max={500}
                      disabled={readonlyMode}
                      aria-label={t('settings.general.maxSteps')}
                      value={maxStepsInput}
                      onChange={(e) => {
                        setMaxStepsInput(e.target.value);
                        setMaxStepsError(null);
                      }}
                      className="w-20 h-8 px-2.5 rounded-xl text-xs font-mono tabular-nums bg-[var(--bg-elevated)] border border-[var(--border-l2)] text-[var(--label-primary)] disabled:opacity-50 focus:outline-none focus:border-[var(--accent-primary)]"
                    />
                    <button
                      type="button"
                      disabled={readonlyMode || maxStepsSaving}
                      onClick={() => void handleSaveMaxSteps()}
                      className="h-8 px-3 rounded-xl text-xs font-medium bg-[var(--accent-primary)] hover:bg-[var(--accent-primary-hover)] text-white disabled:opacity-40 disabled:cursor-not-allowed cursor-pointer"
                    >
                      {maxStepsSaving ? t('common.saving') : t('common.save')}
                    </button>
                  </div>
                </div>
                {maxStepsError && (
                  <div className="text-[11px] text-rose-600 dark:text-rose-300">{maxStepsError}</div>
                )}
              </div>
            </>
          )}

          {activeTab === 'providers' && (
            <>
              {settingsLoading && !settingsData ? (
                <div className="text-xs text-[var(--label-caption)]">{t('common.loading')}</div>
              ) : (
                <ProvidersSettingsTab
                  readonlyMode={readonlyMode}
                  envProviders={settingsData?.providers.env ?? []}
                  uiProviders={settingsData?.providers.ui ?? []}
                  onChanged={handleChanged}
                  t={t}
                />
              )}
            </>
          )}

          {activeTab === 'runtime' && (
            <>
              {/* Active Model */}
              <div className="space-y-2">
                <div>
                  <div className="text-[13.5px] font-medium text-[var(--label-primary)]">
                    {t('settings.runtime.model')}
                  </div>
                  <div className="text-xs text-[var(--label-tertiary)] mt-0.5">
                    {t('settings.runtime.modelDesc')}
                  </div>
                </div>
                <select
                  aria-label={t('settings.runtime.model')}
                  value={activeModelId}
                  onChange={(e) => onChangeModel(e.target.value)}
                  className="w-full h-9 px-3 rounded-xl text-sm sm:text-xs font-medium bg-[var(--bg-elevated)] border border-[var(--border-l2)] text-[var(--label-primary)] focus:outline-none focus:border-[var(--accent-primary)] cursor-pointer"
                >
                  {models.map((m) => {
                    const caps = [
                      m.capabilities?.vision ? t('settings.providers.cap.vision') : null,
                      m.capabilities?.thinking ? t('settings.providers.cap.reasoning') : null,
                    ]
                      .filter(Boolean)
                      .join(' · ');
                    return (
                      <option key={m.id} value={m.id} className="bg-[var(--bg-surface)] text-[var(--label-primary)]">
                        {m.displayName} ({m.provider}){caps ? ` [${caps}]` : ''}
                      </option>
                    );
                  })}
                </select>
              </div>

              {/* Reasoning Effort */}
              <div className="space-y-2 pt-3 border-t border-[var(--border-l1)]">
                <div>
                  <div className="text-[13.5px] font-medium text-[var(--label-primary)]">
                    {t('settings.runtime.effort')}
                  </div>
                  <div className="text-xs text-[var(--label-tertiary)] mt-0.5">
                    {t('settings.runtime.effortDesc')}
                  </div>
                </div>
                <SegmentedControl<ReasoningEffort>
                  value={activeEffort}
                  onChange={onChangeEffort}
                  options={EFFORTS.map((eff) => ({
                    value: eff,
                    label: t(`composer.effort.full.${eff}` as MessageKey),
                  }))}
                />
              </div>

              {/* Permission Policy Cards */}
              <div className="space-y-2 pt-3 border-t border-[var(--border-l1)]">
                <div>
                  <div className="text-[13.5px] font-medium text-[var(--label-primary)]">
                    {t('settings.runtime.permission')}
                  </div>
                  <div className="text-xs text-[var(--label-tertiary)] mt-0.5">
                    {t('settings.runtime.permissionDesc')}
                  </div>
                </div>
                <div className="grid grid-cols-1 sm:grid-cols-2 gap-2">
                  {permissionModes.map((mode) => {
                    const active = mode.id === activePermissionMode;
                    return (
                      <button
                        key={mode.id}
                        type="button"
                        onClick={() => onChangePermission(mode.id)}
                        className={`p-3 rounded-xl border text-left transition-all cursor-pointer flex items-start justify-between gap-2 ${
                          active
                            ? 'border-[var(--accent-primary)] bg-[var(--accent-soft)]'
                            : 'border-[var(--border-l2)] bg-[var(--bg-elevated)]/60 hover:bg-[var(--bg-elevated)]'
                        }`}
                      >
                        <div className="flex items-start gap-2 min-w-0">
                          <span className="mt-0.5 shrink-0">
                            <PermissionShieldIcon modeId={mode.id} className="w-4 h-4" />
                          </span>
                          <div className="min-w-0">
                            <div className="text-xs font-semibold text-[var(--label-primary)]">
                              {permissionLabel(mode.id, mode.label)}
                            </div>
                            <div className="text-[11px] text-[var(--label-tertiary)] mt-0.5 leading-snug break-words">
                              {mode.description}
                            </div>
                          </div>
                        </div>
                        {active && <Check className="w-3.5 h-3.5 text-[var(--accent-primary)] shrink-0 mt-0.5" />}
                      </button>
                    );
                  })}
                </div>
              </div>

              {/* OS Sandbox Status */}
              <div className="pt-3 border-t border-[var(--border-l1)] space-y-3">
                <div className="p-3 rounded-xl border border-[var(--border-l2)] bg-[var(--bg-elevated)]/70 flex items-center justify-between gap-3">
                  <div className="flex items-start gap-2.5 min-w-0">
                    <ShieldCheck
                      className={`w-4 h-4 shrink-0 mt-0.5 ${
                        osSandboxEnabled ? 'text-emerald-500' : 'text-[var(--label-tertiary)]'
                      }`}
                    />
                    <div className="min-w-0">
                      <div className="text-xs font-medium text-[var(--label-primary)]">
                        {t('settings.runtime.sandbox')}
                      </div>
                      <div className="text-[11px] text-[var(--label-tertiary)] mt-0.5">
                        {t('settings.runtime.sandboxDesc')}
                      </div>
                    </div>
                  </div>
                  <span
                    className={`shrink-0 px-2.5 py-1 rounded-lg font-mono text-[11px] font-medium ${
                      osSandboxEnabled
                        ? 'bg-emerald-500/12 text-emerald-700 dark:text-emerald-300'
                        : 'bg-[var(--bg-active)] text-[var(--label-secondary)]'
                    }`}
                  >
                    {osSandboxEnabled
                      ? `${t('settings.runtime.sandboxEnabled')} (${osSandboxCapability})`
                      : `${t('settings.runtime.sandboxHost')} (${osSandboxCapability})`}
                  </span>
                </div>

                {/* DeepSeek Web Search & Fetch + Balance Configuration Card */}
                <div className="p-3.5 rounded-xl border border-[var(--border-l2)] bg-[var(--bg-elevated)]/70 space-y-3">
                  <div className="flex items-center justify-between gap-3">
                    <div className="flex items-start gap-2.5 min-w-0">
                      <Globe
                        className={`w-4 h-4 shrink-0 mt-0.5 ${
                          webToolsEnabled ? 'text-[var(--accent-primary)]' : 'text-[var(--label-tertiary)]'
                        }`}
                      />
                      <div className="min-w-0">
                        <div className="flex items-center gap-2 flex-wrap">
                          <span className="text-xs font-medium text-[var(--label-primary)]">
                            {t('settings.runtime.webTools')}
                          </span>
                          <span className="px-1.5 py-0.5 rounded font-mono text-[10px] bg-[var(--bg-active)] text-[var(--label-secondary)]">
                            {wsSourceBadge}
                          </span>
                        </div>
                        <div className="text-[11px] text-[var(--label-tertiary)] mt-0.5">
                          {t('settings.runtime.webToolsDesc')}
                        </div>
                      </div>
                    </div>
                    <span
                      className={`shrink-0 px-2.5 py-1 rounded-lg font-mono text-[11px] font-medium ${
                        webToolsEnabled
                          ? 'bg-emerald-500/12 text-emerald-700 dark:text-emerald-300'
                          : 'bg-[var(--bg-active)] text-[var(--label-secondary)]'
                      }`}
                    >
                      {webToolsEnabled
                        ? t('settings.runtime.webToolsEnabled')
                        : t('settings.runtime.webToolsDisabled')}
                    </span>
                  </div>

                  {/* Web Search Edit Controls */}
                  <div className="pt-2.5 border-t border-[var(--border-l1)] space-y-2.5">
                    <label className="flex items-center justify-between gap-2 cursor-pointer">
                      <span className="text-xs font-medium text-[var(--label-secondary)]">
                        {t('settings.runtime.webToolsToggle')}
                      </span>
                      <input
                        type="checkbox"
                        disabled={readonlyMode}
                        checked={wsEnabled}
                        onChange={(e) => setWsEnabled(e.target.checked)}
                        className="rounded border-[var(--border-l3)]"
                      />
                    </label>

                    <div className="grid grid-cols-1 sm:grid-cols-2 gap-2.5">
                      <div className="space-y-1">
                        <div className="flex items-center justify-between">
                          <span className="text-[11px] font-medium text-[var(--label-secondary)]">
                            {t('settings.runtime.webToolsApiKey')}
                          </span>
                          {wsMeta?.hasUiApiKey && !wsClearKey && !readonlyMode && (
                            <button
                              type="button"
                              onClick={() => {
                                setWsClearKey(true);
                                setWsApiKey('');
                              }}
                              className="text-[10.5px] text-rose-500 hover:underline cursor-pointer"
                            >
                              {t('common.clear')}
                            </button>
                          )}
                        </div>
                        <div className="relative">
                          <input
                            type={wsShowKey ? 'text' : 'password'}
                            disabled={readonlyMode}
                            value={wsApiKey}
                            onChange={(e) => {
                              setWsApiKey(e.target.value);
                              setWsClearKey(false);
                            }}
                            placeholder={
                              wsMeta?.hasApiKey && !wsClearKey
                                ? t('settings.providers.form.apiKeyKeepHint', {
                                    masked: wsMeta.maskedApiKey ?? '****',
                                  })
                                : 'sk-...'
                            }
                            className="w-full h-8 pl-2.5 pr-8 rounded-lg text-xs font-mono bg-[var(--bg-surface)] border border-[var(--border-l2)] text-[var(--label-primary)] disabled:opacity-50"
                          />
                          <button
                            type="button"
                            onClick={() => setWsShowKey((s) => !s)}
                            className="absolute right-2 top-1/2 -translate-y-1/2 text-[var(--label-tertiary)] hover:text-[var(--label-primary)] cursor-pointer"
                          >
                            {wsShowKey ? <EyeOff className="w-3.5 h-3.5" /> : <Eye className="w-3.5 h-3.5" />}
                          </button>
                        </div>
                      </div>

                      <label className="space-y-1">
                        <span className="block text-[11px] font-medium text-[var(--label-secondary)]">
                          {t('settings.runtime.webToolsBaseUrl')}
                        </span>
                        <input
                          type="url"
                          disabled={readonlyMode}
                          value={wsBaseUrl}
                          onChange={(e) => setWsBaseUrl(e.target.value)}
                          placeholder="https://api.deepseek.com/v1/tools"
                          className="w-full h-8 px-2.5 rounded-lg text-xs font-mono bg-[var(--bg-surface)] border border-[var(--border-l2)] text-[var(--label-primary)] disabled:opacity-50"
                        />
                      </label>
                    </div>

                    {wsError && (
                      <div className="text-[11px] text-rose-600 dark:text-rose-300">{wsError}</div>
                    )}

                    <div className="flex justify-end">
                      <button
                        type="button"
                        disabled={readonlyMode || wsSaving}
                        onClick={() => void handleSaveWebSearch()}
                        className="px-3 py-1.5 rounded-lg text-xs font-medium bg-[var(--accent-primary)] hover:bg-[var(--accent-primary-hover)] text-white disabled:opacity-40 cursor-pointer"
                      >
                        {wsSaving ? t('common.saving') : t('common.save')}
                      </button>
                    </div>
                  </div>

                  {/* Live Balance */}
                  <div className="pt-2.5 border-t border-[var(--border-l1)] flex items-start justify-between gap-3">
                    <div className="flex items-start gap-2.5 min-w-0">
                      <Wallet className="w-4 h-4 shrink-0 mt-0.5 text-[var(--label-tertiary)]" />
                      <div className="min-w-0">
                        <div className="text-xs font-medium text-[var(--label-primary)]">
                          {t('settings.runtime.balance')}
                        </div>
                        <div className="text-[11px] text-[var(--label-tertiary)] mt-0.5">
                          {webToolsEnabled
                            ? t('settings.runtime.balanceDesc')
                            : t('settings.runtime.balanceNotConfigured')}
                        </div>
                        {balanceLoading && !balance && (
                          <div className="text-[11px] text-[var(--label-caption)] mt-1.5">
                            {t('common.loading')}
                          </div>
                        )}
                        {balance && balance.configured && balance.balances.length > 0 && (
                          <div className="mt-2 flex flex-wrap gap-2">
                            {balance.balances.map((entry, idx) => (
                              <div
                                key={`${entry.currency}-${idx}`}
                                className="px-2.5 py-1.5 rounded-lg bg-[var(--bg-surface)] border border-[var(--border-l2)]"
                              >
                                <div className="font-mono tabular-nums text-xs font-semibold text-[var(--label-primary)]">
                                  {formatBalanceAmount(entry.currency, entry.totalBalance)}
                                </div>
                                <div className="text-[10.5px] font-mono tabular-nums text-[var(--label-caption)] mt-0.5">
                                  {t('settings.runtime.balanceToppedUp', { amount: entry.toppedUpBalance })} ·{' '}
                                  {t('settings.runtime.balanceGranted', { amount: entry.grantedBalance })}
                                </div>
                              </div>
                            ))}
                          </div>
                        )}
                        {balance && balance.configured && balance.error && (
                          <div className="mt-1.5 text-[11px] text-rose-600 dark:text-rose-300 break-words">
                            {balance.error}
                          </div>
                        )}
                        {balance && balance.configured && !balance.error && balance.balances.length === 0 && (
                          <div className="mt-1.5 text-[11px] text-[var(--label-caption)]">
                            {t('settings.runtime.balanceUnavailable')}
                          </div>
                        )}
                      </div>
                    </div>

                    {webToolsEnabled && (
                      <button
                        type="button"
                        disabled={balanceLoading}
                        onClick={() => void loadBalance()}
                        title={t('common.refresh')}
                        aria-label={t('common.refresh')}
                        className="inline-flex items-center gap-1.5 px-2.5 py-1.5 rounded-lg text-xs font-medium border border-[var(--border-l2)] bg-[var(--bg-surface)] hover:bg-[var(--bg-hover)] text-[var(--label-primary)] transition-colors cursor-pointer shrink-0 disabled:opacity-50"
                      >
                        <RefreshCw className={`w-3.5 h-3.5 ${balanceLoading ? 'animate-spin' : ''}`} />
                        <span>{t('common.refresh')}</span>
                      </button>
                    )}
                  </div>
                </div>
              </div>
            </>
          )}

          {activeTab === 'mcp' && (
            <>
              {settingsLoading && !settingsData ? (
                <div className="text-xs text-[var(--label-caption)]">{t('common.loading')}</div>
              ) : (
                <McpSettingsTab
                  readonlyMode={readonlyMode}
                  mcpServers={settingsData?.mcpServers ?? []}
                  onChanged={handleChanged}
                  t={t}
                />
              )}
            </>
          )}

          {activeTab === 'skills' && (
            <div className="space-y-2.5">
              <div className="flex items-start justify-between gap-3">
                <div>
                  <div className="text-[13.5px] font-medium text-[var(--label-primary)]">
                    {t('settings.skills.heading')} ({skills.length})
                  </div>
                  <div className="text-xs text-[var(--label-tertiary)] mt-0.5">
                    {t('settings.skills.desc', { profile: activeProfileName })}
                  </div>
                </div>
                <button
                  type="button"
                  disabled={reloadingSkills}
                  onClick={() => void handleReload()}
                  className="inline-flex items-center gap-1.5 px-2.5 py-1.5 rounded-lg text-xs font-medium border border-[var(--border-l2)] bg-[var(--bg-elevated)] hover:bg-[var(--bg-active)] text-[var(--label-primary)] transition-colors cursor-pointer shrink-0"
                >
                  <RefreshCw className={`w-3.5 h-3.5 ${reloadingSkills ? 'animate-spin' : ''}`} />
                  <span>{t('inspector.reloadSkills')}</span>
                </button>
              </div>

              {skills.length === 0 ? (
                <div className="p-3 rounded-xl border border-[var(--border-l2)] bg-[var(--bg-elevated)]/50 text-xs text-[var(--label-tertiary)]">
                  {t('settings.skills.empty')}
                </div>
              ) : (
                <div className="space-y-2">
                  {skills.map((skill) => (
                    <div
                      key={skill.name}
                      className="p-3 rounded-xl border border-[var(--border-l2)] bg-[var(--bg-elevated)]/60"
                    >
                      <div className="flex items-center justify-between gap-2">
                        <span className="font-mono text-xs font-semibold text-[var(--label-primary)] truncate">
                          {skill.name}
                        </span>
                        {skill.resources.length > 0 && (
                          <span className="text-[10.5px] font-mono px-1.5 py-0.5 rounded bg-[var(--bg-active)] text-[var(--label-secondary)] shrink-0">
                            {skill.resources.length} res
                          </span>
                        )}
                      </div>
                      <p className="text-xs text-[var(--label-tertiary)] mt-1 leading-relaxed break-words">
                        {skill.description}
                      </p>
                    </div>
                  ))}
                </div>
              )}
            </div>
          )}
        </div>
      </div>
    </div>,
    document.body,
  );
};

function formatBalanceAmount(currency: string, total: string): string {
  const code = currency.toUpperCase();
  if (code === 'CNY') return `¥${total} CNY`;
  if (code === 'USD') return `$${total} USD`;
  return `${total} ${code}`;
}

const SettingRow: React.FC<{
  title: string;
  description: string;
  children: React.ReactNode;
}> = ({ title, description, children }) => (
  <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-2.5 sm:gap-4 pb-4 border-b border-[var(--border-l1)] last:border-b-0 last:pb-0">
    <div className="min-w-0">
      <div className="text-[13.5px] font-medium text-[var(--label-primary)]">{title}</div>
      <div className="text-xs text-[var(--label-tertiary)] mt-0.5 leading-snug">{description}</div>
    </div>
    <div className="shrink-0">{children}</div>
  </div>
);

function SegmentedControl<T extends string>({
  value,
  onChange,
  options,
}: {
  value: T;
  onChange: (next: T) => void;
  options: Array<{ value: T; label: string; icon?: React.ReactNode }>;
}) {
  return (
    <div className="inline-flex flex-wrap sm:flex-nowrap items-center gap-0.5 p-1 rounded-xl bg-[var(--bg-elevated)] border border-[var(--border-l1)] max-w-full">
      {options.map((opt) => {
        const active = opt.value === value;
        return (
          <button
            key={opt.value}
            type="button"
            onClick={() => onChange(opt.value)}
            className={`inline-flex items-center justify-center gap-1.5 px-2.5 py-1.5 rounded-lg text-xs font-medium whitespace-nowrap transition-all cursor-pointer ${
              active
                ? 'bg-[var(--bg-surface)] text-[var(--label-primary)] shadow-xs'
                : 'text-[var(--label-tertiary)] hover:text-[var(--label-primary)]'
            }`}
          >
            {opt.icon}
            <span>{opt.label}</span>
          </button>
        );
      })}
    </div>
  );
}
