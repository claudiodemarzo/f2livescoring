import { beforeEach, describe, expect, it, vi } from 'vitest';
import { ApiError } from './api';
import { clearMemoryForTests } from './idb';
import {
  buildBackupExportJson,
  enqueueLiveUpdate,
  enqueueScoreSubmission,
  flushOutbox,
  listOutbox,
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
});
