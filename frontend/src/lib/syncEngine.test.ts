import { beforeEach, describe, expect, it, vi } from 'vitest';
import { ApiError } from './api';
import { clearMemoryForTests } from './idb';
import {
  buildBackupExportJson,
  enqueueLiveUpdate,
  enqueueScoreSubmission,
  flushOutbox,
  listOutbox,
  loadCachedBundle,
  mergeAndSaveCachedBundle,
  saveCachedBundle,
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
      arenas: [{ id: 10, name: 'Main Arena', laneCount: 8, location: null, active: true }],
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
});
