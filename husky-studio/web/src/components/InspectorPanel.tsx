import React, { useEffect, useState } from 'react';
import {
  Activity,
  BookOpen,
  FileText,
  Folder,
  FolderTree,
  RefreshCw,
  ShieldCheck,
  Wrench,
  X,
} from 'lucide-react';
import { formatCompactTokens, type TranslateFn } from '../lib/i18n';
import { billedInputTokens, formatCacheHitPercent, totalUsageTokens } from '../lib/tokenFormat';
import type {
  SkillDetail,
  SkillMeta,
  TokenUsage,
  WorkspaceFileContent,
  WorkspaceFileEntry,
} from '../lib/types';

interface InspectorPanelProps {
  open: boolean;
  onClose: () => void;
  profileId: string;
  osSandboxCapability: string;
  osSandboxEnabled: boolean;
  workspaceFiles: WorkspaceFileEntry[];
  selectedFile: WorkspaceFileContent | null;
  fileLoading: boolean;
  fileError: string | null;
  onRefreshWorkspace: () => void;
  onSelectWorkspaceFile: (path: string) => void;
  skills: SkillMeta[];
  selectedSkill: SkillDetail | null;
  onSelectSkill: (name: string) => void;
  onReloadSkills: () => Promise<void>;
  mcpTools: Array<{ name: string; description: string; readOnly: boolean }>;
  projectedState: Record<string, Record<string, unknown>>;
  contextTokens: number;
  contextWindow: number;
  usage: TokenUsage;
  t: TranslateFn;
}

type InspectorTab = 'workspace' | 'skills' | 'state';

export const InspectorPanel: React.FC<InspectorPanelProps> = ({
  open,
  onClose,
  profileId,
  osSandboxCapability,
  osSandboxEnabled,
  workspaceFiles,
  selectedFile,
  fileLoading,
  fileError,
  onRefreshWorkspace,
  onSelectWorkspaceFile,
  skills,
  selectedSkill,
  onSelectSkill,
  onReloadSkills,
  mcpTools,
  projectedState,
  contextTokens,
  contextWindow,
  usage,
  t,
}) => {
  const [tab, setTab] = useState<InspectorTab>(
    profileId === 'business-support' ? 'state' : 'workspace',
  );
  const [reloadingSkills, setReloadingSkills] = useState(false);

  useEffect(() => {
    setTab(profileId === 'business-support' ? 'state' : 'workspace');
  }, [profileId]);

  const handleReload = async () => {
    setReloadingSkills(true);
    try {
      await onReloadSkills();
    } finally {
      setReloadingSkills(false);
    }
  };

  return (
    <>
      {open && (
        <div
          className="fixed inset-0 z-30 bg-black/40 backdrop-blur-[2px] xl:hidden"
          onClick={onClose}
          aria-hidden="true"
        />
      )}
      <aside
        className={`fixed inset-y-0 right-0 z-40 w-[340px] max-w-[92vw] shadow-2xl transition-transform duration-200 ease-out xl:static xl:z-auto xl:w-[336px] xl:max-w-none xl:shadow-none xl:translate-x-0 shrink-0 h-full flex flex-col border-l border-[var(--border-l2)] bg-[var(--bg-sidebar)] pr-[env(safe-area-inset-right)] pb-[env(safe-area-inset-bottom)] ${
          open ? 'translate-x-0' : 'translate-x-full pointer-events-none xl:hidden'
        }`}
      >
        {/* Tab Header */}
        <div className="h-12 [@media(max-height:520px)]:h-10 px-2.5 border-b border-[var(--border-l2)] flex items-center gap-1.5 min-w-0 shrink-0">
          <div className="flex-1 min-w-0 grid grid-cols-3 gap-1 p-0.5 rounded-xl bg-[var(--bg-elevated)] border border-[var(--border-l1)]">
            <TabButton
              active={tab === 'workspace'}
              onClick={() => setTab('workspace')}
              icon={<FolderTree className="w-3.5 h-3.5 shrink-0" />}
              label={t('inspector.tab.workspace')}
            />
            <TabButton
              active={tab === 'skills'}
              onClick={() => setTab('skills')}
              icon={<BookOpen className="w-3.5 h-3.5 shrink-0" />}
              label={t('inspector.tab.skills')}
            />
            <TabButton
              active={tab === 'state'}
              onClick={() => setTab('state')}
              icon={<Activity className="w-3.5 h-3.5 shrink-0" />}
              label={t('inspector.tab.state')}
            />
          </div>
          <button
            type="button"
            onClick={onClose}
            aria-label={t('inspector.close')}
            title={t('inspector.close')}
            className="xl:hidden shrink-0 w-7 h-7 inline-flex items-center justify-center rounded-lg text-[var(--label-tertiary)] hover:bg-[var(--bg-hover)] hover:text-[var(--label-primary)] transition-colors cursor-pointer"
          >
            <X className="w-4 h-4" />
          </button>
        </div>

        {/* Tab Body */}
        <div className="flex-1 min-h-0 overflow-y-auto overflow-x-hidden p-3 space-y-3 min-w-0 max-w-full">
          {tab === 'workspace' && (
            <div className="space-y-3 min-w-0 max-w-full">
              <div className="flex items-center justify-between gap-2">
                <span className="text-[11px] font-medium uppercase tracking-wider text-[var(--label-caption)] truncate">
                  {t('inspector.sandboxFiles', {
                    count: workspaceFiles.filter((f) => !f.directory).length,
                  })}
                </span>
                <button
                  type="button"
                  onClick={onRefreshWorkspace}
                  className="inline-flex items-center gap-1 px-2 py-1 rounded-lg text-[11px] text-[var(--label-secondary)] hover:bg-[var(--bg-hover)] hover:text-[var(--label-primary)] transition-colors cursor-pointer shrink-0"
                >
                  <RefreshCw className="w-3 h-3" />
                  {t('common.refresh')}
                </button>
              </div>

              {profileId === 'business-support' && (
                <div className="p-2.5 rounded-xl border border-sky-500/25 bg-sky-500/8 text-[11.5px] text-sky-700 dark:text-sky-300 break-words">
                  {t('inspector.businessNotice')}
                </div>
              )}

              <div className="rounded-xl border border-[var(--border-l2)] bg-[var(--bg-surface)] max-h-56 overflow-y-auto divide-y divide-[var(--border-l1)]">
                {workspaceFiles.length === 0 ? (
                  <div className="p-3 text-xs text-[var(--label-caption)]">
                    {t('inspector.workspaceEmpty')}
                  </div>
                ) : (
                  workspaceFiles.map((entry) => (
                    <button
                      key={entry.path}
                      type="button"
                      disabled={entry.directory}
                      onClick={() => onSelectWorkspaceFile(entry.path)}
                      className={`w-full flex items-center justify-between gap-2 px-2.5 py-1.5 text-left text-xs transition-colors ${
                        entry.directory
                          ? 'text-[var(--label-caption)] cursor-default'
                          : selectedFile?.path === entry.path
                            ? 'bg-[var(--accent-soft)] text-[var(--accent-primary)] cursor-pointer'
                            : 'hover:bg-[var(--bg-hover)] text-[var(--label-primary)] cursor-pointer'
                      }`}
                    >
                      <span className="flex items-center gap-1.5 min-w-0 font-mono text-[11.5px] truncate">
                        {entry.directory ? (
                          <Folder className="w-3.5 h-3.5 text-amber-500 shrink-0" />
                        ) : (
                          <FileText className="w-3.5 h-3.5 text-[var(--label-caption)] shrink-0" />
                        )}
                        <span className="truncate">{entry.path}</span>
                      </span>
                      {!entry.directory && (
                        <span className="text-[10px] font-mono tabular-nums text-[var(--label-caption)] shrink-0">
                          {formatBytes(entry.sizeBytes)}
                        </span>
                      )}
                    </button>
                  ))
                )}
              </div>

              {fileLoading && (
                <div className="text-xs text-[var(--label-caption)]">{t('inspector.loadingFile')}</div>
              )}
              {fileError && (
                <div className="p-2.5 rounded-xl bg-rose-500/10 border border-rose-500/30 text-xs text-rose-600 dark:text-rose-300 break-words">
                  {fileError}
                </div>
              )}
              {selectedFile && !fileLoading && (
                <div className="rounded-xl border border-[var(--border-l2)] bg-[var(--bg-code)] overflow-hidden max-w-full">
                  <div className="px-3 py-1.5 bg-[var(--bg-elevated)] border-b border-[var(--border-l1)] flex items-center justify-between gap-2 text-[11px] font-mono text-[var(--label-tertiary)]">
                    <span className="truncate min-w-0">{selectedFile.path}</span>
                    <span className="shrink-0">
                      {selectedFile.truncated ? '64 KiB preview' : formatBytes(selectedFile.bytes)}
                    </span>
                  </div>
                  <div className="max-h-72 overflow-auto max-w-full text-[11.5px] font-mono leading-5">
                    {selectedFile.content.split('\n').map((line, i) => (
                      <div key={i} className="flex min-w-max">
                        <span className="select-none w-9 shrink-0 px-1.5 text-right text-[var(--label-caption)] border-r border-[var(--border-l1)] tabular-nums">
                          {i + 1}
                        </span>
                        <span className="px-2.5 whitespace-pre text-[var(--label-primary)]">
                          {line}
                        </span>
                      </div>
                    ))}
                  </div>
                </div>
              )}
            </div>
          )}

          {tab === 'skills' && (
            <div className="space-y-3 min-w-0 max-w-full">
              {/* OS Sandbox Badge */}
              <div className="p-2.5 rounded-xl border border-[var(--border-l2)] bg-[var(--bg-surface)] flex items-center justify-between gap-2 min-w-0">
                <div className="flex items-center gap-2 text-xs shrink-0">
                  <ShieldCheck className="w-4 h-4 text-emerald-500 shrink-0" />
                  <span className="font-medium text-[var(--label-primary)]">
                    {t('inspector.osSandbox')}
                  </span>
                </div>
                <span className="px-2 py-0.5 rounded-md font-mono text-[10.5px] bg-[var(--bg-elevated)] text-[var(--label-secondary)] truncate min-w-0">
                  {osSandboxEnabled ? osSandboxCapability : `HOST (${osSandboxCapability})`}
                </span>
              </div>

              {/* Available Skills */}
              <div className="flex items-center justify-between gap-2">
                <span className="text-[11px] font-medium uppercase tracking-wider text-[var(--label-caption)] truncate">
                  {t('inspector.availableSkills', { count: skills.length })}
                </span>
                <button
                  type="button"
                  disabled={reloadingSkills}
                  onClick={() => void handleReload()}
                  className="inline-flex items-center gap-1 px-2 py-1 rounded-lg text-[11px] text-[var(--label-secondary)] hover:bg-[var(--bg-hover)] hover:text-[var(--label-primary)] transition-colors cursor-pointer shrink-0"
                >
                  <RefreshCw className={`w-3 h-3 ${reloadingSkills ? 'animate-spin' : ''}`} />
                  {t('inspector.reloadSkills')}
                </button>
              </div>

              <div className="space-y-1.5">
                {skills.map((skill) => {
                  const active = selectedSkill?.name === skill.name;
                  return (
                    <button
                      key={skill.name}
                      type="button"
                      onClick={() => onSelectSkill(skill.name)}
                      className={`w-full text-left p-2.5 rounded-xl border transition-colors cursor-pointer ${
                        active
                          ? 'bg-[var(--accent-soft)] border-[var(--accent-primary)]/40'
                          : 'bg-[var(--bg-surface)] border-[var(--border-l2)] hover:border-[var(--border-l4)]'
                      }`}
                    >
                      <div className="flex items-center justify-between gap-2 min-w-0">
                        <span className="font-mono text-xs font-semibold text-[var(--label-primary)] truncate">
                          {skill.name}
                        </span>
                        {skill.resources.length > 0 && (
                          <span className="text-[10px] font-mono px-1.5 py-0.5 rounded bg-[var(--bg-elevated)] text-[var(--label-tertiary)] shrink-0">
                            {skill.resources.length} res
                          </span>
                        )}
                      </div>
                      <p className="text-[11.5px] text-[var(--label-tertiary)] mt-1 line-clamp-2 break-words">
                        {skill.description}
                      </p>
                    </button>
                  );
                })}
              </div>

              {selectedSkill && (
                <div className="rounded-xl border border-[var(--border-l2)] bg-[var(--bg-code)] overflow-hidden max-w-full">
                  <div className="px-3 py-1.5 bg-[var(--bg-elevated)] border-b border-[var(--border-l1)] text-[11px] font-mono text-emerald-600 dark:text-emerald-400 truncate">
                    SKILL.md — {selectedSkill.name}
                  </div>
                  <pre className="p-2.5 text-[11.5px] font-mono text-[var(--label-secondary)] whitespace-pre-wrap break-words max-h-56 overflow-y-auto overflow-x-auto max-w-full">
                    {selectedSkill.body}
                  </pre>
                  {selectedSkill.resources.length > 0 && (
                    <div className="px-3 py-2 border-t border-[var(--border-l1)] text-[11px] text-[var(--label-tertiary)] space-y-1">
                      <div className="font-semibold uppercase text-[10px]">
                        {t('inspector.resources')}
                      </div>
                      {selectedSkill.resources.map((r) => (
                        <div key={r.relativePath} className="font-mono flex justify-between gap-2 min-w-0">
                          <span className="truncate">{r.relativePath}</span>
                          <span className="shrink-0 tabular-nums">{formatBytes(r.sizeBytes)}</span>
                        </div>
                      ))}
                    </div>
                  )}
                </div>
              )}

              {/* MCP Tools */}
              <div className="pt-1">
                <div className="text-[11px] font-medium uppercase tracking-wider text-[var(--label-caption)] mb-1.5 flex items-center gap-1.5">
                  <Wrench className="w-3.5 h-3.5 shrink-0" />
                  {t('inspector.mcpTools', { count: mcpTools.length })}
                </div>
                {mcpTools.length === 0 ? (
                  <div className="p-2.5 rounded-xl border border-[var(--border-l2)] bg-[var(--bg-surface)] text-[11.5px] text-[var(--label-tertiary)] break-words">
                    {t('inspector.mcpEmpty')}
                  </div>
                ) : (
                  <div className="space-y-1.5">
                    {mcpTools.map((tool) => (
                      <div
                        key={tool.name}
                        className="p-2.5 rounded-xl border border-[var(--border-l2)] bg-[var(--bg-surface)] text-xs min-w-0"
                      >
                        <div className="font-mono font-medium text-[var(--label-primary)] truncate">
                          {tool.name}
                        </div>
                        <div className="text-[11px] text-[var(--label-tertiary)] mt-0.5 break-words">
                          {tool.description}
                        </div>
                      </div>
                    ))}
                  </div>
                )}
              </div>
            </div>
          )}

          {tab === 'state' && (
            <div className="space-y-3 min-w-0 max-w-full">
              {/* Current Context Window Occupancy */}
              <div>
                <div className="text-[11px] font-medium uppercase tracking-wider text-[var(--label-caption)] mb-2">
                  {t('inspector.currentContext')}
                </div>
                {(() => {
                  const safeWindow = contextWindow > 0 ? contextWindow : 128_000;
                  const safeCtx = Math.max(0, contextTokens);
                  const pct = Math.min(100, Math.max(0, Math.round((safeCtx / safeWindow) * 100)));
                  const barClass =
                    pct >= 85
                      ? 'bg-rose-500'
                      : pct >= 65
                        ? 'bg-amber-500'
                        : 'bg-[var(--accent-primary)]';
                  return (
                    <div className="p-2.5 rounded-xl border border-[var(--border-l2)] bg-[var(--bg-surface)] space-y-1.5">
                      <div className="flex items-baseline justify-between gap-2 text-xs font-mono tabular-nums">
                        <span className="font-semibold text-[var(--label-primary)]">
                          {safeCtx.toLocaleString()} / {formatCompactTokens(safeWindow)}
                        </span>
                        <span className="text-[11px] text-[var(--label-tertiary)]">{pct}%</span>
                      </div>
                      <div className="h-1.5 w-full rounded-full bg-[var(--border-l2)] overflow-hidden">
                        <div className={`h-full rounded-full transition-all ${barClass}`} style={{ width: `${pct}%` }} />
                      </div>
                    </div>
                  );
                })()}
              </div>

              {/* Cumulative Session Token Usage Metrics */}
              <div>
                <div className="text-[11px] font-medium uppercase tracking-wider text-[var(--label-caption)] mb-2">
                  {t('inspector.tokenUsage')}
                </div>
                {(() => {
                  const total = totalUsageTokens(usage);
                  const cacheHit = formatCacheHitPercent(
                    usage.cacheReadTokens,
                    billedInputTokens(usage),
                    1,
                  );
                  return (
                    <div className="space-y-2">
                      <div className="p-2.5 rounded-xl border border-[var(--border-l2)] bg-[var(--bg-surface)] flex items-baseline justify-between gap-2">
                        <div className="min-w-0">
                          <div className="text-[10.5px] text-[var(--label-caption)] truncate">
                            {t('inspector.metric.total')}
                          </div>
                          <div className="text-sm font-mono font-semibold tabular-nums mt-0.5 text-[var(--label-primary)]">
                            {total.toLocaleString()}
                          </div>
                        </div>
                        {cacheHit !== null && (
                          <div className="text-right shrink-0">
                            <div className="text-[10.5px] text-[var(--label-caption)]">
                              {t('inspector.metric.cacheHit')}
                            </div>
                            <div className="text-sm font-mono font-semibold tabular-nums mt-0.5 text-emerald-600 dark:text-emerald-400">
                              {cacheHit}%
                            </div>
                          </div>
                        )}
                      </div>
                      <div className="grid grid-cols-2 gap-2">
                        <MetricTile label={t('inspector.metric.input')} value={usage.inputTokens} />
                        <MetricTile label={t('inspector.metric.output')} value={usage.outputTokens} />
                        <MetricTile
                          label={t('inspector.metric.cacheRead')}
                          value={usage.cacheReadTokens}
                          accent="emerald"
                        />
                        <MetricTile label={t('inspector.metric.cacheWrite')} value={usage.cacheWriteTokens} />
                      </div>
                    </div>
                  );
                })()}
              </div>

              {/* Projected Shared State (RFC 6902) */}
              <div className="min-w-0 max-w-full">
                <div className="text-[11px] font-medium uppercase tracking-wider text-[var(--label-caption)] mb-2">
                  {t('inspector.projectedState')}
                </div>
                <pre className="p-3 rounded-xl border border-[var(--border-l2)] bg-[var(--bg-code)] text-[11.5px] font-mono text-[var(--label-primary)] dark:text-emerald-300 overflow-x-auto max-w-full max-h-[420px]">
                  {Object.keys(projectedState).length === 0
                    ? '{}'
                    : JSON.stringify(projectedState, null, 2)}
                </pre>
              </div>
            </div>
          )}
        </div>
      </aside>
    </>
  );
};

const TabButton: React.FC<{
  active: boolean;
  onClick: () => void;
  icon: React.ReactNode;
  label: string;
}> = ({ active, onClick, icon, label }) => (
  <button
    type="button"
    onClick={onClick}
    className={`flex items-center justify-center gap-1 py-1.5 px-1.5 rounded-[9px] text-[11px] font-medium transition-all cursor-pointer ${
      active
        ? 'bg-[var(--bg-surface)] text-[var(--label-primary)] shadow-2xs'
        : 'text-[var(--label-tertiary)] hover:text-[var(--label-primary)]'
    }`}
  >
    {icon}
    <span className="truncate">{label}</span>
  </button>
);

const MetricTile: React.FC<{ label: string; value: number; accent?: 'emerald' }> = ({
  label,
  value,
  accent,
}) => (
  <div className="p-2.5 rounded-xl border border-[var(--border-l2)] bg-[var(--bg-surface)]">
    <div className="text-[10.5px] text-[var(--label-caption)] truncate">{label}</div>
    <div
      className={`text-sm font-mono font-semibold tabular-nums mt-0.5 ${
        accent === 'emerald'
          ? 'text-emerald-600 dark:text-emerald-400'
          : 'text-[var(--label-primary)]'
      }`}
    >
      {value.toLocaleString()}
    </div>
  </div>
);

function formatBytes(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
}
