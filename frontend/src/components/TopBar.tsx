import { t, type Locale } from '../lib/i18n';
import type { SessionConfig } from '../lib/session';
import type { WsConnectionState } from '../lib/stompClient';
import { resolveTheme, type ThemePreference } from '../lib/theme';
import type { EventConfigResponse } from '../types/api';
import {
  IconArrowLeft,
  IconMessage,
  IconMoon,
  IconSettings,
  IconSun,
  IconWifi,
  IconWifiOff,
} from './Icons';

interface TopBarProps {
  locale: Locale;
  eventConfig: EventConfigResponse | null;
  session: SessionConfig | null;
  wsState: WsConnectionState;
  isBrowserOnline: boolean;
  pendingCount: number;
  conflictCount: number;
  themePref: ThemePreference;
  showBack?: boolean;
  backLabel?: string;
  onBack?: () => void;
  titleOverride?: string;
  subtitleOverride?: string;
  showNotesButton?: boolean;
  unreadNotesCount?: number;
  onOpenNotes?: () => void;
  onOpenSync: () => void;
  onToggleTheme: () => void;
  onOpenSettings: () => void;
}

export function TopBar({
  locale,
  eventConfig,
  session,
  wsState,
  isBrowserOnline,
  pendingCount,
  conflictCount,
  themePref,
  showBack,
  backLabel,
  onBack,
  titleOverride,
  subtitleOverride,
  showNotesButton,
  unreadNotesCount = 0,
  onOpenNotes,
  onOpenSync,
  onToggleTheme,
  onOpenSettings,
}: TopBarProps) {
  const renderedTheme = resolveTheme(themePref);
  const isLive = isBrowserOnline && wsState === 'connected';
  const isConnecting = isBrowserOnline && wsState === 'connecting';

  const statusTone =
    conflictCount > 0
      ? 'border-[var(--signal-danger)] bg-[var(--signal-danger-soft)] text-[var(--signal-danger)]'
      : !isLive
        ? 'border-[var(--signal-warn)] bg-[var(--signal-warn-soft)] text-[var(--signal-warn)]'
        : pendingCount > 0
          ? 'border-[var(--signal-warn)] bg-[var(--signal-warn-soft)] text-[var(--signal-warn)]'
          : 'border-[var(--border-hairline)] bg-[var(--bg-recessed)] text-[var(--signal-live)]';

  const roleLabel =
    session?.role === 'ADMIN'
      ? t(locale, 'roleBadgeAdmin')
      : session?.role === 'HEAD_JUDGE'
        ? t(locale, 'roleBadgeHead')
        : session?.role === 'JUDGE'
          ? t(locale, 'roleBadgeJudge')
          : null;

  return (
    <header class="pt-safe sticky top-0 z-30 border-b border-[var(--border-hairline)] bg-[var(--bg-surface)]">
      <div class="mx-auto flex h-13 max-w-6xl items-center justify-between gap-2 px-3 sm:px-4">
        {/* Left: Back OR Event Mark */}
        <div class="flex min-w-0 items-center gap-2.5">
          {showBack && onBack ? (
            <button
              type="button"
              onClick={onBack}
              class="btn-tactile flex h-9 items-center gap-1.5 rounded-md border border-[var(--border-hairline)] bg-[var(--bg-elevated)] px-2.5 text-sm font-medium text-[var(--ink-primary)]"
              aria-label={backLabel || t(locale, 'back')}
            >
              <IconArrowLeft size={16} />
              <span class="hidden sm:inline">{backLabel || t(locale, 'back')}</span>
            </button>
          ) : (
            <div class="flex h-8 w-8 shrink-0 items-center justify-center overflow-hidden rounded-md border border-[var(--border-hairline)] bg-[var(--bg-recessed)]">
              {eventConfig?.logoUrl ? (
                <img
                  src={eventConfig.logoUrl}
                  alt={eventConfig.name}
                  class="h-full w-full object-contain"
                />
              ) : (
                <span class="font-tabular text-xs font-bold tracking-tight text-[var(--ink-primary)]">
                  F2<span class="text-[var(--accent)]">.</span>
                </span>
              )}
            </div>
          )}

          <div class="min-w-0">
            <div class="flex items-center gap-2">
              <span class="truncate text-sm font-semibold tracking-tight text-[var(--ink-primary)]">
                {titleOverride || eventConfig?.name || 'F2LiveScoring'}
              </span>
              {roleLabel && !titleOverride && (
                <span class="font-tabular hidden rounded-sm border border-[var(--border-hairline)] bg-[var(--bg-recessed)] px-1.5 py-0.5 text-[10px] font-semibold tracking-wider text-[var(--ink-secondary)] sm:inline-block">
                  {roleLabel}
                </span>
              )}
            </div>
            {(subtitleOverride || session?.judgeCode) && (
              <div class="truncate text-[11px] text-[var(--ink-muted)]">
                {subtitleOverride ||
                  `${session?.judgeName ? `${session.judgeName} · ` : ''}${session?.judgeCode || ''}`}
              </div>
            )}
          </div>
        </div>

        {/* Right: Sync telemetry + Notes + Theme + Settings */}
        <div class="flex shrink-0 items-center gap-1.5">
          {session && (
            <button
              type="button"
              onClick={onOpenSync}
              class={`btn-tactile font-tabular flex h-9 items-center gap-1.5 rounded-md border px-2.5 text-xs font-semibold tracking-wide ${statusTone}`}
              title={t(locale, 'syncQueueTitle')}
            >
              {isLive ? (
                <span class="live-dot h-2 w-2 rounded-full bg-[var(--signal-live)]" />
              ) : isConnecting ? (
                <IconWifi size={14} />
              ) : (
                <IconWifiOff size={14} />
              )}
              <span>
                {isLive
                  ? t(locale, 'online')
                  : isConnecting
                    ? t(locale, 'connecting')
                    : t(locale, 'offline')}
              </span>
              {conflictCount > 0 ? (
                <span class="rounded-sm bg-[var(--signal-danger)] px-1 py-0.2 text-[10px] text-[var(--signal-danger-ink)]">
                  !{conflictCount}
                </span>
              ) : pendingCount > 0 ? (
                <span class="rounded-sm bg-[var(--signal-warn)] px-1 py-0.2 text-[10px] text-[var(--signal-warn-ink)]">
                  {pendingCount}
                </span>
              ) : null}
            </button>
          )}

          {showNotesButton && onOpenNotes && (
            <button
              type="button"
              onClick={onOpenNotes}
              class="btn-tactile relative flex h-9 w-9 items-center justify-center rounded-md border border-[var(--border-hairline)] bg-[var(--bg-elevated)] text-[var(--ink-secondary)]"
              aria-label={t(locale, 'judgeNotesTitle')}
              title={t(locale, 'judgeNotesTitle')}
            >
              <IconMessage size={17} />
              {unreadNotesCount > 0 && (
                <span class="font-tabular absolute -top-1 -right-1 flex h-4 min-w-4 items-center justify-center rounded-full bg-[var(--accent)] px-1 text-[10px] font-bold text-[var(--accent-ink)]">
                  {unreadNotesCount}
                </span>
              )}
            </button>
          )}

          <button
            type="button"
            onClick={onToggleTheme}
            class="btn-tactile flex h-9 w-9 items-center justify-center rounded-md border border-[var(--border-hairline)] bg-[var(--bg-elevated)] text-[var(--ink-secondary)]"
            aria-label={renderedTheme === 'dark' ? t(locale, 'themeLight') : t(locale, 'themeDark')}
            title={renderedTheme === 'dark' ? t(locale, 'themeLight') : t(locale, 'themeDark')}
          >
            {renderedTheme === 'dark' ? <IconSun size={17} /> : <IconMoon size={17} />}
          </button>

          <button
            type="button"
            onClick={onOpenSettings}
            class="btn-tactile flex h-9 w-9 items-center justify-center rounded-md border border-[var(--border-hairline)] bg-[var(--bg-elevated)] text-[var(--ink-secondary)]"
            aria-label={t(locale, 'settingsTitle')}
            title={t(locale, 'settingsTitle')}
          >
            <IconSettings size={17} />
          </button>
        </div>
      </div>
    </header>
  );
}
