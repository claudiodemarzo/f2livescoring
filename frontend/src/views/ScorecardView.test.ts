import { describe, expect, it } from 'vitest';
import {
  buildScoreSubmissionPayload,
  isScoreReadOnlyForRole,
  type BlockDraft,
} from './ScorecardView';

function makeDraft(overrides: Partial<BlockDraft> = {}): BlockDraft {
  return {
    outcome: 'COMPLETED',
    timeText: '',
    repsText: '',
    numericText: '',
    tiebreakText: '',
    penaltyRepsText: '0',
    penaltySecondsText: '0',
    noRepText: '0',
    notes: '',
    ...overrides,
  };
}

describe('ScorecardView helpers', () => {
  it('ignores hidden repsText on TIME+COMPLETED and WEIGHT blocks (AUD3-5)', () => {
    const timePayload = buildScoreSubmissionPayload({
      locale: 'en',
      scoreType: 'TIME',
      draft: makeDraft({
        outcome: 'COMPLETED',
        timeText: '04:30.00',
        repsText: '12.5', // hidden input left over from CAPPED
      }),
      participantId: 10,
      workoutBlockId: 20,
      heatLaneId: 30,
      judgeCode: 'J-01',
      trackNoReps: true,
      pinOverride: null,
    });
    expect(typeof timePayload).toBe('object');
    if (typeof timePayload !== 'string') {
      expect(timePayload.timeSeconds).toBe(270);
      expect(timePayload.reps).toBeNull();
    }

    const weightPayload = buildScoreSubmissionPayload({
      locale: 'en',
      scoreType: 'WEIGHT',
      draft: makeDraft({
        outcome: 'COMPLETED',
        numericText: '102.5',
        repsText: 'not-a-number',
      }),
      participantId: 10,
      workoutBlockId: 21,
      heatLaneId: 30,
      judgeCode: 'J-01',
      trackNoReps: true,
      pinOverride: null,
    });
    expect(typeof weightPayload).toBe('object');
    if (typeof weightPayload !== 'string') {
      expect(weightPayload.numericValue).toBe(102.5);
      expect(weightPayload.reps).toBeNull();
    }

    // TIME + CAPPED still enforces valid whole-number reps
    const cappedError = buildScoreSubmissionPayload({
      locale: 'en',
      scoreType: 'TIME',
      draft: makeDraft({
        outcome: 'CAPPED',
        repsText: '12.5',
      }),
      participantId: 10,
      workoutBlockId: 20,
      heatLaneId: 30,
      judgeCode: 'J-01',
      trackNoReps: true,
      pinOverride: null,
    });
    expect(typeof cappedError).toBe('string');
  });

  it('ignores and nulls hidden tiebreakText on terminal DNS/DNF/WD/DQ outcomes (AUD3-5)', () => {
    for (const outcome of ['DNS', 'DNF', 'WD', 'DQ'] as const) {
      const builtInvalidTb = buildScoreSubmissionPayload({
        locale: 'en',
        scoreType: 'TIME',
        draft: makeDraft({
          outcome,
          tiebreakText: 'invalid-tb',
          repsText: '12.5',
        }),
        participantId: 10,
        workoutBlockId: 20,
        heatLaneId: 30,
        judgeCode: 'J-01',
        trackNoReps: false,
        pinOverride: null,
      });
      expect(typeof builtInvalidTb).toBe('object');
      if (typeof builtInvalidTb !== 'string') {
        expect(builtInvalidTb.outcome).toBe(outcome);
        expect(builtInvalidTb.tiebreakSeconds).toBeNull();
        expect(builtInvalidTb.timeSeconds).toBeNull();
        expect(builtInvalidTb.reps).toBeNull();
      }

      const builtLiveTb = buildScoreSubmissionPayload({
        locale: 'en',
        scoreType: 'REPS',
        draft: makeDraft({
          outcome,
          tiebreakText: '02:00.00',
        }),
        participantId: 10,
        workoutBlockId: 20,
        heatLaneId: 30,
        judgeCode: 'J-01',
        trackNoReps: false,
        pinOverride: null,
      });
      expect(typeof builtLiveTb).toBe('object');
      if (typeof builtLiveTb !== 'string') {
        expect(builtLiveTb.tiebreakSeconds).toBeNull();
      }
    }
  });

  it('locks UNDER_APPEAL scores for ALL roles including ADMIN, while LOCKED allows ADMIN (AUD3-6)', () => {
    expect(isScoreReadOnlyForRole({ status: 'UNDER_APPEAL' }, true)).toBe(true);
    expect(isScoreReadOnlyForRole({ status: 'UNDER_APPEAL' }, false)).toBe(true);
    expect(isScoreReadOnlyForRole({ status: 'LOCKED' }, true)).toBe(false);
    expect(isScoreReadOnlyForRole({ status: 'LOCKED' }, false)).toBe(true);
    expect(isScoreReadOnlyForRole({ status: 'VALIDATED' }, false)).toBe(false);
    expect(isScoreReadOnlyForRole(null, false)).toBe(false);
  });
});
