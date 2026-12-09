import { describe, expect, it } from 'vitest';
import {
  computeClockOffsetMs,
  formatClockMs,
  formatSeconds,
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
});
