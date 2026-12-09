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
  offlineOnly?: boolean;
}

const SESSION_KEY = 'f2.terminal.session';
const VALID_ROLES: ReadonlySet<Role> = new Set(['PUBLIC', 'JUDGE', 'HEAD_JUDGE', 'ADMIN']);

export function normalizeServerUrl(url: string): string {
  const trimmed = url.trim();
  if (!trimmed) return '';
  return trimmed.replace(/\/+$/, '');
}

export function loadSession(): SessionConfig | null {
  try {
    const raw = localStorage.getItem(SESSION_KEY);
    if (!raw) return null;
    const parsed: unknown = JSON.parse(raw);
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return null;
    const obj = parsed as Record<string, unknown>;

    if (typeof obj.role !== 'string' || !VALID_ROLES.has(obj.role as Role)) return null;
    if (obj.serverUrl !== undefined && typeof obj.serverUrl !== 'string') return null;
    if (obj.apiKey !== undefined && typeof obj.apiKey !== 'string') return null;
    if (obj.judgeCode !== undefined && typeof obj.judgeCode !== 'string') return null;
    if (obj.judgeName !== undefined && typeof obj.judgeName !== 'string') return null;

    return {
      serverUrl: normalizeServerUrl(typeof obj.serverUrl === 'string' ? obj.serverUrl : ''),
      apiKey: typeof obj.apiKey === 'string' ? obj.apiKey : '',
      judgeCode: typeof obj.judgeCode === 'string' ? obj.judgeCode : '',
      judgeName: typeof obj.judgeName === 'string' ? obj.judgeName : '',
      role: obj.role as Role,
      securityEnabled: typeof obj.securityEnabled === 'boolean' ? obj.securityEnabled : true,
      canJudge: typeof obj.canJudge === 'boolean' ? obj.canJudge : false,
      canHeadJudge: typeof obj.canHeadJudge === 'boolean' ? obj.canHeadJudge : false,
      canAdmin: typeof obj.canAdmin === 'boolean' ? obj.canAdmin : false,
      ...(obj.offlineOnly === true ? { offlineOnly: true } : {}),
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
