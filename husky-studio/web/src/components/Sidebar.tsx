import React from 'react';
import {
  Code2,
  GitBranch,
  Plus,
  Search,
  ShoppingBag,
  Trash2,
  X,
} from 'lucide-react';
import type { ProfileMeta, SessionSummary } from '../lib/types';

interface SidebarProps {
  profiles: ProfileMeta[];
  activeProfileId: string;
  onSelectProfile: (profileId: string) => void;
  sessions: SessionSummary[];
  activeSessionId: string | null;
  searchQuery: string;
  onSearchChange: (q: string) => void;
  onCreateSession: (profileId?: string) => void;
  onSelectSession: (sessionId: string) => void;
  onDeleteSession: (sessionId: string) => void;
  mobileOpen: boolean;
  onCloseMobile: () => void;
}

export const Sidebar: React.FC<SidebarProps> = ({
  profiles,
  activeProfileId,
  onSelectProfile,
  sessions,
  activeSessionId,
  searchQuery,
  onSearchChange,
  onCreateSession,
  onSelectSession,
  onDeleteSession,
  mobileOpen,
  onCloseMobile,
}) => {
  return (
    <>
      {mobileOpen && (
        <div
          className="fixed inset-0 z-30 bg-black/50 backdrop-blur-[1px] lg:hidden"
          onClick={onCloseMobile}
          aria-hidden="true"
        />
      )}
      <aside
        className={`fixed inset-y-0 left-0 z-40 w-[280px] max-w-[85vw] shadow-2xl transition-transform duration-200 ease-out lg:static lg:z-auto lg:w-[260px] xl:w-[272px] lg:max-w-none lg:shadow-none lg:translate-x-0 shrink-0 h-full flex flex-col border-r border-slate-200 dark:border-[#1f2433] bg-slate-50 dark:bg-[#0e1118] lg:bg-slate-50/80 pl-[env(safe-area-inset-left)] pb-[env(safe-area-inset-bottom)] ${
          mobileOpen ? 'translate-x-0' : '-translate-x-full pointer-events-none lg:pointer-events-auto'
        }`}
      >
        {/* Brand Header */}
        <div className="px-4 py-3.5 border-b border-slate-200 dark:border-[#1f2433] flex items-center justify-between gap-2">
          <div className="flex items-center gap-2.5 min-w-0">
            <div className="w-7 h-7 rounded-lg bg-emerald-500 flex items-center justify-center text-[#0b0d12] font-bold text-sm shadow-sm shrink-0">
              H
            </div>
            <div className="min-w-0">
              <div className="text-sm font-semibold tracking-tight text-slate-900 dark:text-white leading-none truncate">
                Husky Studio
              </div>
              <div className="text-[11px] text-slate-500 dark:text-slate-400 mt-0.5 truncate">
                Pure JDK 21 Workbench
              </div>
            </div>
          </div>
          <div className="flex items-center gap-1.5 shrink-0">
            <button
              type="button"
              onClick={() => onCreateSession(activeProfileId)}
              title="New session"
              className="inline-flex items-center gap-1 px-2.5 py-1.5 rounded-lg text-xs font-medium bg-emerald-600 hover:bg-emerald-500 text-white transition-colors cursor-pointer"
            >
              <Plus className="w-3.5 h-3.5" />
              New
            </button>
            <button
              type="button"
              onClick={onCloseMobile}
              aria-label="Close sidebar"
              title="Close sidebar"
              className="lg:hidden p-1.5 rounded-lg text-slate-500 dark:text-slate-400 hover:bg-slate-200/70 dark:hover:bg-[#1b2030] hover:text-slate-900 dark:hover:text-white transition-colors cursor-pointer"
            >
              <X className="w-4 h-4" />
            </button>
          </div>
        </div>

        {/* Profile Switcher */}
        <div className="px-3 pt-3 pb-2">
          <div className="text-[10px] font-semibold uppercase tracking-wider text-slate-500 dark:text-slate-400 px-1 mb-1.5">
            Agent Profile
          </div>
          <div className="grid grid-cols-2 gap-1 p-1 rounded-lg bg-slate-200/70 dark:bg-[#12151e] border border-slate-200 dark:border-[#1f2433]">
            {profiles.map((profile) => {
              const active = profile.id === activeProfileId;
              const isCoding = profile.id === 'coding-ops';
              return (
                <button
                  key={profile.id}
                  type="button"
                  onClick={() => onSelectProfile(profile.id)}
                  className={`flex items-center justify-center gap-1 px-1.5 py-1.5 rounded-md text-[11px] font-medium whitespace-nowrap transition-all cursor-pointer ${
                    active
                      ? 'bg-white dark:bg-[#1b2030] text-slate-900 dark:text-white shadow-xs'
                      : 'text-slate-600 dark:text-slate-400 hover:text-slate-900 dark:hover:text-slate-200'
                  }`}
                >
                  {isCoding ? (
                    <Code2 className="w-3.5 h-3.5 text-emerald-500 shrink-0" />
                  ) : (
                    <ShoppingBag className="w-3.5 h-3.5 text-sky-500 shrink-0" />
                  )}
                  <span>{isCoding ? 'Coding & Ops' : 'Support'}</span>
                </button>
              );
            })}
          </div>
        </div>

        {/* FTS5 Search */}
        <div className="px-3 pb-2.5">
          <div className="relative">
            <Search className="w-3.5 h-3.5 text-slate-400 absolute left-2.5 top-1/2 -translate-y-1/2 pointer-events-none" />
            <input
              type="text"
              value={searchQuery}
              onChange={(e) => onSearchChange(e.target.value)}
              placeholder="Search sessions (FTS5)..."
              className="w-full pl-8 pr-3 py-1.5 rounded-lg text-base sm:text-xs bg-white dark:bg-[#12151e] border border-slate-200 dark:border-[#1f2433] text-slate-900 dark:text-slate-100 placeholder:text-slate-400 dark:placeholder:text-slate-500 focus:outline-none focus:border-emerald-500/60"
            />
          </div>
        </div>

        {/* Session Tree List */}
        <div className="flex-1 min-h-0 overflow-y-auto px-2 pb-3 space-y-1">
          {sessions.length === 0 ? (
            <div className="px-3 py-8 text-center text-xs text-slate-500 dark:text-slate-500">
              {searchQuery ? 'No matching sessions found.' : 'No sessions yet. Click New to begin.'}
            </div>
          ) : (
            sessions.map((session) => {
              const selected = session.id === activeSessionId;
              const isCoding = session.profileId === 'coding-ops';
              return (
                <div
                  key={session.id}
                  onClick={() => onSelectSession(session.id)}
                  className={`group relative rounded-lg px-2.5 py-2 cursor-pointer border transition-colors ${
                    selected
                      ? 'bg-white dark:bg-[#161b26] border-emerald-500/40 shadow-xs'
                      : 'border-transparent hover:bg-slate-200/50 dark:hover:bg-[#141824]'
                  }`}
                >
                  <div className="flex items-start justify-between gap-2">
                    <div className="flex items-center gap-2 min-w-0">
                      <StatusDot status={session.status} />
                      <span className="text-xs font-medium text-slate-900 dark:text-slate-100 truncate">
                        {session.title || 'New Session'}
                      </span>
                    </div>
                    <button
                      type="button"
                      onClick={(e) => {
                        e.stopPropagation();
                        onDeleteSession(session.id);
                      }}
                      title="Delete session"
                      aria-label="Delete session"
                      className="opacity-70 sm:opacity-0 sm:group-hover:opacity-100 p-1 rounded hover:bg-rose-500/15 text-slate-400 hover:text-rose-500 transition-all cursor-pointer shrink-0"
                    >
                      <Trash2 className="w-3 h-3" />
                    </button>
                  </div>

                  <div className="mt-1.5 flex items-center justify-between gap-2 text-[10.5px] text-slate-500 dark:text-slate-400">
                    <div className="flex items-center gap-1.5 min-w-0">
                      <span
                        className={`px-1.5 py-0.2 rounded font-medium ${
                          isCoding
                            ? 'bg-emerald-500/10 text-emerald-600 dark:text-emerald-400'
                            : 'bg-sky-500/10 text-sky-600 dark:text-sky-400'
                        }`}
                      >
                        {isCoding ? 'coding' : 'support'}
                      </span>
                      {session.parentSessionId && (
                        <span
                          title={`Forked from ${session.parentSessionId}`}
                          className="inline-flex items-center gap-0.5 text-violet-500 dark:text-violet-400"
                        >
                          <GitBranch className="w-3 h-3" />
                          fork
                        </span>
                      )}
                      {session.status === 'WAITING_APPROVAL' && (
                        <span className="px-1.5 py-0.2 rounded bg-amber-500/15 text-amber-600 dark:text-amber-400 font-medium">
                          Approval
                        </span>
                      )}
                    </div>
                    <span className="font-mono shrink-0">{session.messageCount}m</span>
                  </div>
                </div>
              );
            })
          )}
        </div>
      </aside>
    </>
  );
};

const StatusDot: React.FC<{ status: SessionSummary['status'] }> = ({ status }) => {
  if (status === 'RUNNING') {
    return (
      <span className="relative flex h-2 w-2 shrink-0" title="Running">
        <span className="animate-ping absolute inline-flex h-full w-full rounded-full bg-emerald-400 opacity-75" />
        <span className="relative inline-flex rounded-full h-2 w-2 bg-emerald-500" />
      </span>
    );
  }
  if (status === 'WAITING_APPROVAL') {
    return <span className="h-2 w-2 rounded-full bg-amber-500 shrink-0" title="Waiting for approval" />;
  }
  return <span className="h-2 w-2 rounded-full bg-slate-300 dark:bg-slate-600 shrink-0" title="Idle" />;
};
