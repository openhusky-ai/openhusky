import React from 'react';
import { ArrowUpRight, Code2, ShoppingBag, Sparkles } from 'lucide-react';
import type { TranslateFn } from '../lib/i18n';
import type { ReadingWidth } from '../lib/preferences';

interface EmptyHeroProps {
  profileId: string;
  profileName: string;
  starterPrompts: string[];
  readingWidth: ReadingWidth;
  t: TranslateFn;
  onSelectPrompt: (prompt: string) => void;
}

export const EmptyHero: React.FC<EmptyHeroProps> = ({
  profileId,
  profileName,
  starterPrompts,
  readingWidth,
  t,
  onSelectPrompt,
}) => {
  const isCoding = profileId === 'coding-ops';
  const isSupport = profileId === 'business-support';
  const widthClass = readingWidth === 'wide' ? 'max-w-5xl' : 'max-w-3xl';

  const subtitle = isCoding
    ? t('hero.subtitle.coding')
    : isSupport
      ? t('hero.subtitle.support')
      : t('hero.subtitle.default');

  return (
    <div className="flex-1 min-h-0 overflow-y-auto overflow-x-hidden flex flex-col items-center justify-center px-4 sm:px-6 py-6 sm:py-10 [@media(max-height:520px)]:py-2.5">
      <div className={`w-full ${widthClass} mx-auto flex flex-col items-center text-center min-w-0`}>
        {/* Calm Brand Mark + Title Row (DSH HeroShell inspired) */}
        <div className="flex items-center justify-center gap-3 [@media(max-height:520px)]:gap-2 mb-2.5 [@media(max-height:520px)]:mb-1">
          <div className="w-10 h-10 sm:w-11 sm:h-11 [@media(max-height:520px)]:w-8 [@media(max-height:520px)]:h-8 rounded-2xl [@media(max-height:520px)]:rounded-xl bg-emerald-500/12 border border-emerald-500/25 flex items-center justify-center shrink-0 transition-transform duration-200 hover:scale-105">
            {isCoding ? (
              <Code2 className="w-5 h-5 [@media(max-height:520px)]:w-4 [@media(max-height:520px)]:h-4 text-emerald-500" />
            ) : isSupport ? (
              <ShoppingBag className="w-5 h-5 [@media(max-height:520px)]:w-4 [@media(max-height:520px)]:h-4 text-sky-500" />
            ) : (
              <Sparkles className="w-5 h-5 [@media(max-height:520px)]:w-4 [@media(max-height:520px)]:h-4 text-emerald-500" />
            )}
          </div>
          <div className="text-left min-w-0">
            <div className="flex items-center gap-2">
              <h2 className="text-xl sm:text-2xl [@media(max-height:520px)]:text-base font-semibold tracking-tight text-[var(--label-primary)] truncate">
                {profileName}
              </h2>
              <span className="hidden sm:inline-flex items-center px-2 py-0.5 rounded-full text-[10.5px] font-mono font-medium bg-[var(--accent-soft)] text-[var(--accent-primary)] border border-[var(--border-l1)]">
                AG-UI
              </span>
            </div>
          </div>
        </div>

        <p className="text-xs sm:text-[13.5px] [@media(max-height:520px)]:text-[11.5px] text-[var(--label-tertiary)] max-w-lg leading-relaxed [@media(max-height:520px)]:line-clamp-2">
          {subtitle}
        </p>

        {/* Starter Prompt Cards: 2-column grid on sm+, horizontal scroll on short landscape, 1-column stack on mobile */}
        {starterPrompts.length > 0 && (
          <div className="w-full mt-6 sm:mt-8 [@media(max-height:520px)]:mt-3 min-w-0">
            <div className="hidden sm:block [@media(max-height:520px)]:hidden text-[11px] font-medium uppercase tracking-wider text-[var(--label-caption)] text-left mb-2.5 px-0.5">
              {t('hero.startersHeading')}
            </div>

            {/* Short-landscape compact horizontal scroll strip */}
            <div className="hidden [@media(max-height:520px)]:flex flex-nowrap overflow-x-auto no-scrollbar gap-2 max-w-full pb-0.5">
              {starterPrompts.map((prompt) => (
                <button
                  key={prompt}
                  type="button"
                  onClick={() => onSelectPrompt(prompt)}
                  className="shrink-0 whitespace-nowrap px-3 py-1.5 rounded-xl text-xs border border-[var(--border-l2)] bg-[var(--bg-elevated)] hover:bg-[var(--bg-active)] text-[var(--label-secondary)] hover:text-[var(--label-primary)] transition-colors cursor-pointer"
                >
                  {prompt}
                </button>
              ))}
            </div>

            {/* Normal viewport: 1-col on narrow mobile, 2-col on sm+ */}
            <div className="grid grid-cols-1 sm:grid-cols-2 [@media(max-height:520px)]:hidden gap-2 sm:gap-2.5 text-left">
              {starterPrompts.map((prompt) => (
                <button
                  key={prompt}
                  type="button"
                  onClick={() => onSelectPrompt(prompt)}
                  className="group flex items-start justify-between gap-2.5 p-3 sm:p-3.5 rounded-xl border border-[var(--border-l2)] bg-[var(--bg-elevated)]/65 hover:bg-[var(--bg-elevated)] hover:border-[var(--border-l4)] text-[12.5px] sm:text-[13px] leading-snug text-[var(--label-secondary)] hover:text-[var(--label-primary)] transition-all cursor-pointer min-w-0"
                >
                  <span className="line-clamp-2 break-words min-w-0">{prompt}</span>
                  <ArrowUpRight className="w-3.5 h-3.5 shrink-0 mt-0.5 text-[var(--label-caption)] group-hover:text-[var(--accent-primary)] transition-colors" />
                </button>
              ))}
            </div>
          </div>
        )}
      </div>
    </div>
  );
};
