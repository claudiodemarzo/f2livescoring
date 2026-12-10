import { beforeEach, describe, expect, it, vi } from 'vitest';
import { ApiError } from './api';
import { clearMemoryForTests, kvSet } from './idb';
import {
  buildBackupExportJson,
  createSessionSingleFlight,
  enqueueJudgeNote,
  enqueueLiveUpdate,
  enqueueScoreSubmission,
  flushOutbox,
  hasUnsyncedLocalFallbackProgress,
  isCountdownBlockingFinish,
  isDraftAheadOfCachedLane,
  listOutbox,
  loadCachedBundle,
  loadFallbackPromotionCandidates,
  loadLocalFallbackTimers,
  loadLocalReceipts,
  mergeAndSaveCachedBundle,
  mergeHeatPreservingJudgeCodes,
  persistHeatInCachedBundle,
  saveCachedBundle,
  saveLocalFallbackTimers,
  shouldPreserveLocalFallbackCursor,
  updateQueuedScorePinAndRetry,
} from './syncEngine';

describe('syncEngine', () => {
  beforeEach(async () => {
    await clearMemoryForTests();
  });

  it('coalesces multiple offline live updates per lane into a single absolute snapshot', async () => {
    await enqueueLiveUpdate(5, 2, 'Heat 1 · Lane 2', { currentReps: 10, noRepCount: 0, liveStatus: 'ACTIVE' });
    await enqueueLiveUpdate(5, 2, 'Heat 1 · Lane 2', { currentReps: 15, noRepCount: 1, liveStatus: 'ACTIVE' });
    await enqueueLiveUpdate(5, 2, 'Heat 1 · Lane 2', { currentReps: 22, noRepCount: 1, liveStatus: 'FINISHED', finishTimeSeconds: 142.5 });

    const queue = await listOutbox();
    expect(queue).toHaveLength(1);
    expect(queue[0].kind).toBe('LIVE_UPDATE');
    if (queue[0].kind === 'LIVE_UPDATE') {
      expect(queue[0].payload.currentReps).toBe(22);
      expect(queue[0].payload.finishTimeSeconds).toBe(142.5);
    }
  });

  it('isolates 403 wrong PIN conflicts without blocking other items and redacts PIN in JSON backup', async () => {
    await enqueueLiveUpdate(5, 1, 'Heat 1 · Lane 1', { currentReps: 50, liveStatus: 'ACTIVE' });
    await enqueueScoreSubmission({
      heatId: 5,
      laneNumber: 1,
      participantName: 'Mario Rossi',
      workoutName: 'Event 1',
      scoreLabel: '1A',
      summaryText: '04:12',
      payload: {
        participantId: 101,
        workoutBlockId: 201,
        outcome: 'COMPLETED',
        timeSeconds: 252,
        athletePin: '9999',
      },
    });

    // Export backup must never expose the raw athlete PIN
    const backup = await buildBackupExportJson();
    expect(backup).not.toContain('9999');
    expect(backup).toContain('"athletePinRedacted": true');

    const mockApi = {
      updateLaneLive: vi.fn().mockResolvedValue({ id: 5, lanes: [] }),
      submitScore: vi.fn().mockRejectedValue(new ApiError('Invalid athlete confirmation PIN', 403, false)),
      postJudgeNote: vi.fn(),
    };

    const res = await flushOutbox(mockApi);
    expect(res.syncedCount).toBe(1); // live update succeeded
    expect(res.conflictCount).toBe(1); // score isolated as conflict

    const after = await listOutbox();
    expect(after).toHaveLength(1);
    expect(after[0].status).toBe('conflict');
    expect(after[0].lastHttpStatus).toBe(403);

    // Fix PIN and retry
    await updateQueuedScorePinAndRetry(after[0].key, '1234');
    mockApi.submitScore.mockResolvedValueOnce({ id: 99, formattedDisplay: '04:12' });
    const res2 = await flushOutbox(mockApi);
    expect(res2.syncedCount).toBe(1);
    expect(res2.remainingCount).toBe(0);
  });

  it('halts flush on network error and preserves pending items', async () => {
    await enqueueLiveUpdate(1, 1, 'H1 L1', { currentReps: 3 });
    const mockApi = {
      updateLaneLive: vi.fn().mockRejectedValue(new ApiError('Failed to fetch', 0, true)),
      submitScore: vi.fn(),
      postJudgeNote: vi.fn(),
    };

    const res = await flushOutbox(mockApi);
    expect(res.syncedCount).toBe(0);
    expect(res.remainingCount).toBe(1);
    expect(res.conflictCount).toBe(0);
  });

  it('preserves existing cached event bundle when refresh fails or partially succeeds (AUD-1)', async () => {
    const initialSyncedAt = '2026-12-09T09:00:00.000Z';
    await saveCachedBundle({
      eventConfig: { id: 1, name: 'Milano Throwdown' } as never,
      arenas: [{ id: 10, name: 'Main Arena', laneCount: 8, description: null, active: true }],
      workouts: [{ id: 20, name: 'Event 1' } as never],
      heats: [{ id: 30, heatNumber: 1 } as never],
      judges: [{ id: 40, code: 'J01' } as never],
      judgeNotes: [],
      lastSyncedAt: initialSyncedAt,
    });

    // Empty patch (all 6 API calls failed): must NOT wipe cache or bump lastSyncedAt
    const noop = await mergeAndSaveCachedBundle({}, '2026-12-09T10:00:00.000Z');
    expect(noop).toBeNull();
    const afterFailure = await loadCachedBundle();
    expect(afterFailure.heats).toHaveLength(1);
    expect(afterFailure.workouts).toHaveLength(1);
    expect(afterFailure.lastSyncedAt).toBe(initialSyncedAt);

    // Partial patch (only heats succeeded): merges over IDB without wiping arenas/workouts
    const updatedSyncedAt = '2026-12-09T10:05:00.000Z';
    const merged = await mergeAndSaveCachedBundle(
      { heats: [{ id: 30, heatNumber: 1 } as never, { id: 31, heatNumber: 2 } as never] },
      updatedSyncedAt
    );
    expect(merged?.heats).toHaveLength(2);
    expect(merged?.arenas).toHaveLength(1);
    expect(merged?.workouts).toHaveLength(1);
    expect(merged?.eventConfig?.name).toBe('Milano Throwdown');
    expect(merged?.lastSyncedAt).toBe(updatedSyncedAt);
  });

  it('serializes concurrent flushOutbox calls to prevent duplicate judge notes and 409 score collisions (AUD-4)', async () => {
    await enqueueJudgeNote('Note 1', { message: 'Check barbell', pinned: false });

    let releaseNote!: () => void;
    const noteGate = new Promise<void>((r) => {
      releaseNote = r;
    });
    const postJudgeNote = vi.fn().mockImplementation(async () => {
      await noteGate;
      return { id: 1, message: 'Check barbell', pinned: false, authorName: 'J01', createdAt: '2026-12-09T10:00:00Z' };
    });

    const mockApi = {
      updateLaneLive: vi.fn(),
      submitScore: vi.fn(),
      postJudgeNote,
    };

    const p1 = flushOutbox(mockApi);
    const p2 = flushOutbox(mockApi);
    releaseNote();
    const [r1, r2] = await Promise.all([p1, p2]);

    expect(postJudgeNote).toHaveBeenCalledTimes(1);
    expect(r1.syncedCount).toBe(1);
    expect(r2.syncedCount).toBe(1);
    expect(await listOutbox()).toHaveLength(0);
  });

  it('preserves newer snapshots enqueued while an earlier flush HTTP call is in flight (AUD-4)', async () => {
    await enqueueLiveUpdate(5, 1, 'H1 L1', { currentReps: 50, liveStatus: 'ACTIVE' });

    let resolveFirst!: (val: unknown) => void;
    let rejectSecond!: (err: unknown) => void;
    const mockApi = {
      updateLaneLive: vi
        .fn()
        .mockImplementationOnce(
          () =>
            new Promise((r) => {
              resolveFirst = r;
            })
        )
        .mockImplementationOnce(
          () =>
            new Promise((_r, rej) => {
              rejectSecond = rej;
            })
        ),
      submitScore: vi.fn(),
      postJudgeNote: vi.fn(),
    };

    // Start flush for reps=50; while in flight, enqueue newer reps=55
    const flush1 = flushOutbox(mockApi);
    await Promise.resolve();
    await enqueueLiveUpdate(5, 1, 'H1 L1', { currentReps: 55, liveStatus: 'ACTIVE' });
    resolveFirst({ id: 5, lanes: [] });
    await flush1;

    // 2xx for stale 50 must NOT delete newer 55
    const afterSuccess = await listOutbox();
    expect(afterSuccess).toHaveLength(1);
    if (afterSuccess[0].kind === 'LIVE_UPDATE') {
      expect(afterSuccess[0].payload.currentReps).toBe(55);
    }

    // Start flush for reps=55; while in flight, enqueue newer reps=60, then fail 55 with 409
    const flush2 = flushOutbox(mockApi);
    await Promise.resolve();
    await enqueueLiveUpdate(5, 1, 'H1 L1', { currentReps: 60, liveStatus: 'ACTIVE' });
    rejectSecond(new ApiError('Conflict', 409, false));
    await flush2;

    // Error on stale 55 must NOT overwrite or conflict newer 60
    const afterError = await listOutbox();
    expect(afterError).toHaveLength(1);
    expect(afterError[0].status).toBe('pending');
    if (afterError[0].kind === 'LIVE_UPDATE') {
      expect(afterError[0].payload.currentReps).toBe(60);
    }
  });

  it('persists local fallback timers and detects unsynced fallback progress against fresh server lane (AUD-5)', async () => {
    await saveLocalFallbackTimers({
      7: { heatId: 7, startedAtMs: 1_700_000_000_000, stoppedAtMs: null },
    });
    const loaded = await loadLocalFallbackTimers();
    expect(loaded[7]?.startedAtMs).toBe(1_700_000_000_000);

    const serverFreshLane = {
      id: 1,
      laneNumber: 1,
      participantId: 10,
      participantName: 'Athlete A',
      bibNumber: 1,
      boxClub: null,
      country: null,
      judgeId: null,
      judgeName: null,
      judgeCode: null,
      liveStatus: 'ACTIVE' as const,
      currentBlockIndex: 0,
      currentRound: 1,
      currentMovementIndex: 0,
      currentReps: 0,
      noRepCount: 0,
      currentWeight: null,
      lastTiebreakSeconds: null,
      finishTimeSeconds: null,
      liveRank: null,
      lastUpdatedAt: null,
    };

    expect(
      hasUnsyncedLocalFallbackProgress(
        {
          liveStatus: 'FINISHED',
          currentBlockIndex: 0,
          currentRound: 3,
          currentMovementIndex: 0,
          currentReps: 60,
          noRepCount: 0,
          currentWeight: null,
          lastTiebreakSeconds: null,
          finishTimeSeconds: 210.4,
        },
        serverFreshLane
      )
    ).toBe(true);

    // Zero local progress should NOT block server sync
    expect(
      hasUnsyncedLocalFallbackProgress(
        {
          liveStatus: 'ACTIVE',
          currentBlockIndex: 0,
          currentRound: 1,
          currentMovementIndex: 0,
          currentReps: 0,
          noRepCount: 0,
          currentWeight: null,
          lastTiebreakSeconds: null,
          finishTimeSeconds: null,
        },
        serverFreshLane
      )
    ).toBe(false);

    // Server already ahead (non-zero reps) should NOT be treated as fresh
    expect(
      hasUnsyncedLocalFallbackProgress(
        {
          liveStatus: 'ACTIVE',
          currentBlockIndex: 0,
          currentRound: 1,
          currentMovementIndex: 0,
          currentReps: 10,
          noRepCount: 0,
          currentWeight: null,
          lastTiebreakSeconds: null,
          finishTimeSeconds: null,
        },
        { ...serverFreshLane, currentReps: 25 }
      )
    ).toBe(false);
  });

  it('preserves lane judgeCode when STOMP broadcasts redact judgeCode to null (AUD-6)', () => {
    const laneBase = {
      id: 1,
      laneNumber: 1,
      participantId: 10,
      participantName: 'Athlete A',
      bibNumber: 1,
      boxClub: null,
      country: null,
      judgeId: 7,
      judgeName: 'Alex',
      judgeCode: 'J01' as string | null,
      liveStatus: 'ACTIVE' as const,
      currentBlockIndex: 0,
      currentRound: 1,
      currentMovementIndex: 0,
      currentReps: 5,
      noRepCount: 0,
      currentWeight: null,
      lastTiebreakSeconds: null,
      finishTimeSeconds: null,
      liveRank: null,
      lastUpdatedAt: null,
    };
    const prevHeat = {
      id: 1,
      lanes: [laneBase],
    } as never;
    const redactedIncoming = {
      id: 1,
      lanes: [
        { ...laneBase, judgeCode: null, currentReps: 12 },
        { ...laneBase, id: 2, laneNumber: 2, judgeId: 8, judgeName: 'Sam', judgeCode: null },
      ],
    } as never;
    const judges = [
      { id: 8, name: 'Sam', surname: 'Judge', fullName: 'Sam Judge', code: 'J02', headJudge: false, active: true },
    ];

    const merged = mergeHeatPreservingJudgeCodes(prevHeat, redactedIncoming, judges);
    expect(merged.lanes[0].judgeCode).toBe('J01');
    expect(merged.lanes[0].currentReps).toBe(12);
    expect(merged.lanes[1].judgeCode).toBe('J02');
  });

  it('pauses outbox on HTTP 401 without poison-pilling items into conflicts (AUD-12)', async () => {
    await enqueueScoreSubmission({
      heatId: 1,
      laneNumber: 1,
      participantName: 'Athlete 1',
      workoutName: 'E1',
      scoreLabel: '1A',
      summaryText: '04:00',
      payload: { participantId: 1, workoutBlockId: 10, outcome: 'COMPLETED', timeSeconds: 240 },
    });
    await enqueueScoreSubmission({
      heatId: 1,
      laneNumber: 2,
      participantName: 'Athlete 2',
      workoutName: 'E1',
      scoreLabel: '1A',
      summaryText: '04:10',
      payload: { participantId: 2, workoutBlockId: 10, outcome: 'COMPLETED', timeSeconds: 250 },
    });

    const mockApi = {
      updateLaneLive: vi.fn(),
      submitScore: vi.fn().mockRejectedValue(new ApiError('Unauthorized', 401, false)),
      postJudgeNote: vi.fn(),
    };

    const paused = await flushOutbox(mockApi);
    expect(paused.authRequired).toBe(true);
    expect(paused.conflictCount).toBe(0);
    expect(paused.remainingCount).toBe(2);
    expect(mockApi.submitScore).toHaveBeenCalledTimes(1); // stopped immediately on first 401

    const queued = await listOutbox();
    expect(queued.every((i) => i.status === 'pending')).toBe(true);

    // After re-auth with a valid key, all pending items auto-sync cleanly
    mockApi.submitScore.mockResolvedValue({ id: 1, formattedDisplay: '04:00' });
    const synced = await flushOutbox(mockApi);
    expect(synced.authRequired).toBe(false);
    expect(synced.syncedCount).toBe(2);
    expect(synced.remainingCount).toBe(0);
  });

  it('recovers fallback drafts from IDB after reload and defers FINISHED promotion during active COUNTDOWN (AUD2-1)', async () => {
    await kvSet('laneDraft:1:1', {
      liveStatus: 'FINISHED',
      currentBlockIndex: 0,
      currentRound: 2,
      currentMovementIndex: 0,
      currentReps: 50,
      noRepCount: 0,
      currentWeight: null,
      lastTiebreakSeconds: null,
      finishTimeSeconds: 185.2,
    });

    const startMs = Date.parse('2026-12-09T10:00:00.000Z');
    const heat = {
      id: 1,
      heatNumber: 1,
      timer: {
        status: 'COUNTDOWN' as const,
        countdownSeconds: 10,
        timerStartedAt: new Date(startMs).toISOString(),
        timerPausedAt: null,
        accumulatedPausedMillis: 0,
        timerStoppedAt: null,
        elapsedMillis: -5000,
        serverTime: new Date(startMs + 5000).toISOString(),
      },
      lanes: [
        {
          id: 11,
          laneNumber: 1,
          participantId: 101,
          participantName: 'Athlete A',
          bibNumber: 1,
          boxClub: null,
          country: null,
          judgeId: null,
          judgeName: null,
          judgeCode: null,
          liveStatus: 'ACTIVE' as const,
          currentBlockIndex: 0,
          currentRound: 1,
          currentMovementIndex: 0,
          currentReps: 0,
          noRepCount: 0,
          currentWeight: null,
          lastTiebreakSeconds: null,
          finishTimeSeconds: null,
          liveRank: null,
          lastUpdatedAt: null,
        },
      ],
    } as never;

    // Memory cursors empty (simulates reload onto /heats before lane view opens) -> recovers from IDB
    const candidates = await loadFallbackPromotionCandidates(heat, {});
    expect(candidates).toHaveLength(1);
    expect(candidates[0].cursor.currentReps).toBe(50);
    expect(candidates[0].cursor.liveStatus).toBe('FINISHED');

    // During COUNTDOWN (5s remaining), FINISHED promotion must defer so server won't return HTTP 400
    const duringCountdown = isCountdownBlockingFinish(
      (heat as { timer: never }).timer,
      startMs + 5000,
      0,
      candidates.map((c) => c.cursor)
    );
    expect(duringCountdown.blocked).toBe(true);
    expect(duringCountdown.retryDelayMs).toBeGreaterThanOrEqual(5000);

    // Once countdown hits 0 (elapsedMs >= 0), promotion proceeds cleanly
    const afterGo = isCountdownBlockingFinish(
      (heat as { timer: never }).timer,
      startMs + 10_500,
      0,
      candidates.map((c) => c.cursor)
    );
    expect(afterGo.blocked).toBe(false);

    // PAUSED while still in countdown also stays blocked (AUD3-1)
    const pausedInCountdown = isCountdownBlockingFinish(
      {
        ...(heat as { timer: Record<string, unknown> }).timer,
        status: 'PAUSED',
        timerPausedAt: new Date(startMs + 5000).toISOString(),
      } as never,
      startMs + 25_000,
      0,
      candidates.map((c) => c.cursor)
    );
    expect(pausedInCountdown.blocked).toBe(true);
  });

  it('does not overwrite local receipt as SYNCED if a newer score superseded the in-flight flush (AUD2-9)', async () => {
    await enqueueScoreSubmission({
      heatId: 1,
      laneNumber: 1,
      participantName: 'Athlete A',
      workoutName: 'E1',
      scoreLabel: '1A',
      summaryText: '05:00',
      payload: { participantId: 10, workoutBlockId: 20, outcome: 'COMPLETED', timeSeconds: 300 },
    });

    let resolveSubmit!: (val: unknown) => void;
    const mockApi = {
      updateLaneLive: vi.fn(),
      submitScore: vi.fn().mockImplementationOnce(
        () =>
          new Promise((r) => {
            resolveSubmit = r;
          })
      ),
      postJudgeNote: vi.fn(),
    };

    const flushing = flushOutbox(mockApi);
    await Promise.resolve();

    // Judge submits a corrected newer score (04:30) while 05:00 is still in flight
    await enqueueScoreSubmission({
      heatId: 1,
      laneNumber: 1,
      participantName: 'Athlete A',
      workoutName: 'E1',
      scoreLabel: '1A',
      summaryText: '04:30',
      payload: { participantId: 10, workoutBlockId: 20, outcome: 'COMPLETED', timeSeconds: 270 },
    });

    resolveSubmit({ id: 1, formattedDisplay: '05:00' });
    await flushing;

    // Receipt must STILL reflect the newer unsynced 04:30 score (synced: false), not stale 05:00!
    const receipts = await loadLocalReceipts();
    expect(receipts).toHaveLength(1);
    expect(receipts[0].summaryText).toBe('04:30');
    expect(receipts[0].synced).toBe(false);
  });

  it('persists STOMP heat updates into cached bundle preserving judgeCodes and detects ahead offline drafts (AUD3-2)', async () => {
    await saveCachedBundle({
      eventConfig: null,
      arenas: [{ id: 1, name: 'Arena 1', laneCount: 4 } as never],
      workouts: [],
      heats: [
        {
          id: 1,
          workoutId: 10,
          eventNumber: 1,
          workoutName: 'W1',
          divisionId: 1,
          divisionName: 'RX',
          arenaId: 1,
          arenaName: 'Arena 1',
          heatNumber: 1,
          name: 'Heat 1',
          scheduledStartTime: null,
          durationMinutes: 10,
          timer: {
            status: 'SCHEDULED',
            countdownSeconds: 10,
            timerStartedAt: null,
            timerPausedAt: null,
            accumulatedPausedMillis: 0,
            timerStoppedAt: null,
            elapsedMillis: 0,
            serverTime: '2026-01-01T10:00:00Z',
          },
          lanes: [
            {
              id: 101,
              laneNumber: 1,
              participantId: 1,
              participantName: 'Athlete A',
              bibNumber: 1,
              boxClub: null,
              country: null,
              judgeId: 7,
              judgeName: 'Judge 7',
              judgeCode: 'J-007',
              liveStatus: 'WAITING',
              currentBlockIndex: 0,
              currentRound: 1,
              currentMovementIndex: 0,
              currentReps: 0,
              noRepCount: 0,
              currentWeight: null,
              lastTiebreakSeconds: null,
              finishTimeSeconds: null,
              liveRank: null,
              lastUpdatedAt: null,
            },
          ],
        } as never,
      ],
      judges: [],
      judgeNotes: [],
      lastSyncedAt: '2026-01-01T10:00:00Z',
    });

    // Public STOMP broadcast arrives with RUNNING status & 25 reps, with judgeCode redacted
    await persistHeatInCachedBundle({
      id: 1,
      workoutId: 10,
      eventNumber: 1,
      workoutName: 'W1',
      divisionId: 1,
      divisionName: 'RX',
      arenaId: 1,
      arenaName: 'Arena 1',
      heatNumber: 1,
      name: 'Heat 1',
      scheduledStartTime: null,
      durationMinutes: 10,
      timer: {
        status: 'RUNNING',
        countdownSeconds: 10,
        timerStartedAt: '2026-01-01T10:01:00Z',
        timerPausedAt: null,
        accumulatedPausedMillis: 0,
        timerStoppedAt: null,
        elapsedMillis: 30000,
        serverTime: '2026-01-01T10:01:40Z',
      },
      lanes: [
        {
          id: 101,
          laneNumber: 1,
          participantId: 1,
          participantName: 'Athlete A',
          bibNumber: 1,
          boxClub: null,
          country: null,
          judgeId: 7,
          judgeName: 'Judge 7',
          judgeCode: null,
          liveStatus: 'ACTIVE',
          currentBlockIndex: 0,
          currentRound: 2,
          currentMovementIndex: 0,
          currentReps: 25,
          noRepCount: 0,
          currentWeight: null,
          lastTiebreakSeconds: null,
          finishTimeSeconds: null,
          liveRank: 1,
          lastUpdatedAt: '2026-01-01T10:01:40Z',
        },
      ],
    } as never);

    const bundle = await loadCachedBundle();
    expect(bundle.arenas).toHaveLength(1);
    expect(bundle.heats[0].timer.status).toBe('RUNNING');
    expect(bundle.heats[0].lanes[0].currentReps).toBe(25);
    expect(bundle.heats[0].lanes[0].judgeCode).toBe('J-007');

    // isDraftAheadOfCachedLane detects reps, block advancement, weight, and terminal status
    const baseLane = bundle.heats[0].lanes[0];
    expect(
      isDraftAheadOfCachedLane(
        { ...baseLane, currentReps: 27 },
        baseLane
      )
    ).toBe(true);
    expect(
      isDraftAheadOfCachedLane(
        { ...baseLane, currentReps: 10 },
        baseLane
      )
    ).toBe(false);
    expect(
      isDraftAheadOfCachedLane(
        { ...baseLane, currentBlockIndex: 1, currentReps: 0 },
        baseLane
      )
    ).toBe(true);
    expect(
      isDraftAheadOfCachedLane(
        { ...baseLane, liveStatus: 'FINISHED', finishTimeSeconds: 95.5 },
        baseLane
      )
    ).toBe(true);
  });

  it('preserves recovered offline fallback progress when server heat is already COMPLETED (AUD4-1)', () => {
    const zeroedServerLane = {
      liveStatus: 'ACTIVE' as const,
      currentBlockIndex: 0,
      currentRound: 1,
      currentMovementIndex: 0,
      currentReps: 0,
      noRepCount: 0,
      currentWeight: null,
      lastTiebreakSeconds: null,
      finishTimeSeconds: null,
    };
    const recoveredOfflineFallback = {
      ...zeroedServerLane,
      liveStatus: 'FINISHED' as const,
      currentReps: 15,
      finishTimeSeconds: 92.4,
    };

    // Once promoteFallbackProgressForHeat clears localFallbackTimers[id] (hadFallback === false),
    // a COMPLETED heat with a zeroed server lane MUST still preserve the recovered offline progress
    expect(hasUnsyncedLocalFallbackProgress(recoveredOfflineFallback, zeroedServerLane)).toBe(true);
    expect(
      shouldPreserveLocalFallbackCursor(
        'COMPLETED',
        false,
        recoveredOfflineFallback,
        zeroedServerLane
      )
    ).toBe(true);

    // If server lane already has non-zero progress (e.g. another judge recorded reps), do NOT overwrite server
    const serverWithProgress = { ...zeroedServerLane, currentReps: 20 };
    expect(hasUnsyncedLocalFallbackProgress(recoveredOfflineFallback, serverWithProgress)).toBe(false);
    expect(
      shouldPreserveLocalFallbackCursor(
        'COMPLETED',
        false,
        recoveredOfflineFallback,
        serverWithProgress
      )
    ).toBe(false);

    // Non-COMPLETED RUNNING heat without active fallback timer allows normal server reconciliation
    expect(
      shouldPreserveLocalFallbackCursor(
        'RUNNING',
        false,
        recoveredOfflineFallback,
        zeroedServerLane
      )
    ).toBe(false);

    // Zeroed local cursor is never preserved
    expect(hasUnsyncedLocalFallbackProgress(zeroedServerLane, zeroedServerLane)).toBe(false);
    expect(
      shouldPreserveLocalFallbackCursor('COMPLETED', false, zeroedServerLane, zeroedServerLane)
    ).toBe(false);
  });

  it('isolates session single-flight mutex and outbox flush across session switches while prior requests are stalled (AUD4-2)', async () => {
    // 1. SessionSingleFlight: stalled Session A never swallows Session B
    let currentGen = 1;
    const sf = createSessionSingleFlight(() => currentGen);
    let resolveA!: () => void;
    const calls: string[] = [];

    const runA = sf.run(1, async () => {
      calls.push('A-start');
      await new Promise<void>((r) => {
        resolveA = r;
      });
      calls.push('A-end');
    });

    // Coalesced call within Session A queues a trailing run only if still on gen 1
    const runACoalesced = sf.run(1, async () => {
      calls.push('A-should-not-run-after-switch');
    });
    expect(runACoalesced).toBe(runA);

    // Switch to Session B while Session A is still stalled
    currentGen = 2;
    sf.reset();
    await sf.run(2, async () => {
      calls.push('B-run');
    });
    expect(calls).toEqual(['A-start', 'B-run']);

    // Stalled Session A finally finishes — must NOT re-run A or affect gen 2
    resolveA();
    await runA;
    expect(calls).toEqual(['A-start', 'B-run', 'A-end']);

    // 2. flushOutbox: stalled Session A apiA must not block Session B apiB or corrupt outbox on late error
    await enqueueLiveUpdate(2, 1, 'H2 · L1', { currentReps: 18, liveStatus: 'ACTIVE' });

    let staleA = false;
    let markApiACalled!: () => void;
    const apiACalled = new Promise<void>((r) => {
      markApiACalled = r;
    });
    let rejectStalledA!: (err: unknown) => void;
    const apiA = {
      updateLaneLive: vi.fn(
        () =>
          new Promise<never>((_res, rej) => {
            rejectStalledA = rej;
            markApiACalled();
          })
      ),
      submitScore: vi.fn(),
      postJudgeNote: vi.fn(),
    };
    const apiB = {
      updateLaneLive: vi.fn().mockResolvedValue({ id: 2, lanes: [], timer: { status: 'RUNNING' } }),
      submitScore: vi.fn(),
      postJudgeNote: vi.fn(),
    };

    const flushA = flushOutbox(apiA, { isStale: () => staleA });
    await apiACalled;

    // Disconnect Session A while apiA is mid-flight and flush immediately with Session B
    staleA = true;
    const resB = await flushOutbox(apiB, { isStale: () => false });
    expect(apiB.updateLaneLive).toHaveBeenCalledTimes(1);
    expect(resB.syncedCount).toBe(1);
    expect(await listOutbox()).toHaveLength(0);

    // Late 409/network rejection from Session A must not re-add or mark anything as conflict
    rejectStalledA(new ApiError('Stale conflict', 409, false));
    await flushA;
    expect(await listOutbox()).toHaveLength(0);
  });
});
