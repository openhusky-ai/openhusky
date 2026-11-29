export type ThemeMode = 'system' | 'light' | 'dark';
export type Locale = 'zh' | 'en';
export type SendShortcut = 'enter' | 'mod+enter';
export type ReadingWidth = 'standard' | 'wide';
export type TranscriptView = 'compact' | 'detailed';

export interface StudioPreferences {
  theme: ThemeMode;
  locale: Locale;
  sendShortcut: SendShortcut;
  readingWidth: ReadingWidth;
  transcriptView: TranscriptView;
  sidebarCollapsed: boolean;
}

export const PREFERENCES_STORAGE_KEY = 'openhusky-studio-prefs-v1';
const LEGACY_PREFERENCES_STORAGE_KEY = ['hu', 'sky-studio-prefs-v1'].join('');

export function detectDefaultLocale(): Locale {
  if (typeof navigator !== 'undefined' && typeof navigator.language === 'string') {
    return navigator.language.toLowerCase().startsWith('zh') ? 'zh' : 'en';
  }
  return 'en';
}

export function defaultPreferences(): StudioPreferences {
  return {
    theme: 'system',
    locale: detectDefaultLocale(),
    sendShortcut: 'enter',
    readingWidth: 'standard',
    transcriptView: 'compact',
    sidebarCollapsed: false,
  };
}

export function loadPreferences(): StudioPreferences {
  const defaults = defaultPreferences();
  if (typeof window === 'undefined') return defaults;
  try {
    let raw = window.localStorage.getItem(PREFERENCES_STORAGE_KEY);
    if (!raw) {
      const legacyRaw = window.localStorage.getItem(LEGACY_PREFERENCES_STORAGE_KEY);
      if (legacyRaw) {
        raw = legacyRaw;
        try {
          window.localStorage.setItem(PREFERENCES_STORAGE_KEY, legacyRaw);
          window.localStorage.removeItem(LEGACY_PREFERENCES_STORAGE_KEY);
        } catch {
          // Ignore storage write/remove errors
        }
      }
    }
    if (!raw) return defaults;
    const parsed = JSON.parse(raw) as Partial<Record<keyof StudioPreferences, unknown>>;
    return {
      theme:
        parsed.theme === 'system' || parsed.theme === 'light' || parsed.theme === 'dark'
          ? parsed.theme
          : defaults.theme,
      locale: parsed.locale === 'zh' || parsed.locale === 'en' ? parsed.locale : defaults.locale,
      sendShortcut:
        parsed.sendShortcut === 'enter' || parsed.sendShortcut === 'mod+enter'
          ? parsed.sendShortcut
          : defaults.sendShortcut,
      readingWidth:
        parsed.readingWidth === 'standard' || parsed.readingWidth === 'wide'
          ? parsed.readingWidth
          : defaults.readingWidth,
      transcriptView:
        parsed.transcriptView === 'compact' || parsed.transcriptView === 'detailed'
          ? parsed.transcriptView
          : defaults.transcriptView,
      sidebarCollapsed:
        typeof parsed.sidebarCollapsed === 'boolean'
          ? parsed.sidebarCollapsed
          : defaults.sidebarCollapsed,
    };
  } catch {
    return defaults;
  }
}

export function savePreferences(prefs: StudioPreferences): void {
  if (typeof window === 'undefined') return;
  try {
    window.localStorage.setItem(PREFERENCES_STORAGE_KEY, JSON.stringify(prefs));
  } catch {
    // Ignore storage quota or private browsing errors
  }
}

export function resolveEffectiveDark(theme: ThemeMode): boolean {
  if (theme === 'dark') return true;
  if (theme === 'light') return false;
  if (typeof window !== 'undefined' && typeof window.matchMedia === 'function') {
    return window.matchMedia('(prefers-color-scheme: dark)').matches;
  }
  return true;
}
