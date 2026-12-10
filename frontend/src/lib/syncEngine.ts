import type {
  ArenaResponse,
  EventConfigResponse,
  HeatLaneResponse,
  HeatResponse,
  JudgeNoteRequest,
  JudgeNoteResponse,
  JudgeResponse,
  LiveLaneUpdateRequest,
  ScoreResponse,
  SubmitScoreRequest,
  WorkoutResponse,
} from '../types/api';
import { ApiError, type F2ApiClient } from './api';
import { kvGet, kvSet, outboxDelete, outboxGetAll, outboxPut } from './idb';
import { projectHeatTimer, type LocalFallbackTimer } from './timerEngine';
import type { LaneLiveCursor } from './workoutEngine';

export type OutboxKind = 'LIVE_UPDATE' | 'SUBMIT_SCORE' | 'JUDGE_NOTE';
export type OutboxItemStatus = 'pending' | 'conflict';

export interface LiveUpdateOutboxItem {
  key: string; // coalesced: live:<heatId>:<laneNumber>
  kind: 'LIVE_UPDATE';
  heatId: number;
  laneNumber: number;
  label: string;
  payload: LiveLaneUpdateRequest;
  revision?: number;
  createdAt: string;
  updatedAt: string;
  attempts: number;
  status: OutboxItemStatus;
  lastError: string | null;
  lastHttpStatus: number | null;
}

export interface SubmitScoreOutboxItem {
  key: string; // coalesced: score:<participantId>:<workoutBlockId>
  kind: 'SUBMIT_SCORE';
  heatId: number | null;
  laneNumber: number | null;
  participantName: string;
  workoutName: string;
  scoreLabel: string;
  summaryText: string;
  payload: SubmitScoreRequest;
  revision?: number;
  createdAt: string;
  updatedAt: string;
  attempts: number;
  status: OutboxItemStatus;
  lastError: string | null;
  lastHttpStatus: number | null;
}

export interface JudgeNoteOutboxItem {
  key: string; // unique: note:<timestamp>-<rand>
  kind: 'JUDGE_NOTE';
  label: string;
  payload: JudgeNoteRequest;
  revision?: number;
  createdAt: string;
  updatedAt: string;
  attempts: number;
  status: OutboxItemStatus;
  lastError: string | null;
  lastHttpStatus: number | null;
}

export type OutboxItem = LiveUpdateOutboxItem | SubmitScoreOutboxItem | JudgeNoteOutboxItem;

export interface CachedEventBundle {
  eventConfig: EventConfigResponse | null;
  arenas: ArenaResponse[];
  workouts: WorkoutResponse[];
  heats: HeatResponse[];
  judges: JudgeResponse[];
  judgeNotes: JudgeNoteResponse[];
  lastSyncedAt: string | null;
}

export interface LocalReceiptRecord {
  id: string;
  savedAt: string;
  synced: boolean;
  participantName: string;
  workoutName: string;
  scoreLabel: string;
  summaryText: string;
  payload: Omit<SubmitScoreRequest, 'athletePin'> & { hadAthletePin: boolean };
}

const CACHE_KEY_BUNDLE = 'cache:event-bundle';
const CACHE_KEY_RECEIPTS = 'cache:local-receipts';
const CACHE_KEY_FALLBACK_TIMERS = 'cache:local-fallback-timers';

let revisionSeq = 0;
function nextRevision(existing?: OutboxItem): number {
  const prev = typeof existing?.revision === 'number' ? existing.revision : 0;
  revisionSeq = Math.max(revisionSeq + 1, prev + 1, Date.now());
  return revisionSeq;
}

// Per-key serialization chain prevents out-of-order IDB overwrites during rapid taps or in-flight flush
const keyLocks = new Map<string, Promise<unknown>>();
function withOutboxKeyLock<T>(key: string, fn: () => Promise<T>): Promise<T> {
  const prev = keyLocks.get(key) ?? Promise.resolve();
  const next = prev.catch(() => {}).then(fn);
  const tracked = next.finally(() => {
    if (keyLocks.get(key) === tracked) {
      keyLocks.delete(key);
    }
  });
  keyLocks.set(key, tracked);
  return next;
}

let activeFlush: Promise<FlushResult> | null = null;
let activeFlushApi: object | null = null;

export interface SessionSingleFlight {
  run: (gen: number, fn: () => Promise<void>) => Promise<void>;
  reset: () => void;
}

/**
 * Coalesces concurrent calls within the same session generation into at most one active
 * execution + one trailing rerun, while immediately isolating a new session generation
 * so a stalled previous-session request can never swallow or block the new session (AUD4-2).
 */
export function createSessionSingleFlight(getCurrentGen: () => number): SessionSingleFlight {
  let activeRun: Promise<void> | null = null;
  let activeGen = -1;
  let pendingForGen = -1;

  const run = (gen: number, fn: () => Promise<void>): Promise<void> => {
    if (getCurrentGen() !== gen) return Promise.resolve();
    if (activeRun && activeGen === gen) {
      pendingForGen = gen;
      return activeRun;
    }
    activeGen = gen;
    pendingForGen = -1;
    const p = (async () => {
      do {
        pendingForGen = -1;
        await fn();
      } while (pendingForGen === gen && getCurrentGen() === gen);
    })().finally(() => {
      if (activeRun === p) {
        activeRun = null;
        activeGen = -1;
      }
    });
    activeRun = p;
    return p;
  };

  const reset = () => {
    activeRun = null;
    activeGen = -1;
    pendingForGen = -1;
  };

  return { run, reset };
}

export async function loadCachedBundle(): Promise<CachedEventBundle> {
  const bundle = await kvGet<CachedEventBundle>(CACHE_KEY_BUNDLE);
  if (bundle) return bundle;
  return {
    eventConfig: null,
    arenas: [],
    workouts: [],
    heats: [],
    judges: [],
    judgeNotes: [],
    lastSyncedAt: null,
  };
}

export async function saveCachedBundle(bundle: CachedEventBundle): Promise<void> {
  await withOutboxKeyLock(CACHE_KEY_BUNDLE, async () => {
    await kvSet(CACHE_KEY_BUNDLE, bundle);
  });
}

/**
 * Merges only fulfilled slices over the existing persisted IndexedDB bundle.
 * Serialized on CACHE_KEY_BUNDLE so concurrent STOMP heat persistence never overwrites it (AUD3-2).
 * Returns null without modifying IndexedDB when patch is empty (e.g. total refresh failure).
 */
export async function mergeAndSaveCachedBundle(
  patch: Partial<Omit<CachedEventBundle, 'lastSyncedAt'>>,
  syncedAt?: string
): Promise<CachedEventBundle | null> {
  const hasUpdates = (
    Object.values(patch) as unknown[]
  ).some((value) => value !== undefined);
  if (!hasUpdates) return null;

  return withOutboxKeyLock(CACHE_KEY_BUNDLE, async () => {
    const existing = await loadCachedBundle();
    const merged: CachedEventBundle = {
      eventConfig: patch.eventConfig !== undefined ? patch.eventConfig : existing.eventConfig,
      arenas: patch.arenas !== undefined ? patch.arenas : existing.arenas,
      workouts: patch.workouts !== undefined ? patch.workouts : existing.workouts,
      heats: patch.heats !== undefined ? patch.heats : existing.heats,
      judges: patch.judges !== undefined ? patch.judges : existing.judges,
      judgeNotes: patch.judgeNotes !== undefined ? patch.judgeNotes : existing.judgeNotes,
      lastSyncedAt: syncedAt ?? new Date().toISOString(),
    };
    await kvSet(CACHE_KEY_BUNDLE, merged);
    return merged;
  });
}

/**
 * Persists a single updated HeatResponse (e.g. from STOMP /topic/heats/{id} or api.getHeat)
 * into the cached offline event bundle while preserving authenticated lane judgeCodes (AUD3-2).
 */
export async function persistHeatInCachedBundle(
  heat: HeatResponse,
  judges: JudgeResponse[] = []
): Promise<void> {
  await withOutboxKeyLock(CACHE_KEY_BUNDLE, async () => {
    const existing = await loadCachedBundle();
    const prevHeat = existing.heats.find((h) => h.id === heat.id);
    const mergedHeat = mergeHeatPreservingJudgeCodes(
      prevHeat,
      heat,
      judges.length > 0 ? judges : existing.judges
    );
    const nextHeats = prevHeat
      ? existing.heats.map((h) => (h.id === heat.id ? mergedHeat : h))
      : [...existing.heats, mergedHeat];
    await kvSet(CACHE_KEY_BUNDLE, {
      ...existing,
      heats: nextHeats,
    });
  });
}

export async function loadLocalReceipts(): Promise<LocalReceiptRecord[]> {
  return (await kvGet<LocalReceiptRecord[]>(CACHE_KEY_RECEIPTS)) ?? [];
}

export async function loadLocalFallbackTimers(): Promise<Record<number, LocalFallbackTimer>> {
  const saved = await kvGet<Record<number, LocalFallbackTimer>>(CACHE_KEY_FALLBACK_TIMERS);
  return saved && typeof saved === 'object' ? saved : {};
}

export async function saveLocalFallbackTimers(
  timers: Record<number, LocalFallbackTimer>
): Promise<void> {
  await kvSet(CACHE_KEY_FALLBACK_TIMERS, timers);
}

/**
 * Returns true when a lane holds unsynced non-zero local fallback progress
 * while the server still reports a fresh/unmodified lane state (AUD-5).
 */
export function hasUnsyncedLocalFallbackProgress(
  local: LaneLiveCursor | undefined,
  serverLane: LaneLiveCursor
): boolean {
  if (!local) return false;
  const localHasWork =
    local.currentReps > 0 ||
    local.noRepCount > 0 ||
    local.currentWeight != null ||
    local.finishTimeSeconds != null ||
    local.lastTiebreakSeconds != null ||
    (local.liveStatus !== 'WAITING' && local.liveStatus !== 'ACTIVE');
  if (!localHasWork) return false;

  return (
    serverLane.currentReps === 0 &&
    serverLane.noRepCount === 0 &&
    serverLane.currentWeight == null &&
    serverLane.finishTimeSeconds == null &&
    serverLane.lastTiebreakSeconds == null &&
    (serverLane.liveStatus === 'WAITING' || serverLane.liveStatus === 'ACTIVE')
  );
}

/**
 * Returns true when an incoming server lane snapshot must not overwrite localCursors[key]:
 * - Active local fallback timer on a pre-start heat (SCHEDULED/WARMUP) or with unsynced local work
 * - Already COMPLETED server heat whose lane is still zeroed while local holds unsynced fallback work (AUD4-1)
 */
export function shouldPreserveLocalFallbackCursor(
  heatStatus: HeatResponse['timer']['status'],
  hadFallback: boolean,
  local: LaneLiveCursor | undefined,
  serverLane: LaneLiveCursor
): boolean {
  if (hadFallback) {
    if (heatStatus === 'SCHEDULED' || heatStatus === 'WARMUP') return true;
    if (hasUnsyncedLocalFallbackProgress(local, serverLane)) return true;
  }
  if (heatStatus === 'COMPLETED' && hasUnsyncedLocalFallbackProgress(local, serverLane)) {
    return true;
  }
  return false;
}

const TERMINAL_LANE_STATUSES = new Set<LaneLiveCursor['liveStatus']>([
  'FINISHED',
  'CAPPED',
  'DNS',
  'DNF',
]);

/**
 * Returns true when a persisted local laneDraft holds further progress than a cached
 * lane snapshot (e.g. online STOMP taps right before an offline reload where the debounced
 * event-bundle persistence had not flushed yet) (AUD3-2).
 */
export function isDraftAheadOfCachedLane(
  draft: LaneLiveCursor,
  baseline: LaneLiveCursor
): boolean {
  if (draft.currentBlockIndex !== baseline.currentBlockIndex) {
    return draft.currentBlockIndex > baseline.currentBlockIndex;
  }
  if (draft.currentReps > baseline.currentReps) return true;
  if (draft.currentRound > baseline.currentRound) return true;
  if (draft.noRepCount > baseline.noRepCount) return true;
  if (
    draft.currentWeight != null &&
    (baseline.currentWeight == null || draft.currentWeight > baseline.currentWeight)
  ) {
    return true;
  }
  if (draft.finishTimeSeconds != null && baseline.finishTimeSeconds == null) return true;
  if (draft.lastTiebreakSeconds != null && baseline.lastTiebreakSeconds == null) return true;
  if (
    TERMINAL_LANE_STATUSES.has(draft.liveStatus) &&
    !TERMINAL_LANE_STATUSES.has(baseline.liveStatus)
  ) {
    return true;
  }
  return false;
}

/**
 * Loads all lanes on a heat that have unsynced local fallback progress, falling back to
 * persisted IDB laneDraft:<heatId>:<laneNumber> when React state hasn't hydrated yet (AUD2-1).
 */
export async function loadFallbackPromotionCandidates(
  heat: HeatResponse,
  memoryCursors: Record<string, LaneLiveCursor>
): Promise<Array<{ key: string; lane: HeatLaneResponse; cursor: LaneLiveCursor }>> {
  const results = await Promise.all(
    heat.lanes.map(async (lane) => {
      const key = `${heat.id}:${lane.laneNumber}`;
      const cursor = memoryCursors[key] ?? (await kvGet<LaneLiveCursor>(`laneDraft:${key}`)) ?? undefined;
      if (cursor && hasUnsyncedLocalFallbackProgress(cursor, lane)) {
        return { key, lane, cursor };
      }
      return null;
    })
  );
  return results.filter(
    (entry): entry is { key: string; lane: HeatLaneResponse; cursor: LaneLiveCursor } => entry !== null
  );
}

/**
 * Backend LiveJudgingService rejects FINISHED / finishTimeSeconds with HTTP 400 while
 * heat countdown is still active (elapsedMs < 0). Detects when promotion must wait for Go (AUD2-1).
 */
export function isCountdownBlockingFinish(
  timer: HeatResponse['timer'],
  nowMs: number,
  clockOffsetMs: number,
  cursors: LaneLiveCursor[]
): { blocked: boolean; retryDelayMs: number } {
  const hasFinish = cursors.some(
    (c) => c.liveStatus === 'FINISHED' || c.finishTimeSeconds != null
  );
  if (!hasFinish) return { blocked: false, retryDelayMs: 0 };
  const projected = projectHeatTimer(timer, nowMs, clockOffsetMs);
  if (
    (timer.status === 'COUNTDOWN' || timer.status === 'PAUSED') &&
    projected.isCountdown
  ) {
    return {
      blocked: true,
      retryDelayMs: Math.max(300, Math.abs(projected.elapsedMs) + 350),
    };
  }
  return { blocked: false, retryDelayMs: 0 };
}

/**
 * Preserves authenticated lane.judgeCode values across public STOMP /topic/heats/{id} broadcasts
 * where HeatService.redactJudgeCodes() nulls out judgeCode (AUD-6).
 */
export function mergeHeatPreservingJudgeCodes(
  prevHeat: HeatResponse | undefined,
  incoming: HeatResponse,
  judges: JudgeResponse[]
): HeatResponse {
  let changed = false;
  const lanes = incoming.lanes.map((lane) => {
    if (lane.judgeCode != null || lane.judgeId == null) return lane;
    const prevLane = prevHeat?.lanes.find((p) => p.laneNumber === lane.laneNumber);
    if (prevLane && prevLane.judgeId === lane.judgeId && prevLane.judgeCode) {
      changed = true;
      return { ...lane, judgeCode: prevLane.judgeCode };
    }
    const judge = judges.find((j) => j.id === lane.judgeId);
    if (judge?.code) {
      changed = true;
      return { ...lane, judgeCode: judge.code };
    }
    return lane;
  });
  return changed ? { ...incoming, lanes } : incoming;
}

export async function recordLocalReceipt(
  receipt: Omit<LocalReceiptRecord, 'id' | 'savedAt'>
): Promise<LocalReceiptRecord[]> {
  return withOutboxKeyLock(CACHE_KEY_RECEIPTS, async () => {
    const existing = await loadLocalReceipts();
    const id = `${receipt.payload.participantId}:${receipt.payload.workoutBlockId}`;
    const next: LocalReceiptRecord = {
      ...receipt,
      id,
      savedAt: new Date().toISOString(),
    };
    const filtered = existing.filter((r) => r.id !== id);
    const updated = [next, ...filtered].slice(0, 200);
    await kvSet(CACHE_KEY_RECEIPTS, updated);
    return updated;
  });
}

/**
 * Coalesces live updates per (heatId, laneNumber) using absolute state snapshot
 * so retries after offline periods are 100% idempotent and never duplicate reps.
 */
export async function enqueueLiveUpdate(
  heatId: number,
  laneNumber: number,
  label: string,
  payload: LiveLaneUpdateRequest
): Promise<LiveUpdateOutboxItem> {
  const key = `live:${heatId}:${laneNumber}`;
  return withOutboxKeyLock(key, async () => {
    const now = new Date().toISOString();
    const existing = (await outboxGetAll<OutboxItem>()).find((i) => i.key === key);
    const item: LiveUpdateOutboxItem = {
      key,
      kind: 'LIVE_UPDATE',
      heatId,
      laneNumber,
      label,
      payload,
      revision: nextRevision(existing),
      createdAt: existing?.createdAt ?? now,
      updatedAt: now,
      attempts: 0,
      status: 'pending',
      lastError: null,
      lastHttpStatus: null,
    };
    await outboxPut(item);
    return item;
  });
}

export async function enqueueScoreSubmission(args: {
  heatId: number | null;
  laneNumber: number | null;
  participantName: string;
  workoutName: string;
  scoreLabel: string;
  summaryText: string;
  payload: SubmitScoreRequest;
}): Promise<SubmitScoreOutboxItem> {
  const key = `score:${args.payload.participantId}:${args.payload.workoutBlockId}`;
  return withOutboxKeyLock(key, async () => {
    const now = new Date().toISOString();
    const existing = (await outboxGetAll<OutboxItem>()).find((i) => i.key === key);
    const item: SubmitScoreOutboxItem = {
      key,
      kind: 'SUBMIT_SCORE',
      heatId: args.heatId,
      laneNumber: args.laneNumber,
      participantName: args.participantName,
      workoutName: args.workoutName,
      scoreLabel: args.scoreLabel,
      summaryText: args.summaryText,
      payload: args.payload,
      revision: nextRevision(existing),
      createdAt: existing?.createdAt ?? now,
      updatedAt: now,
      attempts: 0,
      status: 'pending',
      lastError: null,
      lastHttpStatus: null,
    };
    await outboxPut(item);

    const { athletePin, ...safePayload } = args.payload;
    await recordLocalReceipt({
      synced: false,
      participantName: args.participantName,
      workoutName: args.workoutName,
      scoreLabel: args.scoreLabel,
      summaryText: args.summaryText,
      payload: { ...safePayload, hadAthletePin: Boolean(athletePin && athletePin.trim()) },
    });

    return item;
  });
}

export async function enqueueJudgeNote(label: string, payload: JudgeNoteRequest): Promise<JudgeNoteOutboxItem> {
  const now = new Date().toISOString();
  const key = `note:${Date.now()}-${Math.random().toString(36).slice(2, 8)}`;
  return withOutboxKeyLock(key, async () => {
    const item: JudgeNoteOutboxItem = {
      key,
      kind: 'JUDGE_NOTE',
      label,
      payload,
      revision: nextRevision(),
      createdAt: now,
      updatedAt: now,
      attempts: 0,
      status: 'pending',
      lastError: null,
      lastHttpStatus: null,
    };
    await outboxPut(item);
    return item;
  });
}

export async function listOutbox(): Promise<OutboxItem[]> {
  const all = await outboxGetAll<OutboxItem>();
  return all.sort((a, b) => a.createdAt.localeCompare(b.createdAt));
}

export async function removeOutboxItem(key: string): Promise<void> {
  await withOutboxKeyLock(key, async () => {
    await outboxDelete(key);
  });
}

export async function updateQueuedScorePinAndRetry(key: string, newPin: string | null): Promise<void> {
  await withOutboxKeyLock(key, async () => {
    const all = await outboxGetAll<OutboxItem>();
    const item = all.find((i) => i.key === key);
    if (!item || item.kind !== 'SUBMIT_SCORE') return;
    await outboxPut<SubmitScoreOutboxItem>({
      ...item,
      payload: {
        ...item.payload,
        athletePin: newPin && newPin.trim() ? newPin.trim() : undefined,
      },
      revision: nextRevision(item),
      status: 'pending',
      lastError: null,
      lastHttpStatus: null,
      updatedAt: new Date().toISOString(),
    });
  });
}

export async function markOutboxItemPending(key: string): Promise<void> {
  await withOutboxKeyLock(key, async () => {
    const all = await outboxGetAll<OutboxItem>();
    const item = all.find((i) => i.key === key);
    if (!item) return;
    await outboxPut({
      ...item,
      revision: nextRevision(item),
      status: 'pending',
      lastError: null,
      lastHttpStatus: null,
      updatedAt: new Date().toISOString(),
    });
  });
}

export interface FlushResult {
  syncedCount: number;
  remainingCount: number;
  conflictCount: number;
  authRequired: boolean;
  updatedHeats: HeatResponse[];
  submittedScores: ScoreResponse[];
  postedNotes: JudgeNoteResponse[];
}

/**
 * Drains pending outbox items sequentially.
 * - 2xx: removes from outbox (and clears any queued athlete PIN from IDB).
 * - Network error / 5xx: stops flush early and keeps items pending for next reconnect.
 * - 400 / 403 / 404 / 409: isolates item as 'conflict' with server reason so other items still sync.
 */
export function flushOutbox(
  api: Pick<F2ApiClient, 'updateLaneLive' | 'submitScore' | 'postJudgeNote'>,
  options?: { isStale?: () => boolean }
): Promise<FlushResult> {
  if (activeFlush && activeFlushApi === api) {
    return activeFlush;
  }
  const run = flushOutboxInternal(api, options).finally(() => {
    if (activeFlush === run) {
      activeFlush = null;
      activeFlushApi = null;
    }
  });
  activeFlush = run;
  activeFlushApi = api;
  return run;
}

async function flushOutboxInternal(
  api: Pick<F2ApiClient, 'updateLaneLive' | 'submitScore' | 'postJudgeNote'>,
  options?: { isStale?: () => boolean }
): Promise<FlushResult> {
  const items = await listOutbox();
  const updatedHeats: HeatResponse[] = [];
  const submittedScores: ScoreResponse[] = [];
  const postedNotes: JudgeNoteResponse[] = [];
  let syncedCount = 0;
  let authRequired = false;

  // Sync live updates first, then official scores, then judge notes
  const orderWeight = (kind: OutboxKind) => (kind === 'LIVE_UPDATE' ? 0 : kind === 'SUBMIT_SCORE' ? 1 : 2);
  const sorted = [...items].sort((a, b) => orderWeight(a.kind) - orderWeight(b.kind) || a.createdAt.localeCompare(b.createdAt));

  for (const item of sorted) {
    if (options?.isStale?.()) break;
    if (item.status === 'conflict') continue;
    const expectedRev = item.revision;

    try {
      let submittedScore: ScoreResponse | null = null;
      if (item.kind === 'LIVE_UPDATE') {
        const heat = await api.updateLaneLive(item.heatId, item.laneNumber, item.payload);
        if (options?.isStale?.()) break;
        updatedHeats.push(heat);
      } else if (item.kind === 'SUBMIT_SCORE') {
        const score = await api.submitScore(item.payload);
        if (options?.isStale?.()) break;
        submittedScores.push(score);
        submittedScore = score;
      } else {
        const note = await api.postJudgeNote(item.payload);
        if (options?.isStale?.()) break;
        postedNotes.push(note);
      }
      // Only remove (and mark receipt synced) if no newer snapshot superseded this key while HTTP was in flight (AUD-4, AUD2-9)
      let wasCurrent = false;
      await withOutboxKeyLock(item.key, async () => {
        const current = (await outboxGetAll<OutboxItem>()).find((i) => i.key === item.key);
        if (current && current.revision === expectedRev) {
          wasCurrent = true;
          await outboxDelete(item.key);
        }
      });
      if (wasCurrent && item.kind === 'SUBMIT_SCORE' && submittedScore) {
        const { athletePin, ...safePayload } = item.payload;
        await recordLocalReceipt({
          synced: true,
          participantName: item.participantName,
          workoutName: item.workoutName,
          scoreLabel: item.scoreLabel,
          summaryText: submittedScore.formattedDisplay || item.summaryText,
          payload: { ...safePayload, hadAthletePin: Boolean(athletePin && athletePin.trim()) },
        });
      }
      syncedCount++;
    } catch (err) {
      if (options?.isStale?.()) break;
      if (err instanceof ApiError) {
        if (err.status === 401) {
          authRequired = true;
          await withOutboxKeyLock(item.key, async () => {
            const current = (await outboxGetAll<OutboxItem>()).find((i) => i.key === item.key);
            if (!current || current.revision !== expectedRev) return;
            await outboxPut({
              ...current,
              status: 'pending',
              lastError: err.message,
              lastHttpStatus: 401,
              updatedAt: new Date().toISOString(),
            });
          });
          // Auth paused: stop cycle without marking items as permanent conflicts (AUD-12)
          break;
        }
        if (err.isNetworkError || err.status >= 500 || err.status === 429) {
          await withOutboxKeyLock(item.key, async () => {
            const current = (await outboxGetAll<OutboxItem>()).find((i) => i.key === item.key);
            if (!current || current.revision !== expectedRev) return;
            await outboxPut({
              ...current,
              attempts: current.attempts + 1,
              lastError: err.message,
              lastHttpStatus: err.status || null,
              updatedAt: new Date().toISOString(),
            });
          });
          // Network/server unreachable: stop trying remaining items this cycle
          break;
        }
        // Client/business conflict (e.g., 403 wrong athlete PIN, 409 locked score or heat not active)
        await withOutboxKeyLock(item.key, async () => {
          const current = (await outboxGetAll<OutboxItem>()).find((i) => i.key === item.key);
          if (!current || current.revision !== expectedRev) return;
          await outboxPut({
            ...current,
            attempts: current.attempts + 1,
            status: 'conflict',
            lastError: err.message,
            lastHttpStatus: err.status,
            updatedAt: new Date().toISOString(),
          });
        });
      } else {
        break;
      }
    }
  }

  const remaining = await listOutbox();
  return {
    syncedCount,
    remainingCount: remaining.length,
    conflictCount: remaining.filter((i) => i.status === 'conflict').length,
    authRequired,
    updatedHeats,
    submittedScores,
    postedNotes,
  };
}

/**
 * Builds an emergency JSON backup containing all local receipts and queued items
 * with athlete PINs explicitly redacted.
 */
export async function buildBackupExportJson(): Promise<string> {
  const [outbox, receipts] = await Promise.all([listOutbox(), loadLocalReceipts()]);
  const sanitizedOutbox = outbox.map((item) => {
    if (item.kind === 'SUBMIT_SCORE') {
      const { athletePin, ...rest } = item.payload;
      return {
        ...item,
        payload: { ...rest, athletePinRedacted: Boolean(athletePin) },
      };
    }
    return item;
  });

  return JSON.stringify(
    {
      exportedAt: new Date().toISOString(),
      app: 'F2LiveScoring Judge Terminal',
      pendingOutbox: sanitizedOutbox,
      localReceipts: receipts,
    },
    null,
    2
  );
}
