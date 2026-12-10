import { afterEach, describe, expect, it, vi } from 'vitest';

const instances: Array<{
  config: Record<string, unknown>;
  active: boolean;
  connected: boolean;
  webSocket: { close: ReturnType<typeof vi.fn> };
  activate: ReturnType<typeof vi.fn>;
  deactivate: ReturnType<typeof vi.fn>;
  publish: ReturnType<typeof vi.fn>;
  subscribe: ReturnType<typeof vi.fn>;
}> = [];

vi.mock('@stomp/stompjs', () => ({
  Client: vi.fn((config: Record<string, unknown>) => {
    const inst = {
      config,
      active: false,
      connected: false,
      webSocket: { close: vi.fn() },
      activate: vi.fn(function (this: typeof inst) {
        this.active = true;
      }),
      deactivate: vi.fn(function (this: typeof inst) {
        this.active = false;
        this.connected = false;
      }),
      publish: vi.fn(),
      subscribe: vi.fn(() => ({ unsubscribe: vi.fn() })),
    };
    instances.push(inst);
    return inst;
  }),
}));

import {
  F2StompManager,
  LaneLiveUpdateCoalescer,
  type CoalescedLaneUpdate,
} from './stompClient';

describe('F2StompManager (E2E2-1, AUD2-4, AUD-13)', () => {
  afterEach(() => {
    instances.length = 0;
  });

  it('closes half-open socket synchronously on disconnect so publishLaneUpdate immediately returns false (E2E2-1)', () => {
    const onStatusChange = vi.fn();
    const onTransportDrop = vi.fn();
    const mgr = new F2StompManager({
      onStatusChange,
      onHeatUpdate: vi.fn(),
      onJudgeNote: vi.fn(),
      onTransportDrop,
    });

    mgr.connect('http://127.0.0.1:18080', 'key', 'J01');
    const client = instances[0];
    client.connected = true;
    (client.config.onConnect as () => void)();
    expect(mgr.isConnected).toBe(true);
    expect(mgr.publishLaneUpdate(1, 1, { currentReps: 5 })).toBe(true);

    // Simulate abrupt browser offline event calling disconnect()
    mgr.disconnect();
    expect(client.webSocket.close).toHaveBeenCalledTimes(1);
    expect(mgr.isConnected).toBe(false);
    expect(mgr.publishLaneUpdate(1, 1, { currentReps: 6 })).toBe(false);
  });

  it('fires onTransportDrop when WebSocket closes so dead server flips UI offline (AUD2-4)', () => {
    const onStatusChange = vi.fn();
    const onTransportDrop = vi.fn();
    const mgr = new F2StompManager({
      onStatusChange,
      onHeatUpdate: vi.fn(),
      onJudgeNote: vi.fn(),
      onTransportDrop,
    });

    mgr.connect('http://127.0.0.1:18080', 'key', 'J01');
    const client = instances[0];
    client.connected = true;
    (client.config.onConnect as () => void)();

    // Server crashes while Wi-Fi stays up -> WebSocket closes with client.active still true
    client.connected = false;
    (client.config.onWebSocketClose as () => void)();
    expect(onTransportDrop).toHaveBeenCalledTimes(1);
    expect(onStatusChange).toHaveBeenLastCalledWith('connecting');
  });

  it('deactivates and triggers onAuthError without looping on STOMP ERROR frames (AUD-12, AUD-13)', () => {
    const onAuthError = vi.fn();
    const mgr = new F2StompManager({
      onStatusChange: vi.fn(),
      onHeatUpdate: vi.fn(),
      onJudgeNote: vi.fn(),
      onAuthError,
    });

    mgr.connect('http://127.0.0.1:18080', '', '');
    const client = instances[0];
    (client.config.onStompError as (f: { headers: Record<string, string>; body: string }) => void)({
      headers: { message: 'Failed to send message to ExecutorSubscribableChannel' },
      body: '',
    });

    expect(client.deactivate).toHaveBeenCalledTimes(1);
    expect(onAuthError).toHaveBeenCalledTimes(1);
    expect(mgr.isActive).toBe(false);
  });
});

describe('LaneLiveUpdateCoalescer (E2E5-1)', () => {
  afterEach(() => {
    vi.useRealTimers();
  });

  function makeEntry(
    reps: number,
    overrides: Partial<CoalescedLaneUpdate['payload']> = {},
    meta: Partial<Pick<CoalescedLaneUpdate, 'heatId' | 'laneNumber' | 'reqGen'>> = {}
  ): CoalescedLaneUpdate {
    const heatId = meta.heatId ?? 1;
    const laneNumber = meta.laneNumber ?? 1;
    return {
      key: `${heatId}:${laneNumber}`,
      heatId,
      laneNumber,
      label: `H${heatId} · L${laneNumber}`,
      reqGen: meta.reqGen ?? 1,
      payload: {
        liveStatus: 'ACTIVE',
        currentBlockIndex: 0,
        currentRound: 1,
        currentMovementIndex: 0,
        currentReps: reps,
        noRepCount: 0,
        currentWeight: null,
        tiebreakSeconds: null,
        finishTimeSeconds: null,
        ...overrides,
      },
    };
  }

  it('collapses synchronous bursts into one microtask frame and throttles spaced bursts into one trailing latest snapshot', async () => {
    vi.useFakeTimers();
    const published: number[] = [];
    const beforePublishCalls: number[] = [];
    const fallbacks: number[] = [];
    const successes: number[] = [];

    const coalescer = new LaneLiveUpdateCoalescer({
      windowMs: 75,
      canPublish: () => true,
      onBeforePublish: (e) => beforePublishCalls.push(e.payload.currentReps ?? 0),
      publish: (e) => {
        published.push(e.payload.currentReps ?? 0);
        return true;
      },
      onPublishSuccess: (e) => successes.push(e.payload.currentReps ?? 0),
      onFallback: (e) => fallbacks.push(e.payload.currentReps ?? 0),
    });

    // Synchronous 20-tap burst in same JS turn -> collapses to ONE microtask publish (200)
    for (let i = 1; i <= 20; i++) {
      coalescer.enqueue(makeEntry(i * 10));
    }
    expect(published).toEqual([]);
    expect(coalescer.hasPending('1:1')).toBe(true);

    await Promise.resolve();
    expect(published).toEqual([200]);
    expect(beforePublishCalls).toEqual([200]);
    expect(successes).toEqual([200]);
    expect(coalescer.hasPending('1:1')).toBe(false);

    // Rapid spaced taps within 75ms window -> held until trailing edge, publishes ONLY latest (250)
    vi.advanceTimersByTime(10);
    coalescer.enqueue(makeEntry(210));
    vi.advanceTimersByTime(10);
    coalescer.enqueue(makeEntry(220));
    vi.advanceTimersByTime(10);
    coalescer.enqueue(makeEntry(250));
    expect(published).toEqual([200]);
    expect(coalescer.hasPending('1:1')).toBe(true);

    vi.advanceTimersByTime(44);
    expect(published).toEqual([200]);
    vi.advanceTimersByTime(1);
    expect(published).toEqual([200, 250]);
    expect(beforePublishCalls).toEqual([200, 250]);
    expect(coalescer.hasPending('1:1')).toBe(false);
    expect(fallbacks).toEqual([]);
  });

  it('flushes immediately on milestone transitions (FINISHED, tiebreak, block switch, weight) and flushAll', async () => {
    vi.useFakeTimers();
    const published: CoalescedLaneUpdate['payload'][] = [];

    const coalescer = new LaneLiveUpdateCoalescer({
      windowMs: 75,
      canPublish: () => true,
      publish: (e) => {
        published.push(e.payload);
        return true;
      },
      onFallback: vi.fn(),
    });

    // Leading tap via microtask
    coalescer.enqueue(makeEntry(10));
    await Promise.resolve();
    expect(published).toHaveLength(1);

    // Next tap coalesced in trailing window, then FINISHED flushes immediately cancelling timer
    vi.advanceTimersByTime(10);
    coalescer.enqueue(makeEntry(20));
    expect(coalescer.hasPending('1:1')).toBe(true);
    coalescer.enqueue(makeEntry(20, { liveStatus: 'FINISHED', finishTimeSeconds: 95.2 }));
    expect(published).toHaveLength(2);
    expect(published[1].liveStatus).toBe('FINISHED');
    expect(coalescer.hasPending('1:1')).toBe(false);

    // No stray trailing publish after 75ms
    vi.advanceTimersByTime(100);
    expect(published).toHaveLength(2);

    // Block switch & weight & tiebreak also flush immediately
    coalescer.enqueue(makeEntry(0, { liveStatus: 'ACTIVE', currentBlockIndex: 1 }));
    expect(published).toHaveLength(3);
    expect(published[2].currentBlockIndex).toBe(1);

    coalescer.enqueue(makeEntry(1, { liveStatus: 'ACTIVE', currentBlockIndex: 1, currentWeight: 102.5 }));
    expect(published).toHaveLength(4);
    expect(published[3].currentWeight).toBe(102.5);

    coalescer.enqueue(
      makeEntry(1, { liveStatus: 'ACTIVE', currentBlockIndex: 1, currentWeight: 102.5, tiebreakSeconds: 120 })
    );
    expect(published).toHaveLength(5);
    expect(published[4].tiebreakSeconds).toBe(120);

    // Pending trailing rep flushes immediately on navigate/unmount via flushAll()
    vi.advanceTimersByTime(5);
    coalescer.enqueue(
      makeEntry(2, { liveStatus: 'ACTIVE', currentBlockIndex: 1, currentWeight: 102.5, tiebreakSeconds: 120 })
    );
    expect(published).toHaveLength(5);
    coalescer.flushAll();
    expect(published).toHaveLength(6);
    expect(published[5].currentReps).toBe(2);
  });

  it('enqueues pending coalesced snapshot to offline fallback on transport drop or failed publish', async () => {
    vi.useFakeTimers();
    let online = true;
    const published: number[] = [];
    const fallbacks: number[] = [];

    const coalescer = new LaneLiveUpdateCoalescer({
      windowMs: 75,
      canPublish: () => online,
      publish: (e) => {
        if (!online) return false;
        published.push(e.payload.currentReps ?? 0);
        return true;
      },
      onFallback: (e) => fallbacks.push(e.payload.currentReps ?? 0),
    });

    coalescer.enqueue(makeEntry(10));
    await Promise.resolve();
    expect(published).toEqual([10]);

    // Queue trailing tap, then transport drops before 75ms window expires
    vi.advanceTimersByTime(20);
    coalescer.enqueue(makeEntry(15));
    expect(coalescer.hasPending('1:1')).toBe(true);

    online = false;
    coalescer.flushAllToFallback();
    expect(coalescer.hasPending('1:1')).toBe(false);
    expect(fallbacks).toEqual([15]);

    // Subsequent taps while offline go straight to fallback without timer delay
    coalescer.enqueue(makeEntry(16));
    expect(fallbacks).toEqual([15, 16]);

    // Trailing timer firing when socket returns false also falls back safely
    online = true;
    const failingCoalescer = new LaneLiveUpdateCoalescer({
      windowMs: 75,
      canPublish: () => true,
      publish: () => false,
      onFallback: (e) => fallbacks.push(e.payload.currentReps ?? 0),
    });
    failingCoalescer.enqueue(makeEntry(30));
    await Promise.resolve();
    expect(fallbacks).toEqual([15, 16, 30]);
  });

  it('cancels pending coalesced snapshots cleanly on heat reset, disconnect, or stale sessionGen', async () => {
    vi.useFakeTimers();
    let currentGen = 1;
    const published: number[] = [];
    const fallbacks: number[] = [];

    const coalescer = new LaneLiveUpdateCoalescer({
      windowMs: 75,
      canPublish: () => true,
      isStale: (e) => e.reqGen !== currentGen,
      publish: (e) => {
        published.push(e.payload.currentReps ?? 0);
        return true;
      },
      onFallback: (e) => fallbacks.push(e.payload.currentReps ?? 0),
    });

    // Leading tap on Heat 2 Lane 1 and Heat 3 Lane 1
    coalescer.enqueue(makeEntry(10, {}, { heatId: 2, laneNumber: 1, reqGen: 1 }));
    coalescer.enqueue(makeEntry(10, {}, { heatId: 3, laneNumber: 1, reqGen: 1 }));
    await Promise.resolve();
    expect(published).toEqual([10, 10]);

    // Queue trailing taps on both heats, then reset ONLY Heat 2
    vi.advanceTimersByTime(10);
    coalescer.enqueue(makeEntry(20, {}, { heatId: 2, laneNumber: 1, reqGen: 1 }));
    coalescer.enqueue(makeEntry(30, {}, { heatId: 3, laneNumber: 1, reqGen: 1 }));
    coalescer.cancelForHeat(2);
    expect(coalescer.hasPending('2:1')).toBe(false);
    expect(coalescer.hasPending('3:1')).toBe(true);

    vi.advanceTimersByTime(75);
    // Only Heat 3's update published; reset Heat 2 was cancelled without fallback
    expect(published).toEqual([10, 10, 30]);
    expect(fallbacks).toEqual([]);

    // Queue trailing tap, then session disconnects (gen bumps + cancelAll)
    vi.advanceTimersByTime(10);
    coalescer.enqueue(makeEntry(40, {}, { heatId: 3, laneNumber: 1, reqGen: 1 }));
    currentGen = 2;
    coalescer.cancelAll();
    vi.advanceTimersByTime(100);
    expect(published).toEqual([10, 10, 30]);
    expect(fallbacks).toEqual([]);
  });
});
