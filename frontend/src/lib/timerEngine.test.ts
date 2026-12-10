import { describe, expect, it } from 'vitest';
import { formatApiErrorMessage } from './api';
import {
  computeClockOffsetMs,
  formatClockMs,
  formatSeconds,
  parseNonNegativeDecimal,
  parseNonNegativeInt,
  parseTimeInputToSeconds,
  projectHeatTimer,
} from './timerEngine';
import type { HeatTimerState } from '../types/api';

describe('timerEngine', () => {
  it('computes clock offset and projects countdown transitioning to running', () => {
    const start = Date.parse('2026-12-09T10:00:00.000Z');
    const timer: HeatTimerState = {
      status: 'COUNTDOWN',
      countdownSeconds: 10,
      timerStartedAt: new Date(start).toISOString(),
      timerPausedAt: null,
      accumulatedPausedMillis: 0,
      timerStoppedAt: null,
      elapsedMillis: -5000,
      serverTime: new Date(start + 5000).toISOString(),
    };

    // Local device clock is 2 seconds behind server
    const localAtSync = start + 3000;
    const offset = computeClockOffsetMs(timer.serverTime, localAtSync);
    expect(offset).toBe(2000);

    const duringCountdown = projectHeatTimer(timer, localAtSync + 1000, offset);
    expect(duringCountdown.isCountdown).toBe(true);
    expect(duringCountdown.effectiveStatus).toBe('COUNTDOWN');
    expect(duringCountdown.countdownRemainingSec).toBe(4);
    expect(formatClockMs(duringCountdown.elapsedMs)).toBe('-00:04');

    const afterGo = projectHeatTimer(timer, localAtSync + 12500, offset);
    expect(afterGo.isCountdown).toBe(false);
    expect(afterGo.effectiveStatus).toBe('RUNNING');
    expect(afterGo.elapsedMs).toBe(7500);
    expect(formatClockMs(afterGo.elapsedMs, true)).toBe('00:07.50');
  });

  it('freezes cleanly during PAUSED and accounts for accumulatedPausedMillis after resume', () => {
    const start = Date.parse('2026-12-09T10:00:00.000Z');
    const paused: HeatTimerState = {
      status: 'PAUSED',
      countdownSeconds: 0,
      timerStartedAt: new Date(start).toISOString(),
      timerPausedAt: new Date(start + 30_000).toISOString(),
      accumulatedPausedMillis: 0,
      timerStoppedAt: null,
      elapsedMillis: 30_000,
      serverTime: new Date(start + 45_000).toISOString(),
    };

    const res = projectHeatTimer(paused, start + 90_000, 0);
    expect(res.elapsedMs).toBe(30_000);
    expect(res.effectiveStatus).toBe('PAUSED');

    const resumed: HeatTimerState = {
      ...paused,
      status: 'RUNNING',
      timerPausedAt: null,
      accumulatedPausedMillis: 20_000,
    };
    const runningRes = projectHeatTimer(resumed, start + 65_000, 0);
    expect(runningRes.elapsedMs).toBe(45_000);
  });

  it('uses local fallback stopwatch when offline before server start', () => {
    const scheduled: HeatTimerState = {
      status: 'SCHEDULED',
      countdownSeconds: 10,
      timerStartedAt: null,
      timerPausedAt: null,
      accumulatedPausedMillis: 0,
      timerStoppedAt: null,
      elapsedMillis: 0,
      serverTime: '2026-12-09T10:00:00.000Z',
    };
    const res = projectHeatTimer(scheduled, 10_500, 0, {
      heatId: 1,
      startedAtMs: 2_000,
      stoppedAtMs: null,
    });
    expect(res.effectiveStatus).toBe('RUNNING');
    expect(res.elapsedMs).toBe(8_500);
  });

  it('parses and formats MM:SS.cc and plain seconds', () => {
    expect(parseTimeInputToSeconds('04:12.5')).toBe(252.5);
    expect(parseTimeInputToSeconds('00:59')).toBe(59);
    expect(parseTimeInputToSeconds('185.25')).toBe(185.25);
    expect(parseTimeInputToSeconds('03:75')).toBeNull();
    expect(parseTimeInputToSeconds('')).toBeNull();
    expect(formatSeconds(252.5, true)).toBe('04:12.50');
  });

  it('handles centisecond rollover, non-finite values, decimal commas, and strict numeric validation (AUD-8, AUD-9)', () => {
    // AUD-8: centisecond rounding rollover must carry into whole seconds/minutes
    expect(formatSeconds(59.996, true)).toBe('01:00');
    expect(formatSeconds(0.999, true)).toBe('00:01');
    expect(formatSeconds(119.995, true)).toBe('02:00');
    expect(formatSeconds(Infinity, true)).toBe('--:--');
    expect(formatSeconds(-Infinity, false)).toBe('--:--');
    expect(formatClockMs(NaN)).toBe('00:00');

    // AUD-9: decimal comma support & malformed time rejections
    expect(parseTimeInputToSeconds('02:45,50')).toBe(165.5);
    expect(parseTimeInputToSeconds('185,25')).toBe(185.25);
    expect(parseTimeInputToSeconds('04:')).toBeNull();
    expect(parseTimeInputToSeconds('1.5:30')).toBeNull();
    expect(parseTimeInputToSeconds('99:99')).toBeNull();
    expect(parseTimeInputToSeconds('-01:10')).toBeNull();

    // AUD-9 / E2E-8 / E2E-10: blank numeric rejected, decimal comma normalized, rounded to @Digits
    expect(parseNonNegativeDecimal('')).toBeNull();
    expect(parseNonNegativeDecimal('   ')).toBeNull();
    expect(parseNonNegativeDecimal('-5')).toBeNull();
    expect(parseNonNegativeDecimal('102,255', 2, 8)).toBe(102.26);
    expect(parseNonNegativeDecimal('102.2555', 3, 9)).toBe(102.256);
    expect(parseNonNegativeDecimal('0', 2, 8)).toBe(0);
    expect(parseNonNegativeDecimal('100000000', 2, 8)).toBeNull();

    // AUD-9.4: ApiError fieldErrors appended to message
    expect(
      formatApiErrorMessage(
        {
          timestamp: '2026-12-09T10:00:00Z',
          status: 400,
          error: 'Bad Request',
          message: 'Validation failed',
          path: '/api/v1/scores',
          fieldErrors: { currentWeight: 'numeric value out of bounds' },
        },
        400,
        'Bad Request'
      )
    ).toBe('Validation failed (currentWeight: numeric value out of bounds)');

    // AUD2-8: strict 32-bit integer validation for reps/penalties/no-reps
    expect(parseNonNegativeInt('0')).toBe(0);
    expect(parseNonNegativeInt('1050')).toBe(1050);
    expect(parseNonNegativeInt('2147483647')).toBe(2_147_483_647);
    expect(parseNonNegativeInt('2147483648')).toBeNull();
    expect(parseNonNegativeInt('3000000000')).toBeNull();
    expect(parseNonNegativeInt('12.5')).toBeNull();
    expect(parseNonNegativeInt('-5')).toBeNull();
    expect(parseNonNegativeInt('')).toBeNull();
    expect(parseNonNegativeInt('  ')).toBeNull();
  });
});
