import React, { useCallback, useEffect, useLayoutEffect, useRef, useState } from 'react';
import {
  ArrowDown,
  Bot,
  Brain,
  ChevronDown,
  ChevronRight,
  GitBranch,
  History,
  Info,
  Sparkles,
  User,
} from 'lucide-react';
import type { LiveAssistantTurn, TrajectoryItem } from '../lib/types';
import { ApprovalCard } from './ApprovalCard';
import { MarkdownView } from './MarkdownView';
import { ToolCallCard } from './ToolCallCard';

interface TrajectoryStreamProps {
  sessionKey: string;
  items: TrajectoryItem[];
  profileName: string;
  isRunning: boolean;
  onForkFrom: (entryId: string) => void;
  onRewindTo: (entryId: string) => void;
  onResolveApproval: (
    approvalId: string,
    decision: 'APPROVE_ONCE' | 'APPROVE_SESSION' | 'REJECT',
  ) => Promise<void>;
}

const NEAR_BOTTOM_THRESHOLD_PX = 80;

export const TrajectoryStream: React.FC<TrajectoryStreamProps> = ({
  sessionKey,
  items,
  profileName,
  isRunning,
  onForkFrom,
  onRewindTo,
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
    ? `${lastItem.id}:${lastItem.assistantTurn.text.length}:${lastItem.assistantTurn.thinking.length}:${lastItem.assistantTurn.toolCalls.length}:${lastItem.assistantTurn.approvals.length}`
    : `${lastItem?.id ?? 'empty'}`;

  // Sticky-bottom pin: instant scrollTop update (zero smooth-animation rubber-banding),
  // and only when user hasn't manually scrolled up to read earlier messages.
  useLayoutEffect(() => {
    const grew = items.length > prevItemCountRef.current;
    prevItemCountRef.current = items.length;
    if (grew && lastItem?.kind === 'user') {
      // User just sent a message: always re-engage follow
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
      <div className="flex-1 min-h-0 overflow-y-auto flex flex-col items-center justify-center p-5 sm:p-8 [@media(max-height:520px)]:p-3 text-center">
        <div className="w-11 h-11 sm:w-12 sm:h-12 [@media(max-height:520px)]:w-8 [@media(max-height:520px)]:h-8 rounded-2xl [@media(max-height:520px)]:rounded-xl bg-emerald-500/12 border border-emerald-500/25 flex items-center justify-center mb-3 sm:mb-4 [@media(max-height:520px)]:mb-1.5 shrink-0">
          <Sparkles className="w-5 h-5 sm:w-6 sm:h-6 [@media(max-height:520px)]:w-4 [@media(max-height:520px)]:h-4 text-emerald-500" />
        </div>
        <h2 className="text-base [@media(max-height:520px)]:text-sm font-semibold text-slate-900 dark:text-white">
          {profileName}
        </h2>
        <p className="text-xs [@media(max-height:520px)]:text-[11px] text-slate-500 dark:text-slate-400 max-w-md mt-1.5 [@media(max-height:520px)]:mt-1 leading-relaxed">
          Start a conversation below or pick one of the starter prompts. All tool calls, thinking traces,
          diffs, HITL approvals, and state updates stream live via AG-UI v1.0.
        </p>
      </div>
    );
  }

  return (
    <div className="relative flex-1 min-h-0 flex flex-col">
      <div
        ref={scrollContainerRef}
        onScroll={handleScroll}
        className="flex-1 min-h-0 overflow-y-auto overflow-x-hidden px-3 sm:px-6 py-4 sm:py-5 [@media(max-height:520px)]:py-2.5 space-y-4 sm:space-y-5 [@media(max-height:520px)]:space-y-3"
      >
        <div className="max-w-3xl mx-auto w-full min-w-0 space-y-4 sm:space-y-5 [@media(max-height:520px)]:space-y-3">
        {items.map((item) => {
          if (item.kind === 'compaction') {
            return (
              <div
                key={item.id}
                className="rounded-xl border border-violet-500/30 bg-violet-500/8 px-3.5 py-2.5 text-xs text-violet-700 dark:text-violet-300 min-w-0 max-w-full break-words"
              >
                <div className="font-semibold flex items-center gap-1.5">
                  <Info className="w-3.5 h-3.5 shrink-0" />
                  <span>Context Compacted ({item.compactionTokensBefore ?? 0} tokens summarized)</span>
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
                className="flex items-center justify-center text-[11px] text-slate-500 dark:text-slate-400 min-w-0 max-w-full"
              >
                <span className="px-2.5 py-1 rounded-full bg-slate-100 dark:bg-[#12151e] border border-slate-200 dark:border-[#1f2433] max-w-full truncate">
                  {item.noticeText}
                </span>
              </div>
            );
          }

          if (item.kind === 'user') {
            return (
              <div key={item.id} className="group flex justify-end min-w-0">
                <div className="max-w-[92%] sm:max-w-[85%] min-w-0 flex flex-col items-end gap-1">
                  <div className="flex items-center gap-2 text-[11px] text-slate-500 dark:text-slate-400">
                    {item.isSteering && (
                      <span className="px-1.5 py-0.5 rounded bg-amber-500/15 text-amber-600 dark:text-amber-400 font-medium">
                        Steering
                      </span>
                    )}
                    <span className="inline-flex items-center gap-1">
                      <User className="w-3 h-3" />
                      You
                    </span>
                  </div>
                  <div className="max-w-full rounded-2xl rounded-tr-sm px-3.5 sm:px-4 py-2 sm:py-2.5 bg-emerald-600 text-white text-[13.5px] leading-relaxed shadow-xs whitespace-pre-wrap break-words [overflow-wrap:anywhere]">
                    {item.userText}
                  </div>
                  {item.entryId && !isRunning && (
                    <EntryActions
                      entryId={item.entryId}
                      onForkFrom={onForkFrom}
                      onRewindTo={onRewindTo}
                    />
                  )}
                </div>
              </div>
            );
          }

          if (item.kind === 'assistant' && item.assistantTurn) {
            return (
              <AssistantTurnView
                key={item.id}
                turn={item.assistantTurn}
                entryId={item.entryId}
                isRunning={isRunning}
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
          className="absolute bottom-3 right-4 z-10 inline-flex items-center gap-1.5 px-3 py-1.5 rounded-full text-xs font-medium bg-slate-900/90 dark:bg-[#1b2030]/95 text-white border border-slate-700/60 shadow-lg hover:bg-slate-800 dark:hover:bg-[#252c42] transition-colors cursor-pointer"
        >
          <ArrowDown className="w-3.5 h-3.5" />
          <span>{isRunning ? 'Follow live' : 'Jump to bottom'}</span>
        </button>
      )}
    </div>
  );
};

const AssistantTurnView: React.FC<{
  turn: LiveAssistantTurn;
  entryId?: string;
  isRunning: boolean;
  onForkFrom: (entryId: string) => void;
  onRewindTo: (entryId: string) => void;
  onResolveApproval: (
    approvalId: string,
    decision: 'APPROVE_ONCE' | 'APPROVE_SESSION' | 'REJECT',
  ) => Promise<void>;
}> = ({ turn, entryId, isRunning, onForkFrom, onRewindTo, onResolveApproval }) => {
  return (
    <div className="group flex items-start gap-2 sm:gap-3 min-w-0 max-w-full">
      <div className="w-6 h-6 sm:w-7 sm:h-7 rounded-lg bg-slate-200 dark:bg-[#161b26] border border-slate-300 dark:border-[#1f2433] flex items-center justify-center shrink-0 mt-0.5">
        <Bot className="w-3.5 h-3.5 sm:w-4 sm:h-4 text-emerald-500" />
      </div>
      <div className="flex-1 min-w-0 max-w-full space-y-2.5">
        {turn.thinking && (
          <ThinkingBlock text={turn.thinking} streaming={turn.thinkingStreaming} />
        )}

        {turn.toolCalls.length > 0 && (
          <div className="space-y-2 min-w-0 max-w-full">
            {turn.toolCalls.map((tc) => (
              <ToolCallCard key={tc.id} toolCall={tc} />
            ))}
          </div>
        )}

        {turn.approvals.length > 0 && (
          <div className="space-y-2 min-w-0 max-w-full">
            {turn.approvals.map((app) => (
              <ApprovalCard key={app.approvalId} approval={app} onResolve={onResolveApproval} />
            ))}
          </div>
        )}

        {turn.notices.length > 0 && (
          <div className="space-y-1 min-w-0 max-w-full">
            {turn.notices.map((n) => (
              <div
                key={n.id}
                className={`text-xs px-2.5 py-1.5 rounded-lg border break-words ${
                  n.kind === 'error' || n.kind === 'doom_loop'
                    ? 'bg-rose-500/10 border-rose-500/30 text-rose-600 dark:text-rose-300'
                    : 'bg-slate-100 dark:bg-[#12151e] border-slate-200 dark:border-[#1f2433] text-slate-600 dark:text-slate-400'
                }`}
              >
                {n.message}
              </div>
            ))}
          </div>
        )}

        {turn.text && (
          <div className="rounded-xl bg-white dark:bg-[#12151e] border border-slate-200 dark:border-[#1f2433] px-3 sm:px-4 py-2.5 sm:py-3 shadow-2xs min-w-0 max-w-full overflow-hidden">
            <MarkdownView content={turn.text} />
            {turn.textStreaming && (
              <span className="inline-block w-1.5 h-4 ml-0.5 align-middle bg-emerald-500 animate-pulse" />
            )}
          </div>
        )}

        {!turn.text && !turn.thinking && turn.toolCalls.length === 0 && turn.notices.length === 0 && (
          <div className="text-xs text-slate-400 dark:text-slate-500 italic py-1">
            Thinking...
          </div>
        )}

        <div className="flex flex-wrap items-center justify-between gap-2">
          {turn.usage && (turn.usage.inputTokens > 0 || turn.usage.outputTokens > 0) ? (
            <span className="text-[10.5px] font-mono text-slate-400 dark:text-slate-500">
              {turn.usage.inputTokens} in · {turn.usage.outputTokens} out
              {turn.usage.cacheReadTokens > 0 ? ` · ${turn.usage.cacheReadTokens} cached` : ''}
            </span>
          ) : (
            <span />
          )}
          {entryId && !isRunning && (
            <EntryActions entryId={entryId} onForkFrom={onForkFrom} onRewindTo={onRewindTo} />
          )}
        </div>
      </div>
    </div>
  );
};

const ThinkingBlock: React.FC<{ text: string; streaming: boolean }> = ({ text, streaming }) => {
  const [open, setOpen] = useState(streaming);
  const userToggledRef = useRef(false);
  const contentRef = useRef<HTMLDivElement>(null);

  useEffect(() => {
    if (userToggledRef.current) return;
    if (streaming) {
      setOpen(true);
    } else {
      // Smoothly collapse once thinking finishes so final persisted render has identical height (zero scroll jump)
      setOpen(false);
    }
  }, [streaming]);

  useEffect(() => {
    if (streaming && open && contentRef.current) {
      contentRef.current.scrollTop = contentRef.current.scrollHeight;
    }
  }, [text, streaming, open]);

  return (
    <div className="rounded-lg border border-slate-200 dark:border-[#1f2433] bg-slate-50 dark:bg-[#0e1118] overflow-hidden min-w-0 max-w-full">
      <button
        type="button"
        onClick={() => {
          userToggledRef.current = true;
          setOpen((prev) => !prev);
        }}
        className="w-full flex items-center gap-2 px-3 py-1.5 text-left text-xs text-slate-600 dark:text-slate-400 hover:bg-slate-100 dark:hover:bg-[#141824] transition-colors cursor-pointer"
      >
        {open ? <ChevronDown className="w-3.5 h-3.5 shrink-0" /> : <ChevronRight className="w-3.5 h-3.5 shrink-0" />}
        <Brain className={`w-3.5 h-3.5 shrink-0 ${streaming ? 'text-emerald-500 animate-pulse' : 'text-slate-400'}`} />
        <span className="font-medium truncate">{streaming ? 'Thinking...' : 'Thought Process'}</span>
      </button>
      {open && (
        <div
          ref={contentRef}
          className="px-3 py-2 border-t border-slate-200 dark:border-[#1f2433] text-xs text-slate-600 dark:text-slate-400 whitespace-pre-wrap break-words overflow-y-auto overflow-x-auto max-h-56 max-w-full leading-relaxed font-mono"
        >
          {text}
        </div>
      )}
    </div>
  );
};

const EntryActions: React.FC<{
  entryId: string;
  onForkFrom: (entryId: string) => void;
  onRewindTo: (entryId: string) => void;
}> = ({ entryId, onForkFrom, onRewindTo }) => (
  <div className="opacity-100 sm:opacity-0 sm:group-hover:opacity-100 flex items-center gap-1 transition-opacity">
    <button
      type="button"
      onClick={() => onForkFrom(entryId)}
      title="Fork a new branch from this turn"
      className="inline-flex items-center gap-1 px-1.5 py-0.5 rounded text-[10.5px] text-slate-500 dark:text-slate-400 hover:bg-slate-200 dark:hover:bg-[#1b2030] hover:text-slate-900 dark:hover:text-white cursor-pointer"
    >
      <GitBranch className="w-3 h-3" />
      Fork
    </button>
    <button
      type="button"
      onClick={() => onRewindTo(entryId)}
      title="Rewind active branch to this turn"
      className="inline-flex items-center gap-1 px-1.5 py-0.5 rounded text-[10.5px] text-slate-500 dark:text-slate-400 hover:bg-slate-200 dark:hover:bg-[#1b2030] hover:text-slate-900 dark:hover:text-white cursor-pointer"
    >
      <History className="w-3 h-3" />
      Rewind
    </button>
  </div>
);
