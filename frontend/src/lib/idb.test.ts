import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { clearMemoryForTests, kvDelete, kvGet, kvSet, outboxDelete, outboxGetAll, outboxPut } from './idb';

describe('idb resilience (AUD-16)', () => {
  beforeEach(async () => {
    await clearMemoryForTests();
  });

  afterEach(async () => {
    vi.unstubAllGlobals();
    await clearMemoryForTests();
  });

  it('resolves write transactions on tx.onabort instead of hanging', async () => {
    const mockDb = {
      onclose: null as null | (() => void),
      onversionchange: null as null | (() => void),
      close: vi.fn(),
      transaction: vi.fn(() => {
        const tx: Record<string, unknown> = {
          oncomplete: null,
          onerror: null,
          onabort: null,
          objectStore: () => ({
            put: () => {
              queueMicrotask(() => (tx.onabort as (() => void) | null)?.());
            },
          }),
        };
        return tx;
      }),
    };

    vi.stubGlobal('indexedDB', {
      open: vi.fn(() => {
        const req: Record<string, unknown> = { result: mockDb };
        queueMicrotask(() => (req.onsuccess as (() => void) | null)?.());
        return req;
      }),
    });

    await expect(kvSet('test:abort', { ok: true })).resolves.toBeUndefined();
    await expect(outboxPut({ key: 'live:1:1', reps: 10 })).resolves.toBeUndefined();
  });

  it('resets dbPromise on db.onclose and req.onblocked so subsequent calls reopen IndexedDB', async () => {
    let openCount = 0;
    const dbs: Array<{
      onclose: null | (() => void);
      onversionchange: null | (() => void);
      close: ReturnType<typeof vi.fn>;
      transaction: ReturnType<typeof vi.fn>;
    }> = [];

    const openMock = vi.fn(() => {
      openCount++;
      const req: Record<string, unknown> = {};
      if (openCount === 1) {
        // First open is blocked -> must resolve null and reset cached dbPromise
        queueMicrotask(() => (req.onblocked as (() => void) | null)?.());
        return req;
      }
      const db = {
        onclose: null as null | (() => void),
        onversionchange: null as null | (() => void),
        close: vi.fn(),
        transaction: vi.fn(() => {
          const tx: Record<string, unknown> = {
            oncomplete: null,
            onerror: null,
            onabort: null,
            objectStore: () => ({
              get: () => {
                const getReq: Record<string, unknown> = { result: `from-db-${openCount}` };
                queueMicrotask(() => (getReq.onsuccess as (() => void) | null)?.());
                return getReq;
              },
            }),
          };
          return tx;
        }),
      };
      dbs.push(db);
      req.result = db;
      queueMicrotask(() => (req.onsuccess as (() => void) | null)?.());
      return req;
    });

    vi.stubGlobal('indexedDB', { open: openMock });

    // 1st call hits onblocked -> falls back safely
    expect(await kvGet('k')).toBeNull();
    // 2nd call reopens IndexedDB -> succeeds
    expect(await kvGet('k')).toBe('from-db-2');
    expect(openMock).toHaveBeenCalledTimes(2);

    // Simulate iOS Safari closing idle DB connection
    dbs[0].onclose?.();
    // 3rd call must reopen instead of reusing dead handle
    expect(await kvGet('k')).toBe('from-db-3');
    expect(openMock).toHaveBeenCalledTimes(3);
  });

  it('keeps memory fallback outbox items visible in outboxGetAll when IDB put fails with QuotaExceededError (AUD2-9)', async () => {
    const mockDb = {
      onclose: null as null | (() => void),
      onversionchange: null as null | (() => void),
      close: vi.fn(),
      transaction: vi.fn((_store: string, mode: string) => {
        const tx: Record<string, unknown> = {
          oncomplete: null,
          onerror: null,
          onabort: null,
          objectStore: () =>
            mode === 'readwrite'
              ? {
                  put: () => {
                    queueMicrotask(() => (tx.onerror as (() => void) | null)?.());
                  },
                }
              : {
                  getAll: () => {
                    const req: Record<string, unknown> = { result: [] };
                    queueMicrotask(() => (req.onsuccess as (() => void) | null)?.());
                    return req;
                  },
                },
        };
        return tx;
      }),
    };

    vi.stubGlobal('indexedDB', {
      open: vi.fn(() => {
        const req: Record<string, unknown> = { result: mockDb };
        queueMicrotask(() => (req.onsuccess as (() => void) | null)?.());
        return req;
      }),
    });

    await outboxPut({ key: 'score:10:20', summaryText: '04:12' });
    const all = await outboxGetAll<{ key: string; summaryText: string }>();
    expect(all).toHaveLength(1);
    expect(all[0].key).toBe('score:10:20');
  });

  it('preserves memory fallback writes and deletes after transient openDb() null/onblocked recovery (AUD3-7)', async () => {
    let openCalls = 0;
    const mockDb = {
      onclose: null as null | (() => void),
      onversionchange: null as null | (() => void),
      close: vi.fn(),
      transaction: vi.fn(() => ({
        oncomplete: null,
        onerror: null,
        onabort: null,
        objectStore: () => ({
          get: (key: string) => {
            const req: Record<string, unknown> = {
              result: key === 'deleted:key' ? 'stale-in-db' : undefined,
            };
            queueMicrotask(() => (req.onsuccess as (() => void) | null)?.());
            return req;
          },
          getAll: () => {
            const req: Record<string, unknown> = {
              result: [{ key: 'live:deleted', summaryText: 'stale' }],
            };
            queueMicrotask(() => (req.onsuccess as (() => void) | null)?.());
            return req;
          },
        }),
      })),
    };

    vi.stubGlobal('indexedDB', {
      open: vi.fn(() => {
        openCalls++;
        const req: Record<string, unknown> = {};
        if (openCalls <= 4) {
          // Transient onblocked during initial writes/deletes
          queueMicrotask(() => (req.onblocked as (() => void) | null)?.());
        } else {
          req.result = mockDb;
          queueMicrotask(() => (req.onsuccess as (() => void) | null)?.());
        }
        return req;
      }),
    });

    // Writes & deletes during transient openDb() === null
    await outboxPut({ key: 'score:99:1', summaryText: '03:55' });
    await outboxDelete('live:deleted');
    await kvSet('draft:1:1', { currentReps: 12 });
    await kvDelete('deleted:key');

    // Subsequent reads after IDB recovers must still merge memory-only writes & hide deleted keys
    const all = await outboxGetAll<{ key: string; summaryText: string }>();
    expect(all).toHaveLength(1);
    expect(all[0].key).toBe('score:99:1');
    expect(await kvGet<{ currentReps: number }>('draft:1:1')).toEqual({ currentReps: 12 });
    expect(await kvGet<string>('deleted:key')).toBeNull();
  });
});
