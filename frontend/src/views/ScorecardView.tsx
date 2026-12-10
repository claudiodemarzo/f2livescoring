import { useEffect, useMemo, useRef, useState } from 'preact/hooks';
import { ApiError, type F2ApiClient } from '../lib/api';
import { t, type Locale } from '../lib/i18n';
import type { SessionConfig } from '../lib/session';
import { enqueueScoreSubmission, recordLocalReceipt, removeOutboxItem } from '../lib/syncEngine';
import {
  formatSeconds,
  parseNonNegativeDecimal,
  parseNonNegativeInt,
  parseTimeInputToSeconds,
} from '../lib/timerEngine';
import {
  resolveBlockScoreType,
  sortBlocks,
  unitToShortLabel,
  type LaneLiveCursor,
} from '../lib/workoutEngine';
import type {
  EventConfigResponse,
  HeatLaneResponse,
  HeatResponse,
  ScoreOutcome,
  ScoreResponse,
  SubmitScoreRequest,
  WorkoutBlockResponse,
  WorkoutResponse,
} from '../types/api';
import { NativeDialog } from '../components/NativeDialog';
import { IconCheck, IconChevronRight, IconLock, IconShield } from '../components/Icons';

interface ScorecardViewProps {
  locale: Locale;
  heat: HeatResponse;
  lane: HeatLaneResponse;
  workout: WorkoutResponse | null;
  eventConfig: EventConfigResponse | null;
  session: SessionConfig;
  liveCursor: LaneLiveCursor;
  blockCursors: Record<number, LaneLiveCursor>;
  trackNoReps: boolean;
  isOnline: boolean;
  api: F2ApiClient;
  nextLockedHeat: { heatId: number; heatNumber: number; laneNumber: number } | null;
  onSubmitted: () => void;
  onAuthRequired?: () => void;
  onBackToLane: () => void;
  onGoNextLockedHeat?: (heatId: number, laneNumber: number) => void;
}

export interface BlockDraft {
  outcome: ScoreOutcome;
  timeText: string;
  repsText: string;
  numericText: string;
  tiebreakText: string;
  penaltyRepsText: string;
  penaltySecondsText: string;
  noRepText: string;
  notes: string;
}

/**
 * Backend ScoreService rejects ALL edits to UNDER_APPEAL scores (including ADMIN) with HTTP 409,
 * whereas LOCKED scores may still be modified by an ADMIN (AUD3-6).
 */
export function isScoreReadOnlyForRole(
  existingScore: Pick<ScoreResponse, 'status'> | null | undefined,
  canAdmin: boolean
): boolean {
  if (!existingScore) return false;
  if (existingScore.status === 'UNDER_APPEAL') return true;
  if (existingScore.status === 'LOCKED' && !canAdmin) return true;
  return false;
}

/**
 * Validates only fields visible for the active outcome & block scoreType, preventing
 * hidden stale inputs (e.g. repsText on TIME+COMPLETED/WEIGHT or tiebreakText on DNS/DNF/WD/DQ)
 * from blocking submission or leaking into the submitted payload (AUD2-8, AUD3-5).
 */
export function buildScoreSubmissionPayload(args: {
  locale: Locale;
  scoreType: ReturnType<typeof resolveBlockScoreType>;
  draft: BlockDraft;
  participantId: number;
  workoutBlockId: number;
  heatLaneId: number;
  judgeCode: string | null | undefined;
  trackNoReps: boolean;
  pinOverride: string | null;
}): SubmitScoreRequest | string {
  const { locale, scoreType, draft } = args;
  const isTerminalNoScore = ['DNS', 'DNF', 'WD', 'DQ'].includes(draft.outcome);
  let timeSeconds: number | null = null;
  let reps: number | null = null;
  let numericValue: number | null = null;
  let tiebreakSeconds: number | null = null;

  if (!isTerminalNoScore) {
    if (scoreType === 'TIME') {
      if (draft.outcome === 'COMPLETED') {
        timeSeconds = parseTimeInputToSeconds(draft.timeText);
        if (timeSeconds == null) {
          return t(locale, 'invalidTime');
        }
      } else {
        // TIME + CAPPED requires a valid integer rep count so backend computes CAP + remaining (AUD2-8)
        const parsedReps = parseNonNegativeInt(draft.repsText);
        if (parsedReps == null) return t(locale, 'invalidReps');
        reps = parsedReps;
      }
    } else if (scoreType === 'REPS') {
      const parsedReps = parseNonNegativeInt(draft.repsText);
      if (parsedReps == null) return t(locale, 'invalidReps');
      reps = parsedReps;
    } else {
      const num = parseNonNegativeDecimal(draft.numericText, 3, 9);
      if (num == null) {
        return t(locale, 'invalidNumeric');
      }
      numericValue = num;
    }

    if (draft.tiebreakText.trim()) {
      tiebreakSeconds = parseTimeInputToSeconds(draft.tiebreakText);
      if (tiebreakSeconds == null) {
        return t(locale, 'invalidTiebreak');
      }
    }
  }

  let penaltyReps = 0;
  if (draft.penaltyRepsText.trim()) {
    const parsedPenReps = parseNonNegativeInt(draft.penaltyRepsText);
    if (parsedPenReps == null) return t(locale, 'invalidPenaltyReps');
    penaltyReps = parsedPenReps;
  }

  let penaltySeconds = 0;
  if (draft.penaltySecondsText.trim()) {
    const parsedPenSec = parseNonNegativeDecimal(draft.penaltySecondsText, 3, 7);
    if (parsedPenSec == null) {
      return t(locale, 'invalidPenaltySeconds');
    }
    penaltySeconds = parsedPenSec;
  }

  const showNoRepField = args.trackNoReps || Number(draft.noRepText) > 0;
  let noRepCount = 0;
  if (showNoRepField && draft.noRepText.trim()) {
    const parsedNoReps = parseNonNegativeInt(draft.noRepText);
    if (parsedNoReps == null) return t(locale, 'invalidNoRepCount');
    noRepCount = parsedNoReps;
  }

  return {
    participantId: args.participantId,
    workoutBlockId: args.workoutBlockId,
    heatLaneId: args.heatLaneId,
    judgeCode: args.judgeCode || undefined,
    outcome: draft.outcome,
    timeSeconds,
    reps,
    numericValue,
    tiebreakSeconds,
    penaltyReps,
    penaltySeconds,
    noRepCount,
    athletePin: args.pinOverride && args.pinOverride.trim() ? args.pinOverride.trim() : undefined,
    notes: draft.notes.trim() || undefined,
  };
}

function initialDraftForBlock(
  block: WorkoutBlockResponse,
  cursor: LaneLiveCursor | null,
  existing?: ScoreResponse | null
): BlockDraft {
  if (existing) {
    return {
      outcome: existing.outcome,
      timeText: existing.timeSeconds != null ? formatSeconds(existing.timeSeconds, true) : '',
      repsText: existing.reps != null ? String(existing.reps) : '',
      numericText: existing.numericValue != null ? String(existing.numericValue) : '',
      tiebreakText:
        existing.tiebreakSeconds != null ? formatSeconds(existing.tiebreakSeconds, true) : '',
      penaltyRepsText: String(existing.penaltyReps ?? 0),
      penaltySecondsText: String(existing.penaltySeconds ?? 0),
      noRepText: String(existing.noRepCount ?? 0),
      notes: existing.notes ?? '',
    };
  }

  const scoreType = resolveBlockScoreType(block);
  if (!cursor) {
    return {
      outcome: 'COMPLETED',
      timeText: '',
      repsText: scoreType === 'REPS' ? '0' : '',
      numericText: '',
      tiebreakText: '',
      penaltyRepsText: '0',
      penaltySecondsText: '0',
      noRepText: '0',
      notes: '',
    };
  }

  let outcome: ScoreOutcome = 'COMPLETED';
  if (cursor.liveStatus === 'CAPPED') outcome = 'CAPPED';
  else if (cursor.liveStatus === 'DNS') outcome = 'DNS';
  else if (cursor.liveStatus === 'DNF') outcome = 'DNF';
  else if (scoreType === 'TIME' && cursor.finishTimeSeconds == null) outcome = 'CAPPED';

  return {
    outcome,
    timeText:
      cursor.finishTimeSeconds != null ? formatSeconds(cursor.finishTimeSeconds, true) : '',
    repsText: String(cursor.currentReps ?? 0),
    numericText:
      scoreType === 'WEIGHT'
        ? cursor.currentWeight != null
          ? String(cursor.currentWeight)
          : ''
        : scoreType !== 'TIME' && scoreType !== 'REPS'
          ? String(cursor.currentReps ?? 0)
          : '',
    tiebreakText:
      cursor.lastTiebreakSeconds != null ? formatSeconds(cursor.lastTiebreakSeconds, true) : '',
    penaltyRepsText: '0',
    penaltySecondsText: '0',
    noRepText: String(cursor.noRepCount ?? 0),
    notes: '',
  };
}

function computeSummaryDisplay(block: WorkoutBlockResponse, draft: BlockDraft): string {
  if (['DNS', 'DNF', 'WD', 'DQ'].includes(draft.outcome)) return draft.outcome;
  const st = resolveBlockScoreType(block);
  if (st === 'TIME') {
    if (draft.outcome === 'CAPPED') {
      const reps = Math.max(0, parseInt(draft.repsText || '0', 10) || 0);
      if (block.targetTotalReps && block.targetTotalReps > 0) {
        const rem = Math.max(0, block.targetTotalReps - reps);
        return `CAP + ${rem} (${reps} reps)`;
      }
      return `CAP (${reps} reps)`;
    }
    return draft.timeText || '--:--';
  }
  if (st === 'REPS') {
    return `${Math.max(0, parseInt(draft.repsText || '0', 10) || 0)} reps`;
  }
  const unit = unitToShortLabel(block.movements[0]?.unit, st);
  return `${draft.numericText || '0'} ${unit}`;
}

export function ScorecardView({
  locale,
  heat,
  lane,
  workout,
  eventConfig,
  session,
  liveCursor,
  blockCursors,
  trackNoReps,
  isOnline,
  api,
  nextLockedHeat,
  onSubmitted,
  onAuthRequired,
  onBackToLane,
  onGoNextLockedHeat,
}: ScorecardViewProps) {
  const sortedAllBlocks = useMemo(() => sortBlocks(workout), [workout]);
  const scoredBlocks = useMemo(() => sortedAllBlocks.filter((b) => b.scored), [sortedAllBlocks]);
  const activeLiveBlockId = sortedAllBlocks[liveCursor.currentBlockIndex]?.id ?? null;

  function cursorForBlock(blockId: number): LaneLiveCursor | null {
    if (blockId === activeLiveBlockId) return liveCursor;
    return blockCursors[blockId] ?? null;
  }

  const [activeBlockIdx, setActiveBlockIdx] = useState(0);
  const [existingByBlock, setExistingByBlock] = useState<Record<number, ScoreResponse>>({});
  const [drafts, setDrafts] = useState<Record<number, BlockDraft>>({});
  const dirtyBlocksRef = useRef<Set<number>>(new Set());
  const [tiebreakRevealed, setTiebreakRevealed] = useState<Record<number, boolean>>({});
  const [submittedReceipt, setSubmittedReceipt] = useState<
    Record<number, { status: 'synced' | 'queued'; display: string; confirmed: boolean }>
  >({});
  const [errorMsg, setErrorMsg] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState(false);

  // Isolated Athlete PIN modal state
  const [pinModalOpen, setPinModalOpen] = useState(false);
  const [athletePin, setAthletePin] = useState('');
  const [pinError, setPinError] = useState<string | null>(null);

  const activeBlock = scoredBlocks[activeBlockIdx] ?? scoredBlocks[0] ?? null;

  useEffect(() => {
    if (!lane.participantId || !workout) return;
    let cancelled = false;
    api
      .getScores({ workoutId: workout.id, participantId: lane.participantId })
      .then((list) => {
        if (cancelled) return;
        const map: Record<number, ScoreResponse> = {};
        for (const s of list) map[s.workoutBlockId] = s;
        setExistingByBlock(map);
      })
      .catch(() => {
        // offline: use live cursor drafts
      });
    return () => {
      cancelled = true;
    };
  }, [api, lane.participantId, workout?.id]);

  useEffect(() => {
    setDrafts((prev) => {
      let changed = false;
      const next = { ...prev };
      for (const b of scoredBlocks) {
        if (dirtyBlocksRef.current.has(b.id)) continue;
        const fresh = initialDraftForBlock(b, cursorForBlock(b.id), existingByBlock[b.id]);
        const cur = next[b.id];
        if (
          !cur ||
          cur.outcome !== fresh.outcome ||
          cur.timeText !== fresh.timeText ||
          cur.repsText !== fresh.repsText ||
          cur.numericText !== fresh.numericText ||
          cur.tiebreakText !== fresh.tiebreakText ||
          cur.penaltyRepsText !== fresh.penaltyRepsText ||
          cur.penaltySecondsText !== fresh.penaltySecondsText ||
          cur.noRepText !== fresh.noRepText ||
          cur.notes !== fresh.notes
        ) {
          next[b.id] = fresh;
          changed = true;
        }
      }
      return changed ? next : prev;
    });
    setTiebreakRevealed((prev) => {
      let changed = false;
      const next = { ...prev };
      for (const b of scoredBlocks) {
        if (next[b.id]) continue;
        const cur = cursorForBlock(b.id);
        const existing = existingByBlock[b.id];
        if (existing?.tiebreakSeconds != null || cur?.lastTiebreakSeconds != null) {
          next[b.id] = true;
          changed = true;
        }
      }
      return changed ? next : prev;
    });
  }, [scoredBlocks, existingByBlock, blockCursors, liveCursor]);

  if (!activeBlock || !lane.participantId) {
    return (
      <main class="mx-auto max-w-xl p-6 text-center text-sm text-[var(--ink-muted)]">
        {t(locale, 'noScoredBlocks')}
      </main>
    );
  }

  const existingScore = existingByBlock[activeBlock.id];
  const isScoreLockedForRole = isScoreReadOnlyForRole(existingScore, session.canAdmin);

  const draft =
    drafts[activeBlock.id] ??
    initialDraftForBlock(activeBlock, cursorForBlock(activeBlock.id), existingScore);
  const scoreType = resolveBlockScoreType(activeBlock);
  const unitLabel = unitToShortLabel(activeBlock.movements[0]?.unit, scoreType);
  const blockLabel =
    activeBlock.scoreLabel || activeBlock.name || `${t(locale, 'block')} ${activeBlock.orderIndex + 1}`;
  const summaryPreview = computeSummaryDisplay(activeBlock, draft);

  function updateDraft(patch: Partial<BlockDraft>) {
    if (isScoreLockedForRole) return;
    const blockId = activeBlock.id;
    const blockRef = activeBlock;
    dirtyBlocksRef.current.add(blockId);
    setDrafts((prev) => {
      const base =
        prev[blockId] ??
        initialDraftForBlock(blockRef, cursorForBlock(blockId), existingByBlock[blockId]);
      return {
        ...prev,
        [blockId]: { ...base, ...patch },
      };
    });
  }

  function buildPayload(pinOverride: string | null): SubmitScoreRequest | string {
    return buildScoreSubmissionPayload({
      locale,
      scoreType,
      draft,
      participantId: lane.participantId!,
      workoutBlockId: activeBlock.id,
      heatLaneId: lane.id,
      judgeCode: session.judgeCode,
      trackNoReps,
      pinOverride,
    });
  }

  async function submitWithPin(pin: string | null) {
    if (submitting || isScoreLockedForRole) return;
    setErrorMsg(null);
    setPinError(null);
    const built = buildPayload(pin);
    if (typeof built === 'string') {
      if (pinModalOpen) setPinError(built);
      else setErrorMsg(built);
      return;
    }

    setSubmitting(true);
    try {
      if (session.offlineOnly) {
        // Offline-cached session has no API key: queue safely and prompt re-auth instead of losing score on 401 (AUD2-5)
        await enqueueScoreSubmission({
          heatId: heat.id,
          laneNumber: lane.laneNumber,
          participantName: lane.participantName || 'Athlete',
          workoutName: heat.workoutName,
          scoreLabel: blockLabel,
          summaryText: summaryPreview,
          payload: built,
        });
        setSubmittedReceipt((prev) => ({
          ...prev,
          [activeBlock.id]: {
            status: 'queued',
            display: summaryPreview,
            confirmed: Boolean(pin),
          },
        }));
        setPinModalOpen(false);
        setAthletePin('');
        onSubmitted();
        onAuthRequired?.();
        return;
      }
      const saved = await api.submitScore(built);
      await removeOutboxItem(`score:${built.participantId}:${built.workoutBlockId}`);
      dirtyBlocksRef.current.delete(activeBlock.id);
      setExistingByBlock((prev) => ({ ...prev, [activeBlock.id]: saved }));
      const { athletePin: _pin, ...safePayload } = built;
      await recordLocalReceipt({
        synced: true,
        participantName: lane.participantName || 'Athlete',
        workoutName: heat.workoutName,
        scoreLabel: blockLabel,
        summaryText: saved.formattedDisplay || summaryPreview,
        payload: { ...safePayload, hadAthletePin: Boolean(pin) },
      });
      setSubmittedReceipt((prev) => ({
        ...prev,
        [activeBlock.id]: {
          status: 'synced',
          display: saved.formattedDisplay || summaryPreview,
          confirmed: saved.athleteConfirmed,
        },
      }));
      setPinModalOpen(false);
      setAthletePin('');
      onSubmitted();
    } catch (err) {
      if (
        err instanceof ApiError &&
        (err.isNetworkError || err.status >= 500 || err.status === 429 || err.status === 401)
      ) {
        // Offline-first & 401-safe fallback: persist in outbox so judge never loses a scorecard (AUD2-5)
        await enqueueScoreSubmission({
          heatId: heat.id,
          laneNumber: lane.laneNumber,
          participantName: lane.participantName || 'Athlete',
          workoutName: heat.workoutName,
          scoreLabel: blockLabel,
          summaryText: summaryPreview,
          payload: built,
        });
        setSubmittedReceipt((prev) => ({
          ...prev,
          [activeBlock.id]: {
            status: 'queued',
            display: summaryPreview,
            confirmed: Boolean(pin),
          },
        }));
        setPinModalOpen(false);
        setAthletePin('');
        onSubmitted();
        if (err.status === 401) {
          onAuthRequired?.();
        }
      } else if (err instanceof ApiError && err.status === 403 && pinModalOpen) {
        setPinError(t(locale, 'athletePinInvalid'));
        setAthletePin('');
      } else {
        const msg = err instanceof ApiError ? err.message : t(locale, 'serverUnreachable');
        if (pinModalOpen) setPinError(msg);
        else setErrorMsg(msg);
      }
    } finally {
      setSubmitting(false);
    }
  }

  const receipt = submittedReceipt[activeBlock.id];

  return (
    <main class="pb-safe mx-auto w-full max-w-2xl flex-1 space-y-4 px-3 py-4 sm:px-4">
      {/* Athlete & Heat Banner */}
      <section class="rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-surface)] p-4">
        <div class="flex items-center justify-between gap-2">
          <div class="flex min-w-0 items-center gap-3">
            <span class="font-tabular flex h-11 w-11 shrink-0 items-center justify-center rounded-md bg-[var(--ink-primary)] text-base font-bold text-[var(--bg-canvas)]">
              L{lane.laneNumber}
            </span>
            <div class="min-w-0">
              <h1 class="truncate text-lg font-semibold leading-tight text-[var(--ink-primary)]">
                {lane.participantName}
                {lane.bibNumber != null && (
                  <span class="font-tabular ml-2 text-sm font-normal text-[var(--ink-muted)]">
                    #{lane.bibNumber}
                  </span>
                )}
              </h1>
              <div class="truncate text-xs text-[var(--ink-secondary)]">
                H{heat.heatNumber} · E{heat.eventNumber} {heat.workoutName} · {heat.divisionName}
              </div>
            </div>
          </div>

          <button
            type="button"
            onClick={onBackToLane}
            class="btn-tactile h-9 shrink-0 rounded-md border border-[var(--border-strong)] bg-[var(--bg-elevated)] px-3 text-xs font-semibold text-[var(--ink-primary)]"
          >
            {t(locale, 'openLane')}
          </button>
        </div>

        {/* Multi-Block Tabs (1A / 1B / 1C...) */}
        {scoredBlocks.length > 1 && (
          <div class="mt-3 flex flex-wrap gap-1.5 border-t border-[var(--border-hairline)] pt-3">
            {scoredBlocks.map((b, idx) => {
              const lbl = b.scoreLabel || b.name || `B${idx + 1}`;
              const done = Boolean(submittedReceipt[b.id] || existingByBlock[b.id]);
              return (
                <button
                  key={b.id}
                  type="button"
                  onClick={() => setActiveBlockIdx(idx)}
                  class={`btn-tactile font-tabular flex h-9 items-center gap-1.5 rounded-md border px-3 text-xs font-bold ${
                    idx === activeBlockIdx
                      ? 'border-[var(--accent)] bg-[var(--accent)] text-[var(--accent-ink)]'
                      : 'border-[var(--border-hairline)] bg-[var(--bg-recessed)] text-[var(--ink-secondary)]'
                  }`}
                >
                  <span>{lbl}</span>
                  {done && <IconCheck size={13} />}
                </button>
              );
            })}
          </div>
        )}
      </section>

      {/* Submission Receipt Banner */}
      {receipt && (
        <section
          class={`rounded-lg border p-4 ${
            receipt.status === 'synced'
              ? 'border-[var(--signal-live)] bg-[var(--signal-live-soft)] text-[var(--signal-live)]'
              : 'border-[var(--signal-warn)] bg-[var(--signal-warn-soft)] text-[var(--signal-warn)]'
          }`}
        >
          <div class="flex flex-wrap items-center justify-between gap-2">
            <div>
              <div class="flex items-center gap-1.5 text-xs font-bold uppercase">
                <IconCheck size={15} />
                <span>
                  {receipt.status === 'synced'
                    ? t(locale, 'scoreSubmitted')
                    : t(locale, 'scoreQueuedOffline')}
                </span>
              </div>
              <div class="font-tabular mt-1 text-xl font-bold text-[var(--ink-primary)]">
                {blockLabel}: {receipt.display}
              </div>
              {receipt.confirmed && (
                <div class="text-xs font-medium">{t(locale, 'scoreConfirmed')}</div>
              )}
            </div>

            {nextLockedHeat && onGoNextLockedHeat && (
              <button
                type="button"
                onClick={() =>
                  onGoNextLockedHeat(nextLockedHeat.heatId, nextLockedHeat.laneNumber)
                }
                class="btn-tactile flex h-10 items-center gap-1.5 rounded-md bg-[var(--accent)] px-4 text-xs font-bold text-[var(--accent-ink)]"
              >
                <span>
                  {t(locale, 'nextHeatOnLane')} {nextLockedHeat.laneNumber} (H
                  {nextLockedHeat.heatNumber})
                </span>
                <IconChevronRight size={15} />
              </button>
            )}
          </div>
        </section>
      )}

      {/* Official Score Form */}
      <section class="space-y-4 rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-surface)] p-4">
        <div class="flex items-center justify-between border-b border-[var(--border-hairline)] pb-3">
          <div>
            <div class="font-tabular text-xs font-bold tracking-wider uppercase text-[var(--accent)]">
              {blockLabel} · {activeBlock.blockType} ({scoreType})
            </div>
            <div class="font-tabular mt-0.5 text-2xl font-bold text-[var(--ink-primary)]">
              {summaryPreview}
            </div>
          </div>
          {existingScore && (
            <span class="font-tabular rounded-sm border border-[var(--border-strong)] bg-[var(--bg-recessed)] px-2 py-1 text-[11px] font-bold text-[var(--ink-secondary)]">
              {existingScore.status}
            </span>
          )}
        </div>

        {/* Outcome selector */}
        {isScoreLockedForRole && existingScore && (
          <div
            role="status"
            class="flex items-center gap-2 rounded-md border border-[var(--signal-info)] bg-[var(--signal-info-soft)] px-3 py-2 text-xs font-medium text-[var(--signal-info)]"
          >
            <IconLock size={14} class="shrink-0" />
            <span>
              {existingScore.status === 'UNDER_APPEAL'
                ? t(locale, 'scoreUnderAppealReadOnly')
                : t(locale, 'scoreLockedReadOnly')}
            </span>
          </div>
        )}

        <div>
          <label class="block text-xs font-semibold uppercase text-[var(--ink-muted)]">
            {t(locale, 'outcome')}
          </label>
          <div class="mt-1.5 grid grid-cols-3 gap-1.5 sm:grid-cols-6">
            {(['COMPLETED', 'CAPPED', 'DNS', 'DNF', 'WD', 'DQ'] as ScoreOutcome[]).map((oc) => (
              <button
                key={oc}
                type="button"
                disabled={isScoreLockedForRole}
                onClick={() => updateDraft({ outcome: oc })}
                class={`btn-tactile font-tabular h-9 rounded-md border text-xs font-bold disabled:opacity-50 ${
                  draft.outcome === oc
                    ? 'border-[var(--ink-primary)] bg-[var(--ink-primary)] text-[var(--bg-canvas)]'
                    : 'border-[var(--border-hairline)] bg-[var(--bg-recessed)] text-[var(--ink-secondary)]'
                }`}
              >
                {oc}
              </button>
            ))}
          </div>
        </div>

        {/* Primary Score Inputs */}
        {!['DNS', 'DNF', 'WD', 'DQ'].includes(draft.outcome) && (
          <div class="grid grid-cols-1 gap-3 sm:grid-cols-2">
            {scoreType === 'TIME' && draft.outcome === 'COMPLETED' && (
              <div>
                <label class="block text-xs font-semibold uppercase text-[var(--ink-secondary)]">
                  {t(locale, 'finalTime')}
                </label>
                <input
                  type="text"
                  inputMode="decimal"
                  disabled={isScoreLockedForRole}
                  value={draft.timeText}
                  onInput={(e) => updateDraft({ timeText: (e.target as HTMLInputElement).value })}
                  placeholder="04:32.50"
                  class="font-tabular mt-1 h-11 w-full rounded-md border border-[var(--border-strong)] bg-[var(--bg-recessed)] px-3 text-base font-bold disabled:opacity-60"
                />
              </div>
            )}

            {(scoreType === 'REPS' || (scoreType === 'TIME' && draft.outcome === 'CAPPED')) && (
              <div>
                <label class="block text-xs font-semibold uppercase text-[var(--ink-secondary)]">
                  {t(locale, 'finalReps')}
                </label>
                <input
                  type="number"
                  min={0}
                  inputMode="numeric"
                  disabled={isScoreLockedForRole}
                  value={draft.repsText}
                  onInput={(e) => updateDraft({ repsText: (e.target as HTMLInputElement).value })}
                  class="font-tabular mt-1 h-11 w-full rounded-md border border-[var(--border-strong)] bg-[var(--bg-recessed)] px-3 text-base font-bold disabled:opacity-60"
                />
              </div>
            )}

            {scoreType !== 'TIME' && scoreType !== 'REPS' && (
              <div>
                <label class="block text-xs font-semibold uppercase text-[var(--ink-secondary)]">
                  {t(locale, 'finalValue')} ({unitLabel})
                </label>
                <input
                  type="number"
                  step="any"
                  min={0}
                  inputMode="decimal"
                  disabled={isScoreLockedForRole}
                  value={draft.numericText}
                  onInput={(e) =>
                    updateDraft({ numericText: (e.target as HTMLInputElement).value })
                  }
                  class="font-tabular mt-1 h-11 w-full rounded-md border border-[var(--border-strong)] bg-[var(--bg-recessed)] px-3 text-base font-bold disabled:opacity-60"
                />
              </div>
            )}

            {(activeBlock.tiebreakEnabled ||
              Boolean(draft.tiebreakText) ||
              Boolean(tiebreakRevealed[activeBlock.id])) && (
              <div>
                <label class="block text-xs font-semibold uppercase text-[var(--ink-secondary)]">
                  {activeBlock.tiebreakLabel || t(locale, 'tiebreakTime')}
                </label>
                <input
                  type="text"
                  inputMode="decimal"
                  disabled={isScoreLockedForRole}
                  value={draft.tiebreakText}
                  onInput={(e) =>
                    updateDraft({ tiebreakText: (e.target as HTMLInputElement).value })
                  }
                  placeholder="02:45.00"
                  class="font-tabular mt-1 h-11 w-full rounded-md border border-[var(--border-hairline)] bg-[var(--bg-recessed)] px-3 text-base font-semibold disabled:opacity-60"
                />
              </div>
            )}
          </div>
        )}

        {/* Penalties & optional No-Reps */}
        {(() => {
          const showNoRepField = trackNoReps || Number(draft.noRepText) > 0;
          return (
            <div class={`grid gap-2.5 ${showNoRepField ? 'grid-cols-3' : 'grid-cols-2'}`}>
              <div>
                <label class="block text-[11px] font-semibold uppercase text-[var(--ink-muted)]">
                  {t(locale, 'penaltyReps')}
                </label>
                <input
                  type="number"
                  min={0}
                  inputMode="numeric"
                  disabled={isScoreLockedForRole}
                  value={draft.penaltyRepsText}
                  onInput={(e) =>
                    updateDraft({ penaltyRepsText: (e.target as HTMLInputElement).value })
                  }
                  class="font-tabular mt-1 h-10 w-full rounded-md border border-[var(--border-hairline)] bg-[var(--bg-recessed)] px-2.5 text-sm font-semibold disabled:opacity-60"
                />
              </div>
              <div>
                <label class="block text-[11px] font-semibold uppercase text-[var(--ink-muted)]">
                  {t(locale, 'penaltySeconds')}
                </label>
                <input
                  type="number"
                  min={0}
                  step="any"
                  inputMode="decimal"
                  disabled={isScoreLockedForRole}
                  value={draft.penaltySecondsText}
                  onInput={(e) =>
                    updateDraft({ penaltySecondsText: (e.target as HTMLInputElement).value })
                  }
                  class="font-tabular mt-1 h-10 w-full rounded-md border border-[var(--border-hairline)] bg-[var(--bg-recessed)] px-2.5 text-sm font-semibold disabled:opacity-60"
                />
              </div>
              {showNoRepField && (
                <div>
                  <label class="block text-[11px] font-semibold uppercase text-[var(--ink-muted)]">
                    {t(locale, 'noRep')}
                  </label>
                  <input
                    type="number"
                    min={0}
                    inputMode="numeric"
                    disabled={isScoreLockedForRole}
                    value={draft.noRepText}
                    onInput={(e) => updateDraft({ noRepText: (e.target as HTMLInputElement).value })}
                    class="font-tabular mt-1 h-10 w-full rounded-md border border-[var(--border-hairline)] bg-[var(--bg-recessed)] px-2.5 text-sm font-semibold disabled:opacity-60"
                  />
                </div>
              )}
            </div>
          );
        })()}

        {/* Notes */}
        <div>
          <label class="block text-xs font-semibold uppercase text-[var(--ink-muted)]">
            {t(locale, 'notes')}
          </label>
          <textarea
            rows={2}
            disabled={isScoreLockedForRole}
            value={draft.notes}
            onInput={(e) => updateDraft({ notes: (e.target as HTMLTextAreaElement).value })}
            placeholder={t(locale, 'notesPlaceholder')}
            class="mt-1 w-full resize-y rounded-md border border-[var(--border-hairline)] bg-[var(--bg-recessed)] px-3 py-2 text-sm text-[var(--ink-primary)] placeholder:text-[var(--ink-muted)] disabled:opacity-60"
          />
        </div>

        {errorMsg && (
          <div
            role="alert"
            class="rounded-md border border-[var(--signal-danger)] bg-[var(--signal-danger-soft)] px-3 py-2 text-xs font-medium text-[var(--signal-danger)]"
          >
            {errorMsg}
          </div>
        )}

        {/* Submit Actions */}
        <div class="flex flex-col gap-2 pt-1 sm:flex-row">
          <button
            type="button"
            disabled={submitting || isScoreLockedForRole}
            onClick={() => {
              if (isScoreLockedForRole) return;
              const check = buildPayload(null);
              if (typeof check === 'string') {
                setErrorMsg(check);
                return;
              }
              setErrorMsg(null);
              setPinError(null);
              setAthletePin('');
              setPinModalOpen(true);
            }}
            class="btn-tactile flex h-12 shrink-0 items-center justify-center gap-2 rounded-md bg-[var(--accent)] px-4 text-sm font-bold text-[var(--accent-ink)] disabled:opacity-50 sm:flex-1"
          >
            <IconShield size={17} />
            <span>{t(locale, 'handToAthlete')}</span>
          </button>

          <button
            type="button"
            disabled={submitting || isScoreLockedForRole}
            onClick={() => submitWithPin(null)}
            class="btn-tactile flex h-12 items-center justify-center rounded-md border border-[var(--border-strong)] bg-[var(--bg-elevated)] px-4 text-sm font-semibold text-[var(--ink-primary)] disabled:opacity-50"
          >
            {eventConfig?.requireAthleteConfirmation === false
              ? t(locale, 'submitScore')
              : t(locale, 'submitWithoutPin')}
          </button>
        </div>
      </section>

      {/* Isolated "Pass to Athlete" PIN Confirmation Modal (closedBy="none" locks judge UI behind) */}
      <NativeDialog
        open={pinModalOpen}
        onClose={() => setPinModalOpen(false)}
        titleId="athlete-pin-title"
        variant="fullscreen"
        closedBy="none"
      >
        <div class="pt-safe pb-safe flex min-h-0 flex-1 flex-col overflow-y-auto">
          <div class="flex min-h-full flex-col justify-between gap-3 px-4 py-3 sm:p-5">
            <div class="flex shrink-0 items-center justify-between gap-2 border-b border-[var(--border-hairline)] pb-2.5">
              <h1
                id="athlete-pin-title"
                class="flex min-w-0 items-center gap-1.5 text-xs font-bold tracking-wider uppercase text-[var(--accent)]"
              >
                <IconLock size={14} class="shrink-0" />
                <span class="truncate">{t(locale, 'athletePinTitle')}</span>
              </h1>
              <button
                type="button"
                onClick={() => setPinModalOpen(false)}
                class="btn-tactile min-h-8 shrink-0 whitespace-nowrap rounded-md border border-[var(--border-hairline)] bg-[var(--bg-recessed)] px-2.5 py-1 text-xs font-semibold text-[var(--ink-secondary)]"
              >
                {t(locale, 'exitAthleteMode')}
              </button>
            </div>

            <div class="f2-pin-body flex flex-1 flex-col justify-between gap-3">
              {/* Left / Top: Athlete Score Summary + PIN Slots + Errors */}
              <div class="flex flex-col gap-2.5">
                <div class="rounded-lg border border-[var(--border-strong)] bg-[var(--bg-recessed)] px-3.5 py-2.5 text-center sm:p-4">
                  <div class="truncate text-xs font-semibold uppercase text-[var(--ink-muted)]">
                    {lane.participantName} {lane.bibNumber != null ? `· #${lane.bibNumber}` : ''}
                  </div>
                  <div class="mt-0.5 truncate text-xs text-[var(--ink-secondary)]">
                    E{heat.eventNumber} · {heat.workoutName} ({blockLabel})
                  </div>
                  <div class="font-tabular mt-1.5 text-2xl font-bold tracking-tight text-[var(--ink-primary)] sm:mt-2 sm:text-4xl">
                    {summaryPreview}
                  </div>
                  {(draft.tiebreakText ||
                    Number(draft.penaltyRepsText) > 0 ||
                    Number(draft.penaltySecondsText) > 0) && (
                    <div class="mt-1 flex flex-wrap justify-center gap-3 text-xs text-[var(--ink-secondary)]">
                      {draft.tiebreakText && <span class="font-tabular">TB {draft.tiebreakText}</span>}
                      {Number(draft.penaltyRepsText) > 0 && (
                        <span class="font-tabular text-[var(--signal-danger)]">
                          -{draft.penaltyRepsText} {t(locale, 'penaltyRepsShort')}
                        </span>
                      )}
                      {Number(draft.penaltySecondsText) > 0 && (
                        <span class="font-tabular text-[var(--signal-danger)]">
                          +{draft.penaltySecondsText}s {t(locale, 'penaltyShort')}
                        </span>
                      )}
                    </div>
                  )}
                </div>

                <p class="text-center text-xs text-[var(--ink-secondary)]">
                  {t(locale, 'athletePinSubtitle')}
                </p>

                {!isOnline && (
                  <div class="rounded-md border border-[var(--signal-warn)] bg-[var(--signal-warn-soft)] px-3 py-1.5 text-center text-xs font-medium text-[var(--signal-warn)]">
                    {t(locale, 'athletePinQueued')}
                  </div>
                )}

                {/* 4-digit PIN slots */}
                <div class="flex justify-center gap-2.5 sm:gap-3">
                  {[0, 1, 2, 3].map((i) => {
                    const filled = i < athletePin.length;
                    return (
                      <div
                        key={i}
                        class={`font-tabular flex h-11 w-11 items-center justify-center rounded-md border-2 text-xl font-bold sm:h-14 sm:w-13 sm:text-2xl ${
                          filled
                            ? 'border-[var(--accent)] bg-[var(--accent-soft)] text-[var(--ink-primary)]'
                            : 'border-[var(--border-strong)] bg-[var(--bg-recessed)] text-[var(--ink-muted)]'
                        }`}
                      >
                        {filled ? '●' : ''}
                      </div>
                    );
                  })}
                </div>

                {pinError && (
                  <div
                    role="alert"
                    class="rounded-md border border-[var(--signal-danger)] bg-[var(--signal-danger-soft)] px-3 py-1.5 text-center text-xs font-medium text-[var(--signal-danger)]"
                  >
                    {pinError}
                  </div>
                )}
              </div>

              {/* Right / Bottom: Touch-friendly 0-9 Numeric Keypad + Confirm CTA */}
              <div class="flex flex-col gap-2.5">
                <div class="mx-auto grid w-full max-w-xs grid-cols-3 gap-1.5 sm:gap-2">
                  {['1', '2', '3', '4', '5', '6', '7', '8', '9', 'CLR', '0', '⌫'].map((key) => (
                    <button
                      key={key}
                      type="button"
                      onClick={() => {
                        setPinError(null);
                        if (key === 'CLR') {
                          setAthletePin('');
                        } else if (key === '⌫') {
                          setAthletePin((p) => p.slice(0, -1));
                        } else {
                          setAthletePin((p) => (p.length < 4 ? p + key : p));
                        }
                      }}
                      class="pad-key font-tabular flex h-11 items-center justify-center rounded-md border border-[var(--border-strong)] bg-[var(--bg-elevated)] text-lg font-bold text-[var(--ink-primary)] sm:h-13 sm:text-xl"
                    >
                      {key}
                    </button>
                  ))}
                </div>

                <div class="space-y-1.5">
                  <button
                    type="button"
                    disabled={athletePin.length !== 4 || submitting}
                    onClick={() => submitWithPin(athletePin)}
                    class="btn-tactile flex h-12 w-full items-center justify-center gap-2 rounded-md bg-[var(--signal-live)] text-base font-bold text-[var(--signal-live-ink)] disabled:opacity-45 sm:h-13"
                  >
                    <IconCheck size={18} />
                    <span>{t(locale, 'confirmAndSubmit')}</span>
                  </button>
                  <div class="text-center text-[11px] text-[var(--ink-muted)]">
                    {t(locale, 'judgeLockNote')}
                  </div>
                </div>
              </div>
            </div>
          </div>
        </div>
      </NativeDialog>
    </main>
  );
}
