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
        this.setState('connected');
        this.subscribeNotes();
        if (this.activeHeatId != null) {
          this.subscribeHeat(this.activeHeatId);
        }
      },
      onDisconnect: () => {
        this.setState('disconnected');
      },
      onWebSocketClose: () => {
        this.setState(client.active ? 'connecting' : 'disconnected');
      },
      onStompError: () => {
        this.setState('disconnected');
      },
    });

    this.client = client;
    client.activate();
  }

  disconnect(): void {
    this.heatSub?.unsubscribe();
    this.heatSub = null;
    this.notesSub?.unsubscribe();
    this.notesSub = null;
    if (this.client) {
      this.client.deactivate();
      this.client = null;
    }
    this.setState('disconnected');
  }

  watchHeat(heatId: number | null): void {
    if (this.activeHeatId === heatId && this.heatSub) return;
    this.heatSub?.unsubscribe();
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

  private subscribeHeat(heatId: number): void {
    if (!this.client?.connected) return;
    this.heatSub?.unsubscribe();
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
    this.notesSub?.unsubscribe();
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
