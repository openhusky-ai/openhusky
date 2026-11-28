import React, { useState } from 'react';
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
    <div className="shrink-0 px-4 sm:px-6 pb-4 pt-2 border-t border-slate-200 dark:border-[#1f2433] bg-white/70 dark:bg-[#0b0d12]">
      <div className="max-w-3xl mx-auto space-y-2.5">
        {!hasMessages && !isRunning && starterPrompts.length > 0 && (
          <div className="flex flex-wrap gap-1.5">
            {starterPrompts.map((prompt) => (
              <button
                key={prompt}
                type="button"
                onClick={() => onSend(prompt)}
                className="px-2.5 py-1 rounded-full text-xs bg-slate-100 dark:bg-[#12151e] hover:bg-emerald-500/10 border border-slate-200 dark:border-[#1f2433] hover:border-emerald-500/40 text-slate-700 dark:text-slate-300 transition-colors cursor-pointer"
              >
                {prompt}
              </button>
            ))}
          </div>
        )}

        <div
          className={`rounded-xl border p-2.5 transition-colors ${
            isRunning
              ? 'border-amber-500/40 bg-amber-500/5 dark:bg-[#12151e]'
              : 'border-slate-200 dark:border-[#1f2433] bg-white dark:bg-[#12151e] focus-within:border-emerald-500/60'
          }`}
        >
          <textarea
            rows={2}
            value={input}
            onChange={(e) => setInput(e.target.value)}
            onKeyDown={handleKeyDown}
            placeholder={
              isRunning
                ? 'Send a mid-run steering instruction (injected at the next tool boundary)...'
                : 'Ask Husky Studio to inspect files, edit code, run tools, or manage orders...'
            }
            className="w-full resize-none bg-transparent text-[13.5px] text-slate-900 dark:text-slate-100 placeholder:text-slate-400 dark:placeholder:text-slate-500 focus:outline-none px-1"
          />
          <div className="flex items-center justify-between gap-2 pt-1.5 border-t border-slate-100 dark:border-[#1a1f2d]">
            <div className="text-[11px] text-slate-400 dark:text-slate-500 flex items-center gap-1.5">
              <CornerDownLeft className="w-3 h-3" />
              <span>Enter to {isRunning ? 'steer' : 'send'} · Shift+Enter for newline</span>
              {steerStatus && (
                <span className="ml-2 text-emerald-500 font-medium">{steerStatus}</span>
              )}
            </div>
            <div className="flex items-center gap-2">
              {isRunning ? (
                <>
                  <button
                    type="button"
                    disabled={!input.trim()}
                    onClick={() => void handleSubmit()}
                    className="inline-flex items-center gap-1.5 px-3 py-1.5 rounded-lg text-xs font-medium bg-amber-500 hover:bg-amber-400 text-[#0b0d12] disabled:opacity-40 transition-colors cursor-pointer"
                  >
                    <Navigation className="w-3.5 h-3.5" />
                    Send Steer
                  </button>
                  <button
                    type="button"
                    onClick={() => void onAbort()}
                    className="inline-flex items-center gap-1.5 px-3 py-1.5 rounded-lg text-xs font-medium bg-rose-600 hover:bg-rose-500 text-white transition-colors cursor-pointer"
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
                  className="inline-flex items-center gap-1.5 px-3.5 py-1.5 rounded-lg text-xs font-medium bg-emerald-600 hover:bg-emerald-500 text-white disabled:opacity-40 transition-colors cursor-pointer"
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
