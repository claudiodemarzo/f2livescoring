import { Client, type StompSubscription } from '@stomp/stompjs';
import type {
  HeatResponse,
  JudgeNoteRequest,
  JudgeNoteResponse,
  LiveLaneUpdateRequest,
} from '../types/api';
import { normalizeServerUrl } from './session';

export type WsConnectionState = 'disconnected' | 'connecting' | 'connected';

export interface StompManagerCallbacks {
  onStatusChange: (state: WsConnectionState) => void;
  onHeatUpdate: (heat: HeatResponse) => void;
  onJudgeNote: (note: JudgeNoteResponse) => void;
  onAuthError?: (message: string) => void;
  onTransportDrop?: () => void;
}

export function buildWsUrl(serverUrl: string): string {
  const normalized = normalizeServerUrl(serverUrl);
  if (normalized) {
    const wsBase = normalized.replace(/^http:\/\//i, 'ws://').replace(/^https:\/\//i, 'wss://');
    return `${wsBase}/ws`;
  }
  const proto = window.location.protocol === 'https:' ? 'wss:' : 'ws:';
  return `${proto}//${window.location.host}/ws`;
}

export class F2StompManager {
  private client: Client | null = null;
  private state: WsConnectionState = 'disconnected';
  private activeHeatId: number | null = null;
  private heatSub: StompSubscription | null = null;
  private notesSub: StompSubscription | null = null;
  private callbacks: StompManagerCallbacks;

  constructor(callbacks: StompManagerCallbacks) {
    this.callbacks = callbacks;
  }

  get isConnected(): boolean {
    return this.state === 'connected' && Boolean(this.client?.connected);
  }

  get isActive(): boolean {
    return this.state === 'connected' || this.state === 'connecting';
  }

  connect(serverUrl: string, apiKey: string, judgeCode: string): void {
    this.disconnect();
    this.setState('connecting');

    const connectHeaders: Record<string, string> = {};
    if (apiKey.trim()) connectHeaders['X-API-Key'] = apiKey.trim();
    if (judgeCode.trim()) connectHeaders['X-Judge-Code'] = judgeCode.trim();

    const client = new Client({
      brokerURL: buildWsUrl(serverUrl),
      connectHeaders,
      reconnectDelay: 2500,
      heartbeatIncoming: 10000,
      heartbeatOutgoing: 10000,
      onConnect: () => {
        if (this.client !== client) return;
        this.setState('connected');
        this.subscribeNotes();
        if (this.activeHeatId != null) {
          this.subscribeHeat(this.activeHeatId);
        }
      },
      onDisconnect: () => {
        if (this.client !== client) return;
        this.heatSub = null;
        this.notesSub = null;
        this.setState('disconnected');
      },
      onWebSocketClose: () => {
        if (this.client !== client) return;
        this.heatSub = null;
        this.notesSub = null;
        this.setState(client.active ? 'connecting' : 'disconnected');
        this.callbacks.onTransportDrop?.();
      },
      onStompError: (frame) => {
        if (this.client !== client) return;
        const msg = frame.headers?.message || frame.body || 'STOMP authorization error';
        this.heatSub = null;
        this.notesSub = null;
        this.client = null;
        client.deactivate();
        this.setState('disconnected');
        this.callbacks.onAuthError?.(msg);
      },
    });

    this.client = client;
    client.activate();
  }

  disconnect(): void {
    this.safeUnsubscribe(this.heatSub);
    this.heatSub = null;
    this.safeUnsubscribe(this.notesSub);
    this.notesSub = null;
    const old = this.client;
    this.client = null;
    if (old) {
      try {
        old.webSocket?.close();
      } catch {
        // ignore close errors on half-open sockets
      }
      old.deactivate();
    }
    this.setState('disconnected');
  }

  watchHeat(heatId: number | null): void {
    if (this.activeHeatId === heatId && this.heatSub) return;
    this.safeUnsubscribe(this.heatSub);
    this.heatSub = null;
    this.activeHeatId = heatId;
    if (heatId != null && this.client?.connected) {
      this.subscribeHeat(heatId);
    }
  }

  publishLaneUpdate(heatId: number, laneNumber: number, payload: LiveLaneUpdateRequest): boolean {
    if (!this.client?.connected) return false;
    try {
      this.client.publish({
        destination: `/app/heats/${heatId}/lanes/${laneNumber}/update`,
        body: JSON.stringify(payload),
      });
      return true;
    } catch {
      return false;
    }
  }

  publishTimerCommand(heatId: number, action: string, countdownSeconds?: number): boolean {
    if (!this.client?.connected) return false;
    try {
      this.client.publish({
        destination: `/app/heats/${heatId}/timer`,
        body: JSON.stringify({ action, countdownSeconds }),
      });
      return true;
    } catch {
      return false;
    }
  }

  publishJudgeNote(payload: JudgeNoteRequest): boolean {
    if (!this.client?.connected) return false;
    try {
      this.client.publish({
        destination: '/app/judge-notes',
        body: JSON.stringify(payload),
      });
      return true;
    } catch {
      return false;
    }
  }

  private safeUnsubscribe(sub: StompSubscription | null): void {
    if (!sub) return;
    try {
      sub.unsubscribe();
    } catch {
      // ignore if transport already closed
    }
  }

  private subscribeHeat(heatId: number): void {
    if (!this.client?.connected) return;
    this.safeUnsubscribe(this.heatSub);
    this.heatSub = this.client.subscribe(`/topic/heats/${heatId}`, (frame) => {
      try {
        const parsed = JSON.parse(frame.body) as HeatResponse;
        this.callbacks.onHeatUpdate(parsed);
      } catch {
        // ignore malformed frame
      }
    });
  }

  private subscribeNotes(): void {
    if (!this.client?.connected) return;
    this.safeUnsubscribe(this.notesSub);
    this.notesSub = this.client.subscribe('/topic/judge-notes', (frame) => {
      try {
        const parsed = JSON.parse(frame.body) as JudgeNoteResponse;
        this.callbacks.onJudgeNote(parsed);
      } catch {
        // ignore malformed frame
      }
    });
  }

  private setState(next: WsConnectionState): void {
    if (this.state !== next) {
      this.state = next;
      this.callbacks.onStatusChange(next);
    }
  }
}

const TERMINAL_LIVE_STATUSES = new Set(['FINISHED', 'CAPPED', 'DNS', 'DNF']);

export interface CoalescedLaneUpdate {
  key: string; // `${heatId}:${laneNumber}`
  heatId: number;
  laneNumber: number;
  label: string;
  payload: LiveLaneUpdateRequest;
  reqGen: number;
}

export interface LaneLiveUpdateCoalescerOptions {
  windowMs?: number;
  canPublish: () => boolean;
  isStale?: (entry: CoalescedLaneUpdate) => boolean;
  onBeforePublish?: (entry: CoalescedLaneUpdate) => void;
  publish: (entry: CoalescedLaneUpdate) => boolean;
  onPublishSuccess?: (entry: CoalescedLaneUpdate) => void;
  onFallback: (entry: CoalescedLaneUpdate) => void;
  now?: () => number;
}

/**
 * Identifies terminal or structural transitions that must bypass trailing coalescing
 * and flush immediately to the server (E2E5-1).
 */
export function isMilestoneLiveUpdate(
  next: LiveLaneUpdateRequest,
  prevSent: LiveLaneUpdateRequest | undefined
): boolean {
  if (next.liveStatus && TERMINAL_LIVE_STATUSES.has(next.liveStatus)) return true;
  if (!prevSent) return false;
  if (
    prevSent.liveStatus &&
    TERMINAL_LIVE_STATUSES.has(prevSent.liveStatus) &&
    prevSent.liveStatus !== next.liveStatus
  ) {
    return true;
  }
  if (next.currentBlockIndex !== prevSent.currentBlockIndex) return true;
  if (next.currentWeight !== prevSent.currentWeight) return true;
  if (next.tiebreakSeconds !== prevSent.tiebreakSeconds) return true;
  return false;
}

interface LaneCoalesceSlot {
  pending: CoalescedLaneUpdate | null;
  timerId: ReturnType<typeof setTimeout> | null;
  microtaskToken: number;
  microtaskScheduled: boolean;
  lastSentAt: number;
  lastSentPayload: LiveLaneUpdateRequest | undefined;
}

/**
 * Per-lane STOMP live-update coalescer (microtask-leading + trailing throttle window)
 * so rapid burst taps collapse into ordered authoritative snapshots instead of racing
 * inside Spring's multi-threaded clientInboundChannel (E2E5-1).
 */
export class LaneLiveUpdateCoalescer {
  private readonly windowMs: number;
  private readonly options: LaneLiveUpdateCoalescerOptions;
  private readonly nowFn: () => number;
  private readonly slots = new Map<string, LaneCoalesceSlot>();

  constructor(options: LaneLiveUpdateCoalescerOptions) {
    this.options = options;
    this.windowMs = options.windowMs ?? 75;
    this.nowFn = options.now ?? (() => Date.now());
  }

  enqueue(entry: CoalescedLaneUpdate): void {
    if (this.options.isStale?.(entry)) return;
    let slot = this.slots.get(entry.key);
    if (!slot) {
      slot = {
        pending: null,
        timerId: null,
        microtaskToken: 0,
        microtaskScheduled: false,
        lastSentAt: -Infinity,
        lastSentPayload: undefined,
      };
      this.slots.set(entry.key, slot);
    }

    if (!this.options.canPublish()) {
      this.clearSchedule(slot);
      slot.pending = null;
      this.options.onFallback(entry);
      return;
    }

    const milestone = isMilestoneLiveUpdate(entry.payload, slot.lastSentPayload);
    slot.pending = entry;

    if (milestone) {
      this.flushSlotNow(slot);
      return;
    }

    const elapsed = this.nowFn() - slot.lastSentAt;
    if (elapsed >= this.windowMs && slot.timerId === null) {
      if (!slot.microtaskScheduled) {
        slot.microtaskScheduled = true;
        const token = ++slot.microtaskToken;
        queueMicrotask(() => {
          if (slot.microtaskToken !== token) return;
          slot.microtaskScheduled = false;
          this.flushSlotNow(slot);
        });
      }
      return;
    }

    if (slot.timerId === null && !slot.microtaskScheduled) {
      const delay = Math.max(1, this.windowMs - Math.max(0, elapsed));
      slot.timerId = setTimeout(() => {
        slot.timerId = null;
        this.flushSlotNow(slot);
      }, delay);
    }
  }

  hasPending(key: string): boolean {
    return Boolean(this.slots.get(key)?.pending);
  }

  flushAll(): void {
    for (const slot of this.slots.values()) {
      if (slot.pending) {
        this.flushSlotNow(slot);
      }
    }
  }

  flushAllToFallback(): void {
    for (const slot of this.slots.values()) {
      this.clearSchedule(slot);
      const entry = slot.pending;
      slot.pending = null;
      if (entry && !this.options.isStale?.(entry)) {
        this.options.onFallback(entry);
      }
    }
  }

  cancelForHeat(heatId: number): void {
    const prefix = `${heatId}:`;
    for (const [key, slot] of this.slots.entries()) {
      if (key.startsWith(prefix)) {
        this.clearSchedule(slot);
        slot.pending = null;
        this.slots.delete(key);
      }
    }
  }

  cancelAll(): void {
    for (const slot of this.slots.values()) {
      this.clearSchedule(slot);
      slot.pending = null;
    }
    this.slots.clear();
  }

  private clearSchedule(slot: LaneCoalesceSlot): void {
    if (slot.timerId !== null) {
      clearTimeout(slot.timerId);
      slot.timerId = null;
    }
    if (slot.microtaskScheduled) {
      slot.microtaskScheduled = false;
    }
    slot.microtaskToken += 1;
  }

  private flushSlotNow(slot: LaneCoalesceSlot): void {
    this.clearSchedule(slot);
    const entry = slot.pending;
    slot.pending = null;
    if (!entry || this.options.isStale?.(entry)) return;

    this.options.onBeforePublish?.(entry);
    const sent = this.options.canPublish() && this.options.publish(entry);
    if (sent) {
      slot.lastSentAt = this.nowFn();
      slot.lastSentPayload = entry.payload;
      this.options.onPublishSuccess?.(entry);
    } else {
      this.options.onFallback(entry);
    }
  }
}
