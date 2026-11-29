import React, { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react';
import {
  ArrowDown,
  Bot,
  Brain,
  Check,
  ChevronDown,
  ChevronRight,
  Copy,
  GitBranch,
  History,
  Info,
  Layers,
  Loader2,
  RefreshCw,
  User,
} from 'lucide-react';
import type { TranslateFn } from '../lib/i18n';
import type { ReadingWidth, TranscriptView } from '../lib/preferences';
import {
  partitionToolCallsForCompactView,
  summarizeThinkingPreview,
  summarizeToolArgument,
  summarizeToolNames,
} from '../lib/processGroups';
import type { LiveAssistantTurn, LiveRetryEvent, LiveToolCall, TrajectoryItem } from '../lib/types';
import { ApprovalCard } from './ApprovalCard';
import { EmptyHero } from './EmptyHero';
import { MarkdownView } from './MarkdownView';
import { ToolCallCard } from './ToolCallCard';
import { TurnUsagePopover } from './TurnUsagePopover';

export interface MessageActionTarget {
  entryId: string;
  kind: 'user' | 'assistant';
  previewText: string;
}

interface TrajectoryStreamProps {
  sessionKey: string;
  leafEntryId?: string | null;
  items: TrajectoryItem[];
  profileId: string;
  profileName: string;
  starterPrompts: string[];
  isRunning: boolean;
  readingWidth: ReadingWidth;
  transcriptView: TranscriptView;
  readOnlyToolNames: ReadonlySet<string>;
  t: TranslateFn;
  onSelectStarterPrompt: (prompt: string) => void;
  onForkFrom: (target: MessageActionTarget) => void;
  onRewindTo: (target: MessageActionTarget) => void;
  onPreviewImage: (img: { url: string; alt?: string }) => void;
  onResolveApproval: (
    approvalId: string,
    decision: 'APPROVE_ONCE' | 'APPROVE_SESSION' | 'REJECT',
  ) => Promise<void>;
}

const NEAR_BOTTOM_THRESHOLD_PX = 80;

export const TrajectoryStream: React.FC<TrajectoryStreamProps> = ({
  sessionKey,
  leafEntryId,
  items,
  profileId,
  profileName,
  starterPrompts,
  isRunning,
  readingWidth,
  transcriptView,
  readOnlyToolNames,
  t,
  onSelectStarterPrompt,
  onForkFrom,
  onRewindTo,
  onPreviewImage,
  onResolveApproval,
}) => {
  const scrollContainerRef = useRef<HTMLDivElement>(null);
  const shouldFollowRef = useRef(true);
  const prevItemCountRef = useRef(0);
  const [showJumpToLatest, setShowJumpToLatest] = useState(false);

  const scrollToBottomInstant = useCallback(() => {
    const el = scrollContainerRef.current;
    if (!el) return;
    el.scrollTop = el.scrollHeight;
  }, []);

  const handleScroll = useCallback(() => {
    const el = scrollContainerRef.current;
    if (!el) return;
    const distanceFromBottom = el.scrollHeight - el.scrollTop - el.clientHeight;
    const nearBottom = distanceFromBottom <= NEAR_BOTTOM_THRESHOLD_PX;
    shouldFollowRef.current = nearBottom;
    setShowJumpToLatest(!nearBottom && el.scrollHeight > el.clientHeight + 120);
  }, []);

  // Reset follow & jump instantly when switching sessions
  useLayoutEffect(() => {
    shouldFollowRef.current = true;
    setShowJumpToLatest(false);
    prevItemCountRef.current = items.length;
    scrollToBottomInstant();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [sessionKey]);

  const lastItem = items[items.length - 1];
  const streamSignature = lastItem?.assistantTurn
    ? `${lastItem.id}:${lastItem.assistantTurn.text.length}:${lastItem.assistantTurn.thinking.length}:${lastItem.assistantTurn.toolCalls.length}:${lastItem.assistantTurn.approvals.length}:${lastItem.assistantTurn.retries?.length ?? 0}:${lastItem.assistantTurn.notices.length}`
    : `${lastItem?.id ?? 'empty'}`;

  // Sticky-bottom pin: instant scrollTop update (zero smooth-animation rubber-banding),
  // and only when user hasn't manually scrolled up to read earlier messages.
  useLayoutEffect(() => {
    const grew = items.length > prevItemCountRef.current;
    prevItemCountRef.current = items.length;
    if (grew && lastItem?.kind === 'user') {
      shouldFollowRef.current = true;
      setShowJumpToLatest(false);
    }
    if (shouldFollowRef.current) {
      scrollToBottomInstant();
    }
  }, [items.length, streamSignature, lastItem?.kind, scrollToBottomInstant]);

  const handleJumpToLatest = () => {
    shouldFollowRef.current = true;
    setShowJumpToLatest(false);
    const el = scrollContainerRef.current;
    if (el) {
      el.scrollTo({ top: el.scrollHeight, behavior: 'smooth' });
    }
  };

  const hasConversationMessages = items.some(
    (item) => item.kind === 'user' || item.kind === 'assistant' || item.kind === 'compaction',
  );

  if (!hasConversationMessages) {
    return (
      <EmptyHero
        profileId={profileId}
        profileName={profileName}
        starterPrompts={starterPrompts}
        readingWidth={readingWidth}
        t={t}
        onSelectPrompt={onSelectStarterPrompt}
      />
    );
  }

  const widthClass = readingWidth === 'wide' ? 'max-w-5xl' : 'max-w-3xl';

  return (
    <div className="relative flex-1 min-h-0 flex flex-col">
      <div
        ref={scrollContainerRef}
        onScroll={handleScroll}
        className="flex-1 min-h-0 overflow-y-auto overflow-x-hidden px-3 sm:px-6 py-4 sm:py-6 [@media(max-height:520px)]:py-2.5"
      >
        <div
          className={`${widthClass} mx-auto w-full min-w-0 space-y-5 [@media(max-height:520px)]:space-y-3`}
        >
          {items.map((item) => {
            if (item.kind === 'compaction') {
              return (
                <div
                  key={item.id}
                  className="rounded-xl border border-violet-500/25 bg-violet-500/8 px-3.5 py-2.5 text-xs text-violet-700 dark:text-violet-300 min-w-0 max-w-full break-words"
                >
                  <div className="font-medium flex items-center gap-1.5">
                    <Info className="w-3.5 h-3.5 shrink-0" />
                    <span>
                      {t('trajectory.compacted', { tokens: item.compactionTokensBefore ?? 0 })}
                    </span>
                  </div>
                  {item.compactionSummary && (
                    <p className="mt-1 text-[11.5px] opacity-90 whitespace-pre-wrap break-words">
                      {item.compactionSummary}
                    </p>
                  )}
                </div>
              );
            }

            if (item.kind === 'notice') {
              return (
                <div
                  key={item.id}
                  className="flex items-center justify-center text-[11px] text-[var(--label-caption)] min-w-0 max-w-full"
                >
                  <span className="px-2.5 py-1 rounded-full bg-[var(--bg-elevated)] border border-[var(--border-l1)] max-w-full truncate">
                    {item.noticeText}
                  </span>
                </div>
              );
            }

            if (item.kind === 'user') {
              const images = item.userImages ?? [];
              const hasText = Boolean(item.userText && item.userText.length > 0);
              return (
                <div key={item.id} className="group flex justify-end min-w-0">
                  <div className="max-w-[92%] sm:max-w-[82%] min-w-0 flex flex-col items-end gap-1.5">
                    <div className="flex items-center gap-2 text-[11px] text-[var(--label-caption)]">
                      {item.isSteering && (
                        <span className="px-1.5 py-0.5 rounded-md bg-amber-500/15 text-amber-700 dark:text-amber-300 font-medium">
                          {t('trajectory.steering')}
                        </span>
                      )}
                      <span className="inline-flex items-center gap-1">
                        <User className="w-3 h-3" />
                        {t('trajectory.you')}
                      </span>
                    </div>
                    {images.length > 0 && (
                      <div
                        className={
                          images.length === 1
                            ? 'flex justify-end max-w-full'
                            : 'grid grid-cols-2 gap-1.5 max-w-[296px] w-full'
                        }
                      >
                        {images.map((img, idx) => (
                          <button
                            key={`${item.id}-img-${idx}`}
                            type="button"
                            onClick={() => onPreviewImage({ url: img.url, alt: img.name })}
                            title={t('image.openOriginal')}
                            className={`overflow-hidden rounded-xl border border-[var(--border-l2)] bg-[var(--bg-elevated)] cursor-zoom-in focus:outline-none focus:ring-2 focus:ring-[var(--accent-primary)]/50 transition-transform hover:scale-[1.01] ${
                              images.length === 1 ? 'max-w-[260px]' : 'w-full h-28 sm:h-32'
                            }`}
                          >
                            <img
                              src={img.url}
                              alt={img.name || t('image.preview')}
                              className={
                                images.length === 1
                                  ? 'max-h-56 w-auto max-w-full object-cover block'
                                  : 'w-full h-full object-cover block'
                              }
                            />
                          </button>
                        ))}
                      </div>
                    )}
                    {hasText && (
                      <div className="max-w-full rounded-2xl rounded-tr-sm px-3.5 sm:px-4 py-2 sm:py-2.5 bg-[var(--bg-user-bubble)] border border-[var(--border-l1)] text-[var(--label-primary)] text-[14px] leading-relaxed whitespace-pre-wrap break-words [overflow-wrap:anywhere]">
                        {item.userText}
                      </div>
                    )}
                    <MessageActions
                      copyText={hasText ? item.userText : undefined}
                      fallbackPreviewText={images.length > 0 ? t('image.placeholder') : undefined}
                      entryId={!isRunning ? item.entryId : undefined}
                      itemKind="user"
                      canRewind={Boolean(!isRunning && item.entryId)}
                      onForkFrom={onForkFrom}
                      onRewindTo={onRewindTo}
                      t={t}
                    />
                  </div>
                </div>
              );
            }

            if (item.kind === 'assistant' && item.assistantTurn) {
              const isLatestLeaf = Boolean(item.entryId && leafEntryId && item.entryId === leafEntryId);
              return (
                <AssistantTurnView
                  key={item.id}
                  turn={item.assistantTurn}
                  entryId={item.entryId}
                  canRewind={Boolean(!isRunning && item.entryId && !isLatestLeaf)}
                  isRunning={isRunning}
                  transcriptView={transcriptView}
                  readOnlyToolNames={readOnlyToolNames}
                  t={t}
                  onForkFrom={onForkFrom}
                  onRewindTo={onRewindTo}
                  onResolveApproval={onResolveApproval}
                />
              );
            }

            return null;
          })}
        </div>
      </div>

      {showJumpToLatest && (
        <button
          type="button"
          onClick={handleJumpToLatest}
          className="absolute bottom-3 right-4 z-10 inline-flex items-center gap-1.5 px-3 py-1.5 rounded-full text-xs font-medium bg-[var(--bg-composer)] text-[var(--label-primary)] border border-[var(--border-l3)] shadow-lg hover:bg-[var(--bg-active)] transition-colors cursor-pointer"
        >
          <ArrowDown className="w-3.5 h-3.5" />
          <span>{isRunning ? t('trajectory.followLive') : t('trajectory.jumpBottom')}</span>
        </button>
      )}
    </div>
  );
};

const AssistantTurnView: React.FC<{
  turn: LiveAssistantTurn;
  entryId?: string;
  canRewind: boolean;
  isRunning: boolean;
  transcriptView: TranscriptView;
  readOnlyToolNames: ReadonlySet<string>;
  t: TranslateFn;
  onForkFrom: (target: MessageActionTarget) => void;
  onRewindTo: (target: MessageActionTarget) => void;
  onResolveApproval: (
    approvalId: string,
    decision: 'APPROVE_ONCE' | 'APPROVE_SESSION' | 'REJECT',
  ) => Promise<void>;
}> = ({
  turn,
  entryId,
  canRewind,
  isRunning,
  transcriptView,
  readOnlyToolNames,
  t,
  onForkFrom,
  onRewindTo,
  onResolveApproval,
}) => {
  const compactSegments = useMemo(
    () =>
      transcriptView === 'compact'
        ? partitionToolCallsForCompactView(turn.toolCalls, readOnlyToolNames)
        : null,
    [transcriptView, turn.toolCalls, readOnlyToolNames],
  );

  // Only show resolved approvals inline if pending approvals are docked above InputBar,
  // while keeping non-pending history visible in the trajectory.
  const resolvedApprovals = turn.approvals.filter((a) => a.status !== 'pending');

  return (
    <div className="group flex items-start gap-2.5 sm:gap-3 min-w-0 max-w-full">
      <div className="w-6 h-6 sm:w-7 sm:h-7 rounded-lg bg-[var(--bg-elevated)] border border-[var(--border-l2)] flex items-center justify-center shrink-0 mt-0.5">
        <Bot className="w-3.5 h-3.5 sm:w-4 sm:h-4 text-emerald-500" />
      </div>
      <div className="flex-1 min-w-0 max-w-full space-y-2.5">
        {/* Thinking block: collapsed by default with live single-line preview; expands on click */}
        {turn.thinking && (
          <ThinkingBlock text={turn.thinking} streaming={turn.thinkingStreaming} t={t} />
        )}

        {/* Tool Calls: Compact ProcessGroup vs Detailed view */}
        {turn.toolCalls.length > 0 && (
          <div className="space-y-2 min-w-0 max-w-full">
            {compactSegments
              ? compactSegments.map((seg) =>
                  seg.kind === 'group' ? (
                    <ProcessGroupBar key={seg.id} tools={seg.tools} t={t} />
                  ) : (
                    <ToolCallCard key={seg.id} toolCall={seg.tool} t={t} />
                  ),
                )
              : turn.toolCalls.map((tc) => <ToolCallCard key={tc.id} toolCall={tc} t={t} />)}
          </div>
        )}

        {/* Resolved approvals remain in transcript history; pending ones are docked in ApprovalPanel */}
        {resolvedApprovals.length > 0 && (
          <div className="space-y-2 min-w-0 max-w-full">
            {resolvedApprovals.map((app) => (
              <ApprovalCard
                key={app.approvalId}
                approval={app}
                onResolve={onResolveApproval}
                t={t}
              />
            ))}
          </div>
        )}

        {turn.retries && turn.retries.length > 0 && (
          <div className="space-y-1.5 min-w-0 max-w-full">
            {turn.retries.map((retry) => (
              <RetryNoticeCard key={retry.id} retry={retry} t={t} />
            ))}
          </div>
        )}

        {turn.notices.length > 0 && (
          <div className="space-y-1 min-w-0 max-w-full">
            {turn.notices.map((n) => (
              <div
                key={n.id}
                className={`text-xs px-3 py-1.5 rounded-xl border break-words ${
                  n.kind === 'error' || n.kind === 'doom_loop'
                    ? 'bg-rose-500/10 border-rose-500/30 text-rose-600 dark:text-rose-300'
                    : 'bg-[var(--bg-elevated)] border-[var(--border-l2)] text-[var(--label-secondary)]'
                }`}
              >
                {n.message}
              </div>
            ))}
          </div>
        )}

        {turn.text && (
          <div className="min-w-0 max-w-full overflow-hidden py-0.5">
            <MarkdownView content={turn.text} t={t} />
            {turn.textStreaming && (
              <span className="inline-block w-1.5 h-4 ml-0.5 align-middle rounded-xs bg-[var(--accent-primary)] animate-pulse" />
            )}
          </div>
        )}

        {!turn.text &&
          !turn.thinking &&
          turn.toolCalls.length === 0 &&
          turn.notices.length === 0 &&
          (!turn.retries || turn.retries.length === 0) && (
            <div className="text-xs text-[var(--label-caption)] italic py-1">
              {t('trajectory.thinking')}
            </div>
          )}

        {/* Footer metadata + Copy / Fork / Rewind actions */}
        <div className="flex flex-wrap items-center justify-between gap-2 pt-0.5">
          {turn.usage ? (
            <TurnUsagePopover
              usage={turn.usage}
              stepCount={turn.stepCount}
              tps={formatTokensPerSecond(turn.usage.outputTokens, turn.generationMs)}
              t={t}
            />
          ) : (
            <span />
          )}

          <MessageActions
            copyText={turn.text || undefined}
            entryId={!isRunning ? entryId : undefined}
            itemKind="assistant"
            canRewind={canRewind}
            onForkFrom={onForkFrom}
            onRewindTo={onRewindTo}
            t={t}
          />
        </div>
      </div>
    </div>
  );
};

const PROCESS_TITLE_MINIMUM_MS = 150;

interface LiveProcessHeaderState {
  primary: string;
  detail: string;
  stepCount: number;
}

const ProcessGroupBar: React.FC<{ tools: LiveToolCall[]; t: TranslateFn }> = ({ tools, t }) => {
  const [expanded, setExpanded] = useState(false);

  const activeTools = useMemo(
    () => tools.filter((tc) => tc.status === 'running' || tc.status === 'streaming'),
    [tools],
  );
  const isActive = activeTools.length > 0;

  const targetLive: LiveProcessHeaderState | null = useMemo(() => {
    if (activeTools.length === 0) return null;
    const latestActive = activeTools[activeTools.length - 1];
    const primary =
      activeTools.length > 1
        ? t('process.runningParallel', { count: activeTools.length })
        : t('process.runningTool', { name: latestActive.name });
    return {
      primary,
      detail: summarizeToolArgument(latestActive),
      stepCount: tools.length,
    };
  }, [activeTools, tools.length, t]);

  const [displayedLive, setDisplayedLive] = useState<LiveProcessHeaderState | null>(targetLive);
  const lastLiveUpdateAtRef = useRef<number>(targetLive ? Date.now() : 0);

  useEffect(() => {
    if (!targetLive) {
      setDisplayedLive(null);
      lastLiveUpdateAtRef.current = 0;
      return;
    }

    if (!displayedLive) {
      setDisplayedLive(targetLive);
      lastLiveUpdateAtRef.current = Date.now();
      return;
    }

    if (
      displayedLive.primary === targetLive.primary &&
      displayedLive.detail === targetLive.detail &&
      displayedLive.stepCount === targetLive.stepCount
    ) {
      return;
    }

    const elapsed = Date.now() - lastLiveUpdateAtRef.current;
    if (elapsed >= PROCESS_TITLE_MINIMUM_MS) {
      setDisplayedLive(targetLive);
      lastLiveUpdateAtRef.current = Date.now();
      return;
    }

    const remaining = PROCESS_TITLE_MINIMUM_MS - elapsed;
    const timer = window.setTimeout(() => {
      setDisplayedLive(targetLive);
      lastLiveUpdateAtRef.current = Date.now();
    }, remaining);
    return () => window.clearTimeout(timer);
  }, [targetLive, displayedLive]);

  const liveHeader = isActive ? (displayedLive ?? targetLive) : null;
  const summaryNames = summarizeToolNames(tools, 3);
  const completedLabel =
    tools.length === 1
      ? t('process.summaryOne')
      : t('process.summary', { count: tools.length });

  return (
    <div className="rounded-xl border border-[var(--border-l2)] bg-[var(--bg-elevated)]/60 overflow-hidden min-w-0 max-w-full">
      <button
        type="button"
        onClick={() => setExpanded((prev) => !prev)}
        className="w-full flex items-center gap-2 px-3 py-1.5 text-left text-xs text-[var(--label-secondary)] hover:bg-[var(--bg-hover)] hover:text-[var(--label-primary)] transition-colors cursor-pointer min-w-0"
      >
        {expanded ? (
          <ChevronDown className="w-3.5 h-3.5 text-[var(--label-caption)] shrink-0" />
        ) : (
          <ChevronRight className="w-3.5 h-3.5 text-[var(--label-caption)] shrink-0" />
        )}
        {liveHeader ? (
          <>
            <Loader2 className="w-3.5 h-3.5 text-[var(--accent-primary)] animate-spin shrink-0" />
            <span className="font-medium shrink-0 whitespace-nowrap openhusky-shimmer">
              {liveHeader.primary}
            </span>
            {liveHeader.detail ? (
              <>
                <span className="text-[var(--label-caption)] shrink-0" aria-hidden="true">
                  ·
                </span>
                <span className="font-mono text-[11px] leading-4 text-[var(--label-caption)] truncate min-w-0 flex-1">
                  {liveHeader.detail}
                </span>
              </>
            ) : (
              <span className="flex-1 min-w-0" />
            )}
            <span className="text-[11px] leading-4 text-[var(--label-caption)] shrink-0 tabular-nums whitespace-nowrap">
              {t('process.stepCounter', { count: liveHeader.stepCount })}
            </span>
          </>
        ) : (
          <>
            <Layers className="w-3.5 h-3.5 text-[var(--label-tertiary)] shrink-0" />
            <span className="font-medium shrink-0 whitespace-nowrap">{completedLabel}</span>
            <span className="font-mono text-[11px] leading-4 text-[var(--label-caption)] truncate min-w-0 flex-1">
              ({summaryNames})
            </span>
          </>
        )}
      </button>

      {expanded && (
        <div className="p-2 border-t border-[var(--border-l1)] bg-[var(--bg-base)]/60 space-y-2 min-w-0 max-w-full">
          {tools.map((tc) => (
            <ToolCallCard key={tc.id} toolCall={tc} t={t} />
          ))}
        </div>
      )}
    </div>
  );
};

const ThinkingBlock: React.FC<{ text: string; streaming: boolean; t: TranslateFn }> = ({
  text,
  streaming,
  t,
}) => {
  const [open, setOpen] = useState(false);
  const contentRef = useRef<HTMLDivElement>(null);

  useEffect(() => {
    if (streaming && open && contentRef.current) {
      contentRef.current.scrollTop = contentRef.current.scrollHeight;
    }
  }, [text, streaming, open]);

  const preview = useMemo(
    () => (!open ? summarizeThinkingPreview(text, streaming) : ''),
    [open, text, streaming],
  );

  return (
    <div className="rounded-xl border border-[var(--border-l2)] bg-[var(--bg-elevated)]/65 overflow-hidden min-w-0 max-w-full">
      <button
        type="button"
        onClick={() => setOpen((prev) => !prev)}
        className="w-full flex items-center gap-2 px-3 py-1.5 text-left text-xs text-[var(--label-secondary)] hover:bg-[var(--bg-hover)] hover:text-[var(--label-primary)] transition-colors cursor-pointer min-w-0"
      >
        {open ? (
          <ChevronDown className="w-3.5 h-3.5 text-[var(--label-caption)] shrink-0" />
        ) : (
          <ChevronRight className="w-3.5 h-3.5 text-[var(--label-caption)] shrink-0" />
        )}
        <Brain
          className={`w-3.5 h-3.5 shrink-0 ${
            streaming ? 'text-[var(--accent-primary)] animate-pulse' : 'text-[var(--label-tertiary)]'
          }`}
        />
        <span className={`font-medium shrink-0 whitespace-nowrap ${streaming ? 'openhusky-shimmer' : ''}`}>
          {streaming ? t('trajectory.thinking') : t('trajectory.thoughtProcess')}
        </span>
        {!open && preview && (
          <>
            <span className="text-[var(--label-caption)] shrink-0" aria-hidden="true">
              ·
            </span>
            <span className="truncate min-w-0 flex-1 text-[var(--label-caption)]">
              <span className={streaming ? 'openhusky-shimmer' : undefined}>{preview}</span>
            </span>
          </>
        )}
      </button>
      {open && (
        <div
          ref={contentRef}
          className="px-3 py-2 border-t border-[var(--border-l1)] text-xs text-[var(--label-tertiary)] whitespace-pre-wrap break-words overflow-y-auto overflow-x-auto max-h-56 max-w-full leading-relaxed font-mono"
        >
          {text}
        </div>
      )}
    </div>
  );
};

const MessageActions: React.FC<{
  copyText?: string;
  fallbackPreviewText?: string;
  entryId?: string;
  itemKind: 'user' | 'assistant';
  canRewind: boolean;
  onForkFrom: (target: MessageActionTarget) => void;
  onRewindTo: (target: MessageActionTarget) => void;
  t: TranslateFn;
}> = ({ copyText, fallbackPreviewText, entryId, itemKind, canRewind, onForkFrom, onRewindTo, t }) => {
  const [copied, setCopied] = useState(false);

  if (!copyText && !entryId) return null;

  const previewText = ((copyText ?? '').trim() || fallbackPreviewText || '').replace(/\s+/g, ' ').slice(0, 80);

  const handleCopy = () => {
    if (!copyText) return;
    void navigator.clipboard?.writeText(copyText).then(() => {
      setCopied(true);
      setTimeout(() => setCopied(false), 1500);
    });
  };

  return (
    <div className="opacity-100 sm:opacity-0 sm:group-hover:opacity-100 sm:focus-within:opacity-100 flex items-center gap-1 transition-opacity">
      {copyText && (
        <button
          type="button"
          onClick={handleCopy}
          title={copied ? t('trajectory.action.copied') : t('trajectory.action.copy')}
          className="inline-flex items-center gap-1 px-2 py-0.5 rounded-md text-[11px] text-[var(--label-tertiary)] hover:bg-[var(--bg-hover)] hover:text-[var(--label-primary)] transition-colors cursor-pointer"
        >
          {copied ? (
            <Check className="w-3 h-3 text-emerald-500" />
          ) : (
            <Copy className="w-3 h-3" />
          )}
          <span>{copied ? t('trajectory.action.copied') : t('trajectory.action.copy')}</span>
        </button>
      )}
      {entryId && (
        <>
          <button
            type="button"
            onClick={() => onForkFrom({ entryId, kind: itemKind, previewText })}
            title={t('trajectory.action.forkTitle')}
            className="inline-flex items-center gap-1 px-2 py-0.5 rounded-md text-[11px] text-[var(--label-tertiary)] hover:bg-[var(--bg-hover)] hover:text-[var(--label-primary)] transition-colors cursor-pointer"
          >
            <GitBranch className="w-3 h-3" />
            <span>{t('trajectory.action.fork')}</span>
          </button>
          {canRewind && (
            <button
              type="button"
              onClick={() => onRewindTo({ entryId, kind: itemKind, previewText })}
              title={
                itemKind === 'user'
                  ? t('trajectory.action.rewindUserTitle')
                  : t('trajectory.action.rewindTitle')
              }
              className="inline-flex items-center gap-1 px-2 py-0.5 rounded-md text-[11px] text-[var(--label-tertiary)] hover:bg-[var(--bg-hover)] hover:text-[var(--label-primary)] transition-colors cursor-pointer"
            >
              <History className="w-3 h-3" />
              <span>{t('trajectory.action.rewind')}</span>
            </button>
          )}
        </>
      )}
    </div>
  );
};

function formatTokensPerSecond(outputTokens: number, generationMs?: number): string | null {
  if (!outputTokens || outputTokens <= 0 || !generationMs || generationMs < 50) {
    return null;
  }
  const tps = (outputTokens * 1000) / generationMs;
  if (!Number.isFinite(tps) || tps <= 0) {
    return null;
  }
  return tps >= 100 ? Math.round(tps).toString() : tps.toFixed(1);
}

const RetryNoticeCard: React.FC<{ retry: LiveRetryEvent; t: TranslateFn }> = ({ retry, t }) => {
  const isCompleted = retry.status === 'completed';
  const [expanded, setExpanded] = useState(!isCompleted);
  const [now, setNow] = useState(() => Date.now());

  useEffect(() => {
    if (isCompleted) {
      setExpanded(false);
      return;
    }
    setExpanded(true);
    const id = window.setInterval(() => {
      setNow(Date.now());
    }, 200);
    return () => window.clearInterval(id);
  }, [isCompleted, retry.nextRetryAt]);

  const remainingMs = isCompleted ? 0 : Math.max(0, retry.nextRetryAt - now);
  const isWaiting = !isCompleted && remainingMs > 0;
  const label = isCompleted
    ? t('retry.completed')
    : isWaiting
      ? t('retry.waiting')
      : t('retry.active');
  const headline = isWaiting
    ? t('retry.statusWaiting', {
        label,
        attempt: retry.attempt,
        max: retry.maxRetries,
        seconds: (remainingMs / 1000).toFixed(1),
      })
    : t('retry.statusCount', {
        label,
        attempt: retry.attempt,
        max: retry.maxRetries,
      });

  const delaySeconds = (Math.max(0, retry.delayMs) / 1000).toFixed(1);

  return (
    <div
      className={`rounded-xl border overflow-hidden min-w-0 max-w-full text-xs ${
        isCompleted
          ? 'border-[var(--border-l2)] bg-[var(--bg-elevated)]/60 text-[var(--label-secondary)]'
          : 'border-amber-500/35 bg-amber-500/10 text-amber-800 dark:text-amber-200'
      }`}
    >
      <button
        type="button"
        onClick={() => setExpanded((e) => !e)}
        className="w-full px-3 py-1.5 flex items-center gap-2 text-left hover:bg-[var(--bg-hover)] transition-colors cursor-pointer"
      >
        {expanded ? (
          <ChevronDown className="w-3.5 h-3.5 shrink-0 opacity-70" />
        ) : (
          <ChevronRight className="w-3.5 h-3.5 shrink-0 opacity-70" />
        )}
        <RefreshCw
          className={`w-3.5 h-3.5 shrink-0 ${
            isCompleted ? 'opacity-70' : isWaiting ? 'text-amber-500' : 'text-amber-500 animate-spin'
          }`}
        />
        <span className="font-medium tabular-nums truncate">{headline}</span>
      </button>
      {expanded && (
        <div
          className={`px-3 py-2 border-t space-y-1 text-[11.5px] leading-relaxed break-words ${
            isCompleted
              ? 'border-[var(--border-l1)] text-[var(--label-tertiary)]'
              : 'border-amber-500/20 text-amber-900/90 dark:text-amber-100/90'
          }`}
        >
          {retry.reason && (
            <div>
              <span className="font-medium">{t('retry.failure')}</span> {retry.reason}
            </div>
          )}
          <div className="font-mono tabular-nums opacity-85">
            <span className="font-sans font-medium">{t('retry.delay')}</span> {delaySeconds}s
          </div>
        </div>
      )}
    </div>
  );
};
