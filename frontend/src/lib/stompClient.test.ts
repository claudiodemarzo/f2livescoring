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

import { F2StompManager } from './stompClient';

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
