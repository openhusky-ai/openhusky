import React, { useCallback, useEffect, useState } from 'react';
import { createPortal } from 'react-dom';
import {
  BookOpen,
  Check,
  Cpu,
  Globe,
  Monitor,
  Moon,
  RefreshCw,
  Settings,
  ShieldCheck,
  Sun,
  Wallet,
  Wrench,
  X,
} from 'lucide-react';
import { fetchDeepSeekBalance } from '../lib/api';
import type { MessageKey, TranslateFn } from '../lib/i18n';
import type {
  Locale,
  ReadingWidth,
  SendShortcut,
  StudioPreferences,
  ThemeMode,
  TranscriptView,
} from '../lib/preferences';
import type {
  DeepSeekBalanceResult,
  ModelMeta,
  PermissionModeMeta,
  ReasoningEffort,
  SkillMeta,
} from '../lib/types';
import { PermissionShieldIcon } from './InputBar';

export type SettingsTab = 'general' | 'runtime' | 'skills';

interface SettingsModalProps {
  open: boolean;
  onClose: () => void;
  preferences: StudioPreferences;
  onUpdatePreferences: (patch: Partial<StudioPreferences>) => void;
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
  mcpTools: Array<{ name: string; description: string; readOnly: boolean }>;
  onReloadSkills: () => Promise<void>;
  t: TranslateFn;
}

const EFFORTS: ReasoningEffort[] = ['NONE', 'LOW', 'MEDIUM', 'HIGH'];

export const SettingsModal: React.FC<SettingsModalProps> = ({
  open,
  onClose,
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
  mcpTools,
  onReloadSkills,
  t,
}) => {
  const [activeTab, setActiveTab] = useState<SettingsTab>('general');
  const [reloadingSkills, setReloadingSkills] = useState(false);
  const [balance, setBalance] = useState<DeepSeekBalanceResult | null>(null);
  const [balanceLoading, setBalanceLoading] = useState(false);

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
    if (!open || activeTab !== 'runtime') return;
    let active = true;
    setBalanceLoading(true);
    void fetchDeepSeekBalance()
      .then((res) => {
        if (active) setBalance(res);
      })
      .catch((err) => {
        if (active) {
          setBalance({
            configured: webToolsEnabled,
            available: false,
            balances: [],
            error: err instanceof Error ? err.message : 'Failed to load balance',
          });
        }
      })
      .finally(() => {
        if (active) setBalanceLoading(false);
      });
    return () => {
      active = false;
    };
  }, [open, activeTab, webToolsEnabled]);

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
    { id: 'runtime', label: t('settings.tab.runtime'), icon: <Cpu className="w-4 h-4 shrink-0" /> },
    { id: 'skills', label: t('settings.tab.skills'), icon: <BookOpen className="w-4 h-4 shrink-0" /> },
  ];

  const permissionLabel = (modeId: string, fallback: string): string => {
    const key = `composer.permission.${modeId}` as MessageKey;
    const translated = t(key);
    return translated !== key ? translated : fallback;
  };

  return createPortal(
    <div
      className="fixed inset-0 z-50 flex items-center justify-center sm:p-4"
      role="presentation"
    >
      {/* Backdrop mask */}
      <div
        className="absolute inset-0 bg-black/45 backdrop-blur-[2px]"
        onClick={onClose}
        aria-hidden="true"
      />

      {/* Responsive Modal: full-screen sheet on narrow phones, centered DSH panel on sm+ */}
      <div
        role="dialog"
        aria-modal="true"
        aria-label={t('settings.title')}
        className="relative z-10 modal-surface w-full h-full sm:h-[min(600px,calc(100dvh-2.5rem))] sm:max-w-2xl sm:rounded-2xl overflow-hidden flex flex-col sm:grid sm:grid-cols-[188px_minmax(0,1fr)] sm:grid-rows-[auto_minmax(0,1fr)]"
      >
        {/* Top Row: Title (desktop left) + Close button */}
        <div className="flex items-center justify-between px-4 sm:px-5 pt-4 pb-2 sm:pb-3 sm:col-span-2 border-b border-[var(--border-l1)] shrink-0">
          <h2 className="text-base font-semibold text-[var(--label-primary)]">
            {t('settings.title')}
          </h2>
          <button
            type="button"
            onClick={onClose}
            aria-label={t('common.close')}
            className="w-7 h-7 inline-flex items-center justify-center rounded-lg text-[var(--label-secondary)] hover:text-[var(--label-primary)] hover:bg-[var(--bg-hover)] transition-colors cursor-pointer"
          >
            <X className="w-4 h-4" />
          </button>
        </div>

        {/* Navigation: horizontal strip on < sm, left rail on sm+ */}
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

        {/* Active Section Body */}
        <div className="flex-1 min-h-0 overflow-y-auto px-4 sm:px-6 py-4 space-y-5">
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
                  {models.map((m) => (
                    <option key={m.id} value={m.id} className="bg-[var(--bg-surface)] text-[var(--label-primary)]">
                      {m.displayName} ({m.provider})
                    </option>
                  ))}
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
              <div className="pt-3 border-t border-[var(--border-l1)] space-y-2.5">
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

                {/* DeepSeek Web Search & Fetch + Balance */}
                <div className="p-3 rounded-xl border border-[var(--border-l2)] bg-[var(--bg-elevated)]/70 space-y-3">
                  <div className="flex items-center justify-between gap-3">
                    <div className="flex items-start gap-2.5 min-w-0">
                      <Globe
                        className={`w-4 h-4 shrink-0 mt-0.5 ${
                          webToolsEnabled ? 'text-[var(--accent-primary)]' : 'text-[var(--label-tertiary)]'
                        }`}
                      />
                      <div className="min-w-0">
                        <div className="text-xs font-medium text-[var(--label-primary)]">
                          {t('settings.runtime.webTools')}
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

          {activeTab === 'skills' && (
            <>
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

              <div className="space-y-2.5 pt-3 border-t border-[var(--border-l1)]">
                <div>
                  <div className="text-[13.5px] font-medium text-[var(--label-primary)] flex items-center gap-1.5">
                    <Wrench className="w-3.5 h-3.5 text-[var(--label-tertiary)]" />
                    <span>
                      {t('settings.skills.mcpHeading')} ({mcpTools.length})
                    </span>
                  </div>
                  <div className="text-xs text-[var(--label-tertiary)] mt-0.5">
                    {t('settings.skills.mcpDesc')}
                  </div>
                </div>

                {mcpTools.length === 0 ? (
                  <div className="p-3 rounded-xl border border-[var(--border-l2)] bg-[var(--bg-elevated)]/50 text-xs text-[var(--label-tertiary)] break-words">
                    {t('inspector.mcpEmpty')}
                  </div>
                ) : (
                  <div className="space-y-1.5">
                    {mcpTools.map((tool) => (
                      <div
                        key={tool.name}
                        className="p-2.5 rounded-xl border border-[var(--border-l2)] bg-[var(--bg-elevated)]/60"
                      >
                        <div className="font-mono text-xs font-medium text-[var(--label-primary)] truncate">
                          {tool.name}
                        </div>
                        <div className="text-[11.5px] text-[var(--label-tertiary)] mt-0.5 break-words">
                          {tool.description}
                        </div>
                      </div>
                    ))}
                  </div>
                )}
              </div>
            </>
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
