import { describe, expect, it } from 'vitest';
import {
  applyRepDelta,
  computeGuidedSnapshot,
  reduceLaneCursor,
  type LaneLiveCursor,
  type LiveCursorHistoryState,
} from './workoutEngine';
import type { WorkoutResponse } from '../types/api';

const AMRAP_WORKOUT: WorkoutResponse = {
  id: 10,
  name: 'Cindy Style AMRAP',
  eventNumber: 1,
  divisionId: 1,
  divisionName: 'RX Men',
  description: '12 min AMRAP',
  movementStandards: 'Chest to bar',
  flowNotes: null,
  status: 'PUBLISHED',
  releaseAt: null,
  scoresRevealed: true,
  isFinal: false,
  cutTopN: null,
  defaultDurationMinutes: 12,
  estimatedDurationMinutes: 12,
  blocks: [
    {
      id: 100,
      orderIndex: 0,
      name: '1A',
      blockType: 'AMRAP',
      rounds: null,
      timeCapSeconds: 720,
      intervalSeconds: null,
      scored: true,
      scoreLabel: '1A',
      scoreType: 'REPS',
      targetTotalReps: null,
      tiebreakEnabled: true,
      tiebreakLabel: 'After Pull-ups',
      pointsMultiplier: 1,
      movements: [
        { id: 1, movementId: 1, movementName: 'Pull-ups', orderIndex: 0, reps: 5, volume: null, unit: 'REPS', notes: null },
        { id: 2, movementId: 2, movementName: 'Push-ups', orderIndex: 1, reps: 10, volume: null, unit: 'REPS', notes: null },
        { id: 3, movementId: 3, movementName: 'Air Squats', orderIndex: 2, reps: 15, volume: null, unit: 'REPS', notes: null },
      ],
    },
  ],
};

const FOR_TIME_WORKOUT: WorkoutResponse = {
  ...AMRAP_WORKOUT,
  id: 11,
  name: 'Fran 21-15-9',
  blocks: [
    {
      id: 101,
      orderIndex: 0,
      name: 'For Time',
      blockType: 'FOR_TIME',
      rounds: 1,
      timeCapSeconds: 480,
      intervalSeconds: null,
      scored: true,
      scoreLabel: 'Event 2',
      scoreType: 'TIME',
      targetTotalReps: 90,
      tiebreakEnabled: false,
      tiebreakLabel: null,
      pointsMultiplier: 1,
      movements: [
        { id: 11, movementId: 1, movementName: 'Thrusters', orderIndex: 0, reps: 21, volume: 43, unit: 'KG', notes: null },
        { id: 12, movementId: 2, movementName: 'Pull-ups', orderIndex: 1, reps: 21, volume: null, unit: 'REPS', notes: null },
        { id: 13, movementId: 1, movementName: 'Thrusters', orderIndex: 2, reps: 15, volume: 43, unit: 'KG', notes: null },
        { id: 14, movementId: 2, movementName: 'Pull-ups', orderIndex: 3, reps: 15, volume: null, unit: 'REPS', notes: null },
        { id: 15, movementId: 1, movementName: 'Thrusters', orderIndex: 4, reps: 9, volume: 43, unit: 'KG', notes: null },
        { id: 16, movementId: 2, movementName: 'Pull-ups', orderIndex: 5, reps: 9, volume: null, unit: 'REPS', notes: null },
      ],
    },
  ],
};

function baseCursor(overrides: Partial<LaneLiveCursor> = {}): LaneLiveCursor {
  return {
    liveStatus: 'ACTIVE',
    currentBlockIndex: 0,
    currentRound: 1,
    currentMovementIndex: 0,
    currentReps: 0,
    noRepCount: 0,
    currentWeight: null,
    lastTiebreakSeconds: null,
    finishTimeSeconds: null,
    ...overrides,
  };
}

describe('workoutEngine', () => {
  it('advances movements and rounds automatically on repeating AMRAP', () => {
    const step1 = applyRepDelta(AMRAP_WORKOUT, baseCursor({ currentReps: 4 }), 1, true);
    expect(step1.movementAdvanced).toBe(true);
    expect(step1.roundAdvanced).toBe(false);
    expect(step1.nextCursor.currentReps).toBe(5);
    expect(step1.nextCursor.currentMovementIndex).toBe(1); // Push-ups
    expect(step1.nextCursor.currentRound).toBe(1);

    const stepRound = applyRepDelta(AMRAP_WORKOUT, baseCursor({ currentReps: 29, currentMovementIndex: 2 }), 1, true);
    expect(stepRound.roundAdvanced).toBe(true);
    expect(stepRound.nextCursor.currentRound).toBe(2);
    expect(stepRound.nextCursor.currentMovementIndex).toBe(0); // Back to Pull-ups

    const snap = computeGuidedSnapshot(AMRAP_WORKOUT, stepRound.nextCursor);
    expect(snap.currentMovement?.movementName).toBe('Pull-ups');
    expect(snap.nextMovement?.movementName).toBe('Push-ups');
    expect(snap.repsInCurrentMovement).toBe(0);
  });

  it('caps FOR_TIME reps at targetTotalReps and signals reachedTarget', () => {
    const step = applyRepDelta(FOR_TIME_WORKOUT, baseCursor({ currentReps: 85, currentMovementIndex: 5 }), 10, true);
    expect(step.nextCursor.currentReps).toBe(90);
    expect(step.reachedTarget).toBe(true);

    const snap = computeGuidedSnapshot(FOR_TIME_WORKOUT, step.nextCursor);
    expect(snap.blockCompleted).toBe(true);
    expect(snap.progressRatio).toBe(1);
    expect(snap.nextMovement).toBeNull();
  });

  it('falls back to free mode cleanly when guided is disabled', () => {
    const step = applyRepDelta(AMRAP_WORKOUT, baseCursor({ currentReps: 4 }), 5, false);
    expect(step.nextCursor.currentReps).toBe(9);
    expect(step.nextCursor.currentMovementIndex).toBe(0);
    expect(step.movementAdvanced).toBe(false);
  });

  it('accumulates rapid same-frame rep bursts and unwinds cleanly with undo (E2E-4)', () => {
    let state: LiveCursorHistoryState = { cursor: baseCursor({ currentReps: 0 }), undoStack: [] };
    for (let i = 0; i < 7; i++) {
      state = reduceLaneCursor(state, {
        type: 'REP_DELTA',
        workout: AMRAP_WORKOUT,
        delta: 1,
        guidedEnabled: true,
      }).state;
    }
    expect(state.cursor.currentReps).toBe(7);
    expect(state.cursor.currentMovementIndex).toBe(1); // 5 Pull-ups complete -> Push-ups
    expect(state.undoStack).toHaveLength(7);

    // Burst +5 on top of 7 -> 12
    state = reduceLaneCursor(state, {
      type: 'REP_DELTA',
      workout: AMRAP_WORKOUT,
      delta: 5,
      guidedEnabled: true,
    }).state;
    expect(state.cursor.currentReps).toBe(12);

    // Rapid double undo unwinds 12 -> 7 -> 6
    state = reduceLaneCursor(state, { type: 'UNDO' }).state;
    expect(state.cursor.currentReps).toBe(7);
    state = reduceLaneCursor(state, { type: 'UNDO' }).state;
    expect(state.cursor.currentReps).toBe(6);
  });
});
