import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  compactSession,
  createSession,
  deleteSession,
  fetchMeta,
  fetchSessionDetail,
  fetchSessions,
  fetchSkillDetail,
  fetchWorkspaceFile,
  fetchWorkspaceFiles,
  forkSession,
  reloadSkills,
  rewindSession,
  switchSessionModel,
  switchSessionPermission,
} from './lib/api';
import {
  abortRun,
  applyJsonPatch,
  approveToolCall,
  steerRun,
  streamAgUiRun,
  type AgUiEvent,
} from './lib/agui';
import type {
  LiveAssistantTurn,
  LiveToolCall,
  ReasoningEffort,
  SessionDetail,
  SessionEntry,
  SessionSummary,
  SkillDetail,
  SkillMeta,
  StudioMeta,
  TokenUsage,
  TrajectoryItem,
  WorkspaceFileContent,
  WorkspaceFileEntry,
} from './lib/types';
import { ComposerBar } from './components/ComposerBar';
import { InspectorPanel } from './components/InspectorPanel';
import { Sidebar } from './components/Sidebar';
import { TopBar } from './components/TopBar';
import { TrajectoryStream } from './components/TrajectoryStream';

const EMPTY_USAGE: TokenUsage = {
  inputTokens: 0,
  outputTokens: 0,
  cacheReadTokens: 0,
  cacheWriteTokens: 0,
  totalTokens: 0,
};

export const App: React.FC = () => {
  const [meta, setMeta] = useState<StudioMeta | null>(null);
  const [sessions, setSessions] = useState<SessionSummary[]>([]);
  const [activeSessionId, setActiveSessionId] = useState<string | null>(null);
  const [sessionDetail, setSessionDetail] = useState<SessionDetail | null>(null);
  const [selectedProfileId, setSelectedProfileId] = useState<string>('coding-ops');
  const [searchQuery, setSearchQuery] = useState('');

  // Live streaming state
  const [isRunning, setIsRunning] = useState(false);
  const [liveUserPrompt, setLiveUserPrompt] = useState<string | null>(null);
  const [liveTurn, setLiveTurn] = useState<LiveAssistantTurn | null>(null);
  const [liveState, setLiveState] = useState<Record<string, Record<string, unknown>> | null>(null);
  const [liveUsage, setLiveUsage] = useState<TokenUsage | null>(null);
  const runAbortRef = useRef<AbortController | null>(null);

  // UI state
  const [darkMode, setDarkMode] = useState(true);
  const [sidebarOpen, setSidebarOpen] = useState(false);
  const [inspectorOpen, setInspectorOpen] = useState(() =>
    typeof window !== 'undefined' ? window.innerWidth >= 1280 : true,
  );
  const [compacting, setCompacting] = useState(false);
  const [errorBanner, setErrorBanner] = useState<string | null>(null);

  // Workspace & Skills Inspector state
  const [workspaceFiles, setWorkspaceFiles] = useState<WorkspaceFileEntry[]>([]);
  const [selectedFile, setSelectedFile] = useState<WorkspaceFileContent | null>(null);
  const [fileLoading, setFileLoading] = useState(false);
  const [fileError, setFileError] = useState<string | null>(null);
  const [skillsByProfile, setSkillsByProfile] = useState<Record<string, SkillMeta[]>>({});
  const [selectedSkill, setSelectedSkill] = useState<SkillDetail | null>(null);

  // Sync dark mode class on <html>
  useEffect(() => {
    const root = document.documentElement;
    if (darkMode) {
      root.classList.add('dark');
    } else {
      root.classList.remove('dark');
    }
  }, [darkMode]);

  // Close open mobile/tablet drawers on Escape
  useEffect(() => {
    const handleKeyDown = (e: KeyboardEvent) => {
      if (e.key !== 'Escape') return;
      if (sidebarOpen) {
        setSidebarOpen(false);
      }
      if (inspectorOpen && window.innerWidth < 1280) {
        setInspectorOpen(false);
      }
    };
    window.addEventListener('keydown', handleKeyDown);
    return () => window.removeEventListener('keydown', handleKeyDown);
  }, [sidebarOpen, inspectorOpen]);

  const refreshWorkspace = useCallback(async () => {
    try {
      const files = await fetchWorkspaceFiles('.');
      setWorkspaceFiles(files);
    } catch {
      // ignore transient workspace refresh errors
    }
  }, []);

  const refreshSessions = useCallback(async (q = searchQuery) => {
    const list = await fetchSessions(q, 50);
    setSessions(list);
    return list;
  }, [searchQuery]);

  const loadSession = useCallback(async (id: string) => {
    const detail = await fetchSessionDetail(id);
    setActiveSessionId(detail.id);
    setSessionDetail(detail);
    setSelectedProfileId(detail.profileId);
    setLiveState(null);
    setLiveUsage(null);
  }, []);

  // Initial bootstrap
  useEffect(() => {
    let mounted = true;
    void (async () => {
      try {
        const m = await fetchMeta();
        if (!mounted) return;
        setMeta(m);
        setSkillsByProfile(m.skills);
        setSelectedProfileId(m.defaultProfileId);

        const existing = await fetchSessions('', 50);
        if (!mounted) return;
        setSessions(existing);
        if (existing.length > 0) {
          await loadSession(existing[0].id);
        } else {
          const created = await createSession({
            profileId: m.defaultProfileId,
            modelId: m.defaultModelId,
          });
          if (!mounted) return;
          setSessions([created]);
          await loadSession(created.id);
        }
        await refreshWorkspace();
      } catch (err) {
        if (mounted) {
          setErrorBanner(err instanceof Error ? err.message : 'Failed to initialize Husky Studio');
        }
      }
    })();
    return () => {
      mounted = false;
    };
  }, [loadSession, refreshWorkspace]);

  // Debounced FTS5 session search
  useEffect(() => {
    const timer = setTimeout(() => {
      void refreshSessions(searchQuery);
    }, 180);
    return () => clearTimeout(timer);
  }, [searchQuery, refreshSessions]);

  const handleSelectProfile = async (profileId: string) => {
    setSelectedProfileId(profileId);
    setSelectedSkill(null);
    // If current session is empty, switch by creating/opening a session in that profile
    if (sessionDetail && sessionDetail.messageCount === 0 && !isRunning) {
      const created = await createSession({
        profileId,
        modelId: sessionDetail.modelId,
      });
      await refreshSessions();
      await loadSession(created.id);
    } else if (!isRunning) {
      const matching = sessions.find((s) => s.profileId === profileId);
      if (matching) {
        await loadSession(matching.id);
      } else {
        const created = await createSession({
          profileId,
          modelId: meta?.defaultModelId,
        });
        await refreshSessions();
        await loadSession(created.id);
      }
    }
  };

  const handleCreateSession = async (profileId = selectedProfileId) => {
    if (isRunning) return;
    try {
      const created = await createSession({
        profileId,
        modelId: sessionDetail?.modelId ?? meta?.defaultModelId,
      });
      await refreshSessions();
      await loadSession(created.id);
    } catch (err) {
      setErrorBanner(err instanceof Error ? err.message : 'Failed to create session');
    }
  };

  const handleDeleteSession = async (id: string) => {
    try {
      await deleteSession(id);
      const updated = await refreshSessions();
      if (id === activeSessionId) {
        if (updated.length > 0) {
          await loadSession(updated[0].id);
        } else {
          await handleCreateSession(selectedProfileId);
        }
      }
    } catch (err) {
      setErrorBanner(err instanceof Error ? err.message : 'Failed to delete session');
    }
  };

  const handleChangeModel = async (modelId: string) => {
    if (!activeSessionId) return;
    try {
      const updated = await switchSessionModel(activeSessionId, { modelId });
      setSessionDetail((prev) => (prev ? { ...prev, ...updated } : prev));
      await refreshSessions();
    } catch (err) {
      setErrorBanner(err instanceof Error ? err.message : 'Failed to switch model');
    }
  };

  const handleChangeEffort = async (effort: ReasoningEffort) => {
    if (!activeSessionId) return;
    try {
      const updated = await switchSessionModel(activeSessionId, { reasoningEffort: effort });
      setSessionDetail((prev) => (prev ? { ...prev, ...updated } : prev));
      await refreshSessions();
    } catch (err) {
      setErrorBanner(err instanceof Error ? err.message : 'Failed to switch reasoning effort');
    }
  };

  const handleChangePermission = async (mode: string) => {
    if (!activeSessionId) return;
    try {
      const updated = await switchSessionPermission(activeSessionId, mode);
      setSessionDetail((prev) => (prev ? { ...prev, ...updated } : prev));
      await refreshSessions();
    } catch (err) {
      setErrorBanner(err instanceof Error ? err.message : 'Failed to switch permission mode');
    }
  };

  const handleCompact = async () => {
    if (!activeSessionId || isRunning) return;
    setCompacting(true);
    try {
      const res = await compactSession(activeSessionId);
      setSessionDetail(res.session);
      await refreshSessions();
    } catch (err) {
      setErrorBanner(err instanceof Error ? err.message : 'Compaction failed');
    } finally {
      setCompacting(false);
    }
  };

  const handleForkFrom = async (entryId: string) => {
    if (!activeSessionId || isRunning) return;
    try {
      const forked = await forkSession(activeSessionId, {
        fromEntryId: entryId,
        title: `Fork of ${sessionDetail?.title || 'Session'}`,
      });
      await refreshSessions();
      await loadSession(forked.id);
    } catch (err) {
      setErrorBanner(err instanceof Error ? err.message : 'Failed to fork session');
    }
  };

  const handleRewindTo = async (entryId: string) => {
    if (!activeSessionId || isRunning) return;
    try {
      const detail = await rewindSession(activeSessionId, entryId);
      setSessionDetail(detail);
      setLiveState(null);
      await refreshSessions();
    } catch (err) {
      setErrorBanner(err instanceof Error ? err.message : 'Failed to rewind session');
    }
  };

  const handleSelectWorkspaceFile = async (path: string) => {
    setFileLoading(true);
    setFileError(null);
    try {
      const file = await fetchWorkspaceFile(path);
      setSelectedFile(file);
    } catch (err) {
      setFileError(err instanceof Error ? err.message : 'Failed to load file');
    } finally {
      setFileLoading(false);
    }
  };

  const handleSelectSkill = async (name: string) => {
    try {
      const detail = await fetchSkillDetail(selectedProfileId, name);
      setSelectedSkill(detail);
    } catch (err) {
      setErrorBanner(err instanceof Error ? err.message : 'Failed to load skill');
    }
  };

  const handleReloadSkills = async () => {
    try {
      const res = await reloadSkills();
      setSkillsByProfile(res.skills);
      await refreshWorkspace();
      if (selectedSkill) {
        const updated = await fetchSkillDetail(selectedProfileId, selectedSkill.name);
        setSelectedSkill(updated);
      }
    } catch (err) {
      setErrorBanner(err instanceof Error ? err.message : 'Failed to reload skills');
    }
  };

  const applyAgUiEvent = useCallback((event: AgUiEvent, activeThreadId: string) => {
    if (event.type === 'STATE_SNAPSHOT' && event.snapshot) {
      const next: Record<string, Record<string, unknown>> = {};
      for (const [k, v] of Object.entries(event.snapshot)) {
        if (v && typeof v === 'object') {
          next[k] = v as Record<string, unknown>;
        }
      }
      setLiveState(next);
      return;
    }

    if (event.type === 'STATE_DELTA' && Array.isArray(event.deltaOps)) {
      const ops = event.deltaOps;
      setLiveState((prev) => applyJsonPatch(prev ?? sessionDetail?.projectedState ?? {}, ops));
      return;
    }

    setLiveTurn((prev) => {
      const turn: LiveAssistantTurn = prev
        ? {
            ...prev,
            toolCalls: prev.toolCalls.map((tc) => ({ ...tc, progressMessages: [...tc.progressMessages] })),
            approvals: prev.approvals.map((a) => ({ ...a })),
            notices: [...prev.notices],
          }
        : {
            runId: event.runId ?? 'live-run',
            thinking: '',
            thinkingStreaming: false,
            text: '',
            textStreaming: false,
            toolCalls: [],
            approvals: [],
            notices: [],
          };

      switch (event.type) {
        case 'RUN_STARTED':
          if (event.runId) turn.runId = event.runId;
          break;
        case 'REASONING_START':
        case 'REASONING_MESSAGE_START':
          turn.thinkingStreaming = true;
          break;
        case 'REASONING_MESSAGE_CONTENT':
          turn.thinkingStreaming = true;
          turn.thinking += event.delta ?? '';
          break;
        case 'REASONING_MESSAGE_END':
        case 'REASONING_END':
          turn.thinkingStreaming = false;
          break;
        case 'TEXT_MESSAGE_START':
          turn.thinkingStreaming = false;
          turn.textStreaming = true;
          break;
        case 'TEXT_MESSAGE_CONTENT':
          turn.thinkingStreaming = false;
          turn.textStreaming = true;
          turn.text += event.delta ?? '';
          break;
        case 'TEXT_MESSAGE_END':
          turn.textStreaming = false;
          break;
        case 'TOOL_CALL_START': {
          turn.thinkingStreaming = false;
          const callId = event.toolCallId ?? `tc-${turn.toolCalls.length}`;
          const existing = turn.toolCalls.find((tc) => tc.id === callId);
          if (!existing) {
            turn.toolCalls.push({
              id: callId,
              name: event.toolCallName ?? 'tool',
              argumentsJson: '',
              status: 'streaming',
              progressMessages: [],
            });
          }
          break;
        }
        case 'TOOL_CALL_ARGS': {
          const tc = turn.toolCalls.find((t) => t.id === event.toolCallId);
          if (tc) {
            tc.argumentsJson += event.delta ?? '';
          }
          break;
        }
        case 'TOOL_CALL_END': {
          const tc = turn.toolCalls.find((t) => t.id === event.toolCallId);
          if (tc && tc.status === 'streaming') {
            tc.status = 'running';
          }
          break;
        }
        case 'TOOL_CALL_RESULT': {
          const tc = turn.toolCalls.find((t) => t.id === event.toolCallId);
          const metaObj = (event.metadata ?? {}) as Record<string, unknown>;
          const isError = Boolean(metaObj.isError);
          const durationMs = typeof metaObj.durationMs === 'number' ? metaObj.durationMs : undefined;
          const details =
            metaObj.details && typeof metaObj.details === 'object'
              ? (metaObj.details as Record<string, unknown>)
              : undefined;
          if (tc) {
            tc.resultContent = event.content ?? '';
            tc.isError = isError;
            tc.durationMs = durationMs;
            tc.details = details;
            tc.status = isError ? 'error' : 'completed';
            if (tc.name === 'write_file' || tc.name === 'edit_file' || tc.name === 'shell_exec') {
              void refreshWorkspace();
            }
          }
          break;
        }
        case 'CUSTOM': {
          const name = event.name;
          const val = (event.value ?? {}) as Record<string, unknown>;
          if (name === 'husky:approval_requested') {
            const approvalId = String(val.approvalId ?? '');
            const toolCallId = String(val.toolCallId ?? '');
            turn.approvals.push({
              approvalId,
              toolCallId,
              toolName: String(val.toolName ?? 'tool'),
              argumentsJson: String(val.argumentsJson ?? '{}'),
              reason: String(val.reason ?? 'Requires confirmation'),
              status: 'pending',
            });
            const tc = turn.toolCalls.find((t) => t.id === toolCallId);
            if (tc) tc.status = 'waiting_approval';
            setSessions((list) =>
              list.map((s) => (s.id === activeThreadId ? { ...s, status: 'WAITING_APPROVAL' } : s)),
            );
          } else if (name === 'husky:approval_resolved') {
            const approvalId = String(val.approvalId ?? '');
            const approved = Boolean(val.approved);
            const app = turn.approvals.find((a) => a.approvalId === approvalId);
            if (app) {
              app.status = approved ? 'approved' : 'rejected';
              app.resolutionReason = typeof val.reason === 'string' ? val.reason : undefined;
              const tc = turn.toolCalls.find((t) => t.id === app.toolCallId);
              if (tc && tc.status === 'waiting_approval') tc.status = 'running';
            }
            setSessions((list) =>
              list.map((s) => (s.id === activeThreadId ? { ...s, status: 'RUNNING' } : s)),
            );
          } else if (name === 'husky:tool_progress') {
            const tc = turn.toolCalls.find((t) => t.id === String(val.toolCallId ?? ''));
            if (tc && typeof val.message === 'string') {
              tc.progressMessages.push(val.message);
            }
          } else if (name === 'husky:steering_applied') {
            turn.notices.push({
              id: `steer-${event.timestamp}`,
              kind: 'steering',
              message: `Steering applied: "${String(val.steeringText ?? '')}" (skipped ${String(val.skippedToolsCount ?? 0)} tool(s))`,
              timestamp: event.timestamp,
            });
          } else if (name === 'husky:doom_loop_detected') {
            turn.notices.push({
              id: `doom-${event.timestamp}`,
              kind: 'doom_loop',
              message: `Doom loop guard (${String(val.action ?? '')}): ${String(val.toolName ?? '')} x${String(val.consecutiveCount ?? '')}`,
              timestamp: event.timestamp,
            });
          }
          break;
        }
        case 'RUN_ERROR':
          turn.thinkingStreaming = false;
          turn.textStreaming = false;
          setErrorBanner(event.message ?? 'Run failed');
          turn.notices.push({
            id: `err-${event.timestamp}`,
            kind: 'error',
            message: event.message ?? 'Run failed',
            timestamp: event.timestamp,
          });
          break;
        case 'RUN_FINISHED':
          turn.thinkingStreaming = false;
          turn.textStreaming = false;
          turn.outcome = event.outcome;
          if (event.usage) {
            const u: TokenUsage = {
              inputTokens: Number(event.usage.inputTokens ?? 0),
              outputTokens: Number(event.usage.outputTokens ?? 0),
              cacheReadTokens: Number(event.usage.cacheReadTokens ?? 0),
              cacheWriteTokens: Number(event.usage.cacheWriteTokens ?? 0),
              totalTokens: Number(event.usage.totalTokens ?? 0),
            };
            turn.usage = u;
            setLiveUsage((prevUsage) => {
              const base = prevUsage ?? sessionDetail?.usage ?? EMPTY_USAGE;
              return {
                inputTokens: base.inputTokens + u.inputTokens,
                outputTokens: base.outputTokens + u.outputTokens,
                cacheReadTokens: base.cacheReadTokens + u.cacheReadTokens,
                cacheWriteTokens: base.cacheWriteTokens + u.cacheWriteTokens,
                totalTokens: base.totalTokens + u.totalTokens,
              };
            });
          }
          break;
      }
      return turn;
    });
  }, [refreshWorkspace, sessionDetail?.projectedState, sessionDetail?.usage]);

  const handleSend = async (promptText: string) => {
    if (isRunning) return;
    setErrorBanner(null);
    let targetSessionId = activeSessionId;
    if (!targetSessionId) {
      const created = await createSession({
        profileId: selectedProfileId,
        modelId: meta?.defaultModelId,
      });
      targetSessionId = created.id;
      setActiveSessionId(created.id);
    }

    const controller = new AbortController();
    runAbortRef.current = controller;
    setIsRunning(true);
    setLiveUserPrompt(promptText);
    setLiveTurn({
      runId: 'pending',
      thinking: '',
      thinkingStreaming: false,
      text: '',
      textStreaming: false,
      toolCalls: [],
      approvals: [],
      notices: [],
    });
    setSessions((list) =>
      list.map((s) => (s.id === targetSessionId ? { ...s, status: 'RUNNING' } : s)),
    );

    try {
      await streamAgUiRun(
        {
          threadId: targetSessionId,
          messages: [{ role: 'user', content: promptText }],
          forwardedProps: { profileId: selectedProfileId },
        },
        (ev) => applyAgUiEvent(ev, targetSessionId),
        controller.signal,
      );
    } catch (err) {
      if (!(err instanceof DOMException && err.name === 'AbortError')) {
        setErrorBanner(err instanceof Error ? err.message : 'AG-UI stream error');
      }
    } finally {
      runAbortRef.current = null;
      try {
        const detail = await fetchSessionDetail(targetSessionId);
        // Atomic React 19 state batch: swap live turn -> persisted entries in one render (zero flicker/scroll jump)
        setActiveSessionId(detail.id);
        setSessionDetail(detail);
        setSelectedProfileId(detail.profileId);
        setLiveState(null);
        setLiveUsage(null);
        setLiveUserPrompt(null);
        setLiveTurn(null);
        setIsRunning(false);
      } catch {
        setIsRunning(false);
        setLiveUserPrompt(null);
        setLiveTurn(null);
      }
      void refreshSessions();
      void refreshWorkspace();
    }
  };

  const handleSteer = async (instruction: string) => {
    if (!activeSessionId) return;
    await steerRun(activeSessionId, instruction);
  };

  const handleAbort = async () => {
    if (!activeSessionId) return;
    await abortRun(activeSessionId, 'Aborted from Husky Studio UI');
  };

  const handleResolveApproval = async (
    approvalId: string,
    decision: 'APPROVE_ONCE' | 'APPROVE_SESSION' | 'REJECT',
  ) => {
    await approveToolCall(approvalId, decision);
  };

  // Build trajectory items from persisted entries + active live turn
  const trajectoryItems = useMemo(() => {
    const items = buildTrajectoryFromEntries(sessionDetail?.entries ?? []);
    if (liveUserPrompt) {
      items.push({
        id: 'live-user',
        kind: 'user',
        userText: liveUserPrompt,
      });
    }
    if (liveTurn) {
      items.push({
        id: 'live-assistant',
        kind: 'assistant',
        assistantTurn: liveTurn,
      });
    }
    return items;
  }, [sessionDetail?.entries, liveUserPrompt, liveTurn]);

  const activeProfileMeta = useMemo(
    () => meta?.profiles.find((p) => p.id === selectedProfileId) ?? meta?.profiles[0],
    [meta, selectedProfileId],
  );

  const effectiveProjectedState = liveState ?? sessionDetail?.projectedState ?? {};
  const effectiveUsage = liveUsage ?? sessionDetail?.usage ?? EMPTY_USAGE;

  return (
    <div className="h-dvh w-full overflow-hidden flex bg-[#f8fafc] dark:bg-[#0b0d12] text-slate-900 dark:text-slate-100">
      <Sidebar
        profiles={meta?.profiles ?? []}
        activeProfileId={selectedProfileId}
        onSelectProfile={(id) => {
          setSidebarOpen(false);
          void handleSelectProfile(id);
        }}
        sessions={sessions}
        activeSessionId={activeSessionId}
        searchQuery={searchQuery}
        onSearchChange={setSearchQuery}
        onCreateSession={(profileId) => {
          setSidebarOpen(false);
          void handleCreateSession(profileId);
        }}
        onSelectSession={(id) => {
          setSidebarOpen(false);
          if (!isRunning) void loadSession(id);
        }}
        onDeleteSession={(id) => void handleDeleteSession(id)}
        mobileOpen={sidebarOpen}
        onCloseMobile={() => setSidebarOpen(false)}
      />

      <div className="flex-1 min-w-0 flex flex-col h-full overflow-hidden">
        <TopBar
          session={sessionDetail}
          models={meta?.models ?? []}
          permissionModes={meta?.permissionModes ?? []}
          activeModelId={sessionDetail?.modelId ?? meta?.defaultModelId ?? 'demo-mock'}
          activeEffort={(sessionDetail?.reasoningEffort as ReasoningEffort) ?? 'NONE'}
          activePermissionMode={sessionDetail?.permissionMode ?? 'approval-required'}
          isRunning={isRunning}
          compacting={compacting}
          darkMode={darkMode}
          inspectorOpen={inspectorOpen}
          onOpenSidebar={() => {
            if (typeof window !== 'undefined' && window.innerWidth < 1280) {
              setInspectorOpen(false);
            }
            setSidebarOpen(true);
          }}
          onChangeModel={(m) => void handleChangeModel(m)}
          onChangeEffort={(e) => void handleChangeEffort(e)}
          onChangePermission={(p) => void handleChangePermission(p)}
          onCompact={() => void handleCompact()}
          onToggleTheme={() => setDarkMode((d) => !d)}
          onToggleInspector={() => {
            setInspectorOpen((o) => {
              const next = !o;
              if (next && typeof window !== 'undefined' && window.innerWidth < 1024) {
                setSidebarOpen(false);
              }
              return next;
            });
          }}
        />

        {errorBanner && (
          <div className="px-3 sm:px-4 py-2 bg-rose-500/12 border-b border-rose-500/30 text-xs text-rose-600 dark:text-rose-300 flex items-center justify-between gap-2 min-w-0">
            <span className="min-w-0 break-words">{errorBanner}</span>
            <button
              type="button"
              onClick={() => setErrorBanner(null)}
              className="underline cursor-pointer shrink-0"
            >
              Dismiss
            </button>
          </div>
        )}

        <TrajectoryStream
          sessionKey={activeSessionId ?? 'none'}
          items={trajectoryItems}
          profileName={activeProfileMeta?.name ?? 'Husky Studio'}
          isRunning={isRunning}
          onForkFrom={(entryId) => void handleForkFrom(entryId)}
          onRewindTo={(entryId) => void handleRewindTo(entryId)}
          onResolveApproval={handleResolveApproval}
        />

        <ComposerBar
          isRunning={isRunning}
          hasMessages={trajectoryItems.some(
            (item) => item.kind === 'user' || item.kind === 'assistant' || item.kind === 'compaction',
          )}
          starterPrompts={activeProfileMeta?.starterPrompts ?? []}
          onSend={(text) => void handleSend(text)}
          onSteer={handleSteer}
          onAbort={handleAbort}
        />
      </div>

      <InspectorPanel
        open={inspectorOpen}
        onClose={() => setInspectorOpen(false)}
        profileId={selectedProfileId}
        osSandboxCapability={meta?.osSandboxCapability ?? 'UNAVAILABLE'}
        osSandboxEnabled={meta?.osSandboxEnabled ?? false}
        workspaceFiles={workspaceFiles}
        selectedFile={selectedFile}
        fileLoading={fileLoading}
        fileError={fileError}
        onRefreshWorkspace={() => void refreshWorkspace()}
        onSelectWorkspaceFile={(p) => void handleSelectWorkspaceFile(p)}
        skills={skillsByProfile[selectedProfileId] ?? []}
        selectedSkill={selectedSkill}
        onSelectSkill={(name) => void handleSelectSkill(name)}
        onReloadSkills={handleReloadSkills}
        mcpTools={meta?.mcpTools ?? []}
        projectedState={effectiveProjectedState}
        usage={effectiveUsage}
      />
    </div>
  );
};

function buildTrajectoryFromEntries(entries: SessionEntry[]): TrajectoryItem[] {
  const items: TrajectoryItem[] = [];
  let currentAssistantTurn: LiveAssistantTurn | null = null;
  let currentAssistantEntryId: string | undefined;

  const flushAssistant = () => {
    if (currentAssistantTurn) {
      items.push({
        id: currentAssistantEntryId ?? `turn-${items.length}`,
        entryId: currentAssistantEntryId,
        kind: 'assistant',
        assistantTurn: currentAssistantTurn,
      });
      currentAssistantTurn = null;
      currentAssistantEntryId = undefined;
    }
  };

  for (const entry of entries) {
    if (entry.entryType === 'compaction') {
      flushAssistant();
      items.push({
        id: entry.id,
        entryId: entry.id,
        kind: 'compaction',
        compactionSummary: entry.summary,
        compactionTokensBefore: entry.tokensBefore,
      });
      continue;
    }

    if (entry.entryType === 'model_change') {
      flushAssistant();
      items.push({
        id: entry.id,
        kind: 'notice',
        noticeText: `Model set to ${entry.modelId ?? ''} (${entry.reasoningEffort ?? 'NONE'})`,
      });
      continue;
    }

    if (entry.entryType !== 'message') {
      continue;
    }

    if (entry.role === 'user') {
      flushAssistant();
      const userText = (entry.blocks ?? [])
        .filter((b) => b.type === 'text' && b.text)
        .map((b) => b.text ?? '')
        .join('\n');
      items.push({
        id: entry.id,
        entryId: entry.id,
        kind: 'user',
        userText,
        isSteering: Boolean(entry.metadata?.steering),
        timestamp: entry.timestamp,
      });
      continue;
    }

    if (entry.role === 'assistant') {
      if (!currentAssistantTurn) {
        currentAssistantTurn = {
          runId: entry.id,
          thinking: '',
          thinkingStreaming: false,
          text: '',
          textStreaming: false,
          toolCalls: [],
          approvals: [],
          notices: [],
          usage: entry.usage,
        };
      } else if (entry.usage) {
        const prev = currentAssistantTurn.usage ?? EMPTY_USAGE;
        currentAssistantTurn.usage = {
          inputTokens: prev.inputTokens + entry.usage.inputTokens,
          outputTokens: prev.outputTokens + entry.usage.outputTokens,
          cacheReadTokens: prev.cacheReadTokens + entry.usage.cacheReadTokens,
          cacheWriteTokens: prev.cacheWriteTokens + entry.usage.cacheWriteTokens,
          totalTokens: prev.totalTokens + entry.usage.totalTokens,
        };
      }
      currentAssistantEntryId = entry.id;

      for (const block of entry.blocks ?? []) {
        if (block.type === 'thinking' && block.thinking) {
          currentAssistantTurn.thinking +=
            (currentAssistantTurn.thinking ? '\n' : '') + block.thinking;
        } else if (block.type === 'text' && block.text) {
          currentAssistantTurn.text += (currentAssistantTurn.text ? '\n' : '') + block.text;
        } else if (block.type === 'tool_call' && block.id) {
          const call: LiveToolCall = {
            id: block.id,
            name: block.name ?? 'tool',
            argumentsJson: block.argumentsJson ?? '{}',
            status: 'completed',
            progressMessages: [],
          };
          currentAssistantTurn.toolCalls.push(call);
        }
      }
      continue;
    }

    if (entry.role === 'tool' && currentAssistantTurn) {
      for (const block of entry.blocks ?? []) {
        if (block.type === 'tool_result' && block.toolCallId) {
          const tc = currentAssistantTurn.toolCalls.find((t) => t.id === block.toolCallId);
          if (tc) {
            tc.resultContent = block.content ?? '';
            tc.isError = Boolean(block.isError);
            tc.status = block.isError ? 'error' : 'completed';
          }
        }
      }
    }
  }

  flushAssistant();
  return items;
}
