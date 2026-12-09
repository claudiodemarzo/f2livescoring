import type { AuthMeResponse, Role } from '../types/api';

export interface SessionConfig {
  serverUrl: string; // empty string => same-origin
  apiKey: string;
  judgeCode: string;
  judgeName: string;
  role: Role;
  securityEnabled: boolean;
  canJudge: boolean;
  canHeadJudge: boolean;
  canAdmin: boolean;
}

const SESSION_KEY = 'f2.terminal.session';

export function normalizeServerUrl(url: string): string {
  const trimmed = url.trim();
  if (!trimmed) return '';
  return trimmed.replace(/\/+$/, '');
}

export function loadSession(): SessionConfig | null {
  try {
    const raw = localStorage.getItem(SESSION_KEY);
    if (!raw) return null;
    const parsed = JSON.parse(raw) as Partial<SessionConfig>;
    if (!parsed.role) return null;
    return {
      serverUrl: normalizeServerUrl(parsed.serverUrl ?? ''),
      apiKey: parsed.apiKey ?? '',
      judgeCode: parsed.judgeCode ?? '',
      judgeName: parsed.judgeName ?? '',
      role: parsed.role,
      securityEnabled: parsed.securityEnabled ?? true,
      canJudge: parsed.canJudge ?? false,
      canHeadJudge: parsed.canHeadJudge ?? false,
      canAdmin: parsed.canAdmin ?? false,
    };
  } catch {
    return null;
  }
}

export function saveSession(session: SessionConfig): void {
  try {
    localStorage.setItem(SESSION_KEY, JSON.stringify(session));
  } catch {
    // ignore
  }
}

export function clearSession(): void {
  try {
    localStorage.removeItem(SESSION_KEY);
  } catch {
    // ignore
  }
}

export function sessionFromAuthMe(
  serverUrl: string,
  apiKey: string,
  me: AuthMeResponse,
  judgeCode = '',
  judgeName = ''
): SessionConfig {
  return {
    serverUrl: normalizeServerUrl(serverUrl),
    apiKey,
    judgeCode: judgeCode || me.judgeCode || '',
    judgeName,
    role: me.role,
    securityEnabled: me.securityEnabled,
    canJudge: me.canJudge,
    canHeadJudge: me.canHeadJudge,
    canAdmin: me.canAdmin,
  };
}
