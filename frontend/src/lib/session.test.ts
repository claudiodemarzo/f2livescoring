import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { loadSession, saveSession, type SessionConfig } from './session';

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

describe('session storage validation (E2E-3 / AUD-22)', () => {
  beforeEach(() => {
    vi.stubGlobal('localStorage', createMemoryStorage());
  });

  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('rejects non-string apiKey or invalid role without throwing', () => {
    localStorage.setItem('f2.terminal.session', '{"role":"JUDGE","apiKey":12345}');
    expect(loadSession()).toBeNull();

    localStorage.setItem('f2.terminal.session', '{"role":"SUPERUSER","apiKey":"abc"}');
    expect(loadSession()).toBeNull();

    localStorage.setItem('f2.terminal.session', 'null');
    expect(loadSession()).toBeNull();

    localStorage.setItem('f2.terminal.session', '[{"role":"JUDGE"}]');
    expect(loadSession()).toBeNull();

    localStorage.setItem('f2.terminal.session', '{"role":"JUDGE","serverUrl":42}');
    expect(loadSession()).toBeNull();
  });

  it('loads valid saved sessions and normalizes trailing slashes', () => {
    const valid: SessionConfig = {
      serverUrl: 'http://192.168.1.5:8080///',
      apiKey: 'f2-judge-dev-key',
      judgeCode: 'J01',
      judgeName: 'Alex Judge',
      role: 'JUDGE',
      securityEnabled: true,
      canJudge: true,
      canHeadJudge: false,
      canAdmin: false,
    };
    saveSession(valid);
    const loaded = loadSession();
    expect(loaded).toEqual({
      ...valid,
      serverUrl: 'http://192.168.1.5:8080',
    });
  });
});
