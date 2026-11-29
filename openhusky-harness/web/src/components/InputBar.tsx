import React, { useEffect, useLayoutEffect, useRef, useState } from 'react';
import { createPortal } from 'react-dom';
import {
  ArrowUp,
  Brain,
  Check,
  ChevronDown,
  Cpu,
  ImagePlus,
  Navigation,
  Shield,
  ShieldAlert,
  ShieldCheck,
  ShieldOff,
  Square,
  X,
} from 'lucide-react';
import type { MessageKey, TranslateFn } from '../lib/i18n';
import {
  formatImageBytes,
  MAX_IMAGE_ATTACHMENTS,
  type PendingImageAttachment,
} from '../lib/images';
import type { ReadingWidth, SendShortcut } from '../lib/preferences';
import type { ModelMeta, PermissionModeMeta, ReasoningEffort } from '../lib/types';

interface InputBarProps {
  models: ModelMeta[];
  permissionModes: PermissionModeMeta[];
  activeModelId: string;
  activeEffort: ReasoningEffort;
  activePermissionMode: string;
  isRunning: boolean;
  sendShortcut: SendShortcut;
  readingWidth: ReadingWidth;
  t: TranslateFn;
  draftText?: string | null;
  onDraftApplied?: () => void;
  attachments: PendingImageAttachment[];
  onAddFiles: (files: File[]) => void | Promise<void>;
  onRemoveAttachment: (id: string) => void;
  onPreviewImage: (img: { url: string; alt?: string }) => void;
  onChangeModel: (modelId: string) => void;
  onChangeEffort: (effort: ReasoningEffort) => void;
  onChangePermission: (mode: string) => void;
  onOpenModelSettings?: () => void;
  onSend: (text: string) => void;
  onSteer: (instruction: string) => Promise<void>;
  onAbort: () => Promise<void>;
}

const EFFORTS: ReasoningEffort[] = ['NONE', 'LOW', 'MEDIUM', 'HIGH'];

type OpenMenu = 'model' | 'effort' | 'permission' | null;

export const InputBar: React.FC<InputBarProps> = ({
  models,
  permissionModes,
  activeModelId,
  activeEffort,
  activePermissionMode,
  isRunning,
  sendShortcut,
  readingWidth,
  t,
  draftText,
  onDraftApplied,
  attachments,
  onAddFiles,
  onRemoveAttachment,
  onPreviewImage,
  onChangeModel,
  onChangeEffort,
  onChangePermission,
  onOpenModelSettings,
  onSend,
  onSteer,
  onAbort,
}) => {
  const [input, setInput] = useState('');
  const [steerStatus, setSteerStatus] = useState<string | null>(null);
  const [openMenu, setOpenMenu] = useState<OpenMenu>(null);
  const [menuPos, setMenuPos] = useState<{ left: number; bottom: number } | null>(null);
  const [isShortViewport, setIsShortViewport] = useState(() =>
    typeof window !== 'undefined' ? window.innerHeight <= 520 : false,
  );

  const textareaRef = useRef<HTMLTextAreaElement>(null);
  const fileInputRef = useRef<HTMLInputElement>(null);
  const modelBtnRef = useRef<HTMLButtonElement>(null);
  const effortBtnRef = useRef<HTMLButtonElement>(null);
  const permBtnRef = useRef<HTMLButtonElement>(null);
  const menuRef = useRef<HTMLDivElement>(null);

  useEffect(() => {
    if (typeof window === 'undefined' || !window.matchMedia) return;
    const mq = window.matchMedia('(max-height: 520px)');
    const update = () => setIsShortViewport(mq.matches);
    update();
    mq.addEventListener('change', update);
    return () => mq.removeEventListener('change', update);
  }, []);

  useEffect(() => {
    if (draftText != null) {
      setInput(draftText);
      onDraftApplied?.();
      requestAnimationFrame(() => {
        const el = textareaRef.current;
        if (el) {
          el.focus();
          el.setSelectionRange(el.value.length, el.value.length);
        }
      });
    }
  }, [draftText, onDraftApplied]);

  // Auto-resize textarea smoothly without overflow
  useLayoutEffect(() => {
    const el = textareaRef.current;
    if (!el) return;
    el.style.height = 'auto';
    const maxHeight = isShortViewport ? 40 : 180;
    const nextHeight = Math.min(el.scrollHeight, maxHeight);
    el.style.height = `${Math.max(isShortViewport ? 32 : 44, nextHeight)}px`;
  }, [input, isShortViewport]);

  // Dismiss open dropdown on outside pointer or Escape
  useEffect(() => {
    if (!openMenu) return;
    const handlePointerDown = (e: MouseEvent) => {
      const target = e.target as Node;
      if (
        menuRef.current?.contains(target) ||
        modelBtnRef.current?.contains(target) ||
        effortBtnRef.current?.contains(target) ||
        permBtnRef.current?.contains(target)
      ) {
        return;
      }
      setOpenMenu(null);
    };
    const handleKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') setOpenMenu(null);
    };
    const handleResizeOrScroll = () => setOpenMenu(null);
    document.addEventListener('mousedown', handlePointerDown);
    document.addEventListener('keydown', handleKeyDown);
    window.addEventListener('resize', handleResizeOrScroll);
    return () => {
      document.removeEventListener('mousedown', handlePointerDown);
      document.removeEventListener('keydown', handleKeyDown);
      window.removeEventListener('resize', handleResizeOrScroll);
    };
  }, [openMenu]);

  const toggleMenu = (kind: Exclude<OpenMenu, null>, anchor: HTMLButtonElement | null) => {
    if (openMenu === kind) {
      setOpenMenu(null);
      return;
    }
    if (!anchor) return;
    const rect = anchor.getBoundingClientRect();
    const menuWidth = kind === 'model' ? 280 : kind === 'permission' ? 270 : 170;
    const clampedLeft = Math.max(12, Math.min(rect.left, window.innerWidth - menuWidth - 12));
    const bottom = Math.max(12, window.innerHeight - rect.top + 8);
    setMenuPos({ left: clampedLeft, bottom });
    setOpenMenu(kind);
  };

  const handleSubmit = async () => {
    const trimmed = input.trim();
    if (isRunning) {
      if (!trimmed) return;
      setInput('');
      await onSteer(trimmed);
      setSteerStatus(t('composer.steerSent'));
      setTimeout(() => setSteerStatus(null), 2000);
    } else {
      if (!trimmed && attachments.length === 0) return;
      setInput('');
      onSend(trimmed);
    }
  };

  const handlePaste = (e: React.ClipboardEvent<HTMLTextAreaElement>) => {
    if (isRunning) return;
    const clipboard = e.clipboardData;
    if (!clipboard) return;

    const imageFiles: File[] = [];
    for (const item of Array.from(clipboard.items ?? [])) {
      if (item.kind === 'file' && item.type.startsWith('image/')) {
        const file = item.getAsFile();
        if (file) {
          imageFiles.push(file);
        }
      }
    }
    if (imageFiles.length === 0 && clipboard.files && clipboard.files.length > 0) {
      for (const file of Array.from(clipboard.files)) {
        if (file.type.startsWith('image/')) {
          imageFiles.push(file);
        }
      }
    }

    if (imageFiles.length > 0) {
      const plainText = clipboard.getData('text/plain');
      if (!plainText) {
        e.preventDefault();
      }
      void onAddFiles(imageFiles);
    }
  };

  const handleFileChange = (e: React.ChangeEvent<HTMLInputElement>) => {
    const files = e.target.files ? Array.from(e.target.files) : [];
    e.target.value = '';
    if (files.length > 0) {
      void onAddFiles(files);
    }
  };

  const handleKeyDown = (e: React.KeyboardEvent<HTMLTextAreaElement>) => {
    if (e.nativeEvent.isComposing || e.keyCode === 229) return;
    if (sendShortcut === 'mod+enter') {
      if (e.key === 'Enter' && (e.metaKey || e.ctrlKey)) {
        e.preventDefault();
        void handleSubmit();
      }
      return;
    }
    if (e.key === 'Enter' && !e.shiftKey) {
      e.preventDefault();
      void handleSubmit();
    }
  };

  const activeModel = models.find((m) => m.id === activeModelId);
  const fullModelLabel = activeModel?.displayName ?? activeModelId;
  const shortModelLabel = activeModel?.id ?? activeModelId;

  const permissionLabel = (modeId: string, fallback?: string): string => {
    const key = `composer.permission.${modeId}` as MessageKey;
    const translated = t(key);
    return translated !== key ? translated : fallback ?? modeId;
  };

  const activePermMeta = permissionModes.find((m) => m.id === activePermissionMode);
  const activePermLabel = permissionLabel(activePermissionMode, activePermMeta?.label);

  const widthClass = readingWidth === 'wide' ? 'max-w-5xl' : 'max-w-3xl';
  const hasTextInput = input.trim().length > 0;
  const canSend = hasTextInput || attachments.length > 0;
  const atAttachmentLimit = attachments.length >= MAX_IMAGE_ATTACHMENTS;
  const visionUnsupported =
    attachments.length > 0 && activeModel != null && !activeModel.capabilities.vision;

  return (
    <div className="shrink-0 px-3 sm:px-6 pt-1.5 pb-[max(0.75rem,env(safe-area-inset-bottom))] sm:pb-[max(1rem,env(safe-area-inset-bottom))] [@media(max-height:520px)]:pt-1 [@media(max-height:520px)]:pb-[max(0.375rem,env(safe-area-inset-bottom))] bg-[var(--bg-base)] min-w-0 max-w-full">
      <div className={`${widthClass} mx-auto min-w-0`}>
        {/* Transient Steering Confirmation */}
        {steerStatus && (
          <div className="mb-1.5 px-3 py-1 rounded-xl bg-[var(--bg-elevated)] border border-[var(--border-l2)] text-[11.5px] text-emerald-600 dark:text-emerald-400 font-medium inline-flex items-center gap-1.5">
            <Navigation className="w-3 h-3" />
            <span>{steerStatus}</span>
          </div>
        )}

        {/* DSH-style Elevated Composer Card */}
        <div
          className={`composer-card rounded-[20px] sm:rounded-[22px] [@media(max-height:520px)]:rounded-2xl px-3 pt-2.5 pb-2 [@media(max-height:520px)]:px-2.5 [@media(max-height:520px)]:py-1.5 min-w-0 ${
            isRunning ? 'ring-1 ring-amber-500/35' : ''
          }`}
        >
          {/* Hidden Mobile & Desktop Image File Picker */}
          <input
            ref={fileInputRef}
            type="file"
            accept="image/png,image/jpeg,image/webp,image/gif"
            multiple
            className="hidden"
            onChange={handleFileChange}
          />

          {/* DSH-style Thumbnail Attachment Rail */}
          {attachments.length > 0 && (
            <div
              role="group"
              aria-label={t('composer.attachImage')}
              className="flex items-center gap-2 overflow-x-auto no-scrollbar pb-2 mb-1 px-0.5"
            >
              {attachments.map((att) => {
                const metaTitle = `${att.name} (${formatImageBytes(att.sizeBytes)}${
                  att.width && att.height ? ` · ${att.width}×${att.height}` : ''
                })`;
                return (
                  <div key={att.id} className="relative shrink-0 group/thumb pt-1 pr-1">
                    <button
                      type="button"
                      title={metaTitle}
                      onClick={() => onPreviewImage({ url: att.dataUrl, alt: att.name })}
                      className="w-14 h-14 rounded-xl overflow-hidden border border-[var(--border-l2)] bg-[var(--bg-elevated)] block cursor-zoom-in focus:outline-none focus:ring-2 focus:ring-[var(--accent-primary)]/50 transition-transform hover:scale-[1.02]"
                    >
                      <img
                        src={att.dataUrl}
                        alt={att.name}
                        className="w-full h-full object-cover"
                      />
                    </button>
                    <button
                      type="button"
                      onClick={() => onRemoveAttachment(att.id)}
                      aria-label={t('image.remove', { name: att.name })}
                      title={t('image.remove', { name: att.name })}
                      className="absolute top-0 right-0 w-5 h-5 rounded-full bg-slate-900/85 hover:bg-rose-600 text-white border border-white/25 inline-flex items-center justify-center shadow-sm transition-colors cursor-pointer"
                    >
                      <X className="w-3 h-3 stroke-[2.5]" />
                    </button>
                  </div>
                );
              })}
            </div>
          )}

          {visionUnsupported && (
            <div className="mb-1.5 px-2.5 py-1.5 rounded-xl bg-amber-500/10 border border-amber-500/30 text-[11.5px] text-amber-800 dark:text-amber-300 flex items-center justify-between gap-2 flex-wrap">
              <span>{t('composer.visionNotice', { model: fullModelLabel })}</span>
              {onOpenModelSettings && (
                <button
                  type="button"
                  onClick={onOpenModelSettings}
                  className="font-medium underline cursor-pointer shrink-0"
                >
                  {t('composer.visionOpenSettings')}
                </button>
              )}
            </div>
          )}

          <textarea
            ref={textareaRef}
            rows={1}
            value={input}
            onChange={(e) => setInput(e.target.value)}
            onKeyDown={handleKeyDown}
            onPaste={handlePaste}
            placeholder={
              isRunning ? t('composer.placeholder.running') : t('composer.placeholder.idle')
            }
            className="w-full resize-none bg-transparent text-base sm:text-sm leading-6 [@media(max-height:520px)]:leading-snug text-[var(--label-primary)] placeholder:text-[var(--label-caption)] focus:outline-none px-1 max-h-[180px] [@media(max-height:520px)]:max-h-10 overflow-y-auto"
          />

          {/* Bottom Control Row: Left Pill Strip + Right Action Group */}
          <div className="flex items-center justify-between gap-2 pt-1.5 [@media(max-height:520px)]:pt-1 min-w-0">
            {/* Left pill strip (scrollable cleanly on very narrow screens without clipping popovers) */}
            <div className="flex items-center gap-1 sm:gap-1.5 overflow-x-auto no-scrollbar min-w-0 flex-1">
              {/* Image Picker Button (Desktop + Mobile Camera Roll) */}
              <button
                type="button"
                disabled={isRunning || atAttachmentLimit}
                title={
                  atAttachmentLimit
                    ? t('composer.attachLimit', { max: MAX_IMAGE_ATTACHMENTS })
                    : t('composer.attachImage')
                }
                aria-label={t('composer.attachImage')}
                onClick={() => fileInputRef.current?.click()}
                className="inline-flex items-center justify-center h-7 w-7 rounded-lg text-[var(--label-secondary)] hover:bg-[var(--bg-hover)] hover:text-[var(--label-primary)] disabled:opacity-35 disabled:cursor-default shrink-0 transition-colors cursor-pointer"
              >
                <ImagePlus className="w-4 h-4" />
              </button>
              {/* Model Selector Pill */}
              <button
                ref={modelBtnRef}
                type="button"
                aria-haspopup="menu"
                aria-expanded={openMenu === 'model'}
                title={fullModelLabel}
                onClick={() => toggleMenu('model', modelBtnRef.current)}
                className={`inline-flex items-center gap-1.5 h-7 px-2 rounded-lg text-xs font-medium shrink-0 transition-colors cursor-pointer ${
                  openMenu === 'model'
                    ? 'bg-[var(--bg-active)] text-[var(--label-primary)]'
                    : 'text-[var(--label-secondary)] hover:bg-[var(--bg-hover)] hover:text-[var(--label-primary)]'
                }`}
              >
                <Cpu className="w-3.5 h-3.5 text-emerald-500 shrink-0" />
                <span className="sm:hidden max-w-[92px] truncate">{shortModelLabel}</span>
                <span className="hidden sm:inline max-w-[176px] truncate">{fullModelLabel}</span>
                <ChevronDown
                  className={`w-3 h-3 text-[var(--label-caption)] shrink-0 transition-transform ${
                    openMenu === 'model' ? 'rotate-180' : ''
                  }`}
                />
              </button>

              {/* Reasoning Effort Pill */}
              <button
                ref={effortBtnRef}
                type="button"
                aria-haspopup="menu"
                aria-expanded={openMenu === 'effort'}
                title={`${t('composer.effort')}: ${t(`composer.effort.full.${activeEffort}` as MessageKey)}`}
                onClick={() => toggleMenu('effort', effortBtnRef.current)}
                className={`inline-flex items-center gap-1 h-7 px-2 rounded-lg text-xs font-medium shrink-0 transition-colors cursor-pointer ${
                  openMenu === 'effort'
                    ? 'bg-[var(--bg-active)] text-[var(--label-primary)]'
                    : 'text-[var(--label-secondary)] hover:bg-[var(--bg-hover)] hover:text-[var(--label-primary)]'
                }`}
              >
                <Brain
                  className={`w-3.5 h-3.5 shrink-0 ${
                    activeEffort === 'NONE'
                      ? 'text-[var(--label-caption)]'
                      : 'text-[var(--accent-primary)]'
                  }`}
                />
                <span className="whitespace-nowrap">
                  {t(`composer.effort.${activeEffort}` as MessageKey)}
                </span>
                <ChevronDown
                  className={`w-3 h-3 text-[var(--label-caption)] shrink-0 transition-transform ${
                    openMenu === 'effort' ? 'rotate-180' : ''
                  }`}
                />
              </button>

              {/* Permission Mode Pill with Color-Coded Shield */}
              <button
                ref={permBtnRef}
                type="button"
                aria-haspopup="menu"
                aria-expanded={openMenu === 'permission'}
                title={activePermMeta?.description || activePermLabel}
                onClick={() => toggleMenu('permission', permBtnRef.current)}
                className={`inline-flex items-center gap-1.5 h-7 px-2 rounded-lg text-xs font-medium shrink-0 transition-colors cursor-pointer ${
                  openMenu === 'permission'
                    ? 'bg-[var(--bg-active)] text-[var(--label-primary)]'
                    : 'text-[var(--label-secondary)] hover:bg-[var(--bg-hover)] hover:text-[var(--label-primary)]'
                }`}
              >
                <PermissionShieldIcon modeId={activePermissionMode} />
                <span className="whitespace-nowrap">{activePermLabel}</span>
                <ChevronDown
                  className={`w-3 h-3 text-[var(--label-caption)] shrink-0 transition-transform ${
                    openMenu === 'permission' ? 'rotate-180' : ''
                  }`}
                />
              </button>
            </div>

            {/* Right Action Group */}
            <div className="flex items-center gap-1.5 shrink-0">
              {isRunning ? (
                <>
                  {hasTextInput && (
                    <button
                      type="button"
                      onClick={() => void handleSubmit()}
                      title={t('composer.steer')}
                      className="inline-flex items-center gap-1.5 h-8 px-2.5 sm:px-3 rounded-full text-xs font-medium bg-amber-500 hover:bg-amber-400 text-[#0f1115] transition-colors cursor-pointer whitespace-nowrap"
                    >
                      <Navigation className="w-3.5 h-3.5" />
                      <span className="hidden sm:inline">{t('composer.steer')}</span>
                    </button>
                  )}
                  <button
                    type="button"
                    onClick={() => void onAbort()}
                    title={t('composer.stop')}
                    aria-label={t('composer.stop')}
                    className="inline-flex items-center justify-center gap-1.5 h-8 px-2.5 sm:px-3 rounded-full text-xs font-medium bg-rose-600 hover:bg-rose-500 text-white transition-colors cursor-pointer whitespace-nowrap"
                  >
                    <Square className="w-3 h-3 fill-current" />
                    <span className="hidden sm:inline">{t('composer.stop')}</span>
                  </button>
                </>
              ) : (
                <button
                  type="button"
                  disabled={!canSend}
                  onClick={() => void handleSubmit()}
                  title={
                    sendShortcut === 'mod+enter'
                      ? t('composer.hint.modEnter')
                      : t('composer.hint.enter')
                  }
                  aria-label={t('composer.send')}
                  className="w-8 h-8 rounded-full inline-flex items-center justify-center bg-[var(--accent-primary)] hover:bg-[var(--accent-primary-hover)] text-white disabled:opacity-35 disabled:cursor-default transition-all cursor-pointer"
                >
                  <ArrowUp className="w-4 h-4 stroke-[2.25]" />
                </button>
              )}
            </div>
          </div>
        </div>
      </div>

      {/* Portaled Upward Popover Menus (never clipped by overflow-x-auto) */}
      {openMenu &&
        menuPos &&
        createPortal(
          <div
            ref={menuRef}
            role="menu"
            style={{ left: menuPos.left, bottom: menuPos.bottom }}
            className="fixed z-50 popover-surface rounded-xl p-1.5 max-h-[min(320px,calc(100dvh-100px))] overflow-y-auto"
          >
            {openMenu === 'model' && (
              <div className="w-[min(280px,calc(100vw-24px))] space-y-0.5">
                <div className="px-2.5 py-1 text-[10.5px] font-medium uppercase tracking-wider text-[var(--label-caption)]">
                  {t('composer.model')}
                </div>
                {models.map((m) => {
                  const selected = m.id === activeModelId;
                  return (
                    <button
                      key={m.id}
                      type="button"
                      role="menuitemradio"
                      aria-checked={selected}
                      onClick={() => {
                        onChangeModel(m.id);
                        setOpenMenu(null);
                      }}
                      className={`w-full flex items-center justify-between gap-2 px-2.5 py-2 rounded-lg text-left transition-colors cursor-pointer ${
                        selected
                          ? 'bg-[var(--bg-active)] text-[var(--label-primary)]'
                          : 'text-[var(--label-secondary)] hover:bg-[var(--bg-hover)] hover:text-[var(--label-primary)]'
                      }`}
                    >
                      <div className="min-w-0">
                        <div className="text-xs font-medium truncate">{m.displayName}</div>
                        <div className="text-[10.5px] text-[var(--label-caption)] flex items-center gap-1.5 mt-0.5">
                          <span className="truncate">{m.provider}</span>
                          <span>·</span>
                          <span
                            className={
                              m.live
                                ? 'text-emerald-600 dark:text-emerald-400'
                                : 'text-[var(--label-caption)]'
                            }
                          >
                            {m.live ? t('composer.model.live') : t('composer.model.mock')}
                          </span>
                        </div>
                      </div>
                      {selected && <Check className="w-3.5 h-3.5 shrink-0 text-[var(--accent-primary)]" />}
                    </button>
                  );
                })}
              </div>
            )}

            {openMenu === 'effort' && (
              <div className="w-[170px] space-y-0.5">
                <div className="px-2.5 py-1 text-[10.5px] font-medium uppercase tracking-wider text-[var(--label-caption)]">
                  {t('composer.effort')}
                </div>
                {EFFORTS.map((eff) => {
                  const selected = eff === activeEffort;
                  return (
                    <button
                      key={eff}
                      type="button"
                      role="menuitemradio"
                      aria-checked={selected}
                      onClick={() => {
                        onChangeEffort(eff);
                        setOpenMenu(null);
                      }}
                      className={`w-full flex items-center justify-between gap-2 px-2.5 py-1.5 rounded-lg text-xs transition-colors cursor-pointer ${
                        selected
                          ? 'bg-[var(--bg-active)] text-[var(--label-primary)] font-medium'
                          : 'text-[var(--label-secondary)] hover:bg-[var(--bg-hover)] hover:text-[var(--label-primary)]'
                      }`}
                    >
                      <span>{t(`composer.effort.full.${eff}` as MessageKey)}</span>
                      {selected && <Check className="w-3.5 h-3.5 text-[var(--accent-primary)]" />}
                    </button>
                  );
                })}
              </div>
            )}

            {openMenu === 'permission' && (
              <div className="w-[min(276px,calc(100vw-24px))] space-y-0.5">
                <div className="px-2.5 py-1 text-[10.5px] font-medium uppercase tracking-wider text-[var(--label-caption)]">
                  {t('composer.permission')}
                </div>
                {permissionModes.map((mode) => {
                  const selected = mode.id === activePermissionMode;
                  return (
                    <button
                      key={mode.id}
                      type="button"
                      role="menuitemradio"
                      aria-checked={selected}
                      onClick={() => {
                        onChangePermission(mode.id);
                        setOpenMenu(null);
                      }}
                      className={`w-full flex items-start justify-between gap-2 px-2.5 py-2 rounded-lg text-left transition-colors cursor-pointer ${
                        selected
                          ? 'bg-[var(--bg-active)] text-[var(--label-primary)]'
                          : 'text-[var(--label-secondary)] hover:bg-[var(--bg-hover)] hover:text-[var(--label-primary)]'
                      }`}
                    >
                      <div className="flex items-start gap-2 min-w-0">
                        <span className="mt-0.5 shrink-0">
                          <PermissionShieldIcon modeId={mode.id} />
                        </span>
                        <div className="min-w-0">
                          <div className="text-xs font-medium">
                            {permissionLabel(mode.id, mode.label)}
                          </div>
                          <div className="text-[11px] text-[var(--label-caption)] leading-snug mt-0.5">
                            {mode.description}
                          </div>
                        </div>
                      </div>
                      {selected && (
                        <Check className="w-3.5 h-3.5 shrink-0 mt-0.5 text-[var(--accent-primary)]" />
                      )}
                    </button>
                  );
                })}
              </div>
            )}
          </div>,
          document.body,
        )}
    </div>
  );
};

export const PermissionShieldIcon: React.FC<{ modeId: string; className?: string }> = ({
  modeId,
  className = 'w-3.5 h-3.5',
}) => {
  if (modeId === 'read-only') {
    return <Shield className={`${className} text-sky-500`} />;
  }
  if (modeId === 'auto-accept-edits') {
    return <ShieldCheck className={`${className} text-emerald-500`} />;
  }
  if (modeId === 'full-access') {
    return <ShieldOff className={`${className} text-rose-500`} />;
  }
  return <ShieldAlert className={`${className} text-amber-500`} />;
};
