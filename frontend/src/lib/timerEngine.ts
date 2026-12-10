import type { HeatStatus, HeatTimerState } from '../types/api';

export interface ProjectedTimer {
  elapsedMs: number;
  effectiveStatus: HeatStatus;
  isCountdown: boolean;
  countdownRemainingSec: number;
}

export interface LocalFallbackTimer {
  heatId: number;
  startedAtMs: number;
  stoppedAtMs: number | null;
}

export function computeClockOffsetMs(serverTimeIso: string | null | undefined, localNowMs: number): number {
  if (!serverTimeIso) return 0;
  const parsed = Date.parse(serverTimeIso);
  if (Number.isNaN(parsed)) return 0;
  return parsed - localNowMs;
}

/**
 * Mirrors backend Heat.computeElapsedMillis(now) using server-synchronized clock offset
 * so the timer stays drift-free during live heats and continues accurately while offline.
 */
export function projectHeatTimer(
  timer: HeatTimerState | null | undefined,
  localNowMs: number,
  clockOffsetMs: number,
  localFallback?: LocalFallbackTimer | null
): ProjectedTimer {
  if (
    localFallback &&
    (!timer || timer.status === 'SCHEDULED' || timer.status === 'WARMUP')
  ) {
    const endMs = localFallback.stoppedAtMs ?? localNowMs;
    const elapsedMs = Math.max(0, endMs - localFallback.startedAtMs);
    return {
      elapsedMs,
      effectiveStatus: localFallback.stoppedAtMs ? 'FINISHED' : 'RUNNING',
      isCountdown: false,
      countdownRemainingSec: 0,
    };
  }

  if (!timer) {
    return {
      elapsedMs: 0,
      effectiveStatus: 'SCHEDULED',
      isCountdown: false,
      countdownRemainingSec: 0,
    };
  }

  if (timer.status === 'SCHEDULED' || timer.status === 'WARMUP' || !timer.timerStartedAt) {
    return {
      elapsedMs: 0,
      effectiveStatus: timer.status,
      isCountdown: false,
      countdownRemainingSec: 0,
    };
  }

  const startedAtMs = Date.parse(timer.timerStartedAt);
  if (Number.isNaN(startedAtMs)) {
    return {
      elapsedMs: timer.elapsedMillis ?? 0,
      effectiveStatus: timer.status,
      isCountdown: (timer.elapsedMillis ?? 0) < 0,
      countdownRemainingSec:
        (timer.elapsedMillis ?? 0) < 0 ? Math.ceil(Math.abs(timer.elapsedMillis) / 1000) : 0,
    };
  }

  const countdownMs = Math.max(0, timer.countdownSeconds ?? 0) * 1000;
  const pausedAccumMs = Math.max(0, timer.accumulatedPausedMillis ?? 0);

  let refMs: number;
  if (timer.status === 'PAUSED' && timer.timerPausedAt) {
    refMs = Date.parse(timer.timerPausedAt);
  } else if ((timer.status === 'FINISHED' || timer.status === 'COMPLETED') && timer.timerStoppedAt) {
    refMs = Date.parse(timer.timerStoppedAt);
  } else {
    refMs = localNowMs + clockOffsetMs;
  }

  if (Number.isNaN(refMs)) {
    refMs = localNowMs + clockOffsetMs;
  }

  const elapsedMs = refMs - startedAtMs - pausedAccumMs - countdownMs;
  const isCountdown = elapsedMs < 0;
  let effectiveStatus = timer.status;
  if (effectiveStatus === 'COUNTDOWN' && elapsedMs >= 0) {
    effectiveStatus = 'RUNNING';
  }

  return {
    elapsedMs,
    effectiveStatus,
    isCountdown,
    countdownRemainingSec: isCountdown ? Math.ceil(Math.abs(elapsedMs) / 1000) : 0,
  };
}

export function formatClockMs(ms: number, showCentiseconds = false): string {
  if (!Number.isFinite(ms)) return '00:00';
  const negative = ms < 0;
  const absMs = Math.abs(ms);
  const totalSeconds = negative ? Math.ceil(absMs / 1000) : Math.floor(absMs / 1000);
  const mins = Math.floor(totalSeconds / 60);
  const secs = totalSeconds % 60;
  const base = `${String(mins).padStart(2, '0')}:${String(secs).padStart(2, '0')}`;
  if (negative) {
    return `-${base}`;
  }
  if (showCentiseconds) {
    const cs = Math.floor((absMs % 1000) / 10);
    return `${base}.${String(cs).padStart(2, '0')}`;
  }
  return base;
}

export function formatSeconds(seconds: number | null | undefined, showDecimals = false): string {
  if (seconds == null || !Number.isFinite(seconds)) return '--:--';
  const clamped = Math.max(0, seconds);
  if (showDecimals) {
    const totalCs = Math.round(clamped * 100);
    const whole = Math.floor(totalCs / 100);
    const frac = totalCs % 100;
    const mins = Math.floor(whole / 60);
    const secs = whole % 60;
    const base = `${String(mins).padStart(2, '0')}:${String(secs).padStart(2, '0')}`;
    return frac > 0 ? `${base}.${String(frac).padStart(2, '0')}` : base;
  }
  const whole = Math.floor(clamped);
  const mins = Math.floor(whole / 60);
  const secs = whole % 60;
  return `${String(mins).padStart(2, '0')}:${String(secs).padStart(2, '0')}`;
}

/**
 * Parses "MM:SS", "MM:SS.cc", "MM:SS,cc", or plain seconds ("195.4" / "195,4")
 * into a non-negative 3-decimal number matching backend @Digits(integer=7, fraction=3).
 */
export function parseTimeInputToSeconds(raw: string): number | null {
  const normalized = raw.trim().replace(',', '.');
  if (!normalized) return null;
  if (normalized.includes(':')) {
    const match = /^(\d+):(\d+(?:\.\d+)?)$/.exec(normalized);
    if (!match) return null;
    const mins = Number(match[1]);
    const secs = Number(match[2]);
    if (!Number.isFinite(mins) || !Number.isFinite(secs) || secs >= 60) {
      return null;
    }
    const total = Math.round((mins * 60 + secs) * 1000) / 1000;
    return total <= 9_999_999.999 ? total : null;
  }
  if (!/^\d+(?:\.\d+)?$/.test(normalized)) return null;
  const n = Number(normalized);
  if (!Number.isFinite(n) || n < 0) return null;
  const rounded = Math.round(n * 1000) / 1000;
  return rounded <= 9_999_999.999 ? rounded : null;
}

/**
 * Strictly parses a non-negative decimal input (supporting dot or comma separator),
 * rejecting empty strings (unlike Number("") === 0) and rounding to backend @Digits bounds.
 */
export function parseNonNegativeDecimal(
  raw: string,
  maxDecimals = 3,
  maxIntegerDigits = 9
): number | null {
  const normalized = raw.trim().replace(',', '.');
  if (!normalized || !/^\d+(?:\.\d+)?$/.test(normalized)) return null;
  const n = Number(normalized);
  if (!Number.isFinite(n) || n < 0) return null;
  const factor = Math.pow(10, maxDecimals);
  const rounded = Math.round(n * factor) / factor;
  if (Math.floor(rounded) >= Math.pow(10, maxIntegerDigits)) return null;
  return rounded;
}

export const JAVA_INT_MAX = 2_147_483_647;

/**
 * Strictly parses a non-negative 32-bit integer (rejecting blanks, decimals, negatives, and > Integer.MAX_VALUE)
 * matching Java DTO Integer fields (AUD2-8).
 */
export function parseNonNegativeInt(raw: string, max = JAVA_INT_MAX): number | null {
  const trimmed = raw.trim();
  if (!trimmed || !/^\d+$/.test(trimmed)) return null;
  const n = Number(trimmed);
  if (!Number.isSafeInteger(n) || n < 0 || n > max) return null;
  return n;
}

export function elapsedMsToSeconds(ms: number): number {
  return Math.round(Math.max(0, ms) / 10) / 100;
}
