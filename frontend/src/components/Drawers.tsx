import { useState } from 'preact/hooks';
import type { TerminalPreferences } from '../lib/fieldTools';
import { t, type Locale } from '../lib/i18n';
import type { SessionConfig } from '../lib/session';
import type { LocalReceiptRecord, OutboxItem } from '../lib/syncEngine';
import type { ThemePreference } from '../lib/theme';
import type { JudgeNoteResponse } from '../types/api';
import { NativeDialog } from './NativeDialog';
import {
  IconCheck,
  IconDownload,
  IconRefresh,
  IconX,
} from './Icons';

/* ==========================================================================
   1. Judge Notes Drawer
   ========================================================================== */

interface JudgeNotesDrawerProps {
  open: boolean;
  onClose: () => void;
  locale: Locale;
  notes: JudgeNoteResponse[];
  heatId: number | null;
  workoutId: number | null;
  canPin: boolean;
  onSendNote: (message: string, pinned: boolean) => Promise<void>;
}

export function JudgeNotesDrawer({
  open,
  onClose,
  locale,
  notes,
  heatId,
  workoutId,
  canPin,
  onSendNote,
}: JudgeNotesDrawerProps) {
  const [message, setMessage] = useState('');
  const [pinned, setPinned] = useState(false);
  const [sending, setSending] = useState(false);
  const [errorMsg, setErrorMsg] = useState<string | null>(null);

  const visibleNotes = notes.filter((n) => {
    if (heatId != null && n.heatId != null && n.heatId !== heatId) return false;
    if (workoutId != null && n.workoutId != null && n.workoutId !== workoutId) return false;
    return true;
  });

  const sorted = [...visibleNotes].sort((a, b) => {
    if (a.pinned !== b.pinned) return a.pinned ? -1 : 1;
    return b.createdAt.localeCompare(a.createdAt);
  });

  async function handleSubmit(e: Event) {
    e.preventDefault();
    const clean = message.trim();
    if (!clean || sending) return;
    setErrorMsg(null);
    setSending(true);
    try {
      await onSendNote(clean, pinned);
      setMessage('');
      setPinned(false);
    } catch (err) {
      setErrorMsg(err instanceof Error && err.message ? err.message : t(locale, 'serverUnreachable'));
    } finally {
      setSending(false);
    }
  }

  return (
    <NativeDialog open={open} onClose={onClose} titleId="notes-drawer-title" variant="drawer">
      <div class="pt-safe border-b border-[var(--border-hairline)]">
        <div class="flex items-center justify-between px-4 py-3.5">
          <h1 id="notes-drawer-title" class="text-base font-semibold text-[var(--ink-primary)]">
            {t(locale, 'judgeNotesTitle')}
          </h1>
          <button
            type="button"
            onClick={onClose}
            class="btn-tactile flex h-8 w-8 items-center justify-center rounded-md border border-[var(--border-hairline)] bg-[var(--bg-elevated)] text-[var(--ink-secondary)]"
            aria-label={t(locale, 'close')}
          >
            <IconX size={16} />
          </button>
        </div>
      </div>

      <div class="flex-1 space-y-2.5 overflow-y-auto p-4">
        {sorted.length === 0 ? (
          <div class="rounded-md border border-dashed border-[var(--border-strong)] p-6 text-center text-sm text-[var(--ink-muted)]">
            {t(locale, 'judgeNotesEmpty')}
          </div>
        ) : (
          sorted.map((note) => (
            <div
              key={note.id}
              class={`rounded-md border p-3 ${
                note.pinned
                  ? 'border-[var(--accent)] bg-[var(--accent-soft)]'
                  : 'border-[var(--border-hairline)] bg-[var(--bg-elevated)]'
              }`}
            >
              <div class="flex items-center justify-between gap-2 text-[11px]">
                <span class="font-semibold text-[var(--ink-primary)]">
                  {note.authorName}
                  {note.pinned && (
                    <span class="font-tabular ml-1.5 rounded-sm bg-[var(--accent)] px-1 py-0.5 text-[9px] font-bold uppercase text-[var(--accent-ink)]">
                      PIN
                    </span>
                  )}
                </span>
                <span class="font-tabular text-[var(--ink-muted)]">
                  {new Date(note.createdAt).toLocaleTimeString([], {
                    hour: '2-digit',
                    minute: '2-digit',
                  })}
                </span>
              </div>
              <p class="mt-1 whitespace-pre-wrap text-sm text-[var(--ink-primary)]">
                {note.message}
              </p>
            </div>
          ))
        )}
      </div>

      <form
        onSubmit={handleSubmit}
        class="pb-safe border-t border-[var(--border-hairline)] bg-[var(--bg-surface)] p-3"
      >
        {errorMsg && (
          <div
            role="alert"
            class="mb-2 rounded-md border border-[var(--signal-danger)] bg-[var(--signal-danger-soft)] px-2.5 py-1.5 text-xs font-medium text-[var(--signal-danger)]"
          >
            {errorMsg}
          </div>
        )}
        <div class="flex gap-2">
          <input
            type="text"
            value={message}
            onInput={(e) => {
              setErrorMsg(null);
              setMessage((e.target as HTMLInputElement).value);
            }}
            placeholder={t(locale, 'notePlaceholder')}
            class="h-10 flex-1 rounded-md border border-[var(--border-strong)] bg-[var(--bg-recessed)] px-3 text-sm text-[var(--ink-primary)] placeholder:text-[var(--ink-muted)]"
          />
          <button
            type="submit"
            disabled={!message.trim() || sending}
            class="btn-tactile h-10 rounded-md bg-[var(--accent)] px-4 text-sm font-semibold text-[var(--accent-ink)] disabled:opacity-50"
          >
            {t(locale, 'sendNote')}
          </button>
        </div>
        {canPin && (
          <label class="mt-2 inline-flex cursor-pointer items-center gap-2 text-xs text-[var(--ink-secondary)]">
            <input
              type="checkbox"
              checked={pinned}
              onChange={(e) => setPinned((e.target as HTMLInputElement).checked)}
              class="h-4 w-4"
            />
            <span>{t(locale, 'pinNote')}</span>
          </label>
        )}
      </form>
    </NativeDialog>
  );
}

/* ==========================================================================
   2. Offline Sync Queue & Emergency Backup Drawer
   ========================================================================== */

interface SyncQueueDrawerProps {
  open: boolean;
  onClose: () => void;
  locale: Locale;
  outbox: OutboxItem[];
  receipts: LocalReceiptRecord[];
  syncing: boolean;
  onSyncNow: () => void;
  onRetryItem: (key: string) => void;
  onDiscardItem: (key: string) => void;
  onFixScorePin: (key: string, newPin: string | null) => void;
  onExportBackup: () => Promise<string>;
}

export function SyncQueueDrawer({
  open,
  onClose,
  locale,
  outbox,
  receipts,
  syncing,
  onSyncNow,
  onRetryItem,
  onDiscardItem,
  onFixScorePin,
  onExportBackup,
}: SyncQueueDrawerProps) {
  const [pinInputs, setPinInputs] = useState<Record<string, string>>({});
  const [copied, setCopied] = useState(false);

  async function handleDownload() {
    const json = await onExportBackup();
    const blob = new Blob([json], { type: 'application/json' });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = `f2-judge-backup-${new Date().toISOString().slice(0, 19).replace(/[:T]/g, '-')}.json`;
    a.click();
    window.setTimeout(() => URL.revokeObjectURL(url), 1000);
  }

  async function handleCopy() {
    const json = await onExportBackup();
    try {
      await navigator.clipboard.writeText(json);
      setCopied(true);
      setTimeout(() => setCopied(false), 1800);
    } catch {
      // fallback: trigger download
      handleDownload();
    }
  }

  return (
    <NativeDialog open={open} onClose={onClose} titleId="sync-drawer-title" variant="drawer">
      <div class="pt-safe border-b border-[var(--border-hairline)]">
        <div class="flex items-center justify-between px-4 py-3.5">
          <h1 id="sync-drawer-title" class="text-base font-semibold text-[var(--ink-primary)]">
            {t(locale, 'syncQueueTitle')}
          </h1>
          <div class="flex items-center gap-2">
            <button
              type="button"
              disabled={syncing}
              onClick={onSyncNow}
              class="btn-tactile flex h-8 items-center gap-1.5 rounded-md bg-[var(--accent)] px-3 text-xs font-semibold text-[var(--accent-ink)] disabled:opacity-50"
            >
              <IconRefresh size={13} class={syncing ? 'animate-spin' : ''} />
              <span>{t(locale, 'syncNow')}</span>
            </button>
            <button
              type="button"
              onClick={onClose}
              class="btn-tactile flex h-8 w-8 items-center justify-center rounded-md border border-[var(--border-hairline)] bg-[var(--bg-elevated)] text-[var(--ink-secondary)]"
              aria-label={t(locale, 'close')}
            >
              <IconX size={16} />
            </button>
          </div>
        </div>
      </div>

      <div class="flex-1 space-y-4 overflow-y-auto p-4">
        {/* Outbox Queue */}
        {outbox.length === 0 ? (
          <div class="flex items-center gap-2.5 rounded-md border border-[var(--signal-live)] bg-[var(--signal-live-soft)] px-3.5 py-3 text-xs font-medium text-[var(--signal-live)]">
            <IconCheck size={16} />
            <span>{t(locale, 'queueEmpty')}</span>
          </div>
        ) : (
          <div class="space-y-2.5">
            {outbox.map((item) => {
              const isConflict = item.status === 'conflict';
              const isPinError = item.kind === 'SUBMIT_SCORE' && item.lastHttpStatus === 403;
              return (
                <div
                  key={item.key}
                  class={`rounded-md border p-3 ${
                    isConflict
                      ? 'border-[var(--signal-danger)] bg-[var(--signal-danger-soft)]'
                      : 'border-[var(--signal-warn)] bg-[var(--signal-warn-soft)]'
                  }`}
                >
                  <div class="flex items-center justify-between gap-2">
                    <span class="font-tabular text-[11px] font-bold uppercase text-[var(--ink-primary)]">
                      {item.kind.replace('_', ' ')}
                    </span>
                    <span class="font-tabular text-[10px] font-semibold uppercase text-[var(--ink-secondary)]">
                      {item.status} · #{item.attempts}
                    </span>
                  </div>

                  <div class="mt-1 text-sm font-semibold text-[var(--ink-primary)]">
                    {item.kind === 'SUBMIT_SCORE'
                      ? `${item.participantName} · ${item.scoreLabel} (${item.summaryText})`
                      : item.label}
                  </div>

                  {item.lastError && (
                    <div class="mt-1 text-xs font-medium text-[var(--signal-danger)]">
                      {item.lastHttpStatus ? `[${item.lastHttpStatus}] ` : ''}
                      {item.lastError}
                    </div>
                  )}

                  {isPinError && (
                    <div class="mt-2.5 flex gap-2">
                      <input
                        type="password"
                        inputMode="numeric"
                        autocomplete="off"
                        maxLength={4}
                        value={pinInputs[item.key] ?? ''}
                        onInput={(e) =>
                          setPinInputs((prev) => ({
                            ...prev,
                            [item.key]: (e.target as HTMLInputElement).value.replace(/\D/g, '').slice(0, 4),
                          }))
                        }
                        placeholder={t(locale, 'newPinPlaceholder')}
                        class="font-tabular h-9 flex-1 rounded-md border border-[var(--border-strong)] bg-[var(--bg-surface)] px-2.5 text-sm"
                      />
                      <button
                        type="button"
                        onClick={() => {
                          const pinVal = pinInputs[item.key] || null;
                          setPinInputs((prev) => {
                            const next = { ...prev };
                            delete next[item.key];
                            return next;
                          });
                          onFixScorePin(item.key, pinVal);
                        }}
                        class="btn-tactile h-9 rounded-md bg-[var(--accent)] px-3 text-xs font-semibold text-[var(--accent-ink)]"
                      >
                        {t(locale, 'editPinRetry')}
                      </button>
                    </div>
                  )}

                  <div class="mt-2.5 flex items-center gap-2">
                    <button
                      type="button"
                      onClick={() => onRetryItem(item.key)}
                      class="btn-tactile h-8 rounded-md border border-[var(--border-strong)] bg-[var(--bg-surface)] px-2.5 text-xs font-semibold text-[var(--ink-primary)]"
                    >
                      {t(locale, 'retryItem')}
                    </button>
                    <button
                      type="button"
                      onClick={() => onDiscardItem(item.key)}
                      class="btn-tactile h-8 rounded-md border border-[var(--border-hairline)] bg-transparent px-2.5 text-xs font-medium text-[var(--ink-secondary)]"
                    >
                      {t(locale, 'discardItem')}
                    </button>
                  </div>
                </div>
              );
            })}
          </div>
        )}

        {/* Recent Local Receipts */}
        {receipts.length > 0 && (
          <div class="space-y-2 border-t border-[var(--border-hairline)] pt-4">
            <h2 class="font-tabular text-xs font-bold tracking-wider uppercase text-[var(--ink-muted)]">
              {t(locale, 'localReceipts')} ({receipts.length})
            </h2>
            <div class="divide-y divide-[var(--border-hairline)] rounded-md border border-[var(--border-hairline)] bg-[var(--bg-elevated)]">
              {receipts.slice(0, 20).map((r) => (
                <div key={r.id} class="flex items-center justify-between gap-2 px-3 py-2 text-xs">
                  <div class="min-w-0">
                    <div class="truncate font-semibold text-[var(--ink-primary)]">
                      {r.participantName} · {r.scoreLabel}
                    </div>
                    <div class="font-tabular text-[var(--ink-secondary)]">{r.summaryText}</div>
                  </div>
                  <span
                    class={`font-tabular shrink-0 rounded-sm px-1.5 py-0.5 text-[10px] font-bold ${
                      r.synced
                        ? 'bg-[var(--signal-live-soft)] text-[var(--signal-live)]'
                        : 'bg-[var(--signal-warn-soft)] text-[var(--signal-warn)]'
                    }`}
                  >
                    {r.synced ? t(locale, 'receiptSynced') : t(locale, 'receiptLocal')}
                  </span>
                </div>
              ))}
            </div>
          </div>
        )}
      </div>

      {/* Emergency JSON Backup Footer */}
      <div class="pb-safe flex gap-2 border-t border-[var(--border-hairline)] bg-[var(--bg-surface)] p-3">
        <button
          type="button"
          onClick={handleDownload}
          class="btn-tactile flex h-10 flex-1 items-center justify-center gap-1.5 rounded-md border border-[var(--border-strong)] bg-[var(--bg-elevated)] px-3 text-xs font-semibold text-[var(--ink-primary)]"
        >
          <IconDownload size={14} />
          <span>{t(locale, 'exportBackupJson')}</span>
        </button>
        <button
          type="button"
          onClick={handleCopy}
          class="btn-tactile h-10 rounded-md border border-[var(--border-hairline)] bg-[var(--bg-recessed)] px-3 text-xs font-semibold text-[var(--ink-secondary)]"
        >
          {copied ? t(locale, 'copied') : t(locale, 'copyBackupJson')}
        </button>
      </div>
    </NativeDialog>
  );
}

/* ==========================================================================
   3. Settings Drawer (Tri-State Theme, EN/IT, Ergonomics, PWA Install)
   ========================================================================== */

interface SettingsDrawerProps {
  open: boolean;
  onClose: () => void;
  locale: Locale;
  onSetLocale: (l: Locale) => void;
  themePref: ThemePreference;
  onSetThemePref: (p: ThemePreference) => void;
  prefs: TerminalPreferences;
  onUpdatePrefs: (patch: Partial<TerminalPreferences>) => void;
  session: SessionConfig | null;
  canInstallPwa: boolean;
  onInstallPwa: () => void;
  onDisconnect: () => void;
}

export function SettingsDrawer({
  open,
  onClose,
  locale,
  onSetLocale,
  themePref,
  onSetThemePref,
  prefs,
  onUpdatePrefs,
  session,
  canInstallPwa,
  onInstallPwa,
  onDisconnect,
}: SettingsDrawerProps) {
  return (
    <NativeDialog open={open} onClose={onClose} titleId="settings-drawer-title" variant="drawer">
      <div class="pt-safe border-b border-[var(--border-hairline)]">
        <div class="flex items-center justify-between px-4 py-3.5">
          <h1 id="settings-drawer-title" class="text-base font-semibold text-[var(--ink-primary)]">
            {t(locale, 'settingsTitle')}
          </h1>
          <button
            type="button"
            onClick={onClose}
            class="btn-tactile flex h-8 w-8 items-center justify-center rounded-md border border-[var(--border-hairline)] bg-[var(--bg-elevated)] text-[var(--ink-secondary)]"
            aria-label={t(locale, 'close')}
          >
            <IconX size={16} />
          </button>
        </div>
      </div>

      <div class="flex-1 space-y-5 overflow-y-auto p-4">
        {/* Theme Tri-State (Modern Web Guidance) */}
        <div>
          <div class="text-xs font-semibold tracking-wider uppercase text-[var(--ink-muted)]">
            {t(locale, 'themeLabel')}
          </div>
          <div class="mt-2 grid grid-cols-3 gap-1.5">
            {(
              [
                ['system', t(locale, 'themeSystem')],
                ['light', t(locale, 'themeLight')],
                ['dark', t(locale, 'themeDark')],
              ] as [ThemePreference, string][]
            ).map(([val, label]) => (
              <button
                key={val}
                type="button"
                onClick={() => onSetThemePref(val)}
                class={`btn-tactile h-10 rounded-md border px-2 text-xs font-semibold ${
                  themePref === val
                    ? 'border-[var(--accent)] bg-[var(--accent-soft)] text-[var(--accent)]'
                    : 'border-[var(--border-hairline)] bg-[var(--bg-elevated)] text-[var(--ink-secondary)]'
                }`}
              >
                {label}
              </button>
            ))}
          </div>
        </div>

        {/* Language */}
        <div>
          <div class="text-xs font-semibold tracking-wider uppercase text-[var(--ink-muted)]">
            {t(locale, 'languageLabel')}
          </div>
          <div class="mt-2 grid grid-cols-2 gap-1.5">
            {(['en', 'it'] as Locale[]).map((lang) => (
              <button
                key={lang}
                type="button"
                onClick={() => onSetLocale(lang)}
                class={`btn-tactile h-10 rounded-md border text-xs font-semibold ${
                  locale === lang
                    ? 'border-[var(--accent)] bg-[var(--accent-soft)] text-[var(--accent)]'
                    : 'border-[var(--border-hairline)] bg-[var(--bg-elevated)] text-[var(--ink-secondary)]'
                }`}
              >
                {lang === 'en' ? 'English (EN)' : 'Italiano (IT)'}
              </button>
            ))}
          </div>
        </div>

        {/* Field Ergonomics */}
        <div class="space-y-3 border-t border-[var(--border-hairline)] pt-4">
          {(
            [
              ['trackNoReps', t(locale, 'trackNoRepsLabel'), t(locale, 'trackNoRepsDesc')],
              ['leftHanded', t(locale, 'leftHandedLabel'), t(locale, 'leftHandedDesc')],
              ['hapticsEnabled', t(locale, 'hapticsLabel'), t(locale, 'hapticsDesc')],
              ['audioEnabled', t(locale, 'audioLabel'), t(locale, 'audioDesc')],
              ['wakeLockEnabled', t(locale, 'wakeLockLabel'), t(locale, 'wakeLockDesc')],
            ] as const
          ).map(([key, title, desc]) => (
            <label
              key={key}
              class="flex cursor-pointer items-start justify-between gap-3 rounded-md border border-[var(--border-hairline)] bg-[var(--bg-elevated)] p-3"
            >
              <div>
                <div class="text-sm font-medium text-[var(--ink-primary)]">{title}</div>
                <div class="mt-0.5 text-xs text-[var(--ink-muted)]">{desc}</div>
              </div>
              <input
                type="checkbox"
                checked={prefs[key]}
                onChange={(e) =>
                  onUpdatePrefs({ [key]: (e.target as HTMLInputElement).checked })
                }
                class="mt-0.5 h-5 w-5 shrink-0"
              />
            </label>
          ))}
        </div>

        {/* Keyboard Shortcuts Cheat-sheet */}
        <div class="rounded-md border border-[var(--border-hairline)] bg-[var(--bg-recessed)] p-3">
          <div class="text-xs font-semibold uppercase text-[var(--ink-secondary)]">
            {t(locale, 'keyboardLabel')}
          </div>
          <div class="font-tabular mt-1 text-xs text-[var(--ink-muted)]">
            {prefs.trackNoReps ? t(locale, 'keyboardDescWithNoRep') : t(locale, 'keyboardDesc')}
          </div>
        </div>

        {/* PWA Install (hidden when unsupported per Modern Web Guidance) */}
        {canInstallPwa && (
          <button
            type="button"
            onClick={onInstallPwa}
            class="btn-tactile flex h-11 w-full items-center justify-center gap-2 rounded-md border border-[var(--accent)] bg-[var(--accent-soft)] text-sm font-semibold text-[var(--accent)]"
          >
            <IconDownload size={16} />
            <span>{t(locale, 'installApp')}</span>
          </button>
        )}
      </div>

      {session && (
        <div class="pb-safe border-t border-[var(--border-hairline)] p-4">
          <button
            type="button"
            onClick={() => {
              onClose();
              onDisconnect();
            }}
            class="btn-tactile h-10 w-full rounded-md border border-[var(--signal-danger)] bg-[var(--signal-danger-soft)] text-xs font-semibold text-[var(--signal-danger)]"
          >
            {t(locale, 'disconnect')}
          </button>
        </div>
      )}
    </NativeDialog>
  );
}
