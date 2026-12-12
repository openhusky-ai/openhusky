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
  type AgUiMessagePart,
} from './lib/agui';
import { createTranslator } from './lib/i18n';
import {
  processImageFiles,
  type PendingImageAttachment,
} from './lib/images';
import {
  loadPreferences,
  resolveEffectiveDark,
  savePreferences,
  type HarnessPreferences,
} from './lib/preferences';
import { createSessionStateGuard } from './lib/sessionStateGuard';
import type {
  LiveApproval,
  LiveAssistantTurn,
  LiveToolCall,
  ReasoningEffort,
  SessionDetail,
  SessionEntry,
  SessionSummary,
  SkillDetail,
  SkillMeta,
  HarnessMeta,
  TokenUsage,
  TrajectoryItem,
  UserMessageImage,
  WorkspaceFileContent,
  WorkspaceFileEntry,
} from './lib/types';
import { ApprovalPanel } from './components/ApprovalPanel';
import { ConversationHeader } from './components/ConversationHeader';
import { DropOverlay } from './components/DropOverlay';
import { ImageLightbox } from './components/ImageLightbox';
import { InputBar } from './components/InputBar';
import { InspectorPanel } from './components/InspectorPanel';
import { SettingsModal, type SettingsTab } from './components/SettingsModal';
import { Sidebar } from './components/Sidebar';
import { TrajectoryStream, type MessageActionTarget } from './components/TrajectoryStream';
import { GitBranch, History, X } from 'lucide-react';

const EMPTY_USAGE: TokenUsage = {
  inputTokens: 0,
  outputTokens: 0,
  cacheReadTokens: 0,
  cacheWriteTokens: 0,
  totalTokens: 0,
};

interface LiveSessionRun {
  isRunning: boolean;
  snapshotEntries: SessionEntry[];
  userPrompt: string | null;
  userImages: UserMessageImage[] | null;
  turn: LiveAssistantTurn | null;
  baseProjectedState: Record<string, Record<string, unknown>>;
  projectedState: Record<string, Record<string, unknown>> | null;
  baseUsage: TokenUsage;
  usage: TokenUsage | null;
  contextTokens: number | null;
}

export const App: React.FC = () => {
  const [meta, setMeta] = useState<HarnessMeta | null>(null);
  const [sessions, setSessions] = useState<SessionSummary[]>([]);
  const [activeSessionId, setActiveSessionId] = useState<string | null>(null);
  const [sessionDetail, setSessionDetail] = useState<SessionDetail | null>(null);
  const [selectedProfileId, setSelectedProfileId] = useState<string>('coding-ops');
  const [searchQuery, setSearchQuery] = useState('');

  // Per-session live streaming state so users can freely switch tabs or run concurrent sessions
  const [liveRuns, setLiveRuns] = useState<Record<string, LiveSessionRun>>({});
  const runAbortRefs = useRef<Map<string, AbortController>>(new Map());
  const activeSessionIdRef = useRef<string | null>(null);
  activeSessionIdRef.current = activeSessionId;
  const loadSeqRef = useRef(0);
  const sessionGuardRef = useRef(createSessionStateGuard());

  const activeRun = activeSessionId ? liveRuns[activeSessionId] : undefined;
  const isRunning = Boolean(activeRun?.isRunning);
  const liveUserPrompt = activeRun?.userPrompt ?? null;
  const liveUserImages = activeRun?.userImages ?? null;
  const liveTurn = activeRun?.turn ?? null;
  const liveState = activeRun?.projectedState ?? null;
  const liveUsage = activeRun?.usage ?? null;
  const liveContextTokens = activeRun?.contextTokens ?? null;

  // Multimodal image attachments, drag-and-drop overlay, and lightbox state
  const [pendingAttachments, setPendingAttachments] = useState<PendingImageAttachment[]>([]);
  const [dragActive, setDragActive] = useState(false);
  const [lightboxImage, setLightboxImage] = useState<{ url: string; alt?: string } | null>(null);
  const dragDepthRef = useRef(0);
  const pendingAttachmentsRef = useRef<PendingImageAttachment[]>([]);
  pendingAttachmentsRef.current = pendingAttachments;

  // Persisted UI Preferences
  const [prefs, setPrefs] = useState<HarnessPreferences>(() => loadPreferences());
  const updatePreferences = useCallback((patch: Partial<HarnessPreferences>) => {
    setPrefs((prev) => {
      const next = { ...prev, ...patch };
      savePreferences(next);
      return next;
    });
  }, []);

  const t = useMemo(() => createTranslator(prefs.locale), [prefs.locale]);

  // Transient UI state
  const [mobileSidebarOpen, setMobileSidebarOpen] = useState(false);
  const [settingsOpen, setSettingsOpen] = useState(false);
  const [settingsInitialTab, setSettingsInitialTab] = useState<SettingsTab>('general');
  const [inspectorOpen, setInspectorOpen] = useState(() =>
    typeof window !== 'undefined' ? window.innerWidth >= 1280 : true,
  );
  const [compactingTokens, setCompactingTokens] = useState<Record<string, number>>({});
  const compacting = activeSessionId !== null && activeSessionId in compactingTokens;
  const [errorBanner, setErrorBanner] = useState<string | null>(null);
  const [toastMessage, setToastMessage] = useState<string | null>(null);
  const [composerDraft, setComposerDraft] = useState<string | null>(null);
  const [pendingDialog, setPendingDialog] = useState<
    | {
        mode: 'fork';
        entryId: string;
        previewText: string;
        branchTitle: string;
      }
    | {
        mode: 'rewind';
        entryId: string;
        targetRewindEntryId: string;
        itemKind: 'user' | 'assistant';
        previewText: string;
        affectedCount: number;
        restorePromptText?: string;
      }
    | null
  >(null);
  const [dialogSubmitting, setDialogSubmitting] = useState(false);
  const toastTimerRef = useRef<number | null>(null);

  const showToast = useCallback((msg: string) => {
    setToastMessage(msg);
    if (toastTimerRef.current !== null) {
      window.clearTimeout(toastTimerRef.current);
    }
    toastTimerRef.current = window.setTimeout(() => {
      setToastMessage(null);
      toastTimerRef.current = null;
    }, 2800);
  }, []);

  const handleAddImageFiles = useCallback(
    async (files: File[]) => {
      if (files.length === 0) return;
      const { attachments, errors } = await processImageFiles(
        files,
        pendingAttachmentsRef.current.length,
      );
      if (attachments.length > 0) {
        setPendingAttachments((prev) => [...prev, ...attachments]);
      }
      if (errors.length > 0) {
        const first = errors[0];
        if (first.code === 'unsupported') {
          showToast(t('image.error.unsupported', { name: first.fileName }));
        } else if (first.code === 'too_large') {
          showToast(t('image.error.tooLarge', { name: first.fileName }));
        } else if (first.code === 'limit_reached') {
          showToast(t('image.error.limitReached', { max: first.max }));
        } else {
          showToast(t('image.error.readFailed', { name: first.fileName }));
        }
      }
    },
    [showToast, t],
  );

  const handleRemoveAttachment = useCallback((id: string) => {
    setPendingAttachments((prev) => prev.filter((item) => item.id !== id));
  }, []);

  // Full-pane drag-and-drop listeners with drag-depth counter (zero child flicker)
  useEffect(() => {
    const hasFiles = (e: DragEvent): DataTransfer | null => {
      const dt = e.dataTransfer;
      if (!dt || !dt.types.includes('Files')) return null;
      return dt;
    };
    const reset = () => {
      dragDepthRef.current = 0;
      setDragActive(false);
    };
    const onDragEnter = (e: DragEvent) => {
      if (settingsOpen || pendingDialog !== null) return;
      if (!hasFiles(e)) return;
      e.preventDefault();
      dragDepthRef.current += 1;
      setDragActive(true);
    };
    const onDragOver = (e: DragEvent) => {
      if (settingsOpen || pendingDialog !== null) return;
      const dt = hasFiles(e);
      if (!dt) return;
      e.preventDefault();
      dt.dropEffect = isRunning ? 'none' : 'copy';
    };
    const onDragLeave = (e: DragEvent) => {
      if (!hasFiles(e)) return;
      dragDepthRef.current = Math.max(0, dragDepthRef.current - 1);
      if (dragDepthRef.current === 0) {
        setDragActive(false);
      }
      const leftViewport =
        e.clientX <= 0 ||
        e.clientY <= 0 ||
        e.clientX >= window.innerWidth ||
        e.clientY >= window.innerHeight;
      if ((e.target === document.documentElement || e.target === document.body) && leftViewport) {
        reset();
      }
    };
    const onDrop = (e: DragEvent) => {
      const dt = hasFiles(e);
      if (!dt) return;
      e.preventDefault();
      reset();
      if (isRunning || settingsOpen || pendingDialog !== null) return;
      const dropped = Array.from(dt.files ?? []);
      if (dropped.length > 0) {
        void handleAddImageFiles(dropped);
      }
    };
    document.addEventListener('dragenter', onDragEnter);
    document.addEventListener('dragover', onDragOver);
    document.addEventListener('dragleave', onDragLeave);
    document.addEventListener('drop', onDrop);
    window.addEventListener('dragend', reset);
    return () => {
      document.removeEventListener('dragenter', onDragEnter);
      document.removeEventListener('dragover', onDragOver);
      document.removeEventListener('dragleave', onDragLeave);
      document.removeEventListener('drop', onDrop);
      window.removeEventListener('dragend', reset);
    };
  }, [handleAddImageFiles, isRunning, pendingDialog, settingsOpen]);

  // Workspace & Skills Inspector state
  const [workspaceFiles, setWorkspaceFiles] = useState<WorkspaceFileEntry[]>([]);
  const [selectedFile, setSelectedFile] = useState<WorkspaceFileContent | null>(null);
  const [fileLoading, setFileLoading] = useState(false);
  const [fileError, setFileError] = useState<string | null>(null);
  const [skillsByProfile, setSkillsByProfile] = useState<Record<string, SkillMeta[]>>({});
  const [selectedSkill, setSelectedSkill] = useState<SkillDetail | null>(null);

  // Sync light/dark/system theme on <html> and follow OS prefers-color-scheme live
  useEffect(() => {
    const applyTheme = () => {
      const isDark = resolveEffectiveDark(prefs.theme);
      document.documentElement.classList.toggle('dark', isDark);
    };
    applyTheme();

    if (prefs.theme !== 'system' || typeof window === 'undefined' || !window.matchMedia) {
      return;
    }
    const mq = window.matchMedia('(prefers-color-scheme: dark)');
    mq.addEventListener('change', applyTheme);
    return () => mq.removeEventListener('change', applyTheme);
  }, [prefs.theme]);

  // Sync document language attribute
  useEffect(() => {
    document.documentElement.lang = prefs.locale === 'zh' ? 'zh-CN' : 'en';
  }, [prefs.locale]);

  // Close open mobile/tablet drawers on Escape
  useEffect(() => {
    const handleKeyDown = (e: KeyboardEvent) => {
      if (e.key !== 'Escape' || settingsOpen) return;
      if (mobileSidebarOpen) {
        setMobileSidebarOpen(false);
      }
      if (inspectorOpen && window.innerWidth < 1280) {
        setInspectorOpen(false);
      }
    };
    window.addEventListener('keydown', handleKeyDown);
    return () => window.removeEventListener('keydown', handleKeyDown);
  }, [mobileSidebarOpen, inspectorOpen, settingsOpen]);

  const refreshWorkspace = useCallback(async () => {
    try {
      const files = await fetchWorkspaceFiles('.');
      setWorkspaceFiles(files);
    } catch {
      // ignore transient workspace refresh errors
    }
  }, []);

  const refreshSessions = useCallback(
    async (q = searchQuery) => {
      const list = await fetchSessions(q, 50);
      setSessions(list);
      return list;
    },
    [searchQuery],
  );

  const loadSession = useCallback(async (id: string) => {
    const seq = sessionGuardRef.current.beginView();
    loadSeqRef.current = seq;
    setErrorBanner(null);
    const detail = await fetchSessionDetail(id);
    if (seq !== loadSeqRef.current || !sessionGuardRef.current.isCurrentView(seq)) return;
    activeSessionIdRef.current = detail.id;
    setActiveSessionId(detail.id);
    setSessionDetail(detail);
    setSelectedProfileId(detail.profileId);
    setPendingAttachments([]);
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
          setErrorBanner(err instanceof Error ? err.message : 'Failed to initialize OpenHusky Harness');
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

  const handleCreateSession = async (profileId = selectedProfileId) => {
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
      const abortCtrl = runAbortRefs.current.get(id);
      if (abortCtrl) {
        abortCtrl.abort();
        runAbortRefs.current.delete(id);
        void abortRun(id, 'Session deleted').catch(() => {});
      }
      sessionGuardRef.current.clearSession(id);
      setCompactingTokens((prev) => {
        if (!(id in prev)) return prev;
        const next = { ...prev };
        delete next[id];
        return next;
      });
      setLiveRuns((prev) => {
        if (!(id in prev)) return prev;
        const next = { ...prev };
        delete next[id];
        return next;
      });
      await deleteSession(id);
      const updated = await refreshSessions();
      if (id === activeSessionIdRef.current) {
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
    const targetSessionId = activeSessionIdRef.current;
    if (!targetSessionId) return;
    const token = sessionGuardRef.current.beginMutation(targetSessionId, 'model');
    try {
      const updated = await switchSessionModel(targetSessionId, { modelId });
      if (
        activeSessionIdRef.current === targetSessionId &&
        loadSeqRef.current === token.viewSeq &&
        sessionGuardRef.current.canApply(token, activeSessionIdRef.current)
      ) {
        setSessionDetail((prev) =>
          sessionGuardRef.current.applyFieldPatch(prev, updated, token, activeSessionIdRef.current),
        );
      }
      await refreshSessions();
    } catch (err) {
      if (activeSessionIdRef.current === targetSessionId && loadSeqRef.current === token.viewSeq) {
        setErrorBanner(err instanceof Error ? err.message : 'Failed to switch model');
      }
    }
  };

  const handleChangeEffort = async (effort: ReasoningEffort) => {
    const targetSessionId = activeSessionIdRef.current;
    if (!targetSessionId) return;
    const token = sessionGuardRef.current.beginMutation(targetSessionId, 'effort');
    try {
      const updated = await switchSessionModel(targetSessionId, { reasoningEffort: effort });
      if (
        activeSessionIdRef.current === targetSessionId &&
        loadSeqRef.current === token.viewSeq &&
        sessionGuardRef.current.canApply(token, activeSessionIdRef.current)
      ) {
        setSessionDetail((prev) =>
          sessionGuardRef.current.applyFieldPatch(prev, updated, token, activeSessionIdRef.current),
        );
      }
      await refreshSessions();
    } catch (err) {
      if (activeSessionIdRef.current === targetSessionId && loadSeqRef.current === token.viewSeq) {
        setErrorBanner(err instanceof Error ? err.message : 'Failed to switch reasoning effort');
      }
    }
  };

  const handleChangePermission = async (mode: string) => {
    const targetSessionId = activeSessionIdRef.current;
    if (!targetSessionId) return;
    const token = sessionGuardRef.current.beginMutation(targetSessionId, 'permission');
    try {
      const updated = await switchSessionPermission(targetSessionId, mode);
      if (
        activeSessionIdRef.current === targetSessionId &&
        loadSeqRef.current === token.viewSeq &&
        sessionGuardRef.current.canApply(token, activeSessionIdRef.current)
      ) {
        setSessionDetail((prev) =>
          sessionGuardRef.current.applyFieldPatch(prev, updated, token, activeSessionIdRef.current),
        );
      }
      await refreshSessions();
    } catch (err) {
      if (activeSessionIdRef.current === targetSessionId && loadSeqRef.current === token.viewSeq) {
        setErrorBanner(err instanceof Error ? err.message : 'Failed to switch permission mode');
      }
    }
  };

  const handleCompact = async () => {
    const targetSessionId = activeSessionIdRef.current;
    if (!targetSessionId || isRunning || compacting) return;
    const token = sessionGuardRef.current.beginMutation(targetSessionId, 'detail');
    setCompactingTokens((prev) => ({ ...prev, [targetSessionId]: token.seq }));
    try {
      const res = await compactSession(targetSessionId);
      if (
        activeSessionIdRef.current === targetSessionId &&
        loadSeqRef.current === token.viewSeq &&
        sessionGuardRef.current.canApply(token, activeSessionIdRef.current)
      ) {
        setSessionDetail((prev) =>
          sessionGuardRef.current.applyDetail(prev, res.session, token, activeSessionIdRef.current),
        );
        showToast(res.compacted ? t('toast.compacted') : t('toast.compactNotNeeded'));
      }
      await refreshSessions();
    } catch (err) {
      if (activeSessionIdRef.current === targetSessionId && loadSeqRef.current === token.viewSeq) {
        setErrorBanner(err instanceof Error ? err.message : 'Compaction failed');
      }
    } finally {
      setCompactingTokens((prev) => {
        if (prev[targetSessionId] !== token.seq) return prev;
        const next = { ...prev };
        delete next[targetSessionId];
        return next;
      });
    }
  };

  const requestForkFrom = (target: MessageActionTarget) => {
    if (!activeSessionId || isRunning) return;
    const baseTitle = sessionDetail?.title || t('common.newSession');
    setPendingDialog({
      mode: 'fork',
      entryId: target.entryId,
      previewText: target.previewText,
      branchTitle: t('dialog.fork.defaultPrefix', { title: baseTitle }),
    });
  };

  const requestRewindTo = (target: MessageActionTarget) => {
    if (!activeSessionId || isRunning || !sessionDetail) return;
    const entries = sessionDetail.entries;
    const idx = entries.findIndex((e) => e.id === target.entryId);
    if (idx < 0) return;

    const entry = entries[idx];
    const laterMessages = entries
      .slice(idx + 1)
      .filter((e) => e.entryType === 'message' && (e.role === 'user' || e.role === 'assistant')).length;

    if (target.kind === 'user' && entry.parentId) {
      const userFullText = (entry.blocks ?? [])
        .filter((b) => b.type === 'text' && b.text)
        .map((b) => b.text ?? '')
        .join('\n');
      setPendingDialog({
        mode: 'rewind',
        entryId: target.entryId,
        targetRewindEntryId: entry.parentId,
        itemKind: 'user',
        previewText: target.previewText,
        affectedCount: laterMessages + 1,
        restorePromptText: userFullText,
      });
      return;
    }

    if (laterMessages === 0) {
      return;
    }

    setPendingDialog({
      mode: 'rewind',
      entryId: target.entryId,
      targetRewindEntryId: target.entryId,
      itemKind: target.kind,
      previewText: target.previewText,
      affectedCount: laterMessages,
    });
  };

  const handleConfirmDialog = async () => {
    const targetSessionId = activeSessionIdRef.current;
    if (!pendingDialog || !targetSessionId || isRunning) return;
    const dialogSnapshot = pendingDialog;
    setDialogSubmitting(true);
    try {
      if (dialogSnapshot.mode === 'fork') {
        const viewSeq = loadSeqRef.current;
        const title =
          dialogSnapshot.branchTitle.trim() ||
          t('dialog.fork.defaultPrefix', { title: sessionDetail?.title || t('common.newSession') });
        const forked = await forkSession(targetSessionId, {
          fromEntryId: dialogSnapshot.entryId,
          title,
        });
        setPendingDialog(null);
        await refreshSessions();
        if (activeSessionIdRef.current === targetSessionId && loadSeqRef.current === viewSeq) {
          await loadSession(forked.id);
          showToast(t('toast.forked'));
        }
      } else {
        const token = sessionGuardRef.current.beginMutation(targetSessionId, 'detail');
        const detail = await rewindSession(targetSessionId, dialogSnapshot.targetRewindEntryId);
        const restoredPrompt = dialogSnapshot.restorePromptText;
        setPendingDialog(null);
        const canApplyRewind =
          activeSessionIdRef.current === targetSessionId &&
          loadSeqRef.current === token.viewSeq &&
          sessionGuardRef.current.canApply(token, activeSessionIdRef.current);
        if (canApplyRewind) {
          setSessionDetail((prev) =>
            sessionGuardRef.current.applyDetail(prev, detail, token, activeSessionIdRef.current),
          );
        }
        await refreshSessions();
        if (canApplyRewind && activeSessionIdRef.current === targetSessionId && loadSeqRef.current === token.viewSeq) {
          if (restoredPrompt != null) {
            setComposerDraft(restoredPrompt);
            showToast(t('toast.rewoundToEdit'));
          } else {
            showToast(t('toast.rewound'));
          }
        }
      }
    } catch (err) {
      if (activeSessionIdRef.current === targetSessionId) {
        setErrorBanner(
          err instanceof Error
            ? err.message
            : dialogSnapshot.mode === 'fork'
              ? 'Failed to fork session'
              : 'Failed to rewind session',
        );
      }
      setPendingDialog(null);
    } finally {
      setDialogSubmitting(false);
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

  const handleSettingsChanged = useCallback(
    async (toast?: string) => {
      const updatedMeta = await fetchMeta();
      setMeta(updatedMeta);
      setSkillsByProfile(updatedMeta.skills);
      const targetSessionId = activeSessionIdRef.current;
      if (targetSessionId) {
        const token = sessionGuardRef.current.beginMutation(targetSessionId, 'detail');
        try {
          const detail = await fetchSessionDetail(targetSessionId);
          if (
            activeSessionIdRef.current === targetSessionId &&
            loadSeqRef.current === token.viewSeq &&
            sessionGuardRef.current.canApply(token, activeSessionIdRef.current)
          ) {
            setSessionDetail((prev) =>
              sessionGuardRef.current.applyDetail(prev, detail, token, activeSessionIdRef.current),
            );
          }
        } catch {
          // ignore transient reload error
        }
      }
      await refreshSessions();
      if (toast) {
        showToast(toast);
      }
    },
    [refreshSessions, showToast],
  );

  const applyAgUiEvent = useCallback(
    (event: AgUiEvent, activeThreadId: string) => {
      if (event.type === 'STATE_SNAPSHOT' && event.snapshot) {
        const next: Record<string, Record<string, unknown>> = {};
        for (const [k, v] of Object.entries(event.snapshot)) {
          if (v && typeof v === 'object') {
            next[k] = v as Record<string, unknown>;
          }
        }
        setLiveRuns((prev) => {
          const existing = prev[activeThreadId];
          if (!existing) return prev;
          return {
            ...prev,
            [activeThreadId]: { ...existing, projectedState: next },
          };
        });
        return;
      }

      if (event.type === 'STATE_DELTA' && Array.isArray(event.deltaOps)) {
        const ops = event.deltaOps;
        setLiveRuns((prev) => {
          const existing = prev[activeThreadId];
          if (!existing) return prev;
          return {
            ...prev,
            [activeThreadId]: {
              ...existing,
              projectedState: applyJsonPatch(
                existing.projectedState ?? existing.baseProjectedState,
                ops,
              ),
            },
          };
        });
        return;
      }

      setLiveRuns((prev) => {
        const existingRun = prev[activeThreadId];
        if (!existingRun) return prev;

        const prevTurn = existingRun.turn;
        const turn: LiveAssistantTurn = prevTurn
          ? {
              ...prevTurn,
              toolCalls: prevTurn.toolCalls.map((tc) => ({
                ...tc,
                progressMessages: [...tc.progressMessages],
              })),
              approvals: prevTurn.approvals.map((a) => ({ ...a })),
              retries: (prevTurn.retries ?? []).map((r) => ({ ...r })),
              notices: [...prevTurn.notices],
            }
          : {
              runId: event.runId ?? 'live-run',
              thinking: '',
              thinkingStreaming: false,
              text: '',
              textStreaming: false,
              toolCalls: [],
              approvals: [],
              retries: [],
              notices: [],
            };

        let nextContextTokens = existingRun.contextTokens;
        let nextUsage = existingRun.usage;

        const markActiveRetriesDone = () => {
          if (turn.retries && turn.retries.length > 0) {
            for (const r of turn.retries) {
              if (r.status !== 'completed') {
                r.status = 'completed';
              }
            }
          }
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
            markActiveRetriesDone();
            if (!turn.stepFirstTokenAt) turn.stepFirstTokenAt = Date.now();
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
            markActiveRetriesDone();
            if (!turn.stepFirstTokenAt) turn.stepFirstTokenAt = Date.now();
            turn.thinkingStreaming = false;
            turn.textStreaming = true;
            turn.text += event.delta ?? '';
            break;
          case 'TEXT_MESSAGE_END':
            turn.textStreaming = false;
            break;
          case 'TOOL_CALL_START': {
            markActiveRetriesDone();
            if (!turn.stepFirstTokenAt) turn.stepFirstTokenAt = Date.now();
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
            const tc = turn.toolCalls.find((tItem) => tItem.id === event.toolCallId);
            if (tc) {
              tc.argumentsJson += event.delta ?? '';
            }
            break;
          }
          case 'TOOL_CALL_END': {
            const tc = turn.toolCalls.find((tItem) => tItem.id === event.toolCallId);
            if (tc && tc.status === 'streaming') {
              tc.status = 'running';
            }
            break;
          }
          case 'TOOL_CALL_RESULT': {
            const tc = turn.toolCalls.find((tItem) => tItem.id === event.toolCallId);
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
            if (name === 'openhusky:approval_requested') {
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
              const tc = turn.toolCalls.find((tItem) => tItem.id === toolCallId);
              if (tc) tc.status = 'waiting_approval';
              setSessions((list) =>
                list.map((s) => (s.id === activeThreadId ? { ...s, status: 'WAITING_APPROVAL' } : s)),
              );
            } else if (name === 'openhusky:approval_resolved') {
              const approvalId = String(val.approvalId ?? '');
              const approved = Boolean(val.approved);
              const app = turn.approvals.find((a) => a.approvalId === approvalId);
              if (app) {
                app.status = approved ? 'approved' : 'rejected';
                app.resolutionReason = typeof val.reason === 'string' ? val.reason : undefined;
                const tc = turn.toolCalls.find((tItem) => tItem.id === app.toolCallId);
                if (tc && tc.status === 'waiting_approval') tc.status = 'running';
              }
              setSessions((list) =>
                list.map((s) => (s.id === activeThreadId ? { ...s, status: 'RUNNING' } : s)),
              );
            } else if (name === 'openhusky:tool_progress') {
              const tc = turn.toolCalls.find((tItem) => tItem.id === String(val.toolCallId ?? ''));
              if (tc && typeof val.message === 'string') {
                tc.progressMessages.push(val.message);
              }
            } else if (name === 'openhusky:steering_applied') {
              turn.notices.push({
                id: `steer-${event.timestamp}`,
                kind: 'steering',
                message: `Steering applied: "${String(val.steeringText ?? '')}" (skipped ${String(val.skippedToolsCount ?? 0)} tool(s))`,
                timestamp: event.timestamp,
              });
            } else if (name === 'openhusky:doom_loop_detected') {
              turn.notices.push({
                id: `doom-${event.timestamp}`,
                kind: 'doom_loop',
                message: `Doom loop guard (${String(val.action ?? '')}): ${String(val.toolName ?? '')} x${String(val.consecutiveCount ?? '')}`,
                timestamp: event.timestamp,
              });
            } else if (name === 'openhusky:model_retry') {
              const attempt = Number(val.attempt ?? 1);
              const maxRetries = Number(val.maxRetries ?? 2);
              const delayMs = Math.max(0, Number(val.delayMs ?? 0));
              const reason = typeof val.reason === 'string' ? val.reason : '';
              markActiveRetriesDone();
              turn.stepFirstTokenAt = undefined;
              turn.retries = turn.retries ?? [];
              turn.retries.push({
                id: `retry-${attempt}-${event.timestamp}`,
                attempt,
                maxRetries,
                delayMs,
                nextRetryAt: Date.now() + delayMs,
                reason,
                status: delayMs > 0 ? 'waiting' : 'retrying',
                timestamp: event.timestamp,
              });
            }
            break;
          }
          case 'STEP_FINISHED': {
            turn.stepCount = (turn.stepCount ?? 0) + 1;
            if (turn.stepFirstTokenAt) {
              turn.generationMs = (turn.generationMs ?? 0) + Math.max(1, Date.now() - turn.stepFirstTokenAt);
              turn.stepFirstTokenAt = undefined;
            }
            const ctxTokens = Number(event.metadata?.contextTokens ?? 0);
            if (Number.isFinite(ctxTokens) && ctxTokens > 0) {
              nextContextTokens = ctxTokens;
            }
            const rawStepUsage = event.metadata?.usage;
            if (rawStepUsage && typeof rawStepUsage === 'object') {
              const suObj = rawStepUsage as Record<string, unknown>;
              const stepUsage: TokenUsage = {
                inputTokens: Number(suObj.inputTokens ?? 0) || 0,
                outputTokens: Number(suObj.outputTokens ?? 0) || 0,
                cacheReadTokens: Number(suObj.cacheReadTokens ?? 0) || 0,
                cacheWriteTokens: Number(suObj.cacheWriteTokens ?? 0) || 0,
                totalTokens: Number(suObj.totalTokens ?? 0) || 0,
              };
              const prevTurnUsage = turn.usage ?? EMPTY_USAGE;
              turn.usage = {
                inputTokens: prevTurnUsage.inputTokens + stepUsage.inputTokens,
                outputTokens: prevTurnUsage.outputTokens + stepUsage.outputTokens,
                cacheReadTokens: prevTurnUsage.cacheReadTokens + stepUsage.cacheReadTokens,
                cacheWriteTokens: prevTurnUsage.cacheWriteTokens + stepUsage.cacheWriteTokens,
                totalTokens: prevTurnUsage.totalTokens + stepUsage.totalTokens,
              };
              const base = nextUsage ?? existingRun.baseUsage;
              nextUsage = {
                inputTokens: base.inputTokens + stepUsage.inputTokens,
                outputTokens: base.outputTokens + stepUsage.outputTokens,
                cacheReadTokens: base.cacheReadTokens + stepUsage.cacheReadTokens,
                cacheWriteTokens: base.cacheWriteTokens + stepUsage.cacheWriteTokens,
                totalTokens: base.totalTokens + stepUsage.totalTokens,
              };
              turn.hasStepUsage = true;
            }
            break;
          }
          case 'RUN_ERROR':
            markActiveRetriesDone();
            turn.thinkingStreaming = false;
            turn.textStreaming = false;
            if (activeSessionIdRef.current === activeThreadId) {
              setErrorBanner(event.message ?? 'Run failed');
            }
            turn.notices.push({
              id: `err-${event.timestamp}`,
              kind: 'error',
              message: event.message ?? 'Run failed',
              timestamp: event.timestamp,
            });
            break;
          case 'RUN_FINISHED': {
            markActiveRetriesDone();
            turn.thinkingStreaming = false;
            turn.textStreaming = false;
            turn.outcome = event.outcome;
            const terminationReason =
              typeof event.metadata?.terminationReason === 'string'
                ? event.metadata.terminationReason
                : null;
            if (terminationReason === 'MAX_STEPS') {
              turn.notices.push({
                id: `term-${event.timestamp}`,
                kind: 'error',
                message: t('run.termination.maxSteps', { max: meta?.maxStepsPerTurn ?? 128 }),
                timestamp: event.timestamp,
              });
            } else if (terminationReason === 'TOKEN_BUDGET_EXHAUSTED') {
              turn.notices.push({
                id: `term-${event.timestamp}`,
                kind: 'error',
                message: t('run.termination.tokenBudget'),
                timestamp: event.timestamp,
              });
            } else if (terminationReason === 'DURATION_BUDGET_EXHAUSTED') {
              turn.notices.push({
                id: `term-${event.timestamp}`,
                kind: 'error',
                message: t('run.termination.durationBudget'),
                timestamp: event.timestamp,
              });
            } else if (terminationReason === 'MODEL_MAX_TOKENS') {
              turn.notices.push({
                id: `term-${event.timestamp}`,
                kind: 'error',
                message: t('run.termination.modelMaxTokens'),
                timestamp: event.timestamp,
              });
            }
            if (turn.stepFirstTokenAt) {
              turn.generationMs = (turn.generationMs ?? 0) + Math.max(1, Date.now() - turn.stepFirstTokenAt);
              turn.stepFirstTokenAt = undefined;
            }
            if (event.metadata && typeof event.metadata.contextTokens === 'number' && event.metadata.contextTokens > 0) {
              nextContextTokens = event.metadata.contextTokens;
            }
            if (!turn.hasStepUsage && event.usage) {
              const u: TokenUsage = {
                inputTokens: Number(event.usage.inputTokens ?? 0),
                outputTokens: Number(event.usage.outputTokens ?? 0),
                cacheReadTokens: Number(event.usage.cacheReadTokens ?? 0),
                cacheWriteTokens: Number(event.usage.cacheWriteTokens ?? 0),
                totalTokens: Number(event.usage.totalTokens ?? 0),
              };
              turn.usage = u;
              const base = existingRun.usage ?? existingRun.baseUsage;
              nextUsage = {
                inputTokens: base.inputTokens + u.inputTokens,
                outputTokens: base.outputTokens + u.outputTokens,
                cacheReadTokens: base.cacheReadTokens + u.cacheReadTokens,
                cacheWriteTokens: base.cacheWriteTokens + u.cacheWriteTokens,
                totalTokens: base.totalTokens + u.totalTokens,
              };
            }
            break;
          }
        }
        return {
          ...prev,
          [activeThreadId]: {
            ...existingRun,
            turn,
            contextTokens: nextContextTokens,
            usage: nextUsage,
          },
        };
      });
    },
    [meta?.maxStepsPerTurn, refreshWorkspace, t],
  );

  const handleSend = async (promptText: string) => {
    if (isRunning) return;
    const imagesToSend = pendingAttachmentsRef.current;
    if (!promptText.trim() && imagesToSend.length === 0) return;

    setErrorBanner(null);
    setPendingAttachments([]);
    let targetSessionId = activeSessionId;
    let targetProfileId = selectedProfileId;
    let snapshotEntries: SessionEntry[] =
      sessionDetail && sessionDetail.id === targetSessionId ? sessionDetail.entries : [];
    let baseProjectedState: Record<string, Record<string, unknown>> =
      sessionDetail && sessionDetail.id === targetSessionId ? sessionDetail.projectedState : {};
    let baseUsage: TokenUsage =
      sessionDetail && sessionDetail.id === targetSessionId ? sessionDetail.usage : EMPTY_USAGE;

    if (!targetSessionId) {
      const created = await createSession({
        profileId: selectedProfileId,
        modelId: meta?.defaultModelId,
      });
      targetSessionId = created.id;
      targetProfileId = created.profileId;
      snapshotEntries = [];
      baseProjectedState = {};
      baseUsage = EMPTY_USAGE;
      const seq = sessionGuardRef.current.beginView();
      loadSeqRef.current = seq;
      activeSessionIdRef.current = created.id;
      setActiveSessionId(created.id);
    }

    const controller = new AbortController();
    runAbortRefs.current.set(targetSessionId, controller);

    const liveImages =
      imagesToSend.length > 0
        ? imagesToSend.map((img) => ({
            url: img.dataUrl,
            mediaType: img.mimeType,
            name: img.name,
          }))
        : null;

    setLiveRuns((prev) => ({
      ...prev,
      [targetSessionId]: {
        isRunning: true,
        snapshotEntries,
        userPrompt: promptText,
        userImages: liveImages,
        turn: {
          runId: 'pending',
          thinking: '',
          thinkingStreaming: false,
          text: '',
          textStreaming: false,
          toolCalls: [],
          approvals: [],
          notices: [],
        },
        baseProjectedState,
        projectedState: null,
        baseUsage,
        usage: null,
        contextTokens: null,
      },
    }));
    setSessions((list) =>
      list.map((s) => (s.id === targetSessionId ? { ...s, status: 'RUNNING' } : s)),
    );

    const messageContent: string | AgUiMessagePart[] =
      imagesToSend.length === 0
        ? promptText
        : [
            ...(promptText.trim().length > 0
              ? [{ type: 'text' as const, text: promptText }]
              : []),
            ...imagesToSend.map((img) => ({
              type: 'image' as const,
              mimeType: img.mimeType,
              data: img.base64Data,
            })),
          ];

    try {
      await streamAgUiRun(
        {
          threadId: targetSessionId,
          messages: [{ role: 'user', content: messageContent }],
          forwardedProps: { profileId: targetProfileId },
        },
        (ev) => applyAgUiEvent(ev, targetSessionId),
        controller.signal,
      );
    } catch (err) {
      if (!(err instanceof DOMException && err.name === 'AbortError')) {
        if (activeSessionIdRef.current === targetSessionId) {
          setErrorBanner(err instanceof Error ? err.message : 'AG-UI stream error');
        }
      }
    } finally {
      runAbortRefs.current.delete(targetSessionId);
      const clearLiveRun = () => {
        setLiveRuns((prev) => {
          if (!(targetSessionId in prev)) return prev;
          const next = { ...prev };
          delete next[targetSessionId];
          return next;
        });
      };
      try {
        if (activeSessionIdRef.current === targetSessionId) {
          const token = sessionGuardRef.current.beginMutation(targetSessionId, 'detail');
          const detail = await fetchSessionDetail(targetSessionId);
          // Only swap sessionDetail if the user is still viewing this session and view generation; otherwise let background finish silently.
          if (
            activeSessionIdRef.current === targetSessionId &&
            loadSeqRef.current === token.viewSeq &&
            sessionGuardRef.current.canApply(token, activeSessionIdRef.current)
          ) {
            activeSessionIdRef.current = detail.id;
            setActiveSessionId(detail.id);
            setSessionDetail((prev) =>
              sessionGuardRef.current.applyDetail(prev, detail, token, activeSessionIdRef.current),
            );
            setSelectedProfileId(detail.profileId);
          }
        }
        clearLiveRun();
      } catch {
        clearLiveRun();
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
    await abortRun(activeSessionId, 'Aborted from OpenHusky Harness UI');
  };

  const handleResolveApproval = async (
    approvalId: string,
    decision: 'APPROVE_ONCE' | 'APPROVE_SESSION' | 'REJECT',
  ) => {
    await approveToolCall(approvalId, decision);
  };

  // Build trajectory items from persisted entries (or pre-run snapshot while running to prevent duplicate entries when switching tabs back and forth)
  const trajectoryItems = useMemo(() => {
    const baseEntries = activeRun?.isRunning
      ? activeRun.snapshotEntries
      : (sessionDetail?.entries ?? []);
    const items = buildTrajectoryFromEntries(baseEntries);
    if ((liveUserPrompt && liveUserPrompt.length > 0) || (liveUserImages && liveUserImages.length > 0)) {
      items.push({
        id: 'live-user',
        kind: 'user',
        userText: liveUserPrompt ?? '',
        userImages: liveUserImages ?? undefined,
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
  }, [activeRun?.isRunning, activeRun?.snapshotEntries, sessionDetail?.entries, liveUserPrompt, liveUserImages, liveTurn]);

  // Overlay live background run statuses onto sidebar session summaries so every running/waiting tab shows live feedback
  const effectiveSessions = useMemo(
    () =>
      sessions.map((s) => {
        const run = liveRuns[s.id];
        if (!run?.isRunning) return s;
        const waiting = (run.turn?.approvals ?? []).some((a) => a.status === 'pending');
        const nextStatus: SessionSummary['status'] = waiting ? 'WAITING_APPROVAL' : 'RUNNING';
        return s.status === nextStatus ? s : { ...s, status: nextStatus };
      }),
    [sessions, liveRuns],
  );

  const activeProfileMeta = useMemo(
    () => meta?.profiles.find((p) => p.id === selectedProfileId) ?? meta?.profiles[0],
    [meta, selectedProfileId],
  );

  // Known read-only tool names from backend metadata for accurate compact ProcessGroup folding
  const readOnlyToolNames = useMemo(() => {
    const names = new Set<string>();
    for (const p of meta?.profiles ?? []) {
      for (const tool of p.tools) {
        if (tool.readOnly) names.add(tool.name);
      }
    }
    for (const tool of meta?.mcpTools ?? []) {
      if (tool.readOnly) names.add(tool.name);
    }
    return names;
  }, [meta]);

  // Collect pending approvals from active liveTurn (or rehydrated sessionDetail.pendingApprovals)
  const pendingApprovals = useMemo<LiveApproval[]>(() => {
    const fromLive = (liveTurn?.approvals ?? []).filter((a) => a.status === 'pending');
    if (fromLive.length > 0) return fromLive;
    if (!liveTurn && sessionDetail?.pendingApprovals && sessionDetail.pendingApprovals.length > 0) {
      return sessionDetail.pendingApprovals.map((a) => ({
        approvalId: a.approvalId,
        toolCallId: a.toolCallId,
        toolName: a.toolName,
        argumentsJson: a.argumentsJson,
        reason: a.reason,
        status: 'pending' as const,
      }));
    }
    return [];
  }, [liveTurn, sessionDetail?.pendingApprovals]);

  const effectiveProjectedState = liveState ?? sessionDetail?.projectedState ?? {};
  const effectiveUsage = liveUsage ?? sessionDetail?.usage ?? EMPTY_USAGE;
  const effectiveContextTokens = liveContextTokens ?? sessionDetail?.contextTokens ?? 0;
  const activeModelId = sessionDetail?.modelId ?? meta?.defaultModelId ?? 'demo-mock';
  const activeEffort = ((sessionDetail?.reasoningEffort as ReasoningEffort) ?? 'NONE') as ReasoningEffort;
  const activePermissionMode = sessionDetail?.permissionMode ?? 'approval-required';
  const activeModelMeta = useMemo(
    () => meta?.models.find((m) => m.id === activeModelId),
    [meta?.models, activeModelId],
  );

  const handleToggleSidebar = () => {
    if (typeof window !== 'undefined' && window.innerWidth >= 1024) {
      updatePreferences({ sidebarCollapsed: !prefs.sidebarCollapsed });
    } else {
      if (typeof window !== 'undefined' && window.innerWidth < 1280) {
        setInspectorOpen(false);
      }
      setMobileSidebarOpen((open) => !open);
    }
  };

  return (
    <div className="h-dvh w-full overflow-hidden flex bg-[var(--bg-base)] text-[var(--label-primary)]">
      <Sidebar
        sessions={effectiveSessions}
        activeSessionId={activeSessionId}
        searchQuery={searchQuery}
        onSearchChange={setSearchQuery}
        onCreateSession={() => {
          setMobileSidebarOpen(false);
          void handleCreateSession(selectedProfileId);
        }}
        onSelectSession={(id) => {
          setMobileSidebarOpen(false);
          if (id !== activeSessionId) {
            void loadSession(id);
          }
        }}
        onDeleteSession={(id) => void handleDeleteSession(id)}
        desktopCollapsed={prefs.sidebarCollapsed}
        onCollapseDesktop={() => updatePreferences({ sidebarCollapsed: true })}
        mobileOpen={mobileSidebarOpen}
        onCloseMobile={() => setMobileSidebarOpen(false)}
        onOpenSettings={() => {
          setMobileSidebarOpen(false);
          setSettingsInitialTab('general');
          setSettingsOpen(true);
        }}
        t={t}
      />

      <div className="flex-1 min-w-0 flex flex-col h-full overflow-hidden">
        <ConversationHeader
          session={sessionDetail}
          activeModel={activeModelMeta}
          contextTokens={effectiveContextTokens}
          usage={effectiveUsage}
          isRunning={isRunning}
          compacting={compacting}
          sidebarCollapsed={prefs.sidebarCollapsed}
          readingWidth={prefs.readingWidth}
          inspectorOpen={inspectorOpen}
          t={t}
          onToggleSidebar={handleToggleSidebar}
          onCreateSession={() => void handleCreateSession(selectedProfileId)}
          onCompact={() => void handleCompact()}
          onToggleReadingWidth={() =>
            updatePreferences({
              readingWidth: prefs.readingWidth === 'standard' ? 'wide' : 'standard',
            })
          }
          onOpenSettings={() => {
            setSettingsInitialTab('general');
            setSettingsOpen(true);
          }}
          onToggleInspector={() => {
            setInspectorOpen((o) => {
              const next = !o;
              if (next && typeof window !== 'undefined' && window.innerWidth < 1024) {
                setMobileSidebarOpen(false);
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
              className="underline cursor-pointer shrink-0 font-medium"
            >
              {t('common.dismiss')}
            </button>
          </div>
        )}

        <TrajectoryStream
          sessionKey={activeSessionId ?? 'none'}
          leafEntryId={sessionDetail?.leafEntryId}
          items={trajectoryItems}
          profileName={activeProfileMeta?.name ?? t('brand.title')}
          starterPrompts={activeProfileMeta?.starterPrompts ?? []}
          isRunning={isRunning}
          readingWidth={prefs.readingWidth}
          transcriptView={prefs.transcriptView}
          readOnlyToolNames={readOnlyToolNames}
          t={t}
          onSelectStarterPrompt={(prompt) => void handleSend(prompt)}
          onForkFrom={requestForkFrom}
          onRewindTo={requestRewindTo}
          onPreviewImage={setLightboxImage}
          onResolveApproval={handleResolveApproval}
        />

        <ApprovalPanel
          approvals={pendingApprovals}
          readingWidth={prefs.readingWidth}
          t={t}
          onResolve={handleResolveApproval}
        />

        <InputBar
          models={meta?.models ?? []}
          permissionModes={meta?.permissionModes ?? []}
          activeModelId={activeModelId}
          activeEffort={activeEffort}
          activePermissionMode={activePermissionMode}
          isRunning={isRunning}
          sendShortcut={prefs.sendShortcut}
          readingWidth={prefs.readingWidth}
          t={t}
          draftText={composerDraft}
          onDraftApplied={() => setComposerDraft(null)}
          attachments={pendingAttachments}
          onAddFiles={handleAddImageFiles}
          onRemoveAttachment={handleRemoveAttachment}
          onPreviewImage={setLightboxImage}
          onChangeModel={(m) => void handleChangeModel(m)}
          onChangeEffort={(e) => void handleChangeEffort(e)}
          onChangePermission={(p) => void handleChangePermission(p)}
          onOpenModelSettings={() => {
            setSettingsInitialTab('providers');
            setSettingsOpen(true);
          }}
          onSend={(text) => void handleSend(text)}
          onSteer={handleSteer}
          onAbort={handleAbort}
        />
      </div>

      <InspectorPanel
        open={inspectorOpen}
        onClose={() => setInspectorOpen(false)}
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
        contextTokens={effectiveContextTokens}
        contextWindow={activeModelMeta?.contextWindow ?? 128_000}
        usage={effectiveUsage}
        t={t}
      />

      <SettingsModal
        open={settingsOpen}
        initialTab={settingsInitialTab}
        onClose={() => setSettingsOpen(false)}
        configMode={meta?.configMode ?? 'editable'}
        preferences={prefs}
        onUpdatePreferences={updatePreferences}
        models={meta?.models ?? []}
        permissionModes={meta?.permissionModes ?? []}
        activeModelId={activeModelId}
        activeEffort={activeEffort}
        activePermissionMode={activePermissionMode}
        onChangeModel={(m) => void handleChangeModel(m)}
        onChangeEffort={(e) => void handleChangeEffort(e)}
        onChangePermission={(p) => void handleChangePermission(p)}
        osSandboxEnabled={meta?.osSandboxEnabled ?? false}
        osSandboxCapability={meta?.osSandboxCapability ?? 'UNAVAILABLE'}
        webToolsEnabled={meta?.webToolsEnabled ?? false}
        activeProfileName={activeProfileMeta?.name ?? selectedProfileId}
        skills={skillsByProfile[selectedProfileId] ?? []}
        onReloadSkills={handleReloadSkills}
        onSettingsChanged={handleSettingsChanged}
        t={t}
      />

      {pendingDialog && (
        <div
          className="fixed inset-0 z-50 flex items-center justify-center p-4 bg-black/45 backdrop-blur-[2px]"
          onClick={() => {
            if (!dialogSubmitting) setPendingDialog(null);
          }}
        >
          <div
            role="dialog"
            aria-modal="true"
            className="w-full max-w-md rounded-2xl border border-[var(--border-l2)] bg-[var(--bg-elevated)] shadow-2xl p-5 space-y-4"
            onClick={(e) => e.stopPropagation()}
          >
            <div className="flex items-start justify-between gap-3">
              <div className="flex items-center gap-2.5">
                <div
                  className={`w-8 h-8 rounded-xl flex items-center justify-center shrink-0 ${
                    pendingDialog.mode === 'fork'
                      ? 'bg-[var(--accent-soft)] text-[var(--accent-primary)]'
                      : 'bg-amber-500/15 text-amber-600 dark:text-amber-400'
                  }`}
                >
                  {pendingDialog.mode === 'fork' ? (
                    <GitBranch className="w-4 h-4" />
                  ) : (
                    <History className="w-4 h-4" />
                  )}
                </div>
                <h3 className="text-sm font-semibold text-[var(--label-primary)]">
                  {pendingDialog.mode === 'fork'
                    ? t('dialog.fork.title')
                    : t('dialog.rewind.title')}
                </h3>
              </div>
              <button
                type="button"
                disabled={dialogSubmitting}
                onClick={() => setPendingDialog(null)}
                className="p-1 rounded-lg text-[var(--label-tertiary)] hover:bg-[var(--bg-hover)] hover:text-[var(--label-primary)] cursor-pointer"
              >
                <X className="w-4 h-4" />
              </button>
            </div>

            <p className="text-xs leading-relaxed text-[var(--label-secondary)]">
              {pendingDialog.mode === 'fork'
                ? t('dialog.fork.desc')
                : pendingDialog.restorePromptText != null
                  ? t('dialog.rewind.descUserEdit', { count: pendingDialog.affectedCount })
                  : t('dialog.rewind.descAssistant', { count: pendingDialog.affectedCount })}
            </p>

            {pendingDialog.previewText && (
              <div className="px-3 py-2 rounded-xl bg-[var(--bg-base)] border border-[var(--border-l1)] text-xs text-[var(--label-secondary)] line-clamp-2 break-words">
                “{pendingDialog.previewText}”
              </div>
            )}

            {pendingDialog.mode === 'fork' && (
              <div className="space-y-1.5">
                <label className="block text-xs font-medium text-[var(--label-secondary)]">
                  {t('dialog.fork.nameLabel')}
                </label>
                <input
                  type="text"
                  autoFocus
                  value={pendingDialog.branchTitle}
                  onChange={(e) =>
                    setPendingDialog((prev) =>
                      prev && prev.mode === 'fork' ? { ...prev, branchTitle: e.target.value } : prev,
                    )
                  }
                  onKeyDown={(e) => {
                    if (e.key === 'Enter' && !dialogSubmitting) {
                      e.preventDefault();
                      void handleConfirmDialog();
                    }
                  }}
                  className="w-full px-3 py-2 rounded-xl text-base sm:text-xs bg-[var(--bg-base)] border border-[var(--border-l2)] text-[var(--label-primary)] focus:outline-none focus:border-[var(--accent-primary)]"
                />
              </div>
            )}

            <div className="flex items-center justify-end gap-2 pt-1">
              <button
                type="button"
                disabled={dialogSubmitting}
                onClick={() => setPendingDialog(null)}
                className="px-3.5 py-1.5 rounded-xl text-xs font-medium border border-[var(--border-l2)] bg-[var(--bg-base)] text-[var(--label-secondary)] hover:bg-[var(--bg-hover)] hover:text-[var(--label-primary)] transition-colors cursor-pointer disabled:opacity-50"
              >
                {t('dialog.cancel')}
              </button>
              <button
                type="button"
                disabled={dialogSubmitting}
                onClick={() => void handleConfirmDialog()}
                className={`px-3.5 py-1.5 rounded-xl text-xs font-medium text-white transition-colors cursor-pointer disabled:opacity-50 ${
                  pendingDialog.mode === 'fork'
                    ? 'bg-[var(--accent-primary)] hover:opacity-90'
                    : 'bg-amber-600 hover:bg-amber-500'
                }`}
              >
                {pendingDialog.mode === 'fork'
                  ? t('dialog.fork.confirm')
                  : pendingDialog.restorePromptText != null
                    ? t('dialog.rewind.confirmEdit')
                    : t('dialog.rewind.confirm')}
              </button>
            </div>
          </div>
        </div>
      )}

      {toastMessage && (
        <div className="fixed top-14 left-1/2 -translate-x-1/2 z-50 px-3.5 py-2 rounded-full bg-slate-900/90 dark:bg-slate-100/95 text-white dark:text-slate-900 text-xs font-medium shadow-lg pointer-events-none">
          {toastMessage}
        </div>
      )}

      {dragActive && <DropOverlay disabled={isRunning} t={t} />}

      {lightboxImage && (
        <ImageLightbox
          src={lightboxImage.url}
          alt={lightboxImage.alt}
          onClose={() => setLightboxImage(null)}
          t={t}
        />
      )}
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

    if (entry.entryType === 'custom' && entry.type === 'studio:model_retry') {
      const attempt = Number(entry.payload?.attempt ?? 1);
      const maxRetries = Number(entry.payload?.maxRetries ?? 2);
      const delayMs = Math.max(0, Number(entry.payload?.delayMs ?? 0));
      const reason = typeof entry.payload?.reason === 'string' ? entry.payload.reason : '';
      if (!currentAssistantTurn) {
        currentAssistantTurn = {
          runId: entry.id,
          thinking: '',
          thinkingStreaming: false,
          text: '',
          textStreaming: false,
          toolCalls: [],
          approvals: [],
          retries: [],
          notices: [],
        };
        currentAssistantEntryId = entry.id;
      }
      currentAssistantTurn.retries = currentAssistantTurn.retries ?? [];
      currentAssistantTurn.retries.push({
        id: entry.id,
        attempt,
        maxRetries,
        delayMs,
        nextRetryAt: 0,
        reason,
        status: 'completed',
        timestamp: Date.parse(entry.timestamp) || Date.now(),
      });
      continue;
    }

    if (entry.entryType === 'custom' && entry.type === 'studio:run_error') {
      const message =
        typeof entry.payload?.message === 'string' && entry.payload.message.trim()
          ? entry.payload.message.trim()
          : 'Run failed';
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
        };
        currentAssistantEntryId = entry.id;
      }
      currentAssistantTurn.notices.push({
        id: entry.id,
        kind: 'error',
        message,
        timestamp: Date.parse(entry.timestamp) || Date.now(),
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
      const userImages: UserMessageImage[] = (entry.blocks ?? [])
        .filter((b) => b.type === 'image' && b.url)
        .map((b) => ({
          url: b.url!,
          mediaType: b.mediaType,
        }));
      items.push({
        id: entry.id,
        entryId: entry.id,
        kind: 'user',
        userText,
        userImages: userImages.length > 0 ? userImages : undefined,
        isSteering: Boolean(entry.metadata?.steering),
        timestamp: entry.timestamp,
      });
      continue;
    }

    if (entry.role === 'assistant') {
      const stepGenMs =
        typeof entry.metadata?.generationMs === 'number' && entry.metadata.generationMs > 0
          ? entry.metadata.generationMs
          : typeof entry.metadata?.durationMs === 'number' && entry.metadata.durationMs > 0
            ? entry.metadata.durationMs
            : 0;
      if (!currentAssistantTurn) {
        currentAssistantTurn = {
          runId: entry.id,
          thinking: '',
          thinkingStreaming: false,
          text: '',
          textStreaming: false,
          toolCalls: [],
          approvals: [],
          retries: [],
          notices: [],
          usage: entry.usage,
          stepCount: 1,
          generationMs: stepGenMs > 0 ? stepGenMs : undefined,
        };
      } else {
        currentAssistantTurn.stepCount = (currentAssistantTurn.stepCount ?? 0) + 1;
        if (entry.usage) {
          const prev = currentAssistantTurn.usage ?? EMPTY_USAGE;
          currentAssistantTurn.usage = {
            inputTokens: prev.inputTokens + entry.usage.inputTokens,
            outputTokens: prev.outputTokens + entry.usage.outputTokens,
            cacheReadTokens: prev.cacheReadTokens + entry.usage.cacheReadTokens,
            cacheWriteTokens: prev.cacheWriteTokens + entry.usage.cacheWriteTokens,
            totalTokens: prev.totalTokens + entry.usage.totalTokens,
          };
        }
        if (stepGenMs > 0) {
          currentAssistantTurn.generationMs = (currentAssistantTurn.generationMs ?? 0) + stepGenMs;
        }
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
          const tc = currentAssistantTurn.toolCalls.find((tItem) => tItem.id === block.toolCallId);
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
