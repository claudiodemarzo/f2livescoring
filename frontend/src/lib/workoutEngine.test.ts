import { describe, expect, it } from 'vitest';
import {
  applyRepDelta,
  computeGuidedSnapshot,
  reconcileServerLaneCursor,
  reduceLaneCursor,
  resolveWorkoutWeightUnit,
  switchBlockCursor,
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

  it('isolates per-block progress when switching multi-block workouts and restores prior blocks (AUD-3, E2E-5)', () => {
    const multiBlockWorkout: WorkoutResponse = {
      ...AMRAP_WORKOUT,
      id: 12,
      name: 'Multi Block WOD',
      blocks: [
        AMRAP_WORKOUT.blocks[0], // id 100 (1A AMRAP)
        { ...FOR_TIME_WORKOUT.blocks[0], id: 102, orderIndex: 1, scoreLabel: '1B', targetTotalReps: 60 },
      ],
    };

    const cursor1A = baseCursor({
      currentBlockIndex: 0,
      currentReps: 90,
      noRepCount: 2,
      lastTiebreakSeconds: 125.5,
      liveStatus: 'ACTIVE',
    });

    // Switch 1A -> 1B: 1B starts completely clean (0 reps, not 90/60 Target Complete)
    const to1B = switchBlockCursor(multiBlockWorkout, cursor1A, 1, {}, 'ACTIVE');
    expect(to1B.nextCursor.currentBlockIndex).toBe(1);
    expect(to1B.nextCursor.currentReps).toBe(0);
    expect(to1B.nextCursor.noRepCount).toBe(0);
    expect(to1B.nextCursor.lastTiebreakSeconds).toBeNull();
    expect(to1B.blockSnapshots[100]?.currentReps).toBe(90);

    const snap1B = computeGuidedSnapshot(multiBlockWorkout, to1B.nextCursor);
    expect(snap1B.blockCompleted).toBe(false);

    // Count 15 reps in 1B, then switch back to 1A -> restores 90 reps cleanly
    const after1BReps = applyRepDelta(multiBlockWorkout, to1B.nextCursor, 15, true).nextCursor;
    const backTo1A = switchBlockCursor(multiBlockWorkout, after1BReps, 0, to1B.blockSnapshots, 'ACTIVE');
    expect(backTo1A.nextCursor.currentBlockIndex).toBe(0);
    expect(backTo1A.nextCursor.currentReps).toBe(90);
    expect(backTo1A.nextCursor.lastTiebreakSeconds).toBe(125.5);
    expect(backTo1A.blockSnapshots[102]?.currentReps).toBe(15);

    // Switching back to 1B restores 15 reps
    const backTo1B = switchBlockCursor(multiBlockWorkout, backTo1A.nextCursor, 1, backTo1A.blockSnapshots, 'ACTIVE');
    expect(backTo1B.nextCursor.currentReps).toBe(15);
  });

  it('honors manual round & clamped movement index when guidedEnabled is false (AUD-10)', () => {
    const manualCursor = baseCursor({ currentReps: 0, currentRound: 3, currentMovementIndex: 2 });
    const freeSnap = computeGuidedSnapshot(AMRAP_WORKOUT, manualCursor, false);
    expect(freeSnap.isGuided).toBe(false);
    expect(freeSnap.currentRound).toBe(3);
    expect(freeSnap.currentMovement?.movementName).toBe('Air Squats');
    expect(freeSnap.nextMovement).toBeNull();

    // Out-of-bounds movement index clamps cleanly to last movement
    const clampedSnap = computeGuidedSnapshot(
      AMRAP_WORKOUT,
      baseCursor({ currentRound: 2, currentMovementIndex: 99 }),
      false
    );
    expect(clampedSnap.currentMovement?.movementName).toBe('Air Squats');
  });

  it('does not push no-op actions onto undoStack at 0 reps or targetTotalReps cap (AUD2-7)', () => {
    let state: LiveCursorHistoryState = { cursor: baseCursor({ currentReps: 0 }), undoStack: [] };

    // Decrementing at 0 reps is a no-op -> undoStack stays empty
    const dec0 = reduceLaneCursor(state, {
      type: 'REP_DELTA',
      workout: AMRAP_WORKOUT,
      delta: -1,
      guidedEnabled: true,
    });
    expect(dec0.changed).toBe(false);
    expect(dec0.state.undoStack).toHaveLength(0);

    // On FOR_TIME capped at 90/90, extra +1 taps do not push duplicates onto undoStack
    state = { cursor: baseCursor({ currentReps: 89, currentMovementIndex: 5 }), undoStack: [] };
    state = reduceLaneCursor(state, {
      type: 'REP_DELTA',
      workout: FOR_TIME_WORKOUT,
      delta: 1,
      guidedEnabled: true,
    }).state;
    expect(state.cursor.currentReps).toBe(90);
    expect(state.undoStack).toHaveLength(1);

    for (let i = 0; i < 3; i++) {
      const capped = reduceLaneCursor(state, {
        type: 'REP_DELTA',
        workout: FOR_TIME_WORKOUT,
        delta: 1,
        guidedEnabled: true,
      });
      expect(capped.changed).toBe(false);
      state = capped.state;
    }
    expect(state.undoStack).toHaveLength(1);

    // A single UNDO immediately reverts 90 -> 89
    state = reduceLaneCursor(state, { type: 'UNDO' }).state;
    expect(state.cursor.currentReps).toBe(89);
  });

  it('strips sticky backend currentWeight and lastTiebreakSeconds across multi-block switches (AUD3-3)', () => {
    const threeBlockWorkout: WorkoutResponse = {
      ...AMRAP_WORKOUT,
      blocks: [
        { ...FOR_TIME_WORKOUT.blocks[0], id: 201, orderIndex: 0, scoreLabel: '1A' },
        {
          ...AMRAP_WORKOUT.blocks[0],
          id: 202,
          orderIndex: 1,
          blockType: 'FOR_WEIGHT',
          scoreType: 'WEIGHT',
          scoreLabel: '1B',
          movements: [{ ...AMRAP_WORKOUT.blocks[0].movements[0], unit: 'KG', movementName: 'Snatch' }],
        },
        {
          ...AMRAP_WORKOUT.blocks[0],
          id: 203,
          orderIndex: 2,
          blockType: 'AMRAP',
          scoreType: 'REPS',
          scoreLabel: '1C',
        },
      ],
    };

    const snapshots: Record<number, LaneLiveCursor> = {
      201: baseCursor({ currentBlockIndex: 0, currentReps: 20, lastTiebreakSeconds: 120 }),
      202: baseCursor({ currentBlockIndex: 1, currentWeight: 102.5 }),
      203: baseCursor({ currentBlockIndex: 2, currentReps: 5, currentWeight: null, lastTiebreakSeconds: null }),
    };

    // Server STOMP frame on Block 1C still carries sticky 102.5kg from 1B and 120s tiebreak from 1A
    const reconciled1C = reconcileServerLaneCursor(
      baseCursor({
        currentBlockIndex: 2,
        currentReps: 5,
        currentWeight: 102.5,
        lastTiebreakSeconds: 120,
      }),
      threeBlockWorkout,
      snapshots
    );
    expect(reconciled1C.currentWeight).toBeNull();
    expect(reconciled1C.lastTiebreakSeconds).toBeNull();

    // Even without local snapshots, non-WEIGHT block strips sticky currentWeight
    const reconciledNoSnaps = reconcileServerLaneCursor(
      baseCursor({ currentBlockIndex: 2, currentWeight: 102.5, lastTiebreakSeconds: 120 }),
      threeBlockWorkout,
      undefined
    );
    expect(reconciledNoSnaps.currentWeight).toBeNull();

    // Two-lift workout: 1A (100kg Snatch) -> 1B (Clean & Jerk, no weight yet)
    const twoLiftWorkout: WorkoutResponse = {
      ...AMRAP_WORKOUT,
      blocks: [
        {
          ...AMRAP_WORKOUT.blocks[0],
          id: 301,
          orderIndex: 0,
          blockType: 'FOR_WEIGHT',
          scoreType: 'WEIGHT',
          scoreLabel: '1A',
          movements: [{ ...AMRAP_WORKOUT.blocks[0].movements[0], unit: 'KG', movementName: 'Snatch' }],
        },
        {
          ...AMRAP_WORKOUT.blocks[0],
          id: 302,
          orderIndex: 1,
          blockType: 'FOR_WEIGHT',
          scoreType: 'WEIGHT',
          scoreLabel: '1B',
          movements: [{ ...AMRAP_WORKOUT.blocks[0].movements[0], unit: 'KG', movementName: 'Clean & Jerk' }],
        },
      ],
    };
    const twoLiftSnaps: Record<number, LaneLiveCursor> = {
      301: baseCursor({ currentBlockIndex: 0, currentWeight: 100 }),
      302: baseCursor({ currentBlockIndex: 1, currentWeight: null }),
    };
    const reconciledCJ = reconcileServerLaneCursor(
      baseCursor({ currentBlockIndex: 1, currentWeight: 100 }),
      twoLiftWorkout,
      twoLiftSnaps
    );
    expect(reconciledCJ.currentWeight).toBeNull();

    // Once athlete actually lifts 120kg on 1B (or another device logs 120kg), it is accepted
    const acceptedNewLift = reconcileServerLaneCursor(
      baseCursor({ currentBlockIndex: 1, currentWeight: 120 }),
      twoLiftWorkout,
      twoLiftSnaps
    );
    expect(acceptedNewLift.currentWeight).toBe(120);

    // If athlete legitimately lifts 100kg on 1B too (recorded in 302 snapshot), keep 100kg
    const acceptedSameLift = reconcileServerLaneCursor(
      baseCursor({ currentBlockIndex: 1, currentWeight: 100 }),
      twoLiftWorkout,
      { ...twoLiftSnaps, 302: baseCursor({ currentBlockIndex: 1, currentWeight: 100 }) }
    );
    expect(acceptedSameLift.currentWeight).toBe(100);
  });

  it('resolves kg/lb weight unit from workout WEIGHT block even when active block is REPS (E2E3-3)', () => {
    const multiWorkoutKg: WorkoutResponse = {
      ...AMRAP_WORKOUT,
      blocks: [
        { ...FOR_TIME_WORKOUT.blocks[0], id: 401, orderIndex: 0, scoreLabel: '1A' },
        {
          ...AMRAP_WORKOUT.blocks[0],
          id: 402,
          orderIndex: 1,
          blockType: 'FOR_WEIGHT',
          scoreType: 'WEIGHT',
          scoreLabel: '1B',
          movements: [{ ...AMRAP_WORKOUT.blocks[0].movements[0], unit: 'KG', movementName: 'Snatch' }],
        },
        {
          ...AMRAP_WORKOUT.blocks[0],
          id: 403,
          orderIndex: 2,
          blockType: 'AMRAP',
          scoreType: 'REPS',
          scoreLabel: '1C',
          movements: [{ ...AMRAP_WORKOUT.blocks[0].movements[0], unit: 'REPS', movementName: 'Burpees' }],
        },
      ],
    };
    // Active block is 1C (unit REPS), must still resolve 'kg' from 1B FOR_WEIGHT
    expect(resolveWorkoutWeightUnit(multiWorkoutKg, 2)).toBe('kg');

    const multiWorkoutLb: WorkoutResponse = {
      ...multiWorkoutKg,
      blocks: multiWorkoutKg.blocks.map((b) =>
        b.id === 402
          ? { ...b, movements: [{ ...b.movements[0], unit: 'LB' }] }
          : b
      ),
    };
    expect(resolveWorkoutWeightUnit(multiWorkoutLb, 2)).toBe('lb');
    // Workout with no weight blocks defaults cleanly to 'kg', never 'reps'
    expect(resolveWorkoutWeightUnit(AMRAP_WORKOUT, 0)).toBe('kg');
    expect(resolveWorkoutWeightUnit(null, 0)).toBe('kg');
  });
});
