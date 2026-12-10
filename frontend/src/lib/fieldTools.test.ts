import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { findNextLockedHeat, loadPreferences, ScreenWakeLockController } from './fieldTools';
import type { HeatResponse } from '../types/api';

function createMemoryStorage(): Storage {
  const store = new Map<string, string>();
  return {
    get length() {
      return store.size;
    },
    clear: () => store.clear(),
    getItem: (k: string) => (store.has(k) ? store.get(k)! : null),
    key: (i: number) => Array.from(store.keys())[i] ?? null,
    removeItem: (k: string) => {
      store.delete(k);
    },
    setItem: (k: string, v: string) => {
      store.set(k, String(v));
    },
  };
}

describe('fieldTools (AUD-22)', () => {
  beforeEach(() => {
    vi.stubGlobal('localStorage', createMemoryStorage());
  });

  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('validates malformed preferences and laneLock shapes safely', () => {
    localStorage.setItem(
      'f2.terminal.prefs',
      JSON.stringify({
        leftHanded: 'yes',
        hapticsEnabled: 'nope',
        laneLock: { arenaId: 1, arenaName: 123, laneNumber: 'bad' },
      })
    );
    const prefs = loadPreferences();
    expect(prefs.leftHanded).toBe(false);
    expect(prefs.hapticsEnabled).toBe(true);
    expect(prefs.laneLock).toBeNull();

    localStorage.setItem(
      'f2.terminal.prefs',
      JSON.stringify({
        laneLock: { arenaId: 2, arenaName: 'Main Arena', laneNumber: 4 },
      })
    );
    expect(loadPreferences().laneLock).toEqual({
      arenaId: 2,
      arenaName: 'Main Arena',
      laneNumber: 4,
    });
  });

  it('releases wake lock sentinel immediately if disabled before request resolves', async () => {
    const release = vi.fn().mockResolvedValue(undefined);
    let resolveReq!: (sentinel: { release: () => Promise<void> }) => void;
    const reqPromise = new Promise<{ release: () => Promise<void> }>((r) => {
      resolveReq = r;
    });

    vi.stubGlobal('document', {
      visibilityState: 'visible',
      addEventListener: vi.fn(),
      removeEventListener: vi.fn(),
    });
    vi.stubGlobal('navigator', {
      wakeLock: {
        request: vi.fn().mockReturnValue(reqPromise),
      },
    });

    const ctrl = new ScreenWakeLockController();
    const enablePromise = ctrl.enable();
    await ctrl.disable();
    resolveReq({ release });

    const enabled = await enablePromise;
    expect(enabled).toBe(false);
    expect(release).toHaveBeenCalledTimes(1);
  });

  it('picks next chronological heat across workout boundaries where heatNumber resets to 1 (AUD-17)', () => {
    const mkHeat = (
      id: number,
      arenaId: number,
      eventNumber: number,
      heatNumber: number,
      scheduledStartTime: string,
      status: 'SCHEDULED' | 'RUNNING' | 'COMPLETED' = 'SCHEDULED'
    ): HeatResponse =>
      ({
        id,
        workoutId: eventNumber * 10,
        eventNumber,
        workoutName: `Event ${eventNumber}`,
        divisionId: 1,
        divisionName: 'RX',
        arenaId,
        arenaName: `Arena ${arenaId}`,
        heatNumber,
        name: `Heat ${heatNumber}`,
        scheduledStartTime,
        durationMinutes: 15,
        timer: {
          status,
          countdownSeconds: 10,
          timerStartedAt: null,
          timerPausedAt: null,
          accumulatedPausedMillis: 0,
          timerStoppedAt: null,
          elapsedMillis: 0,
          serverTime: scheduledStartTime,
        },
        lanes: [{ id: id * 10, laneNumber: 1, participantId: 100 + id }],
      }) as HeatResponse;

    const e1h3 = mkHeat(3, 1, 1, 3, '2026-12-09T09:40:00', 'RUNNING');
    const e2h2 = mkHeat(5, 1, 2, 2, '2026-12-09T10:50:00');
    const e2h1 = mkHeat(4, 1, 2, 1, '2026-12-09T10:30:00');
    const otherArena = mkHeat(6, 2, 2, 1, '2026-12-09T10:00:00');

    const lock = { arenaId: 1, arenaName: 'Arena 1', laneNumber: 1 };

    // Out-of-order heats list: Event 1 Heat 3 -> must pick Event 2 Heat 1 (10:30), NOT skip it!
    const next = findNextLockedHeat([e2h2, otherArena, e1h3, e2h1], e1h3, lock);
    expect(next).toEqual({ heatId: 4, heatNumber: 1, laneNumber: 1 });

    // Viewing a different arena than the locked station returns null
    expect(findNextLockedHeat([e2h2, otherArena, e1h3, e2h1], otherArena, lock)).toBeNull();
  });
});
