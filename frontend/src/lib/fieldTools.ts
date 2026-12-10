import type { HeatResponse } from '../types/api';

export interface LaneLockConfig {
  arenaId: number;
  arenaName: string;
  laneNumber: number;
}

export interface TerminalPreferences {
  leftHanded: boolean;
  hapticsEnabled: boolean;
  audioEnabled: boolean;
  wakeLockEnabled: boolean;
  trackNoReps: boolean;
  laneLock: LaneLockConfig | null;
}

const PREFS_KEY = 'f2.terminal.prefs';

const DEFAULT_PREFS: TerminalPreferences = {
  leftHanded: false,
  hapticsEnabled: true,
  audioEnabled: false,
  wakeLockEnabled: true,
  trackNoReps: false,
  laneLock: null,
};

export function loadPreferences(): TerminalPreferences {
  try {
    const raw = localStorage.getItem(PREFS_KEY);
    if (!raw) return { ...DEFAULT_PREFS };
    const parsed: unknown = JSON.parse(raw);
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
      return { ...DEFAULT_PREFS };
    }
    const obj = parsed as Record<string, unknown>;
    const rawLock = obj.laneLock;
    let laneLock: LaneLockConfig | null = null;
    if (rawLock && typeof rawLock === 'object' && !Array.isArray(rawLock)) {
      const lockObj = rawLock as Record<string, unknown>;
      if (
        typeof lockObj.arenaId === 'number' &&
        Number.isFinite(lockObj.arenaId) &&
        typeof lockObj.laneNumber === 'number' &&
        Number.isInteger(lockObj.laneNumber) &&
        lockObj.laneNumber >= 1 &&
        typeof lockObj.arenaName === 'string'
      ) {
        laneLock = {
          arenaId: lockObj.arenaId,
          arenaName: lockObj.arenaName,
          laneNumber: lockObj.laneNumber,
        };
      }
    }
    return {
      leftHanded: typeof obj.leftHanded === 'boolean' ? obj.leftHanded : false,
      hapticsEnabled: typeof obj.hapticsEnabled === 'boolean' ? obj.hapticsEnabled : true,
      audioEnabled: typeof obj.audioEnabled === 'boolean' ? obj.audioEnabled : false,
      wakeLockEnabled: typeof obj.wakeLockEnabled === 'boolean' ? obj.wakeLockEnabled : true,
      trackNoReps: typeof obj.trackNoReps === 'boolean' ? obj.trackNoReps : false,
      laneLock,
    };
  } catch {
    return { ...DEFAULT_PREFS };
  }
}

export function savePreferences(prefs: TerminalPreferences): void {
  try {
    localStorage.setItem(PREFS_KEY, JSON.stringify(prefs));
  } catch {
    // ignore storage failures
  }
}

export function compareHeatsChronologically(a: HeatResponse, b: HeatResponse): number {
  const ta = a.scheduledStartTime ? Date.parse(a.scheduledStartTime) : Number.NaN;
  const tb = b.scheduledStartTime ? Date.parse(b.scheduledStartTime) : Number.NaN;
  const hasTa = !Number.isNaN(ta);
  const hasTb = !Number.isNaN(tb);
  if (hasTa && hasTb && ta !== tb) return ta - tb;
  if (hasTa !== hasTb) return hasTa ? -1 : 1;
  if (a.eventNumber !== b.eventNumber) return a.eventNumber - b.eventNumber;
  if (a.heatNumber !== b.heatNumber) return a.heatNumber - b.heatNumber;
  return a.id - b.id;
}

/**
 * Picks the next chronological uncompleted heat on the locked Arena+Lane station,
 * working cleanly across workout boundaries where heatNumber resets to 1 (AUD-17).
 */
export function findNextLockedHeat(
  heats: HeatResponse[],
  activeHeat: HeatResponse | null,
  laneLock: LaneLockConfig | null
): { heatId: number; heatNumber: number; laneNumber: number } | null {
  if (!laneLock || !activeHeat) return null;
  if (activeHeat.arenaId !== laneLock.arenaId) return null;

  const eligible = heats
    .filter(
      (h) =>
        h.id !== activeHeat.id &&
        h.arenaId === laneLock.arenaId &&
        h.timer.status !== 'COMPLETED' &&
        h.lanes.some((l) => l.laneNumber === laneLock.laneNumber && l.participantId != null)
    )
    .sort(compareHeatsChronologically);

  const next = eligible.find((h) => compareHeatsChronologically(h, activeHeat) > 0) ?? null;
  return next
    ? {
        heatId: next.id,
        heatNumber: next.heatNumber,
        laneNumber: laneLock.laneNumber,
      }
    : null;
}

/* Haptic patterns */
export function triggerHaptic(kind: 'rep' | 'norep' | 'milestone' | 'finish', enabled: boolean): void {
  if (!enabled || typeof navigator === 'undefined' || typeof navigator.vibrate !== 'function') return;
  try {
    switch (kind) {
      case 'rep':
        navigator.vibrate(14);
        break;
      case 'norep':
        navigator.vibrate([38, 40, 38]);
        break;
      case 'milestone':
        navigator.vibrate([24, 30, 48]);
        break;
      case 'finish':
        navigator.vibrate([60, 40, 120]);
        break;
    }
  } catch {
    // ignore
  }
}

/* Offline Web Audio synthesizer (zero audio file assets) */
let sharedAudioCtx: AudioContext | null = null;

function getAudioContext(): AudioContext | null {
  if (typeof window === 'undefined') return null;
  const Ctx = window.AudioContext || (window as unknown as { webkitAudioContext?: typeof AudioContext }).webkitAudioContext;
  if (!Ctx) return null;
  if (!sharedAudioCtx) {
    sharedAudioCtx = new Ctx();
  }
  if (sharedAudioCtx.state === 'suspended') {
    sharedAudioCtx.resume().catch(() => {});
  }
  return sharedAudioCtx;
}

export function playAudioCue(kind: 'countdown' | 'go' | 'movement' | 'cap', enabled: boolean): void {
  if (!enabled) return;
  const ctx = getAudioContext();
  if (!ctx) return;
  try {
    const now = ctx.currentTime;
    const osc = ctx.createOscillator();
    const gain = ctx.createGain();
    osc.connect(gain);
    gain.connect(ctx.destination);

    if (kind === 'countdown') {
      osc.type = 'sine';
      osc.frequency.setValueAtTime(660, now);
      gain.gain.setValueAtTime(0.14, now);
      gain.gain.exponentialRampToValueAtTime(0.001, now + 0.14);
      osc.start(now);
      osc.stop(now + 0.15);
    } else if (kind === 'go') {
      osc.type = 'triangle';
      osc.frequency.setValueAtTime(988, now);
      gain.gain.setValueAtTime(0.22, now);
      gain.gain.exponentialRampToValueAtTime(0.001, now + 0.42);
      osc.start(now);
      osc.stop(now + 0.44);
    } else if (kind === 'movement') {
      osc.type = 'sine';
      osc.frequency.setValueAtTime(784, now);
      osc.frequency.setValueAtTime(1046, now + 0.08);
      gain.gain.setValueAtTime(0.12, now);
      gain.gain.exponentialRampToValueAtTime(0.001, now + 0.2);
      osc.start(now);
      osc.stop(now + 0.22);
    } else {
      osc.type = 'sawtooth';
      osc.frequency.setValueAtTime(440, now);
      osc.frequency.linearRampToValueAtTime(330, now + 0.45);
      gain.gain.setValueAtTime(0.16, now);
      gain.gain.exponentialRampToValueAtTime(0.001, now + 0.5);
      osc.start(now);
      osc.stop(now + 0.52);
    }
  } catch {
    // ignore audio failure
  }
}

/* Screen Wake Lock helper */
export class ScreenWakeLockController {
  private sentinel: WakeLockSentinel | null = null;
  private active = false;

  private readonly onVisibilityChange = () => {
    if (this.active && document.visibilityState === 'visible') {
      this.request().catch(() => {});
    }
  };

  async enable(): Promise<boolean> {
    this.active = true;
    document.addEventListener('visibilitychange', this.onVisibilityChange);
    return this.request();
  }

  async disable(): Promise<void> {
    this.active = false;
    document.removeEventListener('visibilitychange', this.onVisibilityChange);
    if (this.sentinel) {
      try {
        await this.sentinel.release();
      } catch {
        // ignore
      }
      this.sentinel = null;
    }
  }

  private async request(): Promise<boolean> {
    if (!this.active || typeof navigator === 'undefined' || !('wakeLock' in navigator)) return false;
    try {
      const acquired = await navigator.wakeLock.request('screen');
      if (!this.active) {
        acquired.release().catch(() => {});
        return false;
      }
      if (this.sentinel && this.sentinel !== acquired) {
        this.sentinel.release().catch(() => {});
      }
      this.sentinel = acquired;
      return true;
    } catch {
      return false;
    }
  }
}
