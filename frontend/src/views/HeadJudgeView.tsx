import { useCallback, useEffect, useMemo, useRef, useState } from 'preact/hooks';
import { ApiError, type F2ApiClient } from '../lib/api';
import { t, type Locale } from '../lib/i18n';
import { formatClockMs, formatSeconds, projectHeatTimer } from '../lib/timerEngine';
import { sortBlocks, unitToShortLabel } from '../lib/workoutEngine';
import type { HeatResponse, ScoreResponse, WorkoutResponse } from '../types/api';
import { NativeDialog } from '../components/NativeDialog';
import {
  IconCheck,
  IconChevronRight,
  IconLock,
  IconPause,
  IconPlay,
  IconRefresh,
  IconStop,
  IconSwap,
} from '../components/Icons';

interface HeadJudgeViewProps {
  locale: Locale;
  heat: HeatResponse;
  allHeats: HeatResponse[];
  workout: WorkoutResponse | null;
  clockOffsetMs: number;
  trackNoReps: boolean;
  api: F2ApiClient;
  onHeatUpdated: (heat: HeatResponse) => void;
  onHeatsUpdated: (heats: HeatResponse[]) => void;
  onJumpToLane: (laneNumber: number) => void;
  onSendTimerViaWs: (action: string, countdownSeconds?: number) => boolean;
}

type HeadTab = 'floor' | 'scores' | 'swap';

export function HeadJudgeView({
  locale,
  heat,
  allHeats,
  workout,
  clockOffsetMs,
  trackNoReps,
  api,
  onHeatUpdated,
  onHeatsUpdated,
  onJumpToLane,
  onSendTimerViaWs,
}: HeadJudgeViewProps) {
  const [tab, setTab] = useState<HeadTab>('floor');
  const [nowMs, setNowMs] = useState(() => Date.now());
  const [countdownPreset, setCountdownPreset] = useState<number>(heat.timer.countdownSeconds || 10);
  const [busyAction, setBusyAction] = useState<string | null>(null);
  const [bannerError, setBannerError] = useState<string | null>(null);
  const [resetDialogOpen, setResetDialogOpen] = useState(false);

  // Scores state
  const [scores, setScores] = useState<ScoreResponse[]>([]);
  const [loadingScores, setLoadingScores] = useState(false);
  const scoresReqSeqRef = useRef(0);

  // Lane swap state
  const [sourceLane, setSourceLane] = useState<number>(heat.lanes[0]?.laneNumber ?? 1);
  const [targetHeatId, setTargetHeatId] = useState<number>(heat.id);
  const [targetLane, setTargetLane] = useState<number>(heat.lanes[1]?.laneNumber ?? 1);

  useEffect(() => {
    const id = window.setInterval(() => setNowMs(Date.now()), 100);
    return () => window.clearInterval(id);
  }, []);

  const projected = projectHeatTimer(heat.timer, nowMs, clockOffsetMs);

  const participantIdsKey = heat.lanes.map((l) => l.participantId ?? '').join(',');
  const heatParticipantIds = useMemo(
    () =>
      new Set(
        participantIdsKey
          .split(',')
          .filter(Boolean)
          .map((id) => Number(id))
      ),
    [participantIdsKey]
  );

  const localeRef = useRef(locale);
  localeRef.current = locale;

  const sameWorkoutScheduledHeats = useMemo(
    () =>
      allHeats.filter(
        (h) =>
          h.workoutId === heat.workoutId &&
          (h.timer.status === 'SCHEDULED' || h.timer.status === 'WARMUP')
      ),
    [allHeats, heat.workoutId]
  );

  const loadHeatScores = useCallback(async () => {
    const reqId = ++scoresReqSeqRef.current;
    setLoadingScores(true);
    setBannerError(null);
    try {
      const allWorkoutScores = await api.getScores({ workoutId: heat.workoutId });
      if (scoresReqSeqRef.current !== reqId) return;
      setScores(allWorkoutScores.filter((s) => heatParticipantIds.has(s.participantId)));
    } catch (err) {
      if (scoresReqSeqRef.current !== reqId) return;
      setBannerError(err instanceof ApiError ? err.message : t(localeRef.current, 'serverUnreachable'));
    } finally {
      if (scoresReqSeqRef.current === reqId) {
        setLoadingScores(false);
      }
    }
  }, [api, heat.workoutId, heatParticipantIds]);

  useEffect(() => {
    if (tab === 'scores') {
      loadHeatScores();
    }
    return () => {
      // Cancel in-flight score fetch if tab/heat changes before resolving (AUD-20)
      scoresReqSeqRef.current++;
    };
  }, [tab, heat.id, heat.workoutId, loadHeatScores]);

  const canSwap = heat.timer.status === 'SCHEDULED' || heat.timer.status === 'WARMUP';

  useEffect(() => {
    if (tab === 'swap' && !canSwap) {
      setTab('floor');
    }
  }, [tab, canSwap]);

  async function triggerTimer(action: string, countdown?: number) {
    setBannerError(null);
    setBusyAction(action);
    try {
      // Try REST directly so we immediately get authoritative HeatResponse and clear error feedback
      const updated = await api.controlTimer(heat.id, action, countdown);
      onHeatUpdated(updated);
    } catch (err) {
      // If REST failed due to network glitch while WS still open, try WS fallback
      if (err instanceof ApiError && err.isNetworkError) {
        const sent = onSendTimerViaWs(action, countdown);
        if (!sent) setBannerError(t(locale, 'serverUnreachable'));
      } else {
        setBannerError(err instanceof ApiError ? err.message : String(err));
      }
    } finally {
      setBusyAction(null);
    }
  }

  async function handleScoreAction(scoreId: number, kind: 'validate' | 'lock' | 'override') {
    setBannerError(null);
    setBusyAction(`${kind}-${scoreId}`);
    try {
      let updated: ScoreResponse;
      if (kind === 'validate') {
        updated = await api.validateScore(scoreId);
      } else if (kind === 'lock') {
        updated = await api.lockScore(scoreId);
      } else {
        updated = await api.confirmScore(scoreId, undefined, true);
      }
      setScores((prev) => prev.map((s) => (s.id === updated.id ? updated : s)));
    } catch (err) {
      setBannerError(err instanceof ApiError ? err.message : t(locale, 'serverUnreachable'));
    } finally {
      setBusyAction(null);
    }
  }

  async function handleSwap(e: Event) {
    e.preventDefault();
    setBannerError(null);
    setBusyAction('swap');
    try {
      const updatedList = await api.swapLanes({
        sourceHeatId: heat.id,
        sourceLaneNumber: sourceLane,
        targetHeatId,
        targetLaneNumber: targetLane,
      });
      onHeatsUpdated(updatedList);
      setTab('floor');
    } catch (err) {
      setBannerError(err instanceof ApiError ? err.message : t(locale, 'serverUnreachable'));
    } finally {
      setBusyAction(null);
    }
  }

  const status = projected.effectiveStatus;
  const targetHeatObj = sameWorkoutScheduledHeats.find((h) => h.id === targetHeatId) ?? heat;
  const sortedWorkoutBlocks = useMemo(() => sortBlocks(workout), [workout]);
  const capSeconds = sortedWorkoutBlocks[0]?.timeCapSeconds ?? null;

  return (
    <main class="pb-safe mx-auto w-full max-w-6xl flex-1 space-y-4 px-3 py-4 sm:px-4">
      {/* Server-Authoritative Timer Control Deck */}
      <section class="rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-surface)]">
        <div class="grid grid-cols-1 divide-y divide-[var(--border-hairline)] md:grid-cols-12 md:divide-x md:divide-y-0">
          {/* Clock Readout */}
          <div class="flex flex-col justify-between p-4 md:col-span-5">
            <div class="flex items-center justify-between gap-2">
              <span class="font-tabular text-[11px] font-bold tracking-widest uppercase text-[var(--ink-muted)]">
                {t(locale, 'heat')} {heat.heatNumber} · {heat.arenaName}
              </span>
              <span
                class={`font-tabular inline-flex items-center gap-1.5 rounded-sm border px-2 py-0.5 text-[11px] font-bold ${
                  status === 'RUNNING'
                    ? 'border-[var(--signal-live)] bg-[var(--signal-live-soft)] text-[var(--signal-live)]'
                    : status === 'COUNTDOWN' || status === 'PAUSED'
                      ? 'border-[var(--signal-warn)] bg-[var(--signal-warn-soft)] text-[var(--signal-warn)]'
                      : 'border-[var(--border-hairline)] bg-[var(--bg-recessed)] text-[var(--ink-secondary)]'
                }`}
              >
                {(status === 'RUNNING' || status === 'COUNTDOWN') && (
                  <span class="live-dot h-2 w-2 rounded-full bg-current" />
                )}
                {status}
              </span>
            </div>

            <div
              class={`font-tabular mt-2 text-5xl font-bold tracking-tight sm:text-6xl ${
                projected.isCountdown
                  ? 'text-[var(--signal-warn)]'
                  : status === 'RUNNING'
                    ? 'text-[var(--ink-primary)]'
                    : 'text-[var(--ink-secondary)]'
              }`}
            >
              {formatClockMs(projected.elapsedMs, status === 'RUNNING' || status === 'FINISHED')}
            </div>

            <div class="mt-2 flex items-center gap-3 text-xs text-[var(--ink-muted)]">
              <span class="font-semibold text-[var(--ink-primary)]">
                E{heat.eventNumber} · {heat.workoutName}
              </span>
              {capSeconds != null && (
                <span class="font-tabular">
                  {t(locale, 'capLabel')} {formatSeconds(capSeconds)}
                </span>
              )}
            </div>
          </div>

          {/* Action Controls */}
          <div class="flex flex-col justify-center gap-3 p-4 md:col-span-7">
            <div class="text-[11px] font-semibold tracking-wider uppercase text-[var(--ink-muted)]">
              {t(locale, 'timerControls')}
            </div>

            {(status === 'SCHEDULED' || status === 'WARMUP') && (
              <div class="flex flex-wrap items-center gap-2">
                <div class="flex items-center rounded-md border border-[var(--border-hairline)] bg-[var(--bg-recessed)] p-0.5">
                  {[0, 10, 15].map((sec) => (
                    <button
                      key={sec}
                      type="button"
                      onClick={() => setCountdownPreset(sec)}
                      class={`font-tabular h-8 rounded-sm px-2.5 text-xs font-semibold ${
                        countdownPreset === sec
                          ? 'bg-[var(--bg-surface)] text-[var(--ink-primary)]'
                          : 'text-[var(--ink-muted)]'
                      }`}
                    >
                      {sec}s
                    </button>
                  ))}
                </div>

                {status === 'SCHEDULED' && (
                  <button
                    type="button"
                    disabled={busyAction != null}
                    onClick={() => triggerTimer('warmup')}
                    class="btn-tactile h-10 rounded-md border border-[var(--border-strong)] bg-[var(--bg-elevated)] px-3.5 text-xs font-semibold text-[var(--ink-primary)]"
                  >
                    {t(locale, 'warmup')}
                  </button>
                )}

                <button
                  type="button"
                  disabled={busyAction != null}
                  onClick={() => triggerTimer('start', countdownPreset)}
                  class="btn-tactile flex h-10 items-center gap-1.5 rounded-md bg-[var(--signal-live)] px-5 text-sm font-bold text-[var(--signal-live-ink)]"
                >
                  <IconPlay size={15} />
                  <span>
                    {t(locale, 'startHeat')} ({countdownPreset}s)
                  </span>
                </button>
              </div>
            )}

            {(status === 'COUNTDOWN' || status === 'RUNNING' || status === 'PAUSED' || status === 'FINISHED') && (
              <div class="flex flex-wrap items-center gap-2">
                {status === 'COUNTDOWN' && (
                  <button
                    type="button"
                    disabled={busyAction != null}
                    onClick={() => triggerTimer('running')}
                    class="btn-tactile flex h-10 items-center gap-1.5 rounded-md bg-[var(--signal-live)] px-4 text-sm font-bold text-[var(--signal-live-ink)]"
                  >
                    <IconPlay size={15} />
                    <span>{t(locale, 'goNow')}</span>
                  </button>
                )}

                {(status === 'RUNNING' || status === 'COUNTDOWN') && (
                  <button
                    type="button"
                    disabled={busyAction != null}
                    onClick={() => triggerTimer('pause')}
                    class="btn-tactile flex h-10 items-center gap-1.5 rounded-md border border-[var(--signal-warn)] bg-[var(--signal-warn-soft)] px-4 text-sm font-semibold text-[var(--signal-warn)]"
                  >
                    <IconPause size={15} />
                    <span>{t(locale, 'pause')}</span>
                  </button>
                )}

                {status === 'PAUSED' && (
                  <button
                    type="button"
                    disabled={busyAction != null}
                    onClick={() => triggerTimer('resume')}
                    class="btn-tactile flex h-10 items-center gap-1.5 rounded-md bg-[var(--signal-live)] px-4 text-sm font-bold text-[var(--signal-live-ink)]"
                  >
                    <IconPlay size={15} />
                    <span>{t(locale, 'resume')}</span>
                  </button>
                )}

                {(status === 'RUNNING' || (status === 'PAUSED' && !projected.isCountdown)) && (
                  <button
                    type="button"
                    disabled={busyAction != null}
                    onClick={() => triggerTimer('stop')}
                    class="btn-tactile flex h-10 items-center gap-1.5 rounded-md bg-[var(--signal-danger)] px-4 text-sm font-bold text-[var(--signal-danger-ink)]"
                  >
                    <IconStop size={14} />
                    <span>{t(locale, 'stopHeat')}</span>
                  </button>
                )}

                {(status === 'FINISHED' || status === 'RUNNING') && !projected.isCountdown && (
                  <button
                    type="button"
                    disabled={busyAction != null}
                    onClick={() => triggerTimer('complete')}
                    class="btn-tactile flex h-10 items-center gap-1.5 rounded-md border border-[var(--signal-info)] bg-[var(--signal-info-soft)] px-4 text-sm font-semibold text-[var(--signal-info)]"
                  >
                    <IconCheck size={15} />
                    <span>{t(locale, 'completeHeat')}</span>
                  </button>
                )}

                <button
                  type="button"
                  disabled={busyAction != null}
                  onClick={() => setResetDialogOpen(true)}
                  class="btn-tactile ml-auto flex h-10 items-center gap-1.5 rounded-md border border-[var(--border-hairline)] bg-[var(--bg-recessed)] px-3 text-xs font-semibold text-[var(--ink-secondary)]"
                >
                  <IconRefresh size={14} />
                  <span>{t(locale, 'resetHeat')}</span>
                </button>
              </div>
            )}

            {status === 'COMPLETED' && (
              <div class="text-xs font-medium text-[var(--ink-muted)]">
                {t(locale, 'heatCompletedHeadNote')}
              </div>
            )}
          </div>
        </div>

        {bannerError && (
          <div
            role="alert"
            class="border-t border-[var(--signal-danger)] bg-[var(--signal-danger-soft)] px-4 py-2 text-xs font-medium text-[var(--signal-danger)]"
          >
            {bannerError}
          </div>
        )}
      </section>

      {/* Navigation Tabs */}
      <div class="flex items-center gap-1.5 border-b border-[var(--border-hairline)] pb-2">
        {(
          [
            ['floor', t(locale, 'liveFloorPanel')],
            ['scores', t(locale, 'scoresPanel')],
            ['swap', t(locale, 'swapLanes')],
          ] as [HeadTab, string][]
        ).map(([key, label]) => (
          <button
            key={key}
            type="button"
            disabled={key === 'swap' && !canSwap}
            onClick={() => setTab(key)}
            class={`btn-tactile h-9 rounded-md border px-3.5 text-xs font-semibold disabled:opacity-40 ${
              tab === key
                ? 'border-[var(--ink-primary)] bg-[var(--ink-primary)] text-[var(--bg-canvas)]'
                : 'border-[var(--border-hairline)] bg-[var(--bg-surface)] text-[var(--ink-secondary)]'
            }`}
          >
            {label}
          </button>
        ))}
      </div>

      {/* Tab 1: Live Multi-Lane Floor Grid */}
      {tab === 'floor' && (
        <section class="grid grid-cols-1 gap-3 sm:grid-cols-2 lg:grid-cols-3">
          {heat.lanes.map((lane) => {
            const occupied = lane.participantId != null;
            return (
              <div
                key={lane.id}
                class="flex flex-col justify-between rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-surface)] p-3.5"
              >
                <div class="flex items-start justify-between gap-2">
                  <div class="flex items-center gap-2.5 min-w-0">
                    <span class="font-tabular flex h-9 w-9 shrink-0 items-center justify-center rounded-md border border-[var(--border-strong)] bg-[var(--bg-recessed)] text-sm font-bold">
                      L{lane.laneNumber}
                    </span>
                    <div class="min-w-0">
                      <div class="truncate text-sm font-semibold text-[var(--ink-primary)]">
                        {occupied ? lane.participantName : t(locale, 'emptyLane')}
                      </div>
                      <div class="font-tabular text-[11px] text-[var(--ink-muted)]">
                        {lane.bibNumber != null ? `#${lane.bibNumber}` : '—'}
                        {lane.judgeName ? ` · ${lane.judgeName}` : ''}
                      </div>
                    </div>
                  </div>
                  {lane.liveRank != null && (
                    <span class="font-tabular rounded-sm bg-[var(--ink-primary)] px-2 py-0.5 text-xs font-bold text-[var(--bg-canvas)]">
                      #{lane.liveRank}
                    </span>
                  )}
                </div>

                {occupied && (() => {
                  const showNoRepCol = trackNoReps || lane.noRepCount > 0;
                  return (
                    <div
                      class={`mt-3 grid gap-2 border-y border-[var(--border-hairline)] py-2.5 text-center ${
                        showNoRepCol ? 'grid-cols-3' : 'grid-cols-2'
                      }`}
                    >
                      <div>
                        <div class="text-[10px] font-semibold uppercase text-[var(--ink-muted)]">
                          {t(locale, 'reps')}
                        </div>
                        <div class="font-tabular text-xl font-bold text-[var(--ink-primary)]">
                          {lane.currentReps}
                        </div>
                      </div>
                      <div>
                        <div class="text-[10px] font-semibold uppercase text-[var(--ink-muted)]">
                          {t(locale, 'round')}
                        </div>
                        <div class="font-tabular text-xl font-bold text-[var(--ink-secondary)]">
                          R{lane.currentRound}
                        </div>
                      </div>
                      {showNoRepCol && (
                        <div>
                          <div class="text-[10px] font-semibold uppercase text-[var(--ink-muted)]">
                            {t(locale, 'noRep')}
                          </div>
                          <div
                            class={`font-tabular text-xl font-bold ${
                              lane.noRepCount > 0
                                ? 'text-[var(--signal-danger)]'
                                : 'text-[var(--ink-muted)]'
                            }`}
                          >
                            {lane.noRepCount}
                          </div>
                        </div>
                      )}
                    </div>
                  );
                })()}

                <div class="mt-2.5 flex items-center justify-between gap-2">
                  <span class="font-tabular text-xs font-semibold text-[var(--ink-secondary)]">
                    {lane.finishTimeSeconds != null
                      ? `FIN ${formatSeconds(lane.finishTimeSeconds, true)}`
                      : lane.currentWeight != null
                        ? `${lane.currentWeight} ${unitToShortLabel(
                            (
                              sortedWorkoutBlocks[
                                Math.max(
                                  0,
                                  Math.min(lane.currentBlockIndex, sortedWorkoutBlocks.length - 1)
                                )
                              ] ?? sortedWorkoutBlocks[0]
                            )?.movements?.[0]?.unit,
                            'WEIGHT'
                          )}`
                        : lane.liveStatus}
                  </span>

                  {occupied && (
                    <button
                      type="button"
                      onClick={() => onJumpToLane(lane.laneNumber)}
                      class="btn-tactile flex h-8 items-center gap-1 rounded-md border border-[var(--border-strong)] bg-[var(--bg-elevated)] px-2.5 text-xs font-semibold text-[var(--ink-primary)]"
                    >
                      <span>{t(locale, 'openLane')}</span>
                      <IconChevronRight size={14} />
                    </button>
                  )}
                </div>
              </div>
            );
          })}
        </section>
      )}

      {/* Tab 2: Heat Scorecards Validation & Locking */}
      {tab === 'scores' && (
        <section class="rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-surface)]">
          <div class="flex items-center justify-between border-b border-[var(--border-hairline)] px-4 py-3">
            <h2 class="text-sm font-semibold text-[var(--ink-primary)]">
              {t(locale, 'scoresPanel')}
            </h2>
            <button
              type="button"
              onClick={loadHeatScores}
              disabled={loadingScores}
              class="btn-tactile flex h-8 items-center gap-1.5 rounded-md border border-[var(--border-hairline)] bg-[var(--bg-elevated)] px-2.5 text-xs font-medium text-[var(--ink-secondary)]"
            >
              <IconRefresh size={13} class={loadingScores ? 'animate-spin' : ''} />
              <span>{t(locale, 'syncBtn')}</span>
            </button>
          </div>

          {scores.length === 0 ? (
            <div class="px-4 py-10 text-center text-sm text-[var(--ink-muted)]">
              {t(locale, 'noScoresYet')}
            </div>
          ) : (
            <div class="divide-y divide-[var(--border-hairline)]">
              {scores.map((score) => (
                <div
                  key={score.id}
                  class="flex flex-wrap items-center justify-between gap-3 px-4 py-3"
                >
                  <div>
                    <div class="flex items-center gap-2">
                      <span class="text-sm font-semibold text-[var(--ink-primary)]">
                        {score.participantName}
                      </span>
                      {score.scoreLabel && (
                        <span class="font-tabular rounded-sm border border-[var(--border-hairline)] bg-[var(--bg-recessed)] px-1.5 py-0.5 text-[10px] font-bold">
                          {score.scoreLabel}
                        </span>
                      )}
                      <span
                        class={`font-tabular rounded-sm px-1.5 py-0.5 text-[10px] font-bold ${
                          score.status === 'LOCKED'
                            ? 'bg-[var(--signal-info-soft)] text-[var(--signal-info)]'
                            : score.status === 'VALIDATED'
                              ? 'bg-[var(--signal-live-soft)] text-[var(--signal-live)]'
                              : score.status === 'UNDER_APPEAL'
                                ? 'bg-[var(--signal-danger-soft)] text-[var(--signal-danger)]'
                                : 'bg-[var(--signal-warn-soft)] text-[var(--signal-warn)]'
                        }`}
                      >
                        {score.status}
                      </span>
                    </div>
                    <div class="font-tabular mt-0.5 text-base font-bold text-[var(--ink-primary)]">
                      {score.formattedDisplay}
                      {score.tiebreakSeconds != null && (
                        <span class="ml-2 text-xs font-normal text-[var(--ink-muted)]">
                          TB {formatSeconds(score.tiebreakSeconds, true)}
                        </span>
                      )}
                    </div>
                    <div class="text-[11px] text-[var(--ink-muted)]">
                      {score.athleteConfirmed
                        ? `✓ ${t(locale, 'scoreConfirmed')}`
                        : t(locale, 'scoreUnconfirmed')}
                      {score.judgeName ? ` · ${t(locale, 'judgeLabel')}: ${score.judgeName}` : ''}
                      {score.notes ? ` · "${score.notes}"` : ''}
                    </div>
                  </div>

                  <div class="flex flex-wrap items-center gap-1.5">
                    {!score.athleteConfirmed && score.status !== 'LOCKED' && score.status !== 'UNDER_APPEAL' && (
                      <button
                        type="button"
                        disabled={busyAction != null}
                        onClick={() => handleScoreAction(score.id, 'override')}
                        class="btn-tactile h-8 rounded-md border border-[var(--border-strong)] bg-[var(--bg-elevated)] px-2.5 text-xs font-semibold text-[var(--ink-primary)]"
                      >
                        {t(locale, 'staffOverride')}
                      </button>
                    )}
                    {score.status !== 'VALIDATED' && score.status !== 'LOCKED' && score.status !== 'UNDER_APPEAL' && (
                      <button
                        type="button"
                        disabled={busyAction != null}
                        onClick={() => handleScoreAction(score.id, 'validate')}
                        class="btn-tactile flex h-8 items-center gap-1 rounded-md bg-[var(--signal-live)] px-3 text-xs font-semibold text-[var(--signal-live-ink)]"
                      >
                        <IconCheck size={13} />
                        <span>{t(locale, 'validate')}</span>
                      </button>
                    )}
                    {score.status !== 'LOCKED' && score.status !== 'UNDER_APPEAL' && (
                      <button
                        type="button"
                        disabled={busyAction != null}
                        onClick={() => handleScoreAction(score.id, 'lock')}
                        class="btn-tactile flex h-8 items-center gap-1 rounded-md border border-[var(--signal-info)] bg-[var(--signal-info-soft)] px-3 text-xs font-semibold text-[var(--signal-info)]"
                      >
                        <IconLock size={13} />
                        <span>{t(locale, 'lock')}</span>
                      </button>
                    )}
                  </div>
                </div>
              ))}
            </div>
          )}
        </section>
      )}

      {/* Tab 3: Lane Swap */}
      {tab === 'swap' && canSwap && (
        <form
          onSubmit={handleSwap}
          class="max-w-lg space-y-4 rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-surface)] p-4"
        >
          <div class="flex items-center gap-2 text-sm font-semibold text-[var(--ink-primary)]">
            <IconSwap size={16} />
            <span>{t(locale, 'swapLanes')}</span>
          </div>

          <div>
            <label class="block text-xs font-semibold uppercase text-[var(--ink-secondary)]">
              {t(locale, 'swapSource')} (H{heat.heatNumber})
            </label>
            <select
              value={sourceLane}
              onChange={(e) => setSourceLane(Number((e.target as HTMLSelectElement).value))}
              class="mt-1 h-10 w-full rounded-md border border-[var(--border-strong)] bg-[var(--bg-recessed)] px-3 text-sm"
            >
              {heat.lanes.map((l) => (
                <option key={l.id} value={l.laneNumber}>
                  {t(locale, 'lane')} {l.laneNumber} — {l.participantName || t(locale, 'emptyLane')}
                </option>
              ))}
            </select>
          </div>

          <div class="grid grid-cols-1 gap-3 sm:grid-cols-2">
            <div>
              <label class="block text-xs font-semibold uppercase text-[var(--ink-secondary)]">
                {t(locale, 'swapTargetHeat')}
              </label>
              <select
                value={targetHeatId}
                onChange={(e) => {
                  const nextId = Number((e.target as HTMLSelectElement).value);
                  setTargetHeatId(nextId);
                  const found = sameWorkoutScheduledHeats.find((h) => h.id === nextId);
                  if (found?.lanes[0]) setTargetLane(found.lanes[0].laneNumber);
                }}
                class="mt-1 h-10 w-full rounded-md border border-[var(--border-strong)] bg-[var(--bg-recessed)] px-3 text-sm"
              >
                {sameWorkoutScheduledHeats.map((h) => (
                  <option key={h.id} value={h.id}>
                    {t(locale, 'heat')} {h.heatNumber} ({h.arenaName})
                  </option>
                ))}
              </select>
            </div>

            <div>
              <label class="block text-xs font-semibold uppercase text-[var(--ink-secondary)]">
                {t(locale, 'swapTarget')}
              </label>
              <select
                value={targetLane}
                onChange={(e) => setTargetLane(Number((e.target as HTMLSelectElement).value))}
                class="mt-1 h-10 w-full rounded-md border border-[var(--border-strong)] bg-[var(--bg-recessed)] px-3 text-sm"
              >
                {targetHeatObj.lanes.map((l) => (
                  <option key={l.id} value={l.laneNumber}>
                    {t(locale, 'lane')} {l.laneNumber} — {l.participantName || t(locale, 'emptyLane')}
                  </option>
                ))}
              </select>
            </div>
          </div>

          <button
            type="submit"
            disabled={busyAction === 'swap'}
            class="btn-tactile flex h-11 w-full items-center justify-center gap-2 rounded-md bg-[var(--accent)] px-4 text-sm font-semibold text-[var(--accent-ink)]"
          >
            <IconSwap size={16} />
            <span>{t(locale, 'swapExecute')}</span>
          </button>
        </form>
      )}

      {/* Destructive Reset Confirmation Dialog (safe Cancel gets autofocus per Modern Web Guidance) */}
      <NativeDialog
        open={resetDialogOpen}
        onClose={() => setResetDialogOpen(false)}
        titleId="reset-heat-title"
      >
        <div class="p-5">
          <h1 id="reset-heat-title" class="text-lg font-semibold text-[var(--ink-primary)]">
            {t(locale, 'resetConfirmTitle')}
          </h1>
          <p class="mt-2 text-sm text-[var(--ink-secondary)]">{t(locale, 'resetConfirmBody')}</p>
          <div class="mt-5 flex justify-end gap-2">
            <button
              type="button"
              autofocus
              onClick={() => setResetDialogOpen(false)}
              class="btn-tactile h-10 rounded-md border border-[var(--border-strong)] bg-[var(--bg-elevated)] px-4 text-sm font-medium text-[var(--ink-primary)]"
            >
              {t(locale, 'cancel')}
            </button>
            <button
              type="button"
              onClick={() => {
                setResetDialogOpen(false);
                triggerTimer('reset');
              }}
              class="btn-tactile h-10 rounded-md bg-[var(--signal-danger)] px-4 text-sm font-semibold text-[var(--signal-danger-ink)]"
            >
              {t(locale, 'resetHeat')}
            </button>
          </div>
        </div>
      </NativeDialog>
    </main>
  );
}
