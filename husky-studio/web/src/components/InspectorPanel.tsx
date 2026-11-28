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
  usage: TokenUsage;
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
  usage,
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
          className="fixed inset-0 z-30 bg-black/50 backdrop-blur-[1px] xl:hidden"
          onClick={onClose}
          aria-hidden="true"
        />
      )}
      <aside
        className={`fixed inset-y-0 right-0 z-40 w-[340px] max-w-[92vw] shadow-2xl transition-transform duration-200 ease-out xl:static xl:z-auto xl:w-[340px] xl:max-w-none xl:shadow-none xl:translate-x-0 shrink-0 h-full flex flex-col border-l border-slate-200 dark:border-[#1f2433] bg-slate-50 dark:bg-[#0e1118] xl:bg-slate-50/80 pr-[env(safe-area-inset-right)] pb-[env(safe-area-inset-bottom)] ${
          open ? 'translate-x-0' : 'translate-x-full pointer-events-none xl:hidden'
        }`}
      >
        {/* Tab Header */}
        <div className="px-2.5 py-2.5 border-b border-slate-200 dark:border-[#1f2433] flex items-center gap-1.5 min-w-0">
          <div className="flex-1 min-w-0 grid grid-cols-3 gap-1">
            <TabButton
              active={tab === 'workspace'}
              onClick={() => setTab('workspace')}
              icon={<FolderTree className="w-3.5 h-3.5 shrink-0" />}
              label="Workspace"
            />
            <TabButton
              active={tab === 'skills'}
              onClick={() => setTab('skills')}
              icon={<BookOpen className="w-3.5 h-3.5 shrink-0" />}
              label="Skills"
            />
            <TabButton
              active={tab === 'state'}
              onClick={() => setTab('state')}
              icon={<Activity className="w-3.5 h-3.5 shrink-0" />}
              label="State & Usage"
            />
          </div>
          <button
            type="button"
            onClick={onClose}
            aria-label="Close inspector"
            title="Close inspector"
            className="xl:hidden shrink-0 p-1.5 rounded-lg text-slate-500 dark:text-slate-400 hover:bg-slate-200/70 dark:hover:bg-[#1b2030] hover:text-slate-900 dark:hover:text-white transition-colors cursor-pointer"
          >
            <X className="w-4 h-4" />
          </button>
        </div>

        {/* Tab Body */}
        <div className="flex-1 min-h-0 overflow-y-auto overflow-x-hidden p-3 space-y-3 min-w-0 max-w-full">
          {tab === 'workspace' && (
            <div className="space-y-3 min-w-0 max-w-full">
              <div className="flex items-center justify-between gap-2">
                <span className="text-[11px] font-semibold uppercase tracking-wider text-slate-500 dark:text-slate-400 truncate">
                  Sandbox Files ({workspaceFiles.filter((f) => !f.directory).length})
                </span>
                <button
                  type="button"
                  onClick={onRefreshWorkspace}
                  className="inline-flex items-center gap-1 px-2 py-1 rounded text-[11px] text-slate-600 dark:text-slate-300 hover:bg-slate-200 dark:hover:bg-[#1b2030] transition-colors cursor-pointer shrink-0"
                >
                  <RefreshCw className="w-3 h-3" />
                  Refresh
                </button>
              </div>

              {profileId === 'business-support' && (
                <div className="p-2.5 rounded-lg border border-sky-500/30 bg-sky-500/8 text-[11.5px] text-sky-700 dark:text-sky-300 break-words">
                  The <strong>business-support</strong> profile has zero shell &amp; filesystem tools. Workspace shown is from the <code>coding-ops</code> sandbox.
                </div>
              )}

              <div className="rounded-lg border border-slate-200 dark:border-[#1f2433] bg-white dark:bg-[#12151e] max-h-56 overflow-y-auto divide-y divide-slate-100 dark:divide-[#1a1f2d]">
                {workspaceFiles.length === 0 ? (
                  <div className="p-3 text-xs text-slate-500">Workspace is empty.</div>
                ) : (
                  workspaceFiles.map((entry) => (
                    <button
                      key={entry.path}
                      type="button"
                      disabled={entry.directory}
                      onClick={() => onSelectWorkspaceFile(entry.path)}
                      className={`w-full flex items-center justify-between gap-2 px-2.5 py-1.5 text-left text-xs transition-colors ${
                        entry.directory
                          ? 'text-slate-500 dark:text-slate-400 cursor-default'
                          : selectedFile?.path === entry.path
                            ? 'bg-emerald-500/12 text-emerald-700 dark:text-emerald-300 cursor-pointer'
                            : 'hover:bg-slate-50 dark:hover:bg-[#161b26] text-slate-800 dark:text-slate-200 cursor-pointer'
                      }`}
                    >
                      <span className="flex items-center gap-1.5 min-w-0 font-mono text-[11.5px] truncate">
                        {entry.directory ? (
                          <Folder className="w-3.5 h-3.5 text-amber-500 shrink-0" />
                        ) : (
                          <FileText className="w-3.5 h-3.5 text-slate-400 shrink-0" />
                        )}
                        <span className="truncate">{entry.path}</span>
                      </span>
                      {!entry.directory && (
                        <span className="text-[10px] font-mono text-slate-400 shrink-0">
                          {formatBytes(entry.sizeBytes)}
                        </span>
                      )}
                    </button>
                  ))
                )}
              </div>

              {fileLoading && <div className="text-xs text-slate-500">Loading file...</div>}
              {fileError && (
                <div className="p-2.5 rounded-lg bg-rose-500/10 border border-rose-500/30 text-xs text-rose-600 dark:text-rose-300 break-words">
                  {fileError}
                </div>
              )}
              {selectedFile && !fileLoading && (
                <div className="rounded-lg border border-slate-200 dark:border-[#1f2433] bg-white dark:bg-[#090b10] overflow-hidden max-w-full">
                  <div className="px-3 py-1.5 bg-slate-100 dark:bg-[#12151e] border-b border-slate-200 dark:border-[#1f2433] flex items-center justify-between gap-2 text-[11px] font-mono text-slate-600 dark:text-slate-400">
                    <span className="truncate min-w-0">{selectedFile.path}</span>
                    <span className="shrink-0">{selectedFile.truncated ? '64 KiB preview' : formatBytes(selectedFile.bytes)}</span>
                  </div>
                  <div className="max-h-72 overflow-auto max-w-full text-[11.5px] font-mono leading-5">
                    {selectedFile.content.split('\n').map((line, i) => (
                      <div key={i} className="flex min-w-max">
                        <span className="select-none w-9 shrink-0 px-1.5 text-right text-slate-400 dark:text-slate-600 border-r border-slate-200 dark:border-[#1f2433]">
                          {i + 1}
                        </span>
                        <span className="px-2.5 whitespace-pre text-slate-800 dark:text-slate-200">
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
              <div className="p-2.5 rounded-lg border border-slate-200 dark:border-[#1f2433] bg-white dark:bg-[#12151e] flex items-center justify-between gap-2 min-w-0">
                <div className="flex items-center gap-2 text-xs shrink-0">
                  <ShieldCheck className="w-4 h-4 text-emerald-500 shrink-0" />
                  <span className="font-medium text-slate-800 dark:text-slate-200">OS Sandbox</span>
                </div>
                <span className="px-2 py-0.5 rounded font-mono text-[10.5px] bg-slate-100 dark:bg-[#1b2030] text-slate-700 dark:text-slate-300 truncate min-w-0">
                  {osSandboxEnabled ? osSandboxCapability : `HOST (${osSandboxCapability})`}
                </span>
              </div>

              {/* Available Skills */}
              <div className="flex items-center justify-between gap-2">
                <span className="text-[11px] font-semibold uppercase tracking-wider text-slate-500 dark:text-slate-400 truncate">
                  &lt;available_skills&gt; ({skills.length})
                </span>
                <button
                  type="button"
                  disabled={reloadingSkills}
                  onClick={() => void handleReload()}
                  className="inline-flex items-center gap-1 px-2 py-1 rounded text-[11px] text-slate-600 dark:text-slate-300 hover:bg-slate-200 dark:hover:bg-[#1b2030] transition-colors cursor-pointer shrink-0"
                >
                  <RefreshCw className={`w-3 h-3 ${reloadingSkills ? 'animate-spin' : ''}`} />
                  Reload Skills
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
                      className={`w-full text-left p-2.5 rounded-lg border transition-colors cursor-pointer ${
                        active
                          ? 'bg-emerald-500/10 border-emerald-500/40'
                          : 'bg-white dark:bg-[#12151e] border-slate-200 dark:border-[#1f2433] hover:border-slate-300 dark:hover:border-[#2d354b]'
                      }`}
                    >
                      <div className="flex items-center justify-between gap-2 min-w-0">
                        <span className="font-mono text-xs font-semibold text-slate-900 dark:text-white truncate">
                          {skill.name}
                        </span>
                        {skill.resources.length > 0 && (
                          <span className="text-[10px] font-mono px-1.5 py-0.5 rounded bg-slate-100 dark:bg-[#1b2030] text-slate-500 dark:text-slate-400 shrink-0">
                            {skill.resources.length} res
                          </span>
                        )}
                      </div>
                      <p className="text-[11.5px] text-slate-600 dark:text-slate-400 mt-1 line-clamp-2 break-words">
                        {skill.description}
                      </p>
                    </button>
                  );
                })}
              </div>

              {selectedSkill && (
                <div className="rounded-lg border border-slate-200 dark:border-[#1f2433] bg-white dark:bg-[#090b10] overflow-hidden max-w-full">
                  <div className="px-3 py-1.5 bg-slate-100 dark:bg-[#12151e] border-b border-slate-200 dark:border-[#1f2433] text-[11px] font-mono text-emerald-600 dark:text-emerald-400 truncate">
                    SKILL.md — {selectedSkill.name}
                  </div>
                  <pre className="p-2.5 text-[11.5px] font-mono text-slate-700 dark:text-slate-300 whitespace-pre-wrap break-words max-h-56 overflow-y-auto overflow-x-auto max-w-full">
                    {selectedSkill.body}
                  </pre>
                  {selectedSkill.resources.length > 0 && (
                    <div className="px-3 py-2 border-t border-slate-200 dark:border-[#1f2433] text-[11px] text-slate-500 dark:text-slate-400 space-y-1">
                      <div className="font-semibold uppercase text-[10px]">Resources</div>
                      {selectedSkill.resources.map((r) => (
                        <div key={r.relativePath} className="font-mono flex justify-between gap-2 min-w-0">
                          <span className="truncate">{r.relativePath}</span>
                          <span className="shrink-0">{formatBytes(r.sizeBytes)}</span>
                        </div>
                      ))}
                    </div>
                  )}
                </div>
              )}

              {/* MCP Tools */}
              <div className="pt-1">
                <div className="text-[11px] font-semibold uppercase tracking-wider text-slate-500 dark:text-slate-400 mb-1.5 flex items-center gap-1.5">
                  <Wrench className="w-3.5 h-3.5 shrink-0" />
                  MCP Tools ({mcpTools.length})
                </div>
                {mcpTools.length === 0 ? (
                  <div className="p-2.5 rounded-lg border border-slate-200 dark:border-[#1f2433] bg-white dark:bg-[#12151e] text-[11.5px] text-slate-500 break-words">
                    No MCP servers configured. Pass <code>--mcp-config mcp.json</code> to attach external tools.
                  </div>
                ) : (
                  <div className="space-y-1">
                    {mcpTools.map((t) => (
                      <div
                        key={t.name}
                        className="p-2 rounded-lg border border-slate-200 dark:border-[#1f2433] bg-white dark:bg-[#12151e] text-xs min-w-0"
                      >
                        <div className="font-mono font-medium text-slate-900 dark:text-white truncate">
                          {t.name}
                        </div>
                        <div className="text-[11px] text-slate-500 dark:text-slate-400 mt-0.5 break-words">
                          {t.description}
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
              {/* Token Usage Metrics */}
              <div>
                <div className="text-[11px] font-semibold uppercase tracking-wider text-slate-500 dark:text-slate-400 mb-2">
                  Session Token Usage
                </div>
                <div className="grid grid-cols-2 gap-2">
                  <MetricTile label="Input Tokens" value={usage.inputTokens} />
                  <MetricTile label="Output Tokens" value={usage.outputTokens} />
                  <MetricTile label="Cache Read" value={usage.cacheReadTokens} accent="emerald" />
                  <MetricTile label="Cache Write" value={usage.cacheWriteTokens} />
                </div>
              </div>

              {/* Projected Shared State (RFC 6902) */}
              <div className="min-w-0 max-w-full">
                <div className="text-[11px] font-semibold uppercase tracking-wider text-slate-500 dark:text-slate-400 mb-2">
                  Projected State (RFC 6902)
                </div>
                <pre className="p-3 rounded-lg border border-slate-200 dark:border-[#1f2433] bg-white dark:bg-[#090b10] text-[11.5px] font-mono text-slate-800 dark:text-emerald-300 overflow-x-auto max-w-full max-h-[420px]">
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
    className={`flex items-center justify-center gap-1 py-1.5 px-2 rounded-md text-[11px] font-medium transition-colors cursor-pointer ${
      active
        ? 'bg-white dark:bg-[#1b2030] text-slate-900 dark:text-white shadow-2xs'
        : 'text-slate-500 dark:text-slate-400 hover:text-slate-900 dark:hover:text-slate-200'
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
  <div className="p-2.5 rounded-lg border border-slate-200 dark:border-[#1f2433] bg-white dark:bg-[#12151e]">
    <div className="text-[10.5px] text-slate-500 dark:text-slate-400">{label}</div>
    <div
      className={`text-sm font-mono font-semibold mt-0.5 ${
        accent === 'emerald'
          ? 'text-emerald-600 dark:text-emerald-400'
          : 'text-slate-900 dark:text-white'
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
