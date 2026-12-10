import type {
  ApiErrorDto,
  ArenaResponse,
  AuthMeResponse,
  EventConfigResponse,
  HeatResponse,
  JudgeNoteRequest,
  JudgeNoteResponse,
  JudgeResponse,
  LiveLaneUpdateRequest,
  ScoreResponse,
  SubmitScoreRequest,
  SwapLanesRequest,
  WorkoutResponse,
} from '../types/api';
import { normalizeServerUrl } from './session';

export class ApiError extends Error {
  readonly status: number;
  readonly isNetworkError: boolean;
  readonly payload: ApiErrorDto | null;

  constructor(message: string, status: number, isNetworkError = false, payload: ApiErrorDto | null = null) {
    super(message);
    this.name = 'ApiError';
    this.status = status;
    this.isNetworkError = isNetworkError;
    this.payload = payload;
  }
}

export interface ApiClientConfig {
  serverUrl: string;
  apiKey: string;
  judgeCode?: string;
}

export function formatApiErrorMessage(
  errorPayload: ApiErrorDto | null,
  status: number,
  statusText: string
): string {
  const base = errorPayload?.message || `HTTP ${status} ${statusText}`;
  if (errorPayload?.fieldErrors && Object.keys(errorPayload.fieldErrors).length > 0) {
    const details = Object.entries(errorPayload.fieldErrors)
      .map(([field, msg]) => `${field}: ${msg}`)
      .join('; ');
    return `${base} (${details})`;
  }
  return base;
}

export class F2ApiClient {
  private readonly baseUrl: string;
  private readonly apiKey: string;
  private readonly judgeCode: string;

  constructor(config: ApiClientConfig) {
    this.baseUrl = normalizeServerUrl(config.serverUrl);
    this.apiKey = config.apiKey.trim();
    this.judgeCode = config.judgeCode?.trim() ?? '';
  }

  private buildHeaders(extra?: Record<string, string>): Record<string, string> {
    const headers: Record<string, string> = {
      Accept: 'application/json',
      ...extra,
    };
    if (this.apiKey) {
      headers['X-API-Key'] = this.apiKey;
    }
    if (this.judgeCode) {
      headers['X-Judge-Code'] = this.judgeCode;
    }
    return headers;
  }

  private async request<T>(path: string, init: RequestInit = {}, timeoutMs = 9000): Promise<T> {
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), timeoutMs);
    const url = `${this.baseUrl}${path}`;

    try {
      const hasBody = init.body !== undefined;
      const res = await fetch(url, {
        ...init,
        signal: controller.signal,
        headers: this.buildHeaders({
          ...(hasBody ? { 'Content-Type': 'application/json' } : {}),
          ...(init.headers as Record<string, string> | undefined),
        }),
      });

      if (!res.ok) {
        let errorPayload: ApiErrorDto | null = null;
        try {
          errorPayload = (await res.json()) as ApiErrorDto;
        } catch {
          // non-JSON error
        }
        const message = formatApiErrorMessage(errorPayload, res.status, res.statusText);
        throw new ApiError(message, res.status, false, errorPayload);
      }

      if (res.status === 204) {
        return undefined as T;
      }
      return (await res.json()) as T;
    } catch (err) {
      if (err instanceof ApiError) throw err;
      throw new ApiError(
        err instanceof Error ? err.message : 'Network error',
        0,
        true,
        null
      );
    } finally {
      clearTimeout(timer);
    }
  }

  getAuthMe(): Promise<AuthMeResponse> {
    return this.request<AuthMeResponse>('/api/v1/auth/me', { method: 'GET' }, 6000);
  }

  getEventConfig(): Promise<EventConfigResponse> {
    return this.request<EventConfigResponse>('/api/v1/event-config');
  }

  getArenas(activeOnly = true): Promise<ArenaResponse[]> {
    return this.request<ArenaResponse[]>(`/api/v1/arenas?activeOnly=${activeOnly}`);
  }

  getWorkouts(includeDrafts = true): Promise<WorkoutResponse[]> {
    return this.request<WorkoutResponse[]>(`/api/v1/workouts?includeDrafts=${includeDrafts}`);
  }

  getHeats(params?: { workoutId?: number; arenaId?: number; divisionId?: number }): Promise<HeatResponse[]> {
    const qs = new URLSearchParams();
    if (params?.workoutId != null) qs.set('workoutId', String(params.workoutId));
    if (params?.arenaId != null) qs.set('arenaId', String(params.arenaId));
    if (params?.divisionId != null) qs.set('divisionId', String(params.divisionId));
    const query = qs.toString();
    return this.request<HeatResponse[]>(`/api/v1/heats${query ? `?${query}` : ''}`);
  }

  getHeat(id: number): Promise<HeatResponse> {
    return this.request<HeatResponse>(`/api/v1/heats/${id}`);
  }

  getJudges(activeOnly = true): Promise<JudgeResponse[]> {
    return this.request<JudgeResponse[]>(`/api/v1/judges?activeOnly=${activeOnly}`);
  }

  updateLaneLive(heatId: number, laneNumber: number, payload: LiveLaneUpdateRequest): Promise<HeatResponse> {
    return this.request<HeatResponse>(`/api/v1/heats/${heatId}/lanes/${laneNumber}/live-update`, {
      method: 'POST',
      body: JSON.stringify(payload),
    });
  }

  controlTimer(heatId: number, action: string, countdownSeconds?: number): Promise<HeatResponse> {
    const qs = countdownSeconds != null ? `?countdownSeconds=${countdownSeconds}` : '';
    return this.request<HeatResponse>(`/api/v1/heats/${heatId}/timer/${encodeURIComponent(action)}${qs}`, {
      method: 'POST',
    });
  }

  swapLanes(request: SwapLanesRequest): Promise<HeatResponse[]> {
    return this.request<HeatResponse[]>('/api/v1/heats/swap-lanes', {
      method: 'POST',
      body: JSON.stringify(request),
    });
  }

  getScores(params?: { workoutId?: number; participantId?: number }): Promise<ScoreResponse[]> {
    const qs = new URLSearchParams();
    if (params?.workoutId != null) qs.set('workoutId', String(params.workoutId));
    if (params?.participantId != null) qs.set('participantId', String(params.participantId));
    const query = qs.toString();
    return this.request<ScoreResponse[]>(`/api/v1/scores${query ? `?${query}` : ''}`);
  }

  submitScore(payload: SubmitScoreRequest): Promise<ScoreResponse> {
    return this.request<ScoreResponse>('/api/v1/scores', {
      method: 'POST',
      body: JSON.stringify(payload),
    });
  }

  confirmScore(scoreId: number, confirmationPin?: string, staffOverride = false): Promise<ScoreResponse> {
    return this.request<ScoreResponse>(`/api/v1/scores/${scoreId}/confirm`, {
      method: 'POST',
      body: JSON.stringify({ confirmationPin, staffOverride }),
    });
  }

  validateScore(scoreId: number, reason?: string): Promise<ScoreResponse> {
    return this.request<ScoreResponse>(`/api/v1/scores/${scoreId}/validate`, {
      method: 'POST',
      body: JSON.stringify({ reason }),
    });
  }

  lockScore(scoreId: number, reason?: string): Promise<ScoreResponse> {
    return this.request<ScoreResponse>(`/api/v1/scores/${scoreId}/lock`, {
      method: 'POST',
      body: JSON.stringify({ reason }),
    });
  }

  getJudgeNotes(params?: { heatId?: number; workoutId?: number }): Promise<JudgeNoteResponse[]> {
    const qs = new URLSearchParams();
    if (params?.heatId != null) qs.set('heatId', String(params.heatId));
    if (params?.workoutId != null) qs.set('workoutId', String(params.workoutId));
    const query = qs.toString();
    return this.request<JudgeNoteResponse[]>(`/api/v1/judge-notes${query ? `?${query}` : ''}`);
  }

  postJudgeNote(payload: JudgeNoteRequest): Promise<JudgeNoteResponse> {
    return this.request<JudgeNoteResponse>('/api/v1/judge-notes', {
      method: 'POST',
      body: JSON.stringify(payload),
    });
  }
}
