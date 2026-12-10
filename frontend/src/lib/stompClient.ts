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
