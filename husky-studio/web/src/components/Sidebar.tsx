import React, { useEffect, useMemo, useState } from 'react';
import {
  Code2,
  GitBranch,
  PanelLeftClose,
  Plus,
  Search,
  Settings,
  ShoppingBag,
  Trash2,
  X,
} from 'lucide-react';
import type { MessageKey, TranslateFn } from '../lib/i18n';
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
  desktopCollapsed: boolean;
  onCollapseDesktop: () => void;
  mobileOpen: boolean;
  onCloseMobile: () => void;
  onOpenSettings: () => void;
  t: TranslateFn;
}

type DateGroupKey = 'today' | 'yesterday' | 'previous7Days' | 'older';

interface SessionDateGroup {
  key: DateGroupKey;
  labelKey: MessageKey;
  items: SessionSummary[];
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
  desktopCollapsed,
  onCollapseDesktop,
  mobileOpen,
  onCloseMobile,
  onOpenSettings,
  t,
}) => {
  const [nowMs, setNowMs] = useState(() => Date.now());
  const groupedSessions = useMemo(() => groupSessionsByDate(sessions), [sessions]);

  useEffect(() => {
    const timer = window.setInterval(() => {
      setNowMs(Date.now());
    }, 30_000);
    return () => window.clearInterval(timer);
  }, []);

  return (
    <>
      {/* Mobile Drawer Backdrop */}
      {mobileOpen && (
        <div
          className="fixed inset-0 z-30 bg-black/40 backdrop-blur-[2px] lg:hidden"
          onClick={onCloseMobile}
          aria-hidden="true"
        />
      )}

      <aside
        className={`fixed inset-y-0 left-0 z-40 w-[280px] max-w-[85vw] shadow-2xl transition-transform duration-200 ease-out lg:static lg:z-auto lg:max-w-none lg:shadow-none lg:translate-x-0 lg:transition-[width] lg:duration-200 lg:ease-out shrink-0 h-full flex flex-col border-r border-[var(--border-l2)] bg-[var(--bg-sidebar)] pl-[env(safe-area-inset-left)] pb-[env(safe-area-inset-bottom)] ${
          mobileOpen ? 'translate-x-0' : '-translate-x-full pointer-events-none lg:pointer-events-auto'
        } ${
          desktopCollapsed
            ? 'lg:w-0 lg:overflow-hidden lg:border-r-0'
            : 'lg:w-[264px] xl:w-[276px]'
        }`}
      >
        <div className="flex flex-col h-full min-w-[264px] w-full overflow-hidden">
          {/* Brand Row */}
          <div className="px-3.5 pt-3 pb-2 flex items-center justify-between gap-2 shrink-0">
            <div className="flex items-center gap-2.5 min-w-0">
              <div className="w-7 h-7 rounded-lg bg-emerald-500 flex items-center justify-center text-[#0b0d12] font-bold text-sm shadow-xs shrink-0">
                H
              </div>
              <div className="min-w-0">
                <div className="text-[14px] font-semibold tracking-tight text-[var(--label-primary)] leading-none truncate">
                  {t('brand.title')}
                </div>
                <div className="text-[10.5px] text-[var(--label-caption)] mt-0.5 truncate">
                  {t('brand.subtitle')}
                </div>
              </div>
            </div>

            <button
              type="button"
              onClick={onCollapseDesktop}
              aria-label={t('sidebar.collapse')}
              title={t('sidebar.collapse')}
              className="hidden lg:inline-flex w-7 h-7 items-center justify-center rounded-lg text-[var(--label-tertiary)] hover:text-[var(--label-primary)] hover:bg-[var(--bg-hover)] transition-colors cursor-pointer shrink-0"
            >
              <PanelLeftClose className="w-4 h-4" />
            </button>

            <button
              type="button"
              onClick={onCloseMobile}
              aria-label={t('sidebar.close')}
              title={t('sidebar.close')}
              className="lg:hidden w-7 h-7 inline-flex items-center justify-center rounded-lg text-[var(--label-tertiary)] hover:text-[var(--label-primary)] hover:bg-[var(--bg-hover)] transition-colors cursor-pointer shrink-0"
            >
              <X className="w-4 h-4" />
            </button>
          </div>

          {/* DSH-style Elevated Full-Width New Session Action */}
          <div className="px-3 pb-2.5 shrink-0">
            <button
              type="button"
              onClick={() => onCreateSession(activeProfileId)}
              className="w-full h-9 px-3 rounded-xl border border-[var(--border-l2)] bg-[var(--bg-surface)] hover:bg-[var(--bg-active)] text-[var(--label-primary)] text-[13px] font-medium flex items-center justify-center gap-1.5 shadow-2xs transition-colors cursor-pointer"
            >
              <Plus className="w-4 h-4 text-[var(--accent-brand)]" />
              <span>{t('common.newSession')}</span>
            </button>
          </div>

          {/* Agent Profile Switcher */}
          {profiles.length > 0 && (
            <div className="px-3 pb-2 shrink-0">
              <div className="grid grid-cols-2 gap-1 p-0.5 rounded-xl bg-[var(--bg-elevated)] border border-[var(--border-l1)]">
                {profiles.map((profile) => {
                  const active = profile.id === activeProfileId;
                  const isCoding = profile.id === 'coding-ops';
                  return (
                    <button
                      key={profile.id}
                      type="button"
                      onClick={() => onSelectProfile(profile.id)}
                      className={`flex items-center justify-center gap-1.5 px-2 py-1.5 rounded-[9px] text-[11.5px] font-medium whitespace-nowrap transition-all cursor-pointer ${
                        active
                          ? 'bg-[var(--bg-surface)] text-[var(--label-primary)] shadow-xs'
                          : 'text-[var(--label-tertiary)] hover:text-[var(--label-primary)]'
                      }`}
                    >
                      {isCoding ? (
                        <Code2 className="w-3.5 h-3.5 text-emerald-500 shrink-0" />
                      ) : (
                        <ShoppingBag className="w-3.5 h-3.5 text-sky-500 shrink-0" />
                      )}
                      <span className="truncate">
                        {isCoding ? t('profile.codingShort') : t('profile.supportShort')}
                      </span>
                    </button>
                  );
                })}
              </div>
            </div>
          )}

          {/* FTS5 Search Input */}
          <div className="px-3 pb-2 shrink-0">
            <div className="relative">
              <Search className="w-3.5 h-3.5 text-[var(--label-caption)] absolute left-2.5 top-1/2 -translate-y-1/2 pointer-events-none" />
              <input
                type="text"
                value={searchQuery}
                onChange={(e) => onSearchChange(e.target.value)}
                placeholder={t('sidebar.searchPlaceholder')}
                className="w-full pl-8 pr-7 py-1.5 rounded-xl text-base sm:text-xs bg-[var(--bg-surface)] border border-[var(--border-l2)] text-[var(--label-primary)] placeholder:text-[var(--label-caption)] focus:outline-none focus:border-[var(--accent-primary)] transition-colors"
              />
              {searchQuery && (
                <button
                  type="button"
                  onClick={() => onSearchChange('')}
                  aria-label={t('sidebar.clearSearch')}
                  className="absolute right-1.5 top-1/2 -translate-y-1/2 p-1 rounded-md text-[var(--label-caption)] hover:text-[var(--label-primary)] hover:bg-[var(--bg-hover)] cursor-pointer"
                >
                  <X className="w-3 h-3" />
                </button>
              )}
            </div>
          </div>

          {/* Date-Grouped Session List */}
          <div className="flex-1 min-h-0 overflow-y-auto px-2 pb-3">
            {sessions.length === 0 ? (
              <div className="px-3 py-10 text-center text-xs text-[var(--label-caption)]">
                {searchQuery ? t('sidebar.emptySearch') : t('sidebar.emptySessions')}
              </div>
            ) : (
              groupedSessions.map((group) => (
                <div key={group.key} className="mb-2">
                  <div className="px-2.5 pt-2 pb-1 text-[11px] font-medium text-[var(--label-caption)]">
                    {t(group.labelKey)}
                  </div>
                  <div className="space-y-0.5">
                    {group.items.map((session) => {
                      const selected = session.id === activeSessionId;
                      const isCoding = session.profileId === 'coding-ops';
                      return (
                        <div
                          key={session.id}
                          onClick={() => onSelectSession(session.id)}
                          role="button"
                          tabIndex={0}
                          onKeyDown={(e) => {
                            if (e.key === 'Enter' || e.key === ' ') {
                              e.preventDefault();
                              onSelectSession(session.id);
                            }
                          }}
                          className={`group relative rounded-xl px-2.5 py-2 cursor-pointer transition-colors ${
                            selected
                              ? 'bg-[var(--bg-active)] text-[var(--label-primary)]'
                              : 'hover:bg-[var(--bg-hover)] text-[var(--label-secondary)]'
                          }`}
                        >
                          <div className="flex items-center justify-between gap-1.5 min-w-0">
                            <div className="flex items-center gap-2 min-w-0">
                              <StatusDot status={session.status} t={t} />
                              <span
                                className={`text-[12.5px] truncate ${
                                  selected
                                    ? 'font-medium text-[var(--label-primary)]'
                                    : 'text-[var(--label-primary)]/90'
                                }`}
                              >
                                {session.title || t('common.newSession')}
                              </span>
                            </div>
                            <button
                              type="button"
                              onClick={(e) => {
                                e.stopPropagation();
                                onDeleteSession(session.id);
                              }}
                              title={t('sidebar.deleteSession')}
                              aria-label={t('sidebar.deleteSession')}
                              className="opacity-70 sm:opacity-0 sm:group-hover:opacity-100 sm:group-focus-within:opacity-100 p-1 rounded-md hover:bg-rose-500/15 text-[var(--label-caption)] hover:text-rose-500 transition-all cursor-pointer shrink-0"
                            >
                              <Trash2 className="w-3.5 h-3.5" />
                            </button>
                          </div>

                          <div className="mt-1 pl-4 flex items-center justify-between gap-2 text-[10.5px] text-[var(--label-caption)]">
                            <div className="flex items-center gap-1.5 min-w-0">
                              <span
                                className={`px-1.5 py-0.2 rounded font-medium ${
                                  isCoding
                                    ? 'bg-emerald-500/10 text-emerald-700 dark:text-emerald-400'
                                    : 'bg-sky-500/10 text-sky-700 dark:text-sky-400'
                                }`}
                              >
                                {isCoding ? t('profile.codingShort') : t('profile.supportShort')}
                              </span>
                              {session.parentSessionId && (
                                <span
                                  title={session.parentSessionId}
                                  className="inline-flex items-center gap-0.5 text-violet-600 dark:text-violet-400"
                                >
                                  <GitBranch className="w-2.5 h-2.5" />
                                  {t('sidebar.badge.fork')}
                                </span>
                              )}
                              {session.status === 'WAITING_APPROVAL' && (
                                <span className="px-1.5 py-0.2 rounded bg-amber-500/15 text-amber-700 dark:text-amber-300 font-medium">
                                  {t('sidebar.badge.approval')}
                                </span>
                              )}
                            </div>
                            {(() => {
                              const activeIso = session.updatedAt || session.createdAt;
                              const timeLabel = formatRelativeActiveTime(activeIso, nowMs, t);
                              if (!timeLabel) return null;
                              const timeTooltip = formatRelativeActiveTooltip(
                                activeIso,
                                session.messageCount,
                                nowMs,
                                t,
                              );
                              return (
                                <span
                                  title={timeTooltip}
                                  className="font-sans tabular-nums shrink-0"
                                >
                                  {timeLabel}
                                </span>
                              );
                            })()}
                          </div>
                        </div>
                      );
                    })}
                  </div>
                </div>
              ))
            )}
          </div>

          {/* Bottom Settings Trigger Footer (DSH SettingsRoot style) */}
          <div className="px-2 py-2 border-t border-[var(--border-l1)] shrink-0">
            <button
              type="button"
              onClick={onOpenSettings}
              className="w-full h-10 px-3 rounded-xl flex items-center gap-2.5 text-[13.5px] font-medium text-[var(--label-primary)] hover:bg-[var(--bg-hover)] transition-colors cursor-pointer"
            >
              <Settings className="w-4 h-4 text-[var(--label-secondary)] shrink-0" />
              <span className="truncate">{t('sidebar.settings')}</span>
            </button>
          </div>
        </div>
      </aside>
    </>
  );
};

const StatusDot: React.FC<{ status: SessionSummary['status']; t: TranslateFn }> = ({ status, t }) => {
  if (status === 'RUNNING') {
    return (
      <span className="relative flex h-2 w-2 shrink-0" title={t('sidebar.status.running')}>
        <span className="animate-ping absolute inline-flex h-full w-full rounded-full bg-emerald-400 opacity-75" />
        <span className="relative inline-flex rounded-full h-2 w-2 bg-emerald-500" />
      </span>
    );
  }
  if (status === 'WAITING_APPROVAL') {
    return (
      <span
        className="h-2 w-2 rounded-full bg-amber-500 shrink-0"
        title={t('sidebar.status.waitingApproval')}
      />
    );
  }
  return (
    <span
      className="h-2 w-2 rounded-full bg-[var(--border-l4)] shrink-0"
      title={t('sidebar.status.idle')}
    />
  );
};

function groupSessionsByDate(sessions: SessionSummary[]): SessionDateGroup[] {
  const now = new Date();
  const startOfToday = new Date(now.getFullYear(), now.getMonth(), now.getDate()).getTime();
  const startOfYesterday = startOfToday - 86_400_000;
  const startOfLast7Days = startOfToday - 7 * 86_400_000;

  const buckets: Record<DateGroupKey, SessionSummary[]> = {
    today: [],
    yesterday: [],
    previous7Days: [],
    older: [],
  };

  for (const s of sessions) {
    const rawDate = s.updatedAt || s.createdAt;
    const ts = rawDate ? Date.parse(rawDate) : Number.NaN;
    if (!Number.isFinite(ts) || ts >= startOfToday) {
      buckets.today.push(s);
    } else if (ts >= startOfYesterday) {
      buckets.yesterday.push(s);
    } else if (ts >= startOfLast7Days) {
      buckets.previous7Days.push(s);
    } else {
      buckets.older.push(s);
    }
  }

  const ordered: Array<{ key: DateGroupKey; labelKey: MessageKey }> = [
    { key: 'today', labelKey: 'sidebar.group.today' },
    { key: 'yesterday', labelKey: 'sidebar.group.yesterday' },
    { key: 'previous7Days', labelKey: 'sidebar.group.previous7Days' },
    { key: 'older', labelKey: 'sidebar.group.older' },
  ];

  return ordered
    .filter((entry) => buckets[entry.key].length > 0)
    .map((entry) => ({
      key: entry.key,
      labelKey: entry.labelKey,
      items: buckets[entry.key],
    }));
}

function formatExactTimestamp(ts: number): string {
  const d = new Date(ts);
  const pad = (n: number) => String(n).padStart(2, '0');
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`;
}

function formatRelativeActiveTime(
  iso: string | null | undefined,
  nowMs: number,
  t: TranslateFn,
): string {
  if (!iso) return '';
  const ts = Date.parse(iso);
  if (!Number.isFinite(ts)) return '';
  const diffSec = Math.max(0, Math.floor((nowMs - ts) / 1000));
  if (diffSec < 60) return t('sidebar.time.now');
  if (diffSec < 3600) return t('sidebar.time.minutes', { n: Math.floor(diffSec / 60) });
  if (diffSec < 86400) return t('sidebar.time.hours', { n: Math.floor(diffSec / 3600) });
  if (diffSec < 30 * 86400) return t('sidebar.time.days', { n: Math.floor(diffSec / 86400) });
  if (diffSec < 365 * 86400) {
    return t('sidebar.time.months', { n: Math.max(1, Math.floor(diffSec / (30 * 86400))) });
  }
  return t('sidebar.time.years', { n: Math.max(1, Math.floor(diffSec / (365 * 86400))) });
}

function formatRelativeActiveTooltip(
  iso: string | null | undefined,
  messageCount: number,
  nowMs: number,
  t: TranslateFn,
): string | undefined {
  if (!iso) return undefined;
  const ts = Date.parse(iso);
  if (!Number.isFinite(ts)) return undefined;
  const rel = formatRelativeActiveTime(iso, nowMs, t);
  if (!rel) return undefined;
  const exact = formatExactTimestamp(ts);
  const diffSec = Math.max(0, Math.floor((nowMs - ts) / 1000));
  if (diffSec < 60) {
    return t('sidebar.time.tooltipNow', { exact, count: messageCount });
  }
  return t('sidebar.time.tooltip', {
    ago: t('sidebar.time.ago', { t: rel }),
    exact,
    count: messageCount,
  });
}
