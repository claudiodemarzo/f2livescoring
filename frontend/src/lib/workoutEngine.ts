import type {
  LaneLiveStatus,
  ScoreType,
  Unit,
  WorkoutBlockResponse,
  WorkoutMovementResponse,
  WorkoutResponse,
} from '../types/api';

export interface LaneLiveCursor {
  liveStatus: LaneLiveStatus;
  currentBlockIndex: number;
  currentRound: number;
  currentMovementIndex: number;
  currentReps: number;
  noRepCount: number;
  currentWeight: number | null;
  lastTiebreakSeconds: number | null;
  finishTimeSeconds: number | null;
}

export interface GuidedMovementSnapshot {
  isGuided: boolean;
  scoreType: ScoreType;
  block: WorkoutBlockResponse | null;
  movements: WorkoutMovementResponse[];
  currentMovement: WorkoutMovementResponse | null;
  nextMovement: WorkoutMovementResponse | null;
  currentRound: number;
  totalRounds: number | null;
  repsInCurrentMovement: number;
  targetRepsForCurrentMovement: number | null;
  repsPerRound: number;
  targetTotalReps: number | null;
  blockCompleted: boolean;
  progressRatio: number;
  unitLabel: string;
}

export function resolveBlockScoreType(block: WorkoutBlockResponse | null | undefined): ScoreType {
  if (!block) return 'REPS';
  if (block.scoreType) return block.scoreType;
  if (block.blockType === 'FOR_WEIGHT') return 'WEIGHT';
  if (block.blockType === 'FOR_TIME') return 'TIME';
  return 'REPS';
}

export function unitToShortLabel(unit: Unit | null | undefined, scoreType: ScoreType): string {
  if (unit && unit !== 'NONE') {
    switch (unit) {
      case 'KG': return 'kg';
      case 'LB': return 'lb';
      case 'METERS': return 'm';
      case 'FEET': return 'ft';
      case 'SECONDS': return 's';
      case 'CALORIES': return 'cal';
      case 'WATTS': return 'W';
      case 'REPS': return 'reps';
    }
  }
  switch (scoreType) {
    case 'WEIGHT': return 'kg';
    case 'DISTANCE': return 'm';
    case 'CALORIES': return 'cal';
    case 'WATTS': return 'W';
    case 'POINTS': return 'pts';
    default: return 'reps';
  }
}

/**
 * Resolves the weight unit ('kg' or 'lb') for displaying lane.currentWeight on multi-block
 * workouts where the active block may be a non-weight block (e.g. 1C AMRAP REPS carrying
 * sticky weight from 1B FOR_WEIGHT) (E2E3-3).
 */
export function resolveWorkoutWeightUnit(
  workout: WorkoutResponse | null | undefined,
  currentBlockIndex: number
): string {
  const blocks = sortBlocks(workout);
  if (blocks.length === 0) return 'kg';

  const weightUnitOf = (block: WorkoutBlockResponse | undefined): string | null => {
    if (!block) return null;
    for (const m of sortMovements(block)) {
      if (m.unit === 'KG') return 'kg';
      if (m.unit === 'LB') return 'lb';
    }
    return null;
  };

  const activeBlock =
    blocks[Math.max(0, Math.min(blocks.length - 1, currentBlockIndex))] ?? blocks[0];
  const activeUnit = weightUnitOf(activeBlock);
  if (activeUnit) return activeUnit;

  for (const b of blocks) {
    if (resolveBlockScoreType(b) === 'WEIGHT') {
      const u = weightUnitOf(b);
      if (u) return u;
    }
  }

  for (const b of blocks) {
    const u = weightUnitOf(b);
    if (u) return u;
  }

  return 'kg';
}

export function sortBlocks(workout: WorkoutResponse | null | undefined): WorkoutBlockResponse[] {
  if (!workout?.blocks?.length) return [];
  return [...workout.blocks].sort((a, b) => a.orderIndex - b.orderIndex);
}

export function sortMovements(block: WorkoutBlockResponse | null | undefined): WorkoutMovementResponse[] {
  if (!block?.movements?.length) return [];
  return [...block.movements].sort((a, b) => a.orderIndex - b.orderIndex);
}

/**
 * Computes Circle21-style guided progression for the active workout block.
 * Works for AMRAP, FOR_TIME (fixed rounds or chipper), EMOM, LADDER, INTERVAL,
 * and gracefully falls back to free counter when movements lack rep counts.
 */
export function computeGuidedSnapshot(
  workout: WorkoutResponse | null | undefined,
  cursor: LaneLiveCursor,
  guidedEnabled = true
): GuidedMovementSnapshot {
  const blocks = workout?.blocks
    ? [...workout.blocks].sort((a, b) => a.orderIndex - b.orderIndex)
    : [];
  const safeIdx = blocks.length > 0 ? Math.max(0, Math.min(cursor.currentBlockIndex, blocks.length - 1)) : 0;
  const block = blocks[safeIdx] ?? null;
  const scoreType = resolveBlockScoreType(block);
  const movements = sortMovements(block);
  const primaryUnit = movements[0]?.unit ?? null;
  const unitLabel = unitToShortLabel(primaryUnit, scoreType);

  const countableMovements = movements.filter((m) => m.reps != null && m.reps > 0);
  const isRepGuided =
    guidedEnabled &&
    block != null &&
    scoreType !== 'WEIGHT' &&
    countableMovements.length > 0 &&
    countableMovements.length === movements.length;

  if (!isRepGuided) {
    const manualIdx = movements.length > 0
      ? Math.max(0, Math.min(cursor.currentMovementIndex, movements.length - 1))
      : 0;
    const targetTotal = block?.targetTotalReps ?? null;
    const progress = targetTotal && targetTotal > 0 ? Math.min(1, cursor.currentReps / targetTotal) : 0;
    return {
      isGuided: false,
      scoreType,
      block,
      movements,
      currentMovement: movements[manualIdx] ?? null,
      nextMovement: movements[manualIdx + 1] ?? null,
      currentRound: Math.max(1, cursor.currentRound),
      totalRounds: block?.rounds && block.rounds > 0 ? block.rounds : null,
      repsInCurrentMovement: cursor.currentReps,
      targetRepsForCurrentMovement: movements[manualIdx]?.reps ?? null,
      repsPerRound: 0,
      targetTotalReps: targetTotal,
      blockCompleted: targetTotal != null && targetTotal > 0 && cursor.currentReps >= targetTotal,
      progressRatio: progress,
      unitLabel,
    };
  }

  const repsPerRound = movements.reduce((sum, m) => sum + (m.reps ?? 0), 0);
  const totalRounds =
    block.rounds && block.rounds > 0
      ? block.rounds
      : block.blockType === 'FOR_TIME' || block.blockType === 'LADDER'
        ? 1
        : null;
  const inferredTarget = totalRounds != null ? repsPerRound * totalRounds : null;
  const targetTotalReps = block.targetTotalReps && block.targetTotalReps > 0 ? block.targetTotalReps : inferredTarget;

  const totalReps = Math.max(0, cursor.currentReps);
  const blockCompleted = targetTotalReps != null && totalReps >= targetTotalReps;

  if (blockCompleted) {
    const lastMovement = movements[movements.length - 1];
    return {
      isGuided: true,
      scoreType,
      block,
      movements,
      currentMovement: lastMovement,
      nextMovement: null,
      currentRound: totalRounds ?? Math.max(1, Math.ceil(totalReps / repsPerRound)),
      totalRounds,
      repsInCurrentMovement: lastMovement.reps ?? 0,
      targetRepsForCurrentMovement: lastMovement.reps ?? null,
      repsPerRound,
      targetTotalReps,
      blockCompleted: true,
      progressRatio: 1,
      unitLabel,
    };
  }

  const completedRounds = Math.floor(totalReps / repsPerRound);
  const currentRound = completedRounds + 1;
  let remainder = totalReps % repsPerRound;

  let currentMovementIndex = 0;
  for (let i = 0; i < movements.length; i++) {
    const mReps = movements[i].reps ?? 0;
    if (remainder < mReps) {
      currentMovementIndex = i;
      break;
    }
    remainder -= mReps;
  }

  const currentMovement = movements[currentMovementIndex];
  const isLastMovementInRound = currentMovementIndex === movements.length - 1;
  const isLastRound = totalRounds != null && currentRound >= totalRounds;
  const nextMovement = !isLastMovementInRound
    ? movements[currentMovementIndex + 1]
    : !isLastRound
      ? movements[0]
      : null;

  const progressRatio =
    targetTotalReps && targetTotalReps > 0
      ? Math.min(1, totalReps / targetTotalReps)
      : repsPerRound > 0
        ? (totalReps % repsPerRound) / repsPerRound
        : 0;

  return {
    isGuided: true,
    scoreType,
    block,
    movements,
    currentMovement,
    nextMovement,
    currentRound,
    totalRounds,
    repsInCurrentMovement: remainder,
    targetRepsForCurrentMovement: currentMovement.reps ?? null,
    repsPerRound,
    targetTotalReps,
    blockCompleted: false,
    progressRatio,
    unitLabel,
  };
}

export interface RepStepResult {
  nextCursor: LaneLiveCursor;
  movementAdvanced: boolean;
  roundAdvanced: boolean;
  reachedTarget: boolean;
}

/**
 * Applies a rep increment/decrement cleanly while updating round & movement indices
 * automatically in guided mode and guarding bounds in free mode.
 */
export function applyRepDelta(
  workout: WorkoutResponse | null | undefined,
  cursor: LaneLiveCursor,
  delta: number,
  guidedEnabled: boolean
): RepStepResult {
  const prevGuided = computeGuidedSnapshot(workout, cursor, guidedEnabled);
  const nextReps = Math.max(0, cursor.currentReps + delta);

  const tentative: LaneLiveCursor = {
    ...cursor,
    currentReps: nextReps,
    liveStatus: cursor.liveStatus === 'WAITING' ? 'ACTIVE' : cursor.liveStatus,
  };

  if (!guidedEnabled || !prevGuided.isGuided) {
    return {
      nextCursor: tentative,
      movementAdvanced: false,
      roundAdvanced: false,
      reachedTarget: false,
    };
  }

  // Clamp to targetTotalReps only when moving forward on bounded FOR_TIME blocks if desired?
  // Allow slight overshoot prevention by capping at targetTotalReps on FOR_TIME when delta > 0
  const boundedReps =
    delta > 0 &&
    prevGuided.scoreType === 'TIME' &&
    prevGuided.targetTotalReps != null &&
    nextReps > prevGuided.targetTotalReps
      ? prevGuided.targetTotalReps
      : nextReps;

  const updated: LaneLiveCursor = { ...tentative, currentReps: boundedReps };
  const nextGuided = computeGuidedSnapshot(workout, updated, guidedEnabled);

  const nextMovIndex = nextGuided.currentMovement
    ? Math.max(0, nextGuided.movements.findIndex((m) => m.id === nextGuided.currentMovement?.id))
    : 0;

  updated.currentRound = nextGuided.currentRound;
  updated.currentMovementIndex = nextMovIndex;

  const prevMovId = prevGuided.currentMovement?.id;
  const nextMovId = nextGuided.currentMovement?.id;
  const movementAdvanced = delta > 0 && (prevMovId !== nextMovId || (!prevGuided.blockCompleted && nextGuided.blockCompleted));
  const roundAdvanced = delta > 0 && nextGuided.currentRound > prevGuided.currentRound;
  const reachedTarget = delta > 0 && !prevGuided.blockCompleted && nextGuided.blockCompleted;

  return {
    nextCursor: updated,
    movementAdvanced,
    roundAdvanced,
    reachedTarget,
  };
}

export function createFreshBlockCursor(
  blockIndex: number,
  liveStatus: LaneLiveStatus = 'ACTIVE'
): LaneLiveCursor {
  return {
    liveStatus,
    currentBlockIndex: Math.max(0, blockIndex),
    currentRound: 1,
    currentMovementIndex: 0,
    currentReps: 0,
    noRepCount: 0,
    currentWeight: null,
    lastTiebreakSeconds: null,
    finishTimeSeconds: null,
  };
}

/**
 * Switches between workout blocks (1A -> 1B -> 1C) while isolating per-block live progress:
 * persists the current block's snapshot and either restores the target block's saved snapshot
 * or initializes a clean zeroed cursor for the target block (AUD-3 / E2E-5).
 */
export function switchBlockCursor(
  workout: WorkoutResponse | null | undefined,
  currentCursor: LaneLiveCursor,
  targetBlockIndex: number,
  blockSnapshots: Record<number, LaneLiveCursor>,
  defaultStatus: LaneLiveStatus = 'ACTIVE'
): { nextCursor: LaneLiveCursor; blockSnapshots: Record<number, LaneLiveCursor> } {
  const blocks = sortBlocks(workout);
  const safeTargetIdx =
    blocks.length > 0 ? Math.max(0, Math.min(targetBlockIndex, blocks.length - 1)) : Math.max(0, targetBlockIndex);
  const nextSnapshots: Record<number, LaneLiveCursor> = { ...blockSnapshots };

  const currentBlock = blocks[currentCursor.currentBlockIndex];
  if (currentBlock) {
    nextSnapshots[currentBlock.id] = currentCursor;
  }

  const targetBlock = blocks[safeTargetIdx];
  if (targetBlock && nextSnapshots[targetBlock.id]) {
    const restored: LaneLiveCursor = {
      ...nextSnapshots[targetBlock.id],
      currentBlockIndex: safeTargetIdx,
    };
    return { nextCursor: restored, blockSnapshots: nextSnapshots };
  }

  const inheritedTerminal =
    currentCursor.liveStatus === 'DNS' || currentCursor.liveStatus === 'DNF'
      ? currentCursor.liveStatus
      : defaultStatus;
  const fresh = createFreshBlockCursor(safeTargetIdx, inheritedTerminal);
  if (targetBlock) {
    nextSnapshots[targetBlock.id] = fresh;
  }
  return { nextCursor: fresh, blockSnapshots: nextSnapshots };
}

export function formatMovementLine(m: WorkoutMovementResponse): string {
  const parts: string[] = [];
  if (m.reps != null && m.reps > 0) parts.push(String(m.reps));
  parts.push(m.movementName);
  if (m.volume != null && m.volume > 0) {
    const unit = m.unit && m.unit !== 'NONE' ? ` ${unitToShortLabel(m.unit, 'REPS')}` : '';
    parts.push(`(${m.volume}${unit})`);
  }
  return parts.join(' ');
}

export interface LiveCursorHistoryState {
  cursor: LaneLiveCursor;
  undoStack: LaneLiveCursor[];
}

export type LiveCursorAction =
  | { type: 'REP_DELTA'; workout: WorkoutResponse | null | undefined; delta: number; guidedEnabled: boolean }
  | { type: 'NO_REP' }
  | { type: 'GOOD_LIFT'; weight: number }
  | { type: 'TIEBREAK'; seconds: number }
  | { type: 'FINISH'; seconds: number }
  | { type: 'CAP' }
  | { type: 'SET_STATUS'; liveStatus: LaneLiveCursor['liveStatus'] }
  | { type: 'SET_ROUND'; delta: number }
  | { type: 'SET_MOVEMENT'; delta: number; maxMovementIndex: number }
  | { type: 'REPLACE_CURSOR'; nextCursor: LaneLiveCursor }
  | { type: 'UNDO' };

export interface LiveCursorReduceResult {
  state: LiveCursorHistoryState;
  step?: RepStepResult;
  changed: boolean;
}

const MAX_UNDO_HISTORY = 40;

function cursorsEqual(a: LaneLiveCursor, b: LaneLiveCursor): boolean {
  return (
    a.liveStatus === b.liveStatus &&
    a.currentBlockIndex === b.currentBlockIndex &&
    a.currentRound === b.currentRound &&
    a.currentMovementIndex === b.currentMovementIndex &&
    a.currentReps === b.currentReps &&
    a.noRepCount === b.noRepCount &&
    a.currentWeight === b.currentWeight &&
    a.lastTiebreakSeconds === b.lastTiebreakSeconds &&
    a.finishTimeSeconds === b.finishTimeSeconds
  );
}

/**
 * Pure synchronous state reducer for live lane judging actions.
 * Used with mutable refs in JudgeLaneView so rapid same-frame bursts never drop taps.
 */
export function reduceLaneCursor(
  state: LiveCursorHistoryState,
  action: LiveCursorAction
): LiveCursorReduceResult {
  const { cursor, undoStack } = state;

  if (action.type === 'UNDO') {
    if (undoStack.length === 0) return { state, changed: false };
    const prev = undoStack[undoStack.length - 1];
    return {
      state: {
        cursor: prev,
        undoStack: undoStack.slice(0, -1),
      },
      changed: true,
    };
  }

  const nextUndo = [...undoStack.slice(-(MAX_UNDO_HISTORY - 1)), cursor];

  switch (action.type) {
    case 'REP_DELTA': {
      const step = applyRepDelta(action.workout, cursor, action.delta, action.guidedEnabled);
      if (cursorsEqual(cursor, step.nextCursor)) {
        return { state, step, changed: false };
      }
      return {
        state: { cursor: step.nextCursor, undoStack: nextUndo },
        step,
        changed: true,
      };
    }
    case 'NO_REP':
      return {
        state: {
          cursor: {
            ...cursor,
            liveStatus: cursor.liveStatus === 'WAITING' ? 'ACTIVE' : cursor.liveStatus,
            noRepCount: cursor.noRepCount + 1,
          },
          undoStack: nextUndo,
        },
        changed: true,
      };
    case 'GOOD_LIFT': {
      const best = cursor.currentWeight != null ? Math.max(cursor.currentWeight, action.weight) : action.weight;
      return {
        state: {
          cursor: {
            ...cursor,
            liveStatus: cursor.liveStatus === 'WAITING' ? 'ACTIVE' : cursor.liveStatus,
            currentWeight: best,
            currentReps: cursor.currentReps + 1,
          },
          undoStack: nextUndo,
        },
        changed: true,
      };
    }
    case 'TIEBREAK': {
      const nextCursor: LaneLiveCursor = {
        ...cursor,
        liveStatus: cursor.liveStatus === 'WAITING' ? 'ACTIVE' : cursor.liveStatus,
        lastTiebreakSeconds: action.seconds,
      };
      if (cursorsEqual(cursor, nextCursor)) return { state, changed: false };
      return { state: { cursor: nextCursor, undoStack: nextUndo }, changed: true };
    }
    case 'FINISH': {
      const nextCursor: LaneLiveCursor = {
        ...cursor,
        liveStatus: 'FINISHED',
        finishTimeSeconds: action.seconds,
      };
      if (cursorsEqual(cursor, nextCursor)) return { state, changed: false };
      return { state: { cursor: nextCursor, undoStack: nextUndo }, changed: true };
    }
    case 'CAP': {
      const nextCursor: LaneLiveCursor = {
        ...cursor,
        liveStatus: 'CAPPED',
        finishTimeSeconds: null,
      };
      if (cursorsEqual(cursor, nextCursor)) return { state, changed: false };
      return { state: { cursor: nextCursor, undoStack: nextUndo }, changed: true };
    }
    case 'SET_STATUS': {
      const nextCursor: LaneLiveCursor = {
        ...cursor,
        liveStatus: action.liveStatus,
        finishTimeSeconds: action.liveStatus === 'FINISHED' ? cursor.finishTimeSeconds : null,
      };
      if (cursorsEqual(cursor, nextCursor)) return { state, changed: false };
      return { state: { cursor: nextCursor, undoStack: nextUndo }, changed: true };
    }
    case 'SET_ROUND': {
      const nextCursor: LaneLiveCursor = {
        ...cursor,
        currentRound: Math.max(1, cursor.currentRound + action.delta),
      };
      if (cursorsEqual(cursor, nextCursor)) return { state, changed: false };
      return { state: { cursor: nextCursor, undoStack: nextUndo }, changed: true };
    }
    case 'SET_MOVEMENT': {
      const maxIdx = Math.max(0, action.maxMovementIndex);
      const nextCursor: LaneLiveCursor = {
        ...cursor,
        currentMovementIndex: Math.max(0, Math.min(maxIdx, cursor.currentMovementIndex + action.delta)),
      };
      if (cursorsEqual(cursor, nextCursor)) return { state, changed: false };
      return { state: { cursor: nextCursor, undoStack: nextUndo }, changed: true };
    }
    case 'REPLACE_CURSOR':
      if (cursorsEqual(cursor, action.nextCursor)) return { state, changed: false };
      return {
        state: {
          cursor: action.nextCursor,
          undoStack: nextUndo,
        },
        changed: true,
      };
  }
}

/**
 * Reconciles an incoming server lane snapshot against the active workout block and
 * local per-block snapshots so backend-sticky fields (LiveJudgingService only updates
 * currentWeight and lastTiebreakSeconds when non-null) do not leak across multi-block
 * switches on subsequent STOMP broadcasts (AUD3-3).
 */
export function reconcileServerLaneCursor(
  incomingLane: LaneLiveCursor,
  workout: WorkoutResponse | null | undefined,
  laneBlockSnapshots: Record<number, LaneLiveCursor> | undefined
): LaneLiveCursor {
  let currentWeight = incomingLane.currentWeight;
  let lastTiebreakSeconds = incomingLane.lastTiebreakSeconds;

  const blocks = sortBlocks(workout);
  const activeBlock =
    blocks.length > 0
      ? blocks[Math.max(0, Math.min(blocks.length - 1, incomingLane.currentBlockIndex))] ?? null
      : null;

  if (activeBlock) {
    const activeScoreType = resolveBlockScoreType(activeBlock);
    const activeSnap = laneBlockSnapshots?.[activeBlock.id];

    if (activeScoreType !== 'WEIGHT') {
      currentWeight = null;
    } else if (
      currentWeight != null &&
      activeSnap &&
      activeSnap.currentWeight === null &&
      laneBlockSnapshots
    ) {
      const ownedByOtherBlock = Object.entries(laneBlockSnapshots).some(
        ([bid, snap]) => Number(bid) !== activeBlock.id && snap.currentWeight === currentWeight
      );
      if (ownedByOtherBlock) {
        currentWeight = null;
      }
    }

    if (
      lastTiebreakSeconds != null &&
      activeSnap &&
      activeSnap.lastTiebreakSeconds === null &&
      laneBlockSnapshots
    ) {
      const ownedByOtherBlock = Object.entries(laneBlockSnapshots).some(
        ([bid, snap]) =>
          Number(bid) !== activeBlock.id && snap.lastTiebreakSeconds === lastTiebreakSeconds
      );
      if (ownedByOtherBlock) {
        lastTiebreakSeconds = null;
      }
    }
  }

  return {
    liveStatus: incomingLane.liveStatus,
    currentBlockIndex: incomingLane.currentBlockIndex,
    currentRound: incomingLane.currentRound,
    currentMovementIndex: incomingLane.currentMovementIndex,
    currentReps: incomingLane.currentReps,
    noRepCount: incomingLane.noRepCount,
    currentWeight,
    lastTiebreakSeconds,
    finishTimeSeconds: incomingLane.finishTimeSeconds,
  };
}
