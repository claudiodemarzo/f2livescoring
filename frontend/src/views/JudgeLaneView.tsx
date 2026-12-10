import { useEffect, useMemo, useRef, useState } from 'preact/hooks';
import {
  playAudioCue,
  ScreenWakeLockController,
  triggerHaptic,
  type TerminalPreferences,
} from '../lib/fieldTools';
import { t, type Locale } from '../lib/i18n';
import {
  elapsedMsToSeconds,
  formatClockMs,
  formatSeconds,
  parseNonNegativeDecimal,
  projectHeatTimer,
  type LocalFallbackTimer,
} from '../lib/timerEngine';
import {
  computeGuidedSnapshot,
  formatMovementLine,
  reduceLaneCursor,
  sortBlocks,
  switchBlockCursor,
  type LaneLiveCursor,
  type LiveCursorAction,
} from '../lib/workoutEngine';
import type { HeatLaneResponse, HeatResponse, WorkoutResponse } from '../types/api';
import { NativeDialog } from '../components/NativeDialog';
import {
  IconBook,
  IconCheck,
  IconChevronRight,
  IconClipboard,
  IconClock,
  IconFlag,
  IconPlay,
  IconStop,
  IconUndo,
  IconVolume,
} from '../components/Icons';

interface JudgeLaneViewProps {
  locale: Locale;
  heat: HeatResponse;
  lane: HeatLaneResponse;
  workout: WorkoutResponse | null;
  cursor: LaneLiveCursor;
  blockCursors: Record<number, LaneLiveCursor>;
  clockOffsetMs: number;
  prefs: TerminalPreferences;
  isOnline: boolean;
  canHeadJudge: boolean;
  localFallbackTimer: LocalFallbackTimer | null;
  nextLockedHeat: { heatId: number; heatNumber: number; laneNumber: number } | null;
  onUpdateCursor: (
    next: LaneLiveCursor,
    allowBackendSync: boolean,
    blockSnapshots?: Record<number, LaneLiveCursor>
  ) => void;
  onStartLocalFallback: () => void;
  onStopLocalFallback: () => void;
  onOpenScorecard: () => void;
  onOpenHeadConsole: () => void;
  onGoNextLockedHeat?: (heatId: number, laneNumber: number) => void;
  onToggleAudio: () => void;
}

export function JudgeLaneView({
  locale,
  heat,
  lane,
  workout,
  cursor,
  blockCursors,
  clockOffsetMs,
  prefs,
  isOnline,
  canHeadJudge,
  localFallbackTimer,
  nextLockedHeat,
  onUpdateCursor,
  onStartLocalFallback,
  onStopLocalFallback,
  onOpenScorecard,
  onOpenHeadConsole,
  onGoNextLockedHeat,
  onToggleAudio,
}: JudgeLaneViewProps) {
  const [nowMs, setNowMs] = useState(() => Date.now());
  const [guidedEnabled, setGuidedEnabled] = useState(true);
  const [undoStack, setUndoStack] = useState<LaneLiveCursor[]>([]);
  const [showOverride, setShowOverride] = useState(false);
  const [standardsOpen, setStandardsOpen] = useState(false);
  const [weightInput, setWeightInput] = useState<string>(
    cursor.currentWeight != null ? String(cursor.currentWeight) : '60'
  );
  const [lastFlash, setLastFlash] = useState<'rep' | 'norep' | null>(null);

  const lastCountdownSecRef = useRef<number | null>(null);
  const capChimedRef = useRef(false);

  // Synchronous cursor & undo refs so rapid same-frame bursts never lose reps (E2E-4)
  const prevPropCursorRef = useRef<LaneLiveCursor>(cursor);
  const cursorRef = useRef<LaneLiveCursor>(cursor);
  const undoStackRef = useRef<LaneLiveCursor[]>(undoStack);
  const blockCursorsRef = useRef<Record<number, LaneLiveCursor>>(blockCursors);
  if (prevPropCursorRef.current !== cursor) {
    prevPropCursorRef.current = cursor;
    cursorRef.current = cursor;
  }
  useEffect(() => {
    blockCursorsRef.current = { ...blockCursors, ...blockCursorsRef.current };
    const activeBlocks = sortBlocks(workout);
    const activeBlk = activeBlocks[cursorRef.current.currentBlockIndex];
    if (activeBlk) {
      blockCursorsRef.current = { ...blockCursorsRef.current, [activeBlk.id]: cursorRef.current };
    }
  }, [blockCursors, workout]);

  // Sync weight input when switching lanes, blocks, or resetting heat
  useEffect(() => {
    if (cursor.currentWeight != null) {
      setWeightInput(String(cursor.currentWeight));
    } else {
      setWeightInput('60');
    }
  }, [lane.id, cursor.currentBlockIndex, heat.timer.timerStartedAt, cursor.currentWeight]);

  // Reset audio cue refs on heat start/reset or block change, and clear undo on server heat reset
  const isHeatScheduled = heat.timer.status === 'SCHEDULED';
  useEffect(() => {
    capChimedRef.current = false;
    lastCountdownSecRef.current = null;
    if (isHeatScheduled && !localFallbackTimer) {
      undoStackRef.current = [];
      blockCursorsRef.current = {};
      setUndoStack([]);
    }
  }, [heat.id, heat.timer.timerStartedAt, isHeatScheduled, cursor.currentBlockIndex, localFallbackTimer]);

  // 100ms ticker for crisp tabular clock
  useEffect(() => {
    const id = window.setInterval(() => setNowMs(Date.now()), 100);
    return () => window.clearInterval(id);
  }, []);

  // Screen Wake Lock while actively on the floor
  useEffect(() => {
    if (!prefs.wakeLockEnabled) return;
    const ctrl = new ScreenWakeLockController();
    ctrl.enable().catch(() => {});
    return () => {
      ctrl.disable().catch(() => {});
    };
  }, [prefs.wakeLockEnabled]);

  const projected = projectHeatTimer(heat.timer, nowMs, clockOffsetMs, localFallbackTimer);
  const guided = useMemo(
    () => computeGuidedSnapshot(workout, cursor, guidedEnabled),
    [workout, cursor, guidedEnabled]
  );

  const capSeconds = guided.block?.timeCapSeconds ?? null;

  // Optional offline Web Audio cues for 3-2-1 Go and Time Cap
  useEffect(() => {
    if (!prefs.audioEnabled) return;
    if (projected.isCountdown && projected.countdownRemainingSec <= 3 && projected.countdownRemainingSec > 0) {
      if (lastCountdownSecRef.current !== projected.countdownRemainingSec) {
        lastCountdownSecRef.current = projected.countdownRemainingSec;
        playAudioCue('countdown', true);
      }
    } else if (!projected.isCountdown && lastCountdownSecRef.current !== null && projected.effectiveStatus === 'RUNNING') {
      lastCountdownSecRef.current = null;
      playAudioCue('go', true);
    }

    if (
      capSeconds != null &&
      projected.effectiveStatus === 'RUNNING' &&
      projected.elapsedMs >= capSeconds * 1000 &&
      !capChimedRef.current
    ) {
      capChimedRef.current = true;
      playAudioCue('cap', true);
    }
  }, [
    prefs.audioEnabled,
    projected.isCountdown,
    projected.countdownRemainingSec,
    projected.effectiveStatus,
    projected.elapsedMs,
    capSeconds,
  ]);

  const isPreStartHeat = heat.timer.status === 'SCHEDULED' || heat.timer.status === 'WARMUP';
  const isCompletedHeat = heat.timer.status === 'COMPLETED';
  const serverAllowsJudging = ['COUNTDOWN', 'RUNNING', 'PAUSED', 'FINISHED'].includes(
    heat.timer.status
  );
  const localAllowsJudging = Boolean(localFallbackTimer) && isPreStartHeat;
  const judgingUnlocked = serverAllowsJudging || localAllowsJudging;
  const finishBlockedByCountdown = projected.isCountdown && !localAllowsJudging;

  function dispatchAction(action: LiveCursorAction) {
    const result = reduceLaneCursor(
      { cursor: cursorRef.current, undoStack: undoStackRef.current },
      action
    );
    if (!result.changed) return result;
    cursorRef.current = result.state.cursor;
    undoStackRef.current = result.state.undoStack;
    const sortedBlocks = sortBlocks(workout);
    const curBlk = sortedBlocks[result.state.cursor.currentBlockIndex];
    if (curBlk) {
      blockCursorsRef.current = { ...blockCursorsRef.current, [curBlk.id]: result.state.cursor };
    }
    setUndoStack(result.state.undoStack);
    onUpdateCursor(result.state.cursor, serverAllowsJudging, blockCursorsRef.current);
    return result;
  }

  function flash(kind: 'rep' | 'norep') {
    setLastFlash(kind);
    window.setTimeout(() => setLastFlash((cur) => (cur === kind ? null : cur)), 160);
  }

  function handleRepDelta(delta: number) {
    if (!judgingUnlocked) return;
    const result = dispatchAction({ type: 'REP_DELTA', workout, delta, guidedEnabled });
    const res = result.step;
    if (res?.reachedTarget) {
      triggerHaptic('finish', prefs.hapticsEnabled);
      playAudioCue('movement', prefs.audioEnabled);
    } else if (res?.movementAdvanced || res?.roundAdvanced) {
      triggerHaptic('milestone', prefs.hapticsEnabled);
      playAudioCue('movement', prefs.audioEnabled);
    } else {
      triggerHaptic('rep', prefs.hapticsEnabled);
    }
    flash('rep');
  }

  function handleNoRep() {
    if (!judgingUnlocked) return;
    dispatchAction({ type: 'NO_REP' });
    triggerHaptic('norep', prefs.hapticsEnabled);
    flash('norep');
  }

  function handleUndo() {
    if (!judgingUnlocked) return;
    const result = dispatchAction({ type: 'UNDO' });
    if (!result.changed) return;
    triggerHaptic('rep', prefs.hapticsEnabled);
  }

  function handleTiebreak() {
    if (!judgingUnlocked || finishBlockedByCountdown) return;
    const sec = elapsedMsToSeconds(projected.elapsedMs);
    dispatchAction({ type: 'TIEBREAK', seconds: sec });
    triggerHaptic('milestone', prefs.hapticsEnabled);
  }

  function handleFinish() {
    if (!judgingUnlocked || finishBlockedByCountdown) return;
    const sec = elapsedMsToSeconds(projected.elapsedMs);
    dispatchAction({ type: 'FINISH', seconds: sec });
    triggerHaptic('finish', prefs.hapticsEnabled);
  }

  function handleCap() {
    if (!judgingUnlocked) return;
    dispatchAction({ type: 'CAP' });
    triggerHaptic('finish', prefs.hapticsEnabled);
  }

  function handleStatusChange(liveStatus: LaneLiveCursor['liveStatus']) {
    if (!judgingUnlocked) return;
    dispatchAction({ type: 'SET_STATUS', liveStatus });
  }

  function handleWeightBump(delta: number) {
    const current = parseNonNegativeDecimal(weightInput, 2, 8) ?? 0;
    const next = Math.max(0, Math.round((current + delta) * 100) / 100);
    setWeightInput(String(next));
  }

  function handleGoodLift() {
    if (!judgingUnlocked) return;
    const w = parseNonNegativeDecimal(weightInput, 2, 8);
    if (w == null) return;
    dispatchAction({ type: 'GOOD_LIFT', weight: w });
    triggerHaptic('milestone', prefs.hapticsEnabled);
    flash('rep');
  }

  // Physical keyboard shortcuts (Space = +1, N = No Rep, Z = Undo, T = Tiebreak, F = Finish)
  const keyHandlerRef = useRef<(e: KeyboardEvent) => void>(() => {});
  keyHandlerRef.current = (e: KeyboardEvent) => {
    if (e.repeat) return;
    if (standardsOpen) return;
    if (typeof document !== 'undefined' && document.querySelector('dialog[open]')) return;
    const target = e.target as HTMLElement | null;
    if (target?.closest('input, textarea, select, [contenteditable="true"], [contenteditable=""]')) {
      return;
    }
    if (e.metaKey || e.ctrlKey || e.altKey) return;

    if (e.code === 'Space') {
      // Never hijack Space on focused buttons/links so keyboard activation works normally (AUD-11)
      if (target?.closest('button, a, summary, [role="button"]')) return;
      e.preventDefault();
      if (guided.scoreType === 'WEIGHT') handleGoodLift();
      else handleRepDelta(1);
    } else if (e.key === '-' || e.key === 'Backspace') {
      e.preventDefault();
      if (guided.scoreType !== 'WEIGHT') handleRepDelta(-1);
    } else if (prefs.trackNoReps && (e.key === 'n' || e.key === 'N')) {
      e.preventDefault();
      handleNoRep();
    } else if (e.key === 'z' || e.key === 'Z') {
      e.preventDefault();
      handleUndo();
    } else if (e.key === 't' || e.key === 'T') {
      e.preventDefault();
      handleTiebreak();
    } else if (e.key === 'f' || e.key === 'F') {
      e.preventDefault();
      handleFinish();
    }
  };

  useEffect(() => {
    const onKeyDown = (e: KeyboardEvent) => keyHandlerRef.current(e);
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, []);

  const blocks = workout?.blocks
    ? [...workout.blocks].sort((a, b) => a.orderIndex - b.orderIndex)
    : [];
  const isWeightBlock = guided.scoreType === 'WEIGHT';
  const showScorecardPrompt =
    cursor.liveStatus === 'FINISHED' ||
    cursor.liveStatus === 'CAPPED' ||
    cursor.liveStatus === 'DNS' ||
    cursor.liveStatus === 'DNF' ||
    projected.effectiveStatus === 'FINISHED' ||
    projected.effectiveStatus === 'COMPLETED' ||
    guided.blockCompleted;

  return (
    <main class="pb-safe mx-auto flex w-full max-w-6xl flex-1 flex-col gap-2.5 px-3 py-2.5 sm:gap-3 sm:px-4 sm:py-3">
      {/* Top Instrument Plate: Athlete Identity + Synchronized Server Clock */}
      <section class="grid grid-cols-1 divide-y divide-[var(--border-hairline)] rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-surface)] md:grid-cols-12 md:divide-x md:divide-y-0">
        {/* Athlete & Lane Strip */}
        <div class="flex items-center justify-between gap-2.5 px-3 py-2 sm:px-3.5 sm:py-3 md:col-span-7">
          <div class="flex min-w-0 items-center gap-3">
            <div class="font-tabular flex h-12 w-12 shrink-0 flex-col items-center justify-center rounded-md bg-[var(--ink-primary)] text-[var(--bg-canvas)]">
              <span class="text-[9px] font-semibold tracking-widest uppercase opacity-75">
                {t(locale, 'lane')}
              </span>
              <span class="text-lg font-bold leading-none">{lane.laneNumber}</span>
            </div>
            <div class="min-w-0">
              <div class="flex items-center gap-2">
                <h1 class="truncate text-lg font-semibold leading-tight text-[var(--ink-primary)]">
                  {lane.participantName}
                </h1>
                {lane.bibNumber != null && (
                  <span class="font-tabular shrink-0 rounded-sm border border-[var(--border-hairline)] bg-[var(--bg-recessed)] px-1.5 py-0.5 text-xs font-bold text-[var(--ink-secondary)]">
                    #{lane.bibNumber}
                  </span>
                )}
              </div>
              <div class="mt-0.5 flex flex-wrap items-center gap-x-2 gap-y-0.5 text-xs text-[var(--ink-secondary)]">
                {lane.boxClub && <span class="truncate">{lane.boxClub}</span>}
                <span>
                  H{heat.heatNumber} · E{heat.eventNumber} {heat.workoutName}
                </span>
              </div>
            </div>
          </div>

          <div class="flex shrink-0 items-center gap-2">
            {lane.liveRank != null && (
              <div class="font-tabular flex flex-col items-center rounded-md border border-[var(--border-strong)] bg-[var(--bg-recessed)] px-2.5 py-1">
                <span class="text-[9px] font-semibold tracking-wider text-[var(--ink-muted)]">
                  {t(locale, 'rank')}
                </span>
                <span class="text-base font-bold leading-tight text-[var(--ink-primary)]">
                  #{lane.liveRank}
                </span>
              </div>
            )}
            <button
              type="button"
              onClick={onToggleAudio}
              title={t(locale, 'audioLabel')}
              class={`btn-tactile flex h-10 w-10 items-center justify-center rounded-md border ${
                prefs.audioEnabled
                  ? 'border-[var(--accent)] bg-[var(--accent-soft)] text-[var(--accent)]'
                  : 'border-[var(--border-hairline)] bg-[var(--bg-elevated)] text-[var(--ink-muted)]'
              }`}
              aria-label={t(locale, 'audioLabel')}
            >
              <IconVolume size={17} />
            </button>
          </div>
        </div>

        {/* Synchronized Chronograph */}
        <div class="flex items-center justify-between gap-3 px-3.5 py-2.5 md:col-span-5">
          <div>
            <div class="flex items-center gap-1.5">
              <span
                class={`font-tabular inline-flex items-center gap-1.5 rounded-sm border px-1.5 py-0.5 text-[10px] font-bold tracking-wider ${
                  projected.isCountdown
                    ? 'border-[var(--signal-warn)] bg-[var(--signal-warn-soft)] text-[var(--signal-warn)]'
                    : projected.effectiveStatus === 'RUNNING'
                      ? 'border-[var(--signal-live)] bg-[var(--signal-live-soft)] text-[var(--signal-live)]'
                      : 'border-[var(--border-hairline)] bg-[var(--bg-recessed)] text-[var(--ink-secondary)]'
                }`}
              >
                {(projected.effectiveStatus === 'RUNNING' || projected.isCountdown) && (
                  <span class="live-dot h-1.5 w-1.5 rounded-full bg-current" />
                )}
                {localFallbackTimer && !serverAllowsJudging
                  ? t(locale, 'localTimerActive')
                  : projected.isCountdown
                    ? t(locale, 'countdown')
                    : projected.effectiveStatus}
              </span>
              {capSeconds != null && (
                <span class="font-tabular text-[11px] font-medium text-[var(--ink-muted)]">
                  {t(locale, 'capLabel')} {formatSeconds(capSeconds)}
                </span>
              )}
            </div>
            <div
              class={`font-tabular mt-0.5 text-4xl font-bold leading-none tracking-tight sm:text-5xl ${
                projected.isCountdown
                  ? 'text-[var(--signal-warn)]'
                  : projected.effectiveStatus === 'RUNNING'
                    ? 'text-[var(--ink-primary)]'
                    : 'text-[var(--ink-secondary)]'
              }`}
            >
              {formatClockMs(projected.elapsedMs)}
            </div>
          </div>

          <div class="flex flex-col items-end gap-1.5">
            <span
              class={`font-tabular rounded-sm px-2 py-0.5 text-[11px] font-bold ${
                cursor.liveStatus === 'FINISHED'
                  ? 'bg-[var(--signal-live-soft)] text-[var(--signal-live)]'
                  : cursor.liveStatus === 'CAPPED' ||
                      cursor.liveStatus === 'DNS' ||
                      cursor.liveStatus === 'DNF'
                    ? 'bg-[var(--signal-danger-soft)] text-[var(--signal-danger)]'
                    : 'bg-[var(--bg-recessed)] text-[var(--ink-secondary)]'
              }`}
            >
              {cursor.liveStatus === 'FINISHED' && cursor.finishTimeSeconds != null
                ? `FIN ${formatSeconds(cursor.finishTimeSeconds, true)}`
                : cursor.liveStatus}
            </span>
            <button
              type="button"
              onClick={() => setStandardsOpen(true)}
              class="btn-tactile flex h-8 items-center gap-1 rounded-md border border-[var(--border-hairline)] bg-[var(--bg-elevated)] px-2.5 text-xs font-medium text-[var(--ink-secondary)]"
            >
              <IconBook size={13} />
              <span>{t(locale, 'standards')}</span>
            </button>
          </div>
        </div>
      </section>

      {/* Pre-Start / Offline Local Fallback Timer Strip (SCHEDULED / WARMUP only — AUD-15) */}
      {isPreStartHeat && (
        <section
          class={`flex flex-wrap items-center justify-between gap-2 rounded-lg border px-3.5 py-2.5 text-xs ${
            !isOnline || localFallbackTimer
              ? 'border-[var(--signal-warn)] bg-[var(--signal-warn-soft)] text-[var(--signal-warn)]'
              : 'border-[var(--border-hairline)] bg-[var(--bg-surface)] text-[var(--ink-secondary)]'
          }`}
        >
          <div class="flex items-center gap-2 font-medium">
            <IconClock size={15} />
            <span>
              {!isOnline || localFallbackTimer
                ? t(locale, 'offlineTimerBanner')
                : t(locale, 'waitingServerStart')}
            </span>
          </div>

          <div class="flex items-center gap-2">
            {canHeadJudge && isOnline && (
              <button
                type="button"
                onClick={onOpenHeadConsole}
                class="btn-tactile h-8 rounded-md bg-[var(--accent)] px-3 text-xs font-bold text-[var(--accent-ink)]"
              >
                {t(locale, 'openHeadConsole')}
              </button>
            )}
            {(!isOnline || localFallbackTimer) &&
              (!localFallbackTimer ? (
                <button
                  type="button"
                  onClick={onStartLocalFallback}
                  class="btn-tactile flex h-8 items-center gap-1 rounded-md bg-[var(--signal-warn)] px-3 text-xs font-bold text-[var(--signal-warn-ink)]"
                >
                  <IconPlay size={13} />
                  <span>{t(locale, 'startLocalTimer')}</span>
                </button>
              ) : !localFallbackTimer.stoppedAtMs ? (
                <button
                  type="button"
                  onClick={onStopLocalFallback}
                  class="btn-tactile flex h-8 items-center gap-1 rounded-md bg-[var(--signal-danger)] px-3 text-xs font-bold text-[var(--signal-danger-ink)]"
                >
                  <IconStop size={12} />
                  <span>{t(locale, 'stopLocalTimer')}</span>
                </button>
              ) : null)}
          </div>
        </section>
      )}

      {/* Read-Only Banner for COMPLETED Heats */}
      {isCompletedHeat && (
        <section class="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-surface)] px-3.5 py-2.5 text-xs text-[var(--ink-secondary)]">
          <div class="flex items-center gap-2 font-medium">
            <IconCheck size={15} class="shrink-0 text-[var(--signal-live)]" />
            <span>{t(locale, 'heatCompletedBanner')}</span>
          </div>
        </section>
      )}

      {/* Main Split Ergonomics: 1-col mobile (WOD top + Thumb Pad bottom) | 2-col tablet/desktop */}
      <div class="grid flex-1 grid-cols-1 gap-3 md:grid-cols-12">
        {/* LEFT COLUMN: Workout Progress, Active Movement & Block Switcher */}
        <section
          class={`flex flex-col gap-3 md:col-span-5 ${
            prefs.leftHanded ? 'md:order-2' : 'md:order-1'
          }`}
        >
          {/* Multi-Block Switcher (if workout has >1 block) */}
          {blocks.length > 1 && (
            <div class="flex flex-wrap gap-1.5">
              {blocks.map((b, idx) => (
                <button
                  key={b.id}
                  type="button"
                  disabled={isCompletedHeat}
                  onClick={() => {
                    if (isCompletedHeat || idx === cursorRef.current.currentBlockIndex) return;
                    const switched = switchBlockCursor(
                      workout,
                      cursorRef.current,
                      idx,
                      blockCursorsRef.current,
                      judgingUnlocked ? 'ACTIVE' : 'WAITING'
                    );
                    blockCursorsRef.current = switched.blockSnapshots;
                    dispatchAction({
                      type: 'REPLACE_CURSOR',
                      nextCursor: switched.nextCursor,
                    });
                  }}
                  class={`btn-tactile font-tabular h-9 rounded-md border px-3 text-xs font-bold disabled:opacity-50 ${
                    idx === cursor.currentBlockIndex
                      ? 'border-[var(--accent)] bg-[var(--accent)] text-[var(--accent-ink)]'
                      : 'border-[var(--border-hairline)] bg-[var(--bg-surface)] text-[var(--ink-secondary)]'
                  }`}
                >
                  {b.scoreLabel || b.name || `${t(locale, 'block')} ${idx + 1}`}
                </button>
              ))}
            </div>
          )}

          {/* Active Movement & Monumental Counter Plate */}
          <div
            class={`flex flex-1 flex-col justify-between rounded-lg border bg-[var(--bg-surface)] p-3 sm:p-4 transition-colors duration-100 ${
              lastFlash === 'norep'
                ? 'border-[var(--signal-danger)]'
                : lastFlash === 'rep'
                  ? 'border-[var(--accent)]'
                  : 'border-[var(--border-hairline)]'
            }`}
          >
            <div>
              {/* Round + Mode toggle */}
              <div class="flex items-center justify-between gap-2">
                <div class="flex items-center gap-2">
                  <span class="font-tabular rounded-sm bg-[var(--bg-recessed)] px-2 py-0.5 text-xs font-bold text-[var(--ink-primary)]">
                    {t(locale, 'round')} {guided.currentRound}
                    {guided.totalRounds ? ` / ${guided.totalRounds}` : ''}
                  </span>
                  {guided.block && (
                    <span class="font-tabular text-[11px] font-semibold text-[var(--ink-muted)]">
                      {guided.block.blockType}
                    </span>
                  )}
                </div>

                {!isWeightBlock && guided.movements.length > 0 && (
                  <button
                    type="button"
                    onClick={() => setGuidedEnabled((v) => !v)}
                    class="btn-tactile font-tabular h-7 rounded-sm border border-[var(--border-hairline)] bg-[var(--bg-recessed)] px-2 text-[10px] font-semibold uppercase text-[var(--ink-secondary)]"
                  >
                    {guidedEnabled ? t(locale, 'guidedMode') : t(locale, 'freeCounterMode')}
                  </button>
                )}
              </div>

              {/* Active Movement Name */}
              <div class="mt-3">
                <div class="text-[11px] font-semibold tracking-wider uppercase text-[var(--ink-muted)]">
                  {guided.blockCompleted
                    ? t(locale, 'workoutComplete')
                    : isWeightBlock
                      ? t(locale, 'load')
                      : t(locale, 'currentMovement')}
                </div>
                <div class="mt-0.5 text-xl font-bold tracking-tight text-[var(--ink-primary)] sm:text-2xl">
                  {guided.currentMovement
                    ? formatMovementLine(guided.currentMovement)
                    : guided.block?.name || heat.workoutName}
                </div>
              </div>

              {/* Monumental Numeric Readout */}
              <div class="mt-2 flex items-baseline justify-between gap-3 sm:mt-3">
                {isWeightBlock ? (
                  <div class="font-tabular text-5xl font-bold leading-none tracking-tight text-[var(--ink-primary)] sm:text-6xl">
                    {cursor.currentWeight ?? 0}
                    <span class="ml-1.5 text-2xl font-semibold text-[var(--ink-muted)]">
                      {guided.unitLabel}
                    </span>
                  </div>
                ) : guidedEnabled && guided.isGuided && guided.targetRepsForCurrentMovement ? (
                  <div class="flex items-baseline gap-2">
                    <span class="font-tabular text-5xl font-bold leading-none tracking-tight text-[var(--ink-primary)] sm:text-7xl">
                      {guided.repsInCurrentMovement}
                    </span>
                    <span class="font-tabular text-xl font-semibold text-[var(--ink-muted)] sm:text-2xl">
                      / {guided.targetRepsForCurrentMovement}
                    </span>
                  </div>
                ) : (
                  <div class="flex items-baseline gap-2">
                    <span class="font-tabular text-5xl font-bold leading-none tracking-tight text-[var(--ink-primary)] sm:text-7xl">
                      {cursor.currentReps}
                    </span>
                    <span class="font-tabular text-lg font-semibold text-[var(--ink-muted)]">
                      {guided.targetTotalReps ? `/ ${guided.targetTotalReps}` : guided.unitLabel}
                    </span>
                  </div>
                )}

                <div class="flex flex-col items-end gap-1 text-right">
                  <div class="font-tabular text-xs font-semibold text-[var(--ink-secondary)]">
                    {t(locale, 'totalReps')}:{' '}
                    <span class="font-bold text-[var(--ink-primary)]">{cursor.currentReps}</span>
                  </div>
                  {(prefs.trackNoReps || cursor.noRepCount > 0) && (
                    <div
                      class={`font-tabular text-xs font-semibold ${
                        cursor.noRepCount > 0
                          ? 'text-[var(--signal-danger)]'
                          : 'text-[var(--ink-muted)]'
                      }`}
                    >
                      {t(locale, 'noRep')}: {cursor.noRepCount}
                    </div>
                  )}
                  {cursor.lastTiebreakSeconds != null && (
                    <div class="font-tabular text-xs font-semibold text-[var(--signal-info)]">
                      TB {formatSeconds(cursor.lastTiebreakSeconds, true)}
                    </div>
                  )}
                </div>
              </div>

              {/* Precision Progress Bar */}
              {!isWeightBlock && (
                <div class="mt-3 h-2 w-full overflow-hidden rounded-xs bg-[var(--bg-recessed)]">
                  <div
                    class="h-full bg-[var(--accent)] transition-[width] duration-150 ease-out"
                    style={{ width: `${Math.round(guided.progressRatio * 100)}%` }}
                  />
                </div>
              )}
            </div>

            {/* Next Movement Preview & Manual Override Toggle */}
            <div class="mt-4 space-y-2 border-t border-[var(--border-hairline)] pt-3">
              {guided.nextMovement && (
                <div class="flex items-center justify-between gap-2 text-xs">
                  <span class="font-tabular font-semibold uppercase text-[var(--ink-muted)]">
                    {t(locale, 'nextUp')} →
                  </span>
                  <span class="truncate font-semibold text-[var(--ink-secondary)]">
                    {formatMovementLine(guided.nextMovement)}
                  </span>
                </div>
              )}

              <button
                type="button"
                onClick={() => setShowOverride((v) => !v)}
                class="text-[11px] font-medium text-[var(--ink-muted)] underline decoration-[var(--border-strong)] underline-offset-4"
              >
                {t(locale, 'overrideControls')}
              </button>

              {showOverride && (
                <div class="grid grid-cols-3 gap-2 rounded-md border border-[var(--border-hairline)] bg-[var(--bg-recessed)] p-2 text-center">
                  <div>
                    <div class="text-[10px] font-semibold uppercase text-[var(--ink-muted)]">
                      {t(locale, 'round')}
                    </div>
                    <div class="mt-1 flex items-center justify-center gap-1">
                      <button
                        type="button"
                        disabled={!judgingUnlocked || cursor.currentRound <= 1}
                        onClick={() => {
                          if (!judgingUnlocked) return;
                          if (guidedEnabled) setGuidedEnabled(false);
                          dispatchAction({ type: 'SET_ROUND', delta: -1 });
                        }}
                        class="pad-key font-tabular h-8 w-8 rounded-sm border border-[var(--border-strong)] bg-[var(--bg-surface)] font-bold disabled:opacity-35"
                      >
                        -
                      </button>
                      <span class="font-tabular w-6 text-xs font-bold">{cursor.currentRound}</span>
                      <button
                        type="button"
                        disabled={!judgingUnlocked}
                        onClick={() => {
                          if (!judgingUnlocked) return;
                          if (guidedEnabled) setGuidedEnabled(false);
                          dispatchAction({ type: 'SET_ROUND', delta: 1 });
                        }}
                        class="pad-key font-tabular h-8 w-8 rounded-sm border border-[var(--border-strong)] bg-[var(--bg-surface)] font-bold disabled:opacity-35"
                      >
                        +
                      </button>
                    </div>
                  </div>

                  <div>
                    <div class="text-[10px] font-semibold uppercase text-[var(--ink-muted)]">
                      {t(locale, 'movShort')}
                    </div>
                    <div class="mt-1 flex items-center justify-center gap-1">
                      <button
                        type="button"
                        disabled={!judgingUnlocked || cursor.currentMovementIndex <= 0}
                        onClick={() => {
                          if (!judgingUnlocked) return;
                          if (guidedEnabled) setGuidedEnabled(false);
                          dispatchAction({
                            type: 'SET_MOVEMENT',
                            delta: -1,
                            maxMovementIndex: Math.max(0, guided.movements.length - 1),
                          });
                        }}
                        class="pad-key font-tabular h-8 w-8 rounded-sm border border-[var(--border-strong)] bg-[var(--bg-surface)] font-bold disabled:opacity-35"
                      >
                        -
                      </button>
                      <span class="font-tabular w-6 text-xs font-bold">
                        {Math.min(cursor.currentMovementIndex, Math.max(0, guided.movements.length - 1)) + 1}
                      </span>
                      <button
                        type="button"
                        disabled={
                          !judgingUnlocked ||
                          guided.movements.length <= 1 ||
                          cursor.currentMovementIndex >= guided.movements.length - 1
                        }
                        onClick={() => {
                          if (!judgingUnlocked) return;
                          if (guidedEnabled) setGuidedEnabled(false);
                          dispatchAction({
                            type: 'SET_MOVEMENT',
                            delta: 1,
                            maxMovementIndex: Math.max(0, guided.movements.length - 1),
                          });
                        }}
                        class="pad-key font-tabular h-8 w-8 rounded-sm border border-[var(--border-strong)] bg-[var(--bg-surface)] font-bold disabled:opacity-35"
                      >
                        +
                      </button>
                    </div>
                  </div>

                  <div>
                    <div class="text-[10px] font-semibold uppercase text-[var(--ink-muted)]">
                      {t(locale, 'minusOneRep')}
                    </div>
                    <div class="mt-1 flex justify-center">
                      <button
                        type="button"
                        disabled={!judgingUnlocked || cursor.currentReps <= 0}
                        onClick={() => handleRepDelta(-1)}
                        class="pad-key font-tabular h-8 w-full rounded-sm border border-[var(--border-strong)] bg-[var(--bg-surface)] text-xs font-bold disabled:opacity-35"
                      >
                        -1
                      </button>
                    </div>
                  </div>
                </div>
              )}
            </div>
          </div>
        </section>

        {/* RIGHT COLUMN (THUMB ZONE): Tactile Judging Pad */}
        <section
          class={`flex flex-col justify-between gap-2.5 md:col-span-7 ${
            prefs.leftHanded ? 'md:order-1' : 'md:order-2'
          }`}
        >
          {isWeightBlock ? (
            /* Adaptive FOR_WEIGHT Pad */
            <div class="flex flex-1 flex-col gap-2.5 rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-surface)] p-3.5">
              <div class="flex items-center gap-2">
                <input
                  type="number"
                  step="any"
                  min={0}
                  inputMode="decimal"
                  value={weightInput}
                  onInput={(e) => setWeightInput((e.target as HTMLInputElement).value)}
                  class="font-tabular h-14 flex-1 rounded-md border border-[var(--border-strong)] bg-[var(--bg-recessed)] px-4 text-3xl font-bold text-[var(--ink-primary)]"
                />
                <span class="font-tabular text-lg font-bold text-[var(--ink-muted)]">
                  {guided.unitLabel}
                </span>
              </div>

              <div class="grid grid-cols-3 gap-2 sm:grid-cols-6">
                {[-5, -2.5, -1, 1, 2.5, 5].map((step) => (
                  <button
                    key={step}
                    type="button"
                    onClick={() => handleWeightBump(step)}
                    class="pad-key font-tabular h-12 rounded-md border border-[var(--border-strong)] bg-[var(--bg-elevated)] text-sm font-bold text-[var(--ink-primary)]"
                  >
                    {step > 0 ? `+${step}` : step}
                  </button>
                ))}
              </div>

              <div class={`grid flex-1 gap-2.5 ${prefs.trackNoReps ? 'grid-cols-2' : 'grid-cols-1'}`}>
                <button
                  type="button"
                  disabled={!judgingUnlocked}
                  onClick={handleGoodLift}
                  class="pad-key flex min-h-24 flex-col items-center justify-center rounded-lg bg-[var(--signal-live)] text-[var(--signal-live-ink)] disabled:opacity-40"
                >
                  <IconCheck size={28} />
                  <span class="font-tabular mt-1 text-lg font-bold tracking-wide">
                    {t(locale, 'goodLift')}
                  </span>
                </button>
                {prefs.trackNoReps && (
                  <button
                    type="button"
                    disabled={!judgingUnlocked}
                    onClick={handleNoRep}
                    class="pad-key flex min-h-24 flex-col items-center justify-center rounded-lg border-2 border-[var(--signal-danger)] bg-[var(--signal-danger-soft)] text-[var(--signal-danger)] disabled:opacity-40"
                  >
                    <span class="font-tabular text-lg font-bold tracking-wide">
                      {t(locale, 'noLift')}
                    </span>
                    <span class="font-tabular mt-0.5 text-xs font-semibold">
                      {cursor.noRepCount}
                    </span>
                  </button>
                )}
              </div>

              <button
                type="button"
                disabled={!judgingUnlocked || undoStack.length === 0}
                onClick={handleUndo}
                class="pad-key flex h-12 w-full items-center justify-center gap-1.5 rounded-lg border border-[var(--border-strong)] bg-[var(--bg-elevated)] text-xs font-bold tracking-wider uppercase text-[var(--ink-secondary)] disabled:opacity-35"
              >
                <IconUndo size={16} />
                <span>{t(locale, 'undo')}</span>
              </button>
            </div>
          ) : (
            /* Standard Circle21 Rep / Time / Distance / Cal Tactile Pad */
            <div class="flex flex-1 flex-col gap-2.5">
              {/* Primary Row: Monumental +1 Key + Quick Multipliers */}
              <div
                class={`grid flex-1 grid-cols-12 gap-2.5 ${
                  prefs.leftHanded ? '' : ''
                }`}
              >
                {/* Secondary +5/+10/NO-REP/UNDO rail */}
                <div
                  class={`col-span-4 flex flex-col gap-2 ${
                    prefs.leftHanded ? 'order-1' : 'order-2'
                  }`}
                >
                  <div class="grid grid-cols-2 gap-2">
                    <button
                      type="button"
                      disabled={!judgingUnlocked}
                      onClick={() => handleRepDelta(5)}
                      class="pad-key font-tabular flex h-14 items-center justify-center rounded-lg border border-[var(--border-strong)] bg-[var(--bg-surface)] text-lg font-bold text-[var(--ink-primary)] disabled:opacity-40"
                    >
                      +5
                    </button>
                    <button
                      type="button"
                      disabled={!judgingUnlocked}
                      onClick={() => handleRepDelta(10)}
                      class="pad-key font-tabular flex h-14 items-center justify-center rounded-lg border border-[var(--border-strong)] bg-[var(--bg-surface)] text-lg font-bold text-[var(--ink-primary)] disabled:opacity-40"
                    >
                      +10
                    </button>
                  </div>

                  {prefs.trackNoReps ? (
                    <button
                      type="button"
                      disabled={!judgingUnlocked}
                      onClick={handleNoRep}
                      class="pad-key flex min-h-18 flex-1 flex-col items-center justify-center rounded-lg border-2 border-[var(--signal-danger)] bg-[var(--signal-danger-soft)] px-2 text-[var(--signal-danger)] disabled:opacity-40"
                    >
                      <span class="font-tabular text-base font-bold tracking-wider">
                        {t(locale, 'noRep')}
                      </span>
                      <span class="font-tabular text-xs font-semibold">{cursor.noRepCount}</span>
                    </button>
                  ) : (
                    <button
                      type="button"
                      disabled={!judgingUnlocked || cursor.currentReps <= 0}
                      onClick={() => handleRepDelta(-1)}
                      class="pad-key font-tabular flex min-h-18 flex-1 items-center justify-center rounded-lg border border-[var(--border-strong)] bg-[var(--bg-surface)] text-2xl font-bold text-[var(--ink-primary)] disabled:opacity-35"
                    >
                      -1
                    </button>
                  )}

                  <button
                    type="button"
                    disabled={!judgingUnlocked || undoStack.length === 0}
                    onClick={handleUndo}
                    class="pad-key flex h-14 items-center justify-center gap-1.5 rounded-lg border border-[var(--border-strong)] bg-[var(--bg-surface)] text-xs font-bold tracking-wider uppercase text-[var(--ink-secondary)] disabled:opacity-35"
                  >
                    <IconUndo size={16} />
                    <span>{t(locale, 'undo')}</span>
                  </button>
                </div>

                {/* Monumental +1 Primary Rep Trigger */}
                <button
                  type="button"
                  disabled={!judgingUnlocked}
                  onClick={() => handleRepDelta(1)}
                  class={`pad-key col-span-8 flex min-h-40 flex-col items-center justify-center rounded-lg border border-transparent bg-[var(--accent)] text-[var(--accent-ink)] disabled:opacity-40 sm:min-h-60 ${
                    prefs.leftHanded ? 'order-2' : 'order-1'
                  }`}
                >
                  <span class="font-tabular text-6xl font-bold leading-none sm:text-7xl">+1</span>
                  <span class="font-tabular mt-2 text-xs font-bold tracking-widest uppercase opacity-90">
                    {guided.currentMovement
                      ? guided.currentMovement.movementName
                      : t(locale, 'reps')}
                  </span>
                </button>
              </div>
            </div>
          )}

          {/* Milestone Bar: Tiebreak / Finish / Time Cap / DNS-DNF */}
          <div class="grid grid-cols-3 gap-2">
            <button
              type="button"
              disabled={!judgingUnlocked || finishBlockedByCountdown}
              onClick={handleTiebreak}
              class="pad-key flex h-12 flex-col items-center justify-center rounded-md border border-[var(--border-strong)] bg-[var(--bg-surface)] px-2 text-[var(--ink-primary)] disabled:opacity-40"
            >
              <span class="font-tabular text-xs font-bold tracking-wider uppercase">
                {t(locale, 'tiebreak')}
              </span>
              {cursor.lastTiebreakSeconds != null && (
                <span class="font-tabular text-[11px] font-semibold text-[var(--signal-info)]">
                  {formatSeconds(cursor.lastTiebreakSeconds, true)}
                </span>
              )}
            </button>

            <button
              type="button"
              disabled={!judgingUnlocked || finishBlockedByCountdown}
              onClick={handleFinish}
              class="pad-key flex h-12 items-center justify-center gap-1.5 rounded-md border border-[var(--signal-live)] bg-[var(--signal-live-soft)] px-2 text-xs font-bold tracking-wider uppercase text-[var(--signal-live)] disabled:opacity-40"
            >
              <IconFlag size={15} />
              <span>{t(locale, 'finish')}</span>
            </button>

            <button
              type="button"
              disabled={!judgingUnlocked}
              onClick={handleCap}
              class="pad-key flex h-12 items-center justify-center rounded-md border border-[var(--signal-warn)] bg-[var(--signal-warn-soft)] px-2 text-xs font-bold tracking-wider uppercase text-[var(--signal-warn)] disabled:opacity-40"
            >
              {t(locale, 'cap')}
            </button>
          </div>

          {/* Bottom Strip: DNS / DNF + Official Scorecard CTA + Next Locked Heat */}
          <div class="flex flex-wrap items-center justify-between gap-2 border-t border-[var(--border-hairline)] pt-2">
            <div class="flex items-center gap-1.5">
              {cursor.liveStatus !== 'ACTIVE' && cursor.liveStatus !== 'WAITING' ? (
                <button
                  type="button"
                  disabled={!judgingUnlocked}
                  onClick={() => handleStatusChange('ACTIVE')}
                  class="btn-tactile h-9 rounded-md border border-[var(--border-strong)] bg-[var(--bg-surface)] px-3 text-xs font-semibold text-[var(--ink-primary)]"
                >
                  {t(locale, 'resumeActive')}
                </button>
              ) : (
                <>
                  <button
                    type="button"
                    disabled={!judgingUnlocked}
                    onClick={() => handleStatusChange('DNS')}
                    class="btn-tactile font-tabular h-9 rounded-md border border-[var(--border-hairline)] bg-[var(--bg-surface)] px-2.5 text-xs font-semibold text-[var(--ink-muted)] disabled:opacity-40"
                  >
                    {t(locale, 'markDns')}
                  </button>
                  <button
                    type="button"
                    disabled={!judgingUnlocked}
                    onClick={() => handleStatusChange('DNF')}
                    class="btn-tactile font-tabular h-9 rounded-md border border-[var(--border-hairline)] bg-[var(--bg-surface)] px-2.5 text-xs font-semibold text-[var(--ink-muted)] disabled:opacity-40"
                  >
                    {t(locale, 'markDnf')}
                  </button>
                </>
              )}
            </div>

            <div class="flex items-center gap-2">
              {nextLockedHeat && onGoNextLockedHeat && showScorecardPrompt && (
                <button
                  type="button"
                  onClick={() =>
                    onGoNextLockedHeat(nextLockedHeat.heatId, nextLockedHeat.laneNumber)
                  }
                  class="btn-tactile flex h-10 items-center gap-1 rounded-md border border-[var(--border-strong)] bg-[var(--bg-surface)] px-3 text-xs font-semibold text-[var(--ink-primary)]"
                >
                  <span>H{nextLockedHeat.heatNumber}</span>
                  <IconChevronRight size={14} />
                </button>
              )}

              <button
                type="button"
                onClick={onOpenScorecard}
                class={`btn-tactile flex h-10 items-center gap-1.5 rounded-md px-4 text-xs font-bold tracking-wide uppercase ${
                  showScorecardPrompt
                    ? 'bg-[var(--ink-primary)] text-[var(--bg-canvas)]'
                    : 'border border-[var(--border-strong)] bg-[var(--bg-surface)] text-[var(--ink-primary)]'
                }`}
              >
                <IconClipboard size={15} />
                <span>{t(locale, 'scorecard')}</span>
              </button>
            </div>
          </div>
        </section>
      </div>

      {/* Movement Standards & Flow Notes Dialog */}
      <NativeDialog
        open={standardsOpen}
        onClose={() => setStandardsOpen(false)}
        titleId="standards-dialog-title"
      >
        <div class="flex items-center justify-between border-b border-[var(--border-hairline)] px-5 py-3.5">
          <h1 id="standards-dialog-title" class="text-base font-semibold text-[var(--ink-primary)]">
            E{heat.eventNumber} · {heat.workoutName}
          </h1>
          <button
            type="button"
            onClick={() => setStandardsOpen(false)}
            class="btn-tactile h-8 rounded-md border border-[var(--border-hairline)] bg-[var(--bg-elevated)] px-2.5 text-xs font-semibold"
          >
            {t(locale, 'close')}
          </button>
        </div>
        <div class="space-y-4 overflow-y-auto p-5 text-sm">
          {workout?.description && (
            <div>
              <div class="text-xs font-bold uppercase text-[var(--ink-muted)]">
                {t(locale, 'workoutLabel')}
              </div>
              <p class="mt-1 whitespace-pre-wrap text-[var(--ink-primary)]">
                {workout.description}
              </p>
            </div>
          )}
          <div>
            <div class="text-xs font-bold uppercase text-[var(--ink-muted)]">
              {t(locale, 'standards')}
            </div>
            <p class="mt-1 whitespace-pre-wrap text-[var(--ink-primary)]">
              {workout?.movementStandards || t(locale, 'standardsEmpty')}
            </p>
          </div>
          {workout?.flowNotes && (
            <div>
              <div class="text-xs font-bold uppercase text-[var(--ink-muted)]">
                {t(locale, 'flowNotes')}
              </div>
              <p class="mt-1 whitespace-pre-wrap text-[var(--ink-primary)]">{workout.flowNotes}</p>
            </div>
          )}
        </div>
      </NativeDialog>
    </main>
  );
}
