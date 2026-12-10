import { useMemo, useState } from 'preact/hooks';
import { compareHeatsChronologically, type LaneLockConfig } from '../lib/fieldTools';
import { t, type Locale } from '../lib/i18n';
import type { SessionConfig } from '../lib/session';
import type { ArenaResponse, HeatLaneResponse, HeatResponse, HeatStatus } from '../types/api';
import {
  IconChevronRight,
  IconCloudSync,
  IconGrid,
  IconLock,
  IconRefresh,
  IconUnlock,
} from '../components/Icons';

interface HeatsViewProps {
  locale: Locale;
  session: SessionConfig;
  arenas: ArenaResponse[];
  heats: HeatResponse[];
  laneLock: LaneLockConfig | null;
  lastSyncedAt: string | null;
  refreshing: boolean;
  onRefresh: () => void;
  onSetLaneLock: (lock: LaneLockConfig | null) => void;
  onSelectLane: (heatId: number, laneNumber: number) => void;
  onOpenHeadConsole: (heatId: number) => void;
}

function heatStatusChip(status: HeatStatus): { label: string; cls: string; dot?: boolean } {
  switch (status) {
    case 'RUNNING':
      return {
        label: 'LIVE',
        cls: 'border-[var(--signal-live)] bg-[var(--signal-live-soft)] text-[var(--signal-live)]',
        dot: true,
      };
    case 'COUNTDOWN':
      return {
        label: 'COUNTDOWN',
        cls: 'border-[var(--signal-warn)] bg-[var(--signal-warn-soft)] text-[var(--signal-warn)]',
        dot: true,
      };
    case 'PAUSED':
      return {
        label: 'PAUSED',
        cls: 'border-[var(--signal-warn)] bg-[var(--signal-warn-soft)] text-[var(--signal-warn)]',
      };
    case 'WARMUP':
      return {
        label: 'WARMUP',
        cls: 'border-[var(--signal-info)] bg-[var(--signal-info-soft)] text-[var(--signal-info)]',
      };
    case 'FINISHED':
      return {
        label: 'FINISHED',
        cls: 'border-[var(--border-strong)] bg-[var(--bg-recessed)] text-[var(--ink-primary)]',
      };
    case 'COMPLETED':
      return {
        label: 'COMPLETED',
        cls: 'border-[var(--border-hairline)] bg-[var(--bg-recessed)] text-[var(--ink-muted)]',
      };
    default:
      return {
        label: 'SCHEDULED',
        cls: 'border-[var(--border-hairline)] bg-[var(--bg-recessed)] text-[var(--ink-secondary)]',
      };
  }
}

function formatScheduledTime(iso: string | null): string {
  if (!iso) return '--:--';
  const match = /T(\d{2}:\d{2})/.exec(iso);
  return match ? match[1] : iso.slice(0, 16);
}

function formatSyncTime(iso: string | null): string {
  if (!iso) return '';
  const d = new Date(iso);
  if (Number.isNaN(d.getTime())) return '';
  return d.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });
}

export function HeatsView({
  locale,
  session,
  arenas,
  heats,
  laneLock,
  lastSyncedAt,
  refreshing,
  onRefresh,
  onSetLaneLock,
  onSelectLane,
  onOpenHeadConsole,
}: HeatsViewProps) {
  const [selectedArenaId, setSelectedArenaId] = useState<number | 'ALL'>(
    laneLock ? laneLock.arenaId : 'ALL'
  );
  const [onlyMyHeats, setOnlyMyHeats] = useState(false);

  const myJudgeCodeLower = session.judgeCode.trim().toLowerCase();

  const laneMatchesJudge = (lane: HeatLaneResponse) =>
    Boolean(myJudgeCodeLower) &&
    Boolean(lane.judgeCode) &&
    lane.judgeCode!.toLowerCase() === myJudgeCodeLower;

  // Next active or upcoming heat for locked station
  const lockedStationNext = useMemo(() => {
    if (!laneLock) return null;
    const candidates = heats
      .filter(
        (h) =>
          h.arenaId === laneLock.arenaId &&
          h.timer.status !== 'COMPLETED' &&
          h.lanes.some((l) => l.laneNumber === laneLock.laneNumber && l.participantId != null)
      )
      .sort(compareHeatsChronologically);
    // Prioritize active heats first
    const active = candidates.find((h) =>
      ['RUNNING', 'COUNTDOWN', 'PAUSED', 'WARMUP'].includes(h.timer.status)
    );
    const chosen = active ?? candidates[0] ?? null;
    if (!chosen) return null;
    const lane = chosen.lanes.find((l) => l.laneNumber === laneLock.laneNumber) ?? null;
    return lane ? { heat: chosen, lane } : null;
  }, [heats, laneLock]);

  const filteredHeats = useMemo(() => {
    return heats.filter((h) => {
      if (selectedArenaId !== 'ALL' && h.arenaId !== selectedArenaId) return false;
      if (onlyMyHeats && myJudgeCodeLower) {
        return h.lanes.some(laneMatchesJudge);
      }
      return true;
    });
  }, [heats, selectedArenaId, onlyMyHeats, myJudgeCodeLower]);

  return (
    <main class="pb-safe mx-auto w-full max-w-6xl flex-1 space-y-4 px-3 py-4 sm:px-4">
      {/* Locked Lane Station Banner (Circle21 Tablet Kiosk Flow) */}
      {laneLock && (
        <section class="rounded-lg border-2 border-[var(--accent)] bg-[var(--bg-surface)] p-4">
          <div class="flex flex-wrap items-center justify-between gap-2">
            <div class="flex min-w-0 items-center gap-2">
              <span class="flex h-7 w-7 shrink-0 items-center justify-center rounded-sm bg-[var(--accent)] text-[var(--accent-ink)]">
                <IconLock size={15} />
              </span>
              <div class="min-w-0">
                <div class="font-tabular text-[11px] font-bold tracking-widest uppercase text-[var(--accent)]">
                  {t(locale, 'laneLockActive')} {laneLock.laneNumber} · {laneLock.arenaName}
                </div>
                {lockedStationNext ? (
                  <div class="text-sm font-semibold text-[var(--ink-primary)]">
                    H{lockedStationNext.heat.heatNumber} · {lockedStationNext.heat.workoutName} —{' '}
                    {lockedStationNext.lane.participantName}
                    {lockedStationNext.lane.bibNumber != null
                      ? ` (#${lockedStationNext.lane.bibNumber})`
                      : ''}
                  </div>
                ) : (
                  <div class="text-xs text-[var(--ink-muted)]">{t(locale, 'noHeatsFound')}</div>
                )}
              </div>
            </div>

            <div class="flex items-center gap-2">
              {lockedStationNext && (
                <button
                  type="button"
                  onClick={() => onSelectLane(lockedStationNext.heat.id, laneLock.laneNumber)}
                  class="btn-tactile flex h-10 items-center gap-1.5 rounded-md bg-[var(--accent)] px-4 text-sm font-semibold text-[var(--accent-ink)]"
                >
                  <span>
                    {t(locale, 'openLane')} {laneLock.laneNumber}
                  </span>
                  <IconChevronRight size={16} />
                </button>
              )}
              <button
                type="button"
                onClick={() => onSetLaneLock(null)}
                class="btn-tactile flex h-10 items-center gap-1.5 rounded-md border border-[var(--border-strong)] bg-[var(--bg-elevated)] px-3 text-xs font-semibold text-[var(--ink-secondary)]"
              >
                <IconUnlock size={14} />
                <span>{t(locale, 'unlockLane')}</span>
              </button>
            </div>
          </div>
        </section>
      )}

      {/* Filter & Offline Prefetch Control Bar */}
      <section class="flex flex-wrap items-center justify-between gap-2 border-b border-[var(--border-hairline)] pb-3">
        <div class="flex flex-wrap items-center gap-1.5">
          <button
            type="button"
            onClick={() => setSelectedArenaId('ALL')}
            class={`btn-tactile h-9 rounded-md border px-3 text-xs font-semibold ${
              selectedArenaId === 'ALL'
                ? 'border-[var(--ink-primary)] bg-[var(--ink-primary)] text-[var(--bg-canvas)]'
                : 'border-[var(--border-hairline)] bg-[var(--bg-surface)] text-[var(--ink-secondary)]'
            }`}
          >
            {t(locale, 'allArenas')}
          </button>
          {arenas.map((arena) => (
            <button
              key={arena.id}
              type="button"
              onClick={() => setSelectedArenaId(arena.id)}
              class={`btn-tactile h-9 rounded-md border px-3 text-xs font-semibold ${
                selectedArenaId === arena.id
                  ? 'border-[var(--ink-primary)] bg-[var(--ink-primary)] text-[var(--bg-canvas)]'
                  : 'border-[var(--border-hairline)] bg-[var(--bg-surface)] text-[var(--ink-secondary)]'
              }`}
            >
              {arena.name}
            </button>
          ))}
        </div>

        <div class="flex items-center gap-2">
          {myJudgeCodeLower && (
            <button
              type="button"
              onClick={() => setOnlyMyHeats((v) => !v)}
              class={`btn-tactile h-9 rounded-md border px-3 text-xs font-semibold ${
                onlyMyHeats
                  ? 'border-[var(--accent)] bg-[var(--accent-soft)] text-[var(--accent)]'
                  : 'border-[var(--border-hairline)] bg-[var(--bg-surface)] text-[var(--ink-secondary)]'
              }`}
            >
              {onlyMyHeats ? t(locale, 'myHeatsOnly') : t(locale, 'allHeats')}
            </button>
          )}

          <button
            type="button"
            onClick={onRefresh}
            disabled={refreshing}
            class="btn-tactile flex h-9 items-center gap-1.5 rounded-md border border-[var(--border-hairline)] bg-[var(--bg-surface)] px-3 text-xs font-medium text-[var(--ink-secondary)] disabled:opacity-60"
            title={t(locale, 'prefetchOffline')}
          >
            {refreshing ? <IconRefresh size={14} class="animate-spin" /> : <IconCloudSync size={14} />}
            <span class="hidden sm:inline">{t(locale, 'prefetchOffline')}</span>
            {lastSyncedAt && (
              <span class="font-tabular text-[11px] text-[var(--ink-muted)]">
                {formatSyncTime(lastSyncedAt)}
              </span>
            )}
          </button>
        </div>
      </section>

      {/* Heats Grid */}
      {filteredHeats.length === 0 ? (
        <div class="rounded-lg border border-dashed border-[var(--border-strong)] bg-[var(--bg-surface)] px-6 py-12 text-center text-sm text-[var(--ink-muted)]">
          {t(locale, 'noHeatsFound')}
        </div>
      ) : (
        <div class="grid grid-cols-1 gap-4 lg:grid-cols-2">
          {filteredHeats.map((heat) => {
            const chip = heatStatusChip(heat.timer.status);
            return (
              <article
                key={heat.id}
                class="flex flex-col rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-surface)]"
              >
                {/* Heat Header */}
                <div class="flex items-start justify-between gap-3 border-b border-[var(--border-hairline)] px-4 py-3">
                  <div class="min-w-0">
                    <div class="flex flex-wrap items-center gap-2">
                      <span class="font-tabular text-xs font-bold tracking-wider uppercase text-[var(--ink-primary)]">
                        {t(locale, 'heat')} {String(heat.heatNumber).padStart(2, '0')}
                      </span>
                      <span
                        class={`font-tabular inline-flex items-center gap-1.5 rounded-sm border px-1.5 py-0.5 text-[10px] font-bold tracking-wider ${chip.cls}`}
                      >
                        {chip.dot && (
                          <span class="live-dot h-1.5 w-1.5 rounded-full bg-current" />
                        )}
                        {chip.label}
                      </span>
                      <span class="font-tabular text-xs text-[var(--ink-muted)]">
                        {formatScheduledTime(heat.scheduledStartTime)}
                      </span>
                      <span class="text-xs text-[var(--ink-muted)]">· {heat.arenaName}</span>
                    </div>
                    <h2 class="mt-1 truncate text-base font-semibold tracking-tight text-[var(--ink-primary)]">
                      E{heat.eventNumber} · {heat.workoutName}
                    </h2>
                    <div class="text-xs text-[var(--ink-secondary)]">{heat.divisionName}</div>
                  </div>

                  {session.canHeadJudge && (
                    <button
                      type="button"
                      onClick={() => onOpenHeadConsole(heat.id)}
                      class="btn-tactile flex h-9 shrink-0 items-center gap-1.5 rounded-md border border-[var(--border-strong)] bg-[var(--bg-elevated)] px-3 text-xs font-semibold text-[var(--ink-primary)]"
                    >
                      <IconGrid size={14} />
                      <span>{t(locale, 'openHeadConsole')}</span>
                    </button>
                  )}
                </div>

                {/* Lanes Grid */}
                <div class="grid grid-cols-1 sm:grid-cols-2">
                  {heat.lanes.map((lane) => {
                    const occupied = lane.participantId != null;
                    const isMine = laneMatchesJudge(lane);
                    const isLockedHere =
                      laneLock?.arenaId === heat.arenaId &&
                      laneLock?.laneNumber === lane.laneNumber;

                    return (
                      <div
                        key={lane.id}
                        class={`flex items-center justify-between gap-2 border-b border-[var(--border-hairline)] px-3 py-2.5 last:border-b-0 sm:odd:border-r sm:[&:nth-last-child(2):nth-child(odd)]:border-b-0 ${
                          isMine ? 'bg-[var(--accent-soft)]' : ''
                        }`}
                      >
                        <button
                          type="button"
                          disabled={!occupied}
                          onClick={() => occupied && onSelectLane(heat.id, lane.laneNumber)}
                          class="btn-tactile flex min-w-0 flex-1 items-center gap-2.5 text-left disabled:cursor-not-allowed disabled:opacity-45"
                        >
                          <span
                            class={`font-tabular flex h-9 w-9 shrink-0 items-center justify-center rounded-md border text-sm font-bold ${
                              isLockedHere
                                ? 'border-[var(--accent)] bg-[var(--accent)] text-[var(--accent-ink)]'
                                : occupied
                                  ? 'border-[var(--border-strong)] bg-[var(--bg-recessed)] text-[var(--ink-primary)]'
                                  : 'border-[var(--border-hairline)] bg-[var(--bg-canvas)] text-[var(--ink-muted)]'
                            }`}
                          >
                            L{lane.laneNumber}
                          </span>
                          <div class="min-w-0 flex-1">
                            <div class="flex items-center gap-1.5">
                              <span class="truncate text-sm font-semibold text-[var(--ink-primary)]">
                                {occupied ? lane.participantName : t(locale, 'emptyLane')}
                              </span>
                              {lane.bibNumber != null && (
                                <span class="font-tabular shrink-0 text-[11px] text-[var(--ink-muted)]">
                                  #{lane.bibNumber}
                                </span>
                              )}
                            </div>
                            <div class="flex flex-wrap items-center gap-1.5 text-[11px] text-[var(--ink-secondary)]">
                              {lane.boxClub && <span class="truncate">{lane.boxClub}</span>}
                              {lane.judgeName && (
                                <span
                                  class={`font-medium ${
                                    isMine ? 'text-[var(--accent)]' : 'text-[var(--ink-muted)]'
                                  }`}
                                >
                                  · {lane.judgeName}
                                  {isMine ? ` (${t(locale, 'assignedToYou')})` : ''}
                                </span>
                              )}
                              {lane.currentReps > 0 && (
                                <span class="font-tabular font-semibold text-[var(--signal-live)]">
                                  · {lane.currentReps}r
                                </span>
                              )}
                            </div>
                          </div>
                        </button>

                        {/* Pin tablet to this Arena+Lane station */}
                        <button
                          type="button"
                          onClick={() =>
                            onSetLaneLock(
                              isLockedHere
                                ? null
                                : {
                                    arenaId: heat.arenaId,
                                    arenaName: heat.arenaName,
                                    laneNumber: lane.laneNumber,
                                  }
                            )
                          }
                          title={
                            isLockedHere
                              ? t(locale, 'unlockLane')
                              : t(locale, 'lockThisLane')
                          }
                          aria-label={
                            isLockedHere
                              ? t(locale, 'unlockLane')
                              : t(locale, 'lockThisLane')
                          }
                          class={`btn-tactile flex h-8 w-8 shrink-0 items-center justify-center rounded-md border ${
                            isLockedHere
                              ? 'border-[var(--accent)] bg-[var(--accent-soft)] text-[var(--accent)]'
                              : 'border-[var(--border-hairline)] bg-[var(--bg-elevated)] text-[var(--ink-muted)]'
                          }`}
                        >
                          {isLockedHere ? <IconLock size={14} /> : <IconUnlock size={14} />}
                        </button>
                      </div>
                    );
                  })}
                </div>
              </article>
            );
          })}
        </div>
      )}
    </main>
  );
}
