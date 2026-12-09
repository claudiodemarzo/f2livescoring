import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { loadPreferences, ScreenWakeLockController } from './fieldTools';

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
});
