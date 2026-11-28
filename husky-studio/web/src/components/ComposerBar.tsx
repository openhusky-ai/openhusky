import React, { useEffect, useState } from 'react';
import { CornerDownLeft, Navigation, Send, Square } from 'lucide-react';

interface ComposerBarProps {
  isRunning: boolean;
  hasMessages: boolean;
  starterPrompts: string[];
  onSend: (text: string) => void;
  onSteer: (instruction: string) => Promise<void>;
  onAbort: () => Promise<void>;
}

export const ComposerBar: React.FC<ComposerBarProps> = ({
  isRunning,
  hasMessages,
  starterPrompts,
  onSend,
  onSteer,
  onAbort,
}) => {
  const [input, setInput] = useState('');
  const [steerStatus, setSteerStatus] = useState<string | null>(null);
  const [isShortViewport, setIsShortViewport] = useState(() =>
    typeof window !== 'undefined' ? window.innerHeight <= 520 : false,
  );

  useEffect(() => {
    if (typeof window === 'undefined' || !window.matchMedia) return;
    const mq = window.matchMedia('(max-height: 520px)');
    const update = () => setIsShortViewport(mq.matches);
    update();
    mq.addEventListener('change', update);
    return () => mq.removeEventListener('change', update);
  }, []);

  const handleSubmit = async () => {
    const trimmed = input.trim();
    if (!trimmed) return;
    setInput('');
    if (isRunning) {
      await onSteer(trimmed);
      setSteerStatus('Steering sent');
      setTimeout(() => setSteerStatus(null), 1800);
    } else {
      onSend(trimmed);
    }
  };

  const handleKeyDown = (e: React.KeyboardEvent<HTMLTextAreaElement>) => {
    if (e.key === 'Enter' && !e.shiftKey) {
      e.preventDefault();
      void handleSubmit();
    }
  };

  return (
    <div className="shrink-0 px-3 sm:px-6 pt-2 pb-[max(0.75rem,env(safe-area-inset-bottom))] sm:pb-[max(1rem,env(safe-area-inset-bottom))] [@media(max-height:520px)]:pt-1.5 [@media(max-height:520px)]:pb-[max(0.375rem,env(safe-area-inset-bottom))] border-t border-slate-200 dark:border-[#1f2433] bg-white/70 dark:bg-[#0b0d12] min-w-0 max-w-full">
      <div className="max-w-3xl mx-auto space-y-2 [@media(max-height:520px)]:space-y-1.5 min-w-0">
        {!hasMessages && !isRunning && starterPrompts.length > 0 && (
          <div className="flex flex-nowrap sm:flex-wrap [@media(max-height:520px)]:flex-nowrap overflow-x-auto sm:overflow-visible [@media(max-height:520px)]:overflow-x-auto no-scrollbar gap-1.5 max-w-full">
            {starterPrompts.map((prompt) => (
              <button
                key={prompt}
                type="button"
                onClick={() => onSend(prompt)}
                className="shrink-0 whitespace-nowrap sm:whitespace-normal [@media(max-height:520px)]:whitespace-nowrap px-2.5 py-1 rounded-full text-xs bg-slate-100 dark:bg-[#12151e] hover:bg-emerald-500/10 border border-slate-200 dark:border-[#1f2433] hover:border-emerald-500/40 text-slate-700 dark:text-slate-300 transition-colors cursor-pointer"
              >
                {prompt}
              </button>
            ))}
          </div>
        )}

        <div
          className={`rounded-xl border p-2 sm:p-2.5 [@media(max-height:520px)]:p-1.5 transition-colors ${
            isRunning
              ? 'border-amber-500/40 bg-amber-500/5 dark:bg-[#12151e]'
              : 'border-slate-200 dark:border-[#1f2433] bg-white dark:bg-[#12151e] focus-within:border-emerald-500/60'
          }`}
        >
          <textarea
            rows={isShortViewport ? 1 : 2}
            value={input}
            onChange={(e) => setInput(e.target.value)}
            onKeyDown={handleKeyDown}
            placeholder={
              isRunning
                ? 'Send a mid-run steering instruction (injected at the next tool boundary)...'
                : 'Ask Husky Studio to inspect files, edit code, run tools, or manage orders...'
            }
            className="w-full resize-none bg-transparent text-base sm:text-[13.5px] [@media(max-height:520px)]:max-h-10 [@media(max-height:520px)]:leading-snug text-slate-900 dark:text-slate-100 placeholder:text-slate-400 dark:placeholder:text-slate-500 focus:outline-none px-1"
          />
          <div className="flex items-center justify-between gap-2 pt-1.5 [@media(max-height:520px)]:pt-1 border-t border-slate-100 dark:border-[#1a1f2d]">
            <div className="text-[11px] text-slate-400 dark:text-slate-500 flex items-center gap-1.5 min-w-0">
              <span className="hidden sm:inline-flex [@media(max-height:520px)]:hidden items-center gap-1.5">
                <CornerDownLeft className="w-3 h-3 shrink-0" />
                <span>Enter to {isRunning ? 'steer' : 'send'} · Shift+Enter for newline</span>
              </span>
              {steerStatus && (
                <span className="text-emerald-500 font-medium truncate">{steerStatus}</span>
              )}
            </div>
            <div className="flex items-center gap-2 shrink-0">
              {isRunning ? (
                <>
                  <button
                    type="button"
                    disabled={!input.trim()}
                    onClick={() => void handleSubmit()}
                    className="inline-flex items-center gap-1.5 px-3 py-1.5 [@media(max-height:520px)]:py-1 rounded-lg text-xs font-medium bg-amber-500 hover:bg-amber-400 text-[#0b0d12] disabled:opacity-40 transition-colors cursor-pointer whitespace-nowrap"
                  >
                    <Navigation className="w-3.5 h-3.5" />
                    Send Steer
                  </button>
                  <button
                    type="button"
                    onClick={() => void onAbort()}
                    className="inline-flex items-center gap-1.5 px-3 py-1.5 [@media(max-height:520px)]:py-1 rounded-lg text-xs font-medium bg-rose-600 hover:bg-rose-500 text-white transition-colors cursor-pointer whitespace-nowrap"
                  >
                    <Square className="w-3 h-3 fill-current" />
                    Abort
                  </button>
                </>
              ) : (
                <button
                  type="button"
                  disabled={!input.trim()}
                  onClick={() => void handleSubmit()}
                  className="inline-flex items-center gap-1.5 px-3.5 py-1.5 [@media(max-height:520px)]:py-1 rounded-lg text-xs font-medium bg-emerald-600 hover:bg-emerald-500 text-white disabled:opacity-40 transition-colors cursor-pointer whitespace-nowrap"
                >
                  <Send className="w-3.5 h-3.5" />
                  Send
                </button>
              )}
            </div>
          </div>
        </div>
      </div>
    </div>
  );
};
