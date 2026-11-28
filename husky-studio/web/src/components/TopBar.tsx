import React, { useState } from 'react';
import {
  Cpu,
  Menu,
  Minimize2,
  Moon,
  PanelRightClose,
  PanelRightOpen,
  Shield,
  SlidersHorizontal,
  Sun,
} from 'lucide-react';
import type { ModelMeta, PermissionModeMeta, ReasoningEffort, SessionSummary } from '../lib/types';

interface TopBarProps {
  session: SessionSummary | null;
  models: ModelMeta[];
  permissionModes: PermissionModeMeta[];
  activeModelId: string;
  activeEffort: ReasoningEffort;
  activePermissionMode: string;
  isRunning: boolean;
  compacting: boolean;
  darkMode: boolean;
  inspectorOpen: boolean;
  onOpenSidebar: () => void;
  onChangeModel: (modelId: string) => void;
  onChangeEffort: (effort: ReasoningEffort) => void;
  onChangePermission: (mode: string) => void;
  onCompact: () => void;
  onToggleTheme: () => void;
  onToggleInspector: () => void;
}

const EFFORTS: ReasoningEffort[] = ['NONE', 'LOW', 'MEDIUM', 'HIGH'];

export const TopBar: React.FC<TopBarProps> = ({
  session,
  models,
  permissionModes,
  activeModelId,
  activeEffort,
  activePermissionMode,
  isRunning,
  compacting,
  darkMode,
  inspectorOpen,
  onOpenSidebar,
  onChangeModel,
  onChangeEffort,
  onChangePermission,
  onCompact,
  onToggleTheme,
  onToggleInspector,
}) => {
  const [shortControlsOpen, setShortControlsOpen] = useState(false);

  return (
    <header className="shrink-0 px-3 sm:px-4 py-2 [@media(max-height:520px)]:py-1.5 border-b border-slate-200 dark:border-[#1f2433] bg-white/80 dark:bg-[#0e1118]/90 backdrop-blur-sm space-y-2 [@media(max-height:520px)]:space-y-1.5 min-w-0 max-w-full">
      {/* Row 1: Hamburger (mobile/tablet), Session Title, Profile badge, and Right-aligned Utility Buttons */}
      <div className="flex items-center justify-between gap-2 sm:gap-3 min-w-0">
        <div className="flex items-center gap-2 sm:gap-2.5 min-w-0">
          <button
            type="button"
            onClick={onOpenSidebar}
            aria-label="Open sessions sidebar"
            title="Open sessions sidebar"
            className="lg:hidden shrink-0 p-1.5 rounded-lg bg-slate-100 dark:bg-[#12151e] hover:bg-slate-200 dark:hover:bg-[#1b2030] border border-slate-200 dark:border-[#1f2433] text-slate-700 dark:text-slate-200 transition-colors cursor-pointer"
          >
            <Menu className="w-4 h-4" />
          </button>
          <h1 className="text-sm font-semibold text-slate-900 dark:text-white truncate min-w-0">
            {session?.title || 'New Session'}
          </h1>
          {session && (
            <span
              className={`hidden sm:inline-flex shrink-0 whitespace-nowrap px-2 py-0.5 rounded-full text-[10.5px] font-medium ${
                session.profileId === 'coding-ops'
                  ? 'bg-emerald-500/12 text-emerald-600 dark:text-emerald-400'
                  : 'bg-sky-500/12 text-sky-600 dark:text-sky-400'
              }`}
            >
              {session.profileId}
            </span>
          )}
        </div>

        <div className="flex items-center gap-1.5 shrink-0">
          {/* Short-viewport Row 2 Controls Toggle */}
          <button
            type="button"
            onClick={() => setShortControlsOpen((prev) => !prev)}
            aria-expanded={shortControlsOpen}
            aria-label={shortControlsOpen ? 'Hide runtime controls' : 'Show runtime controls'}
            title={shortControlsOpen ? 'Hide runtime controls' : 'Show runtime controls'}
            className={`hidden [@media(max-height:520px)]:inline-flex items-center justify-center p-1.5 rounded-lg border transition-colors cursor-pointer ${
              shortControlsOpen
                ? 'bg-emerald-500/15 border-emerald-500/40 text-emerald-600 dark:text-emerald-400'
                : 'bg-slate-100 dark:bg-[#12151e] hover:bg-slate-200 dark:hover:bg-[#1b2030] border-slate-200 dark:border-[#1f2433] text-slate-600 dark:text-slate-300'
            }`}
          >
            <SlidersHorizontal className="w-3.5 h-3.5" />
          </button>

          {/* Compact Now */}
          <button
            type="button"
            disabled={!session || isRunning || compacting}
            onClick={onCompact}
            title="Compact branch context now"
            aria-label={compacting ? 'Compacting context' : 'Compact context'}
            className="inline-flex items-center gap-1.5 p-1.5 sm:px-2.5 sm:py-1 rounded-lg text-xs font-medium bg-slate-100 dark:bg-[#12151e] hover:bg-slate-200 dark:hover:bg-[#1b2030] border border-slate-200 dark:border-[#1f2433] text-slate-700 dark:text-slate-200 disabled:opacity-40 transition-colors cursor-pointer whitespace-nowrap"
          >
            <Minimize2 className="w-3.5 h-3.5 shrink-0" />
            <span className="hidden sm:inline">{compacting ? 'Compacting...' : 'Compact'}</span>
          </button>

          {/* Light / Dark Toggle */}
          <button
            type="button"
            onClick={onToggleTheme}
            title={darkMode ? 'Switch to light theme' : 'Switch to dark theme'}
            aria-label={darkMode ? 'Switch to light theme' : 'Switch to dark theme'}
            className="p-1.5 rounded-lg bg-slate-100 dark:bg-[#12151e] hover:bg-slate-200 dark:hover:bg-[#1b2030] border border-slate-200 dark:border-[#1f2433] text-slate-600 dark:text-slate-300 transition-colors cursor-pointer"
          >
            {darkMode ? <Sun className="w-3.5 h-3.5" /> : <Moon className="w-3.5 h-3.5" />}
          </button>

          {/* Inspector Toggle */}
          <button
            type="button"
            onClick={onToggleInspector}
            title={inspectorOpen ? 'Hide inspector' : 'Show inspector'}
            aria-label={inspectorOpen ? 'Hide inspector' : 'Show inspector'}
            className="p-1.5 rounded-lg bg-slate-100 dark:bg-[#12151e] hover:bg-slate-200 dark:hover:bg-[#1b2030] border border-slate-200 dark:border-[#1f2433] text-slate-600 dark:text-slate-300 transition-colors cursor-pointer"
          >
            {inspectorOpen ? <PanelRightClose className="w-3.5 h-3.5" /> : <PanelRightOpen className="w-3.5 h-3.5" />}
          </button>
        </div>
      </div>

      {/* Row 2: Live Runtime Controls (Model, Effort, Permission Policy) */}
      <div
        className={`${
          shortControlsOpen ? 'flex' : 'flex [@media(max-height:520px)]:hidden'
        } flex-nowrap overflow-x-auto no-scrollbar md:flex-wrap md:overflow-visible items-center gap-1.5 sm:gap-2 min-w-0 max-w-full`}
      >
        {/* Model selector */}
        <div className="flex items-center gap-1.5 px-2 py-1 rounded-lg bg-slate-100 dark:bg-[#12151e] border border-slate-200 dark:border-[#1f2433] shrink-0">
          <Cpu className="w-3.5 h-3.5 text-emerald-500 shrink-0" />
          <select
            aria-label="Model"
            value={activeModelId}
            onChange={(e) => onChangeModel(e.target.value)}
            className="bg-transparent text-xs font-medium text-slate-800 dark:text-slate-100 focus:outline-none cursor-pointer max-w-[160px] sm:max-w-[195px] truncate"
          >
            {models.map((m) => (
              <option key={m.id} value={m.id} className="bg-white dark:bg-[#12151e]">
                {m.displayName}
              </option>
            ))}
          </select>
        </div>

        {/* Reasoning Effort selector */}
        <select
          aria-label="Reasoning Effort"
          value={activeEffort}
          onChange={(e) => onChangeEffort(e.target.value as ReasoningEffort)}
          title="Reasoning Effort"
          className="px-2 py-1 rounded-lg text-xs font-mono bg-slate-100 dark:bg-[#12151e] border border-slate-200 dark:border-[#1f2433] text-slate-700 dark:text-slate-200 focus:outline-none cursor-pointer shrink-0 whitespace-nowrap"
        >
          {EFFORTS.map((eff) => (
            <option key={eff} value={eff} className="bg-white dark:bg-[#12151e]">
              {eff === 'NONE' ? 'Effort: Off' : `Effort: ${eff}`}
            </option>
          ))}
        </select>

        {/* Permission Mode segmented pill */}
        <div
          className="flex items-center gap-0.5 p-0.5 rounded-lg bg-slate-100 dark:bg-[#12151e] border border-slate-200 dark:border-[#1f2433] shrink-0 whitespace-nowrap"
          title="Permission Policy"
        >
          <Shield className="w-3.5 h-3.5 text-slate-400 mx-1.5 shrink-0" />
          {permissionModes.map((mode) => {
            const active = mode.id === activePermissionMode;
            return (
              <button
                key={mode.id}
                type="button"
                title={mode.description}
                onClick={() => onChangePermission(mode.id)}
                className={`px-2 py-0.5 rounded-md text-[11px] font-medium whitespace-nowrap transition-colors cursor-pointer ${
                  active
                    ? mode.id === 'full-access'
                      ? 'bg-rose-500/20 text-rose-600 dark:text-rose-300'
                      : mode.id === 'read-only'
                        ? 'bg-sky-500/20 text-sky-600 dark:text-sky-300'
                        : 'bg-emerald-500/20 text-emerald-700 dark:text-emerald-300'
                    : 'text-slate-500 dark:text-slate-400 hover:text-slate-900 dark:hover:text-slate-200'
                }`}
              >
                {mode.label}
              </button>
            );
          })}
        </div>
      </div>
    </header>
  );
};
