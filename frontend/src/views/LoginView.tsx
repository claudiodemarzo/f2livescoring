import { useEffect, useState } from 'preact/hooks';
import { ApiError, F2ApiClient } from '../lib/api';
import { t, type Locale } from '../lib/i18n';
import { normalizeServerUrl, sessionFromAuthMe, type SessionConfig } from '../lib/session';
import { applyEventBrandColor } from '../lib/theme';
import type { EventConfigResponse, JudgeResponse } from '../types/api';
import { IconCheck, IconChevronRight, IconShield, IconWifiOff } from '../components/Icons';

interface LoginViewProps {
  locale: Locale;
  cachedEvent: EventConfigResponse | null;
  hasCachedSession: boolean;
  onAuthenticated: (session: SessionConfig, judges: JudgeResponse[]) => void;
  onContinueOffline: () => void;
}

export function LoginView({
  locale,
  cachedEvent,
  hasCachedSession,
  onAuthenticated,
  onContinueOffline,
}: LoginViewProps) {
  const [serverUrl, setServerUrl] = useState('');
  const [showAdvanced, setShowAdvanced] = useState(false);
  const [apiKey, setApiKey] = useState('');
  const [judgeCode, setJudgeCode] = useState('');
  const [openLanDetected, setOpenLanDetected] = useState(false);
  const [serverEventName, setServerEventName] = useState<string | null>(cachedEvent?.name ?? null);
  const [submitting, setSubmitting] = useState(false);
  const [errorMsg, setErrorMsg] = useState<string | null>(null);

  // Step 2: optional judge roster selector after API key succeeds
  const [pendingSession, setPendingSession] = useState<SessionConfig | null>(null);
  const [roster, setRoster] = useState<JudgeResponse[]>([]);
  const [rosterSearch, setRosterSearch] = useState('');

  useEffect(() => {
    let cancelled = false;
    const probe = new F2ApiClient({ serverUrl: '', apiKey: '' });
    Promise.allSettled([probe.getAuthMe(), probe.getEventConfig()]).then(([authRes, cfgRes]) => {
      if (cancelled) return;
      if (authRes.status === 'fulfilled' && !authRes.value.securityEnabled) {
        setOpenLanDetected(true);
      }
      if (cfgRes.status === 'fulfilled') {
        if (cfgRes.value.name) {
          setServerEventName(cfgRes.value.name);
        }
        applyEventBrandColor(cfgRes.value.brandPrimaryColor);
      }
    });
    return () => {
      cancelled = true;
    };
  }, []);

  async function handleConnect(e: Event) {
    e.preventDefault();
    if (submitting) return;
    setErrorMsg(null);
    setSubmitting(true);

    const form = e.currentTarget as HTMLFormElement | null;
    const fd = form ? new FormData(form) : null;
    const cleanUrl = normalizeServerUrl(String(fd?.get('serverUrl') ?? serverUrl));
    const cleanKey = String(fd?.get('apiKey') ?? apiKey).trim();
    const cleanCode = String(fd?.get('judgeCode') ?? judgeCode).trim();

    try {
      const client = new F2ApiClient({
        serverUrl: cleanUrl,
        apiKey: cleanKey,
        judgeCode: cleanCode,
      });
      const me = await client.getAuthMe();
      if (!me.canJudge) {
        setErrorMsg(t(locale, 'roleInsufficient'));
        setSubmitting(false);
        return;
      }

      let judges: JudgeResponse[] = [];
      try {
        judges = await client.getJudges(true);
      } catch {
        // roster empty or unavailable
      }

      // If judgeCode entered directly, resolve name from roster and complete login
      if (cleanCode) {
        const match = judges.find((j) => j.code.toLowerCase() === cleanCode.toLowerCase());
        const session = sessionFromAuthMe(
          cleanUrl,
          cleanKey,
          me,
          match ? match.code : cleanCode,
          match ? match.fullName : ''
        );
        onAuthenticated(session, judges);
        return;
      }

      const baseSession = sessionFromAuthMe(cleanUrl, cleanKey, me, '', '');
      if (judges.length > 0) {
        setPendingSession(baseSession);
        setRoster(judges);
        setSubmitting(false);
      } else {
        onAuthenticated(baseSession, judges);
      }
    } catch (err) {
      if (err instanceof ApiError) {
        if (err.isNetworkError) {
          setErrorMsg(t(locale, 'serverUnreachable'));
        } else if (err.status === 401) {
          setErrorMsg(t(locale, 'invalidKey'));
        } else {
          setErrorMsg(err.message);
        }
      } else {
        setErrorMsg(t(locale, 'serverUnreachable'));
      }
      setSubmitting(false);
    }
  }

  function pickJudge(judge: JudgeResponse | null) {
    if (!pendingSession) return;
    const finalized: SessionConfig = judge
      ? { ...pendingSession, judgeCode: judge.code, judgeName: judge.fullName }
      : pendingSession;
    onAuthenticated(finalized, roster);
  }

  if (pendingSession) {
    const q = rosterSearch.trim().toLowerCase();
    const filtered = q
      ? roster.filter(
          (j) => j.fullName.toLowerCase().includes(q) || j.code.toLowerCase().includes(q)
        )
      : roster;

    return (
      <main class="mx-auto flex w-full max-w-md flex-1 flex-col justify-center px-4 py-8">
        <div class="rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-surface)]">
          <div class="border-b border-[var(--border-hairline)] p-5">
            <div class="font-tabular text-[11px] font-semibold tracking-widest uppercase text-[var(--accent)]">
              {pendingSession.role.replace('_', ' ')}
            </div>
            <h1 class="mt-1 text-xl font-semibold tracking-tight text-[var(--ink-primary)]">
              {t(locale, 'selectJudgeTitle')}
            </h1>
            <p class="mt-1 text-sm text-[var(--ink-secondary)]">
              {t(locale, 'selectJudgeHint')}
            </p>
            <input
              type="search"
              value={rosterSearch}
              onInput={(e) => setRosterSearch((e.target as HTMLInputElement).value)}
              placeholder={t(locale, 'judgeCodePlaceholder')}
              class="mt-3 h-10 w-full rounded-md border border-[var(--border-hairline)] bg-[var(--bg-recessed)] px-3 text-sm text-[var(--ink-primary)] placeholder:text-[var(--ink-muted)]"
            />
          </div>

          <div class="max-h-72 divide-y divide-[var(--border-hairline)] overflow-y-auto">
            {filtered.map((judge) => (
              <button
                key={judge.id}
                type="button"
                onClick={() => pickJudge(judge)}
                class="btn-tactile flex w-full items-center justify-between px-5 py-3.5 text-left hover:bg-[var(--bg-elevated)]"
              >
                <div class="flex items-center gap-3">
                  <span class="font-tabular inline-flex min-w-12 justify-center rounded-sm border border-[var(--border-strong)] bg-[var(--bg-recessed)] px-2 py-0.5 text-xs font-bold text-[var(--ink-primary)]">
                    {judge.code}
                  </span>
                  <div>
                    <div class="text-sm font-medium text-[var(--ink-primary)]">{judge.fullName}</div>
                    {judge.headJudge && (
                      <div class="font-tabular text-[10px] font-semibold tracking-wider text-[var(--accent)]">
                        HEAD JUDGE
                      </div>
                    )}
                  </div>
                </div>
                <IconChevronRight size={16} class="text-[var(--ink-muted)]" />
              </button>
            ))}
          </div>

          <div class="border-t border-[var(--border-hairline)] p-4">
            <button
              type="button"
              onClick={() => pickJudge(null)}
              class="btn-tactile w-full rounded-md border border-[var(--border-hairline)] bg-[var(--bg-elevated)] px-4 py-2.5 text-sm font-medium text-[var(--ink-secondary)]"
            >
              {t(locale, 'continueAnonymous')}
            </button>
          </div>
        </div>
      </main>
    );
  }

  return (
    <main class="mx-auto flex w-full max-w-md flex-1 flex-col justify-center px-4 py-8">
      <div class="rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-surface)]">
        {/* Header plate */}
        <div class="border-b border-[var(--border-hairline)] p-5">
          <div class="flex items-center justify-between">
            <span class="font-tabular text-[11px] font-bold tracking-widest uppercase text-[var(--accent)]">
              F2LIVESCORING · FLOOR TERMINAL
            </span>
            <IconShield size={16} class="text-[var(--ink-muted)]" />
          </div>
          <h1 class="mt-2 text-2xl font-semibold tracking-tight text-[var(--ink-primary)]">
            {serverEventName || t(locale, 'loginTitle')}
          </h1>
          <p class="mt-1 text-sm text-[var(--ink-secondary)]">{t(locale, 'loginSubtitle')}</p>

          {openLanDetected && !serverUrl.trim() && (
            <div class="mt-3 flex items-center gap-2 rounded-md border border-[var(--signal-live)] bg-[var(--signal-live-soft)] px-3 py-2 text-xs font-medium text-[var(--signal-live)]">
              <IconCheck size={15} />
              <span>{t(locale, 'openLanBanner')}</span>
            </div>
          )}
        </div>

        <form onSubmit={handleConnect} class="space-y-4 p-5">
          <div>
            <label class="block text-xs font-semibold tracking-wide uppercase text-[var(--ink-secondary)]">
              {t(locale, 'apiKey')}
            </label>
            <input
              name="apiKey"
              type="password"
              value={apiKey}
              onInput={(e) => setApiKey((e.target as HTMLInputElement).value)}
              placeholder={t(locale, 'apiKeyPlaceholder')}
              autocomplete="current-password"
              required={!(openLanDetected && !serverUrl.trim())}
              class="font-tabular mt-1.5 h-11 w-full rounded-md border border-[var(--border-strong)] bg-[var(--bg-recessed)] px-3 text-sm text-[var(--ink-primary)] placeholder:font-sans placeholder:text-[var(--ink-muted)]"
            />
          </div>

          <div>
            <label class="block text-xs font-semibold tracking-wide uppercase text-[var(--ink-secondary)]">
              {t(locale, 'judgeIdentity')}
            </label>
            <input
              name="judgeCode"
              type="text"
              value={judgeCode}
              onInput={(e) => setJudgeCode((e.target as HTMLInputElement).value)}
              placeholder={t(locale, 'judgeCodePlaceholder')}
              autocomplete="off"
              autocapitalize="characters"
              class="font-tabular mt-1.5 h-11 w-full rounded-md border border-[var(--border-hairline)] bg-[var(--bg-recessed)] px-3 text-sm text-[var(--ink-primary)] placeholder:font-sans placeholder:text-[var(--ink-muted)]"
            />
          </div>

          <div>
            <button
              type="button"
              onClick={() => setShowAdvanced((v) => !v)}
              class="text-xs font-medium text-[var(--ink-muted)] underline decoration-[var(--border-strong)] underline-offset-4"
            >
              {t(locale, 'serverUrl')}
            </button>
            {showAdvanced && (
              <div class="mt-2">
                <input
                  name="serverUrl"
                  type="url"
                  value={serverUrl}
                  onInput={(e) => setServerUrl((e.target as HTMLInputElement).value)}
                  placeholder="http://192.168.0.104:8080"
                  class="font-tabular h-10 w-full rounded-md border border-[var(--border-hairline)] bg-[var(--bg-recessed)] px-3 text-sm text-[var(--ink-primary)]"
                />
                <p class="mt-1 text-xs text-[var(--ink-muted)]">{t(locale, 'serverUrlHint')}</p>
              </div>
            )}
          </div>

          {errorMsg && (
            <div
              role="alert"
              class="rounded-md border border-[var(--signal-danger)] bg-[var(--signal-danger-soft)] px-3 py-2.5 text-xs font-medium text-[var(--signal-danger)]"
            >
              {errorMsg}
            </div>
          )}

          <button
            type="submit"
            disabled={submitting}
            class="btn-tactile flex h-12 w-full items-center justify-center rounded-md bg-[var(--accent)] px-4 text-sm font-semibold tracking-wide text-[var(--accent-ink)] disabled:opacity-60"
          >
            {submitting ? t(locale, 'connectingBtn') : t(locale, 'connect')}
          </button>

          {hasCachedSession && (
            <button
              type="button"
              onClick={onContinueOffline}
              class="btn-tactile flex h-11 w-full items-center justify-center gap-2 rounded-md border border-[var(--border-strong)] bg-[var(--bg-elevated)] px-4 text-sm font-medium text-[var(--ink-primary)]"
            >
              <IconWifiOff size={16} />
              <span>{t(locale, 'enterOfflineCache')}</span>
            </button>
          )}
        </form>
      </div>
    </main>
  );
}
