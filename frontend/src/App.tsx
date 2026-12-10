import { useCallback, useEffect, useMemo, useRef, useState } from 'preact/hooks';
import { JudgeNotesDrawer, SettingsDrawer, SyncQueueDrawer } from './components/Drawers';
import { NativeDialog } from './components/NativeDialog';
import { TopBar } from './components/TopBar';
import { ApiError, F2ApiClient } from './lib/api';
import {
  findNextLockedHeat,
  loadPreferences,
  savePreferences,
  type LaneLockConfig,
  type TerminalPreferences,
} from './lib/fieldTools';
import { detectInitialLocale, saveLocale, t, type Locale } from './lib/i18n';
import { kvDelete, kvGet, kvSet } from './lib/idb';
import { clearSession, loadSession, saveSession, type SessionConfig } from './lib/session';
import {
  F2StompManager,
  LaneLiveUpdateCoalescer,
  type WsConnectionState,
} from './lib/stompClient';
import {
  buildBackupExportJson,
  createSessionSingleFlight,
  enqueueJudgeNote,
  enqueueLiveUpdate,
  flushOutbox,
  hasUnsyncedLocalFallbackProgress,
  isCountdownBlockingFinish,
  isDraftAheadOfCachedLane,
  listOutbox,
  loadCachedBundle,
  loadFallbackPromotionCandidates,
  loadLocalFallbackTimers,
  loadLocalReceipts,
  markOutboxItemPending,
  mergeAndSaveCachedBundle,
  mergeHeatPreservingJudgeCodes,
  persistHeatInCachedBundle,
  removeOutboxItem,
  saveLocalFallbackTimers,
  shouldPreserveLocalFallbackCursor,
  updateQueuedScorePinAndRetry,
  type CachedEventBundle,
  type LocalReceiptRecord,
  type OutboxItem,
} from './lib/syncEngine';
import {
  applyEventBrandColor,
  applyThemePreference,
  getStoredThemePreference,
  toggleQuickTheme,
  type ThemePreference,
} from './lib/theme';
import { computeClockOffsetMs, type LocalFallbackTimer } from './lib/timerEngine';
import { reconcileServerLaneCursor, sortBlocks, type LaneLiveCursor } from './lib/workoutEngine';
import type {
  ArenaResponse,
  EventConfigResponse,
  HeatLaneResponse,
  HeatResponse,
  JudgeNoteResponse,
  JudgeResponse,
  LiveLaneUpdateRequest,
  WorkoutResponse,
} from './types/api';
import { HeadJudgeView } from './views/HeadJudgeView';
import { HeatsView } from './views/HeatsView';
import { JudgeLaneView } from './views/JudgeLaneView';
import { LoginView } from './views/LoginView';
import { ScorecardView } from './views/ScorecardView';

type Route =
  | { name: 'login' }
  | { name: 'heats' }
  | { name: 'lane'; heatId: number; laneNumber: number }
  | { name: 'scorecard'; heatId: number; laneNumber: number }
  | { name: 'head'; heatId: number };

function parseRoute(pathname: string): Route {
  const laneMatch = /^\/lane\/(\d+)\/(\d+)$/.exec(pathname);
  if (laneMatch) {
    return { name: 'lane', heatId: Number(laneMatch[1]), laneNumber: Number(laneMatch[2]) };
  }
  const scoreMatch = /^\/scorecard\/(\d+)\/(\d+)$/.exec(pathname);
  if (scoreMatch) {
    return { name: 'scorecard', heatId: Number(scoreMatch[1]), laneNumber: Number(scoreMatch[2]) };
  }
  const headMatch = /^\/head\/(\d+)$/.exec(pathname);
  if (headMatch) {
    return { name: 'head', heatId: Number(headMatch[1]) };
  }
  if (pathname === '/login') return { name: 'login' };
  return { name: 'heats' };
}

function routeToPath(route: Route): string {
  switch (route.name) {
    case 'login':
      return '/login';
    case 'heats':
      return '/heats';
    case 'lane':
      return `/lane/${route.heatId}/${route.laneNumber}`;
    case 'scorecard':
      return `/scorecard/${route.heatId}/${route.laneNumber}`;
    case 'head':
      return `/head/${route.heatId}`;
  }
}

function laneToCursor(lane: HeatLaneResponse): LaneLiveCursor {
  return {
    liveStatus: lane.liveStatus,
    currentBlockIndex: lane.currentBlockIndex,
    currentRound: lane.currentRound,
    currentMovementIndex: lane.currentMovementIndex,
    currentReps: lane.currentReps,
    noRepCount: lane.noRepCount,
    currentWeight: lane.currentWeight,
    lastTiebreakSeconds: lane.lastTiebreakSeconds,
    finishTimeSeconds: lane.finishTimeSeconds,
  };
}

interface BeforeInstallPromptEvent extends Event {
  prompt(): Promise<void>;
  userChoice: Promise<{ outcome: 'accepted' | 'dismissed' }>;
}

export function App() {
  const [locale, setLocaleState] = useState<Locale>(() => detectInitialLocale());
  const [themePref, setThemePrefState] = useState<ThemePreference>(() => getStoredThemePreference());
  const [prefs, setPrefs] = useState<TerminalPreferences>(() => loadPreferences());
  const [session, setSession] = useState<SessionConfig | null>(() => loadSession());
  const [route, setRoute] = useState<Route>(() => {
    const existing = loadSession();
    const parsed = parseRoute(window.location.pathname);
    return existing ? parsed : { name: 'login' };
  });

  // Cached domain state
  const [eventConfig, setEventConfig] = useState<EventConfigResponse | null>(null);
  const [arenas, setArenas] = useState<ArenaResponse[]>([]);
  const [workouts, setWorkouts] = useState<WorkoutResponse[]>([]);
  const workoutsRef = useRef<WorkoutResponse[]>(workouts);
  workoutsRef.current = workouts;
  const [heats, setHeats] = useState<HeatResponse[]>([]);
  const [judges, setJudges] = useState<JudgeResponse[]>([]);
  const judgesRef = useRef<JudgeResponse[]>(judges);
  judgesRef.current = judges;
  const [judgeNotes, setJudgeNotes] = useState<JudgeNoteResponse[]>([]);
  const [lastSyncedAt, setLastSyncedAt] = useState<string | null>(null);

  // Live judging local cursors & anti-flicker timestamps
  const [localCursors, setLocalCursors] = useState<Record<string, LaneLiveCursor>>({});
  const localCursorsRef = useRef<Record<string, LaneLiveCursor>>(localCursors);
  localCursorsRef.current = localCursors;
  const [localBlockCursors, setLocalBlockCursors] = useState<
    Record<string, Record<number, LaneLiveCursor>>
  >({});
  const localBlockCursorsRef = useRef<Record<string, Record<number, LaneLiveCursor>>>(
    localBlockCursors
  );
  localBlockCursorsRef.current = localBlockCursors;
  const lastLocalTapAtRef = useRef<Record<string, number>>({});
  const [localFallbackTimers, setLocalFallbackTimers] = useState<Record<number, LocalFallbackTimer>>({});
  const localFallbackTimersRef = useRef<Record<number, LocalFallbackTimer>>(localFallbackTimers);
  localFallbackTimersRef.current = localFallbackTimers;
  const [clockOffsetMs, setClockOffsetMs] = useState(0);
  const clockOffsetMsRef = useRef(clockOffsetMs);
  clockOffsetMsRef.current = clockOffsetMs;
  const promotingFallbackHeatsRef = useRef<Set<number>>(new Set());
  const deferredPromotionTimersRef = useRef<Record<number, number>>({});
  const heatCacheFlushTimersRef = useRef<Record<number, number>>({});
  const latestHeatByIdRef = useRef<Record<number, HeatResponse>>({});

  // Network, WS, outbox & receipts
  const [isBrowserOnline, setIsBrowserOnline] = useState(() =>
    typeof navigator !== 'undefined' ? navigator.onLine : true
  );
  const [serverReachable, setServerReachable] = useState(() =>
    typeof navigator !== 'undefined' ? navigator.onLine : true
  );
  const [wsState, setWsState] = useState<WsConnectionState>('disconnected');
  const effectiveOnline = wsState === 'connected' || serverReachable;
  const effectiveOnlineRef = useRef(effectiveOnline);
  effectiveOnlineRef.current = effectiveOnline;
  const [outbox, setOutbox] = useState<OutboxItem[]>([]);
  const [receipts, setReceipts] = useState<LocalReceiptRecord[]>([]);
  const [refreshing, setRefreshing] = useState(false);
  const [syncingOutbox, setSyncingOutbox] = useState(false);
  const [authRequired, setAuthRequired] = useState(false);
  const authRequiredRef = useRef(authRequired);
  authRequiredRef.current = authRequired;
  const [sessionGen, setSessionGen] = useState(0);
  const sessionGenRef = useRef(0);

  // Drawers & dialogs
  const [notesOpen, setNotesOpen] = useState(false);
  const notesOpenRef = useRef(notesOpen);
  notesOpenRef.current = notesOpen;
  const seenNoteIdsRef = useRef<Set<number>>(new Set());
  const [unreadNotes, setUnreadNotes] = useState(0);
  const [syncOpen, setSyncOpen] = useState(false);
  const [settingsOpen, setSettingsOpen] = useState(false);
  const [leaveGuardTarget, setLeaveGuardTarget] = useState<Route | null>(null);

  // PWA install prompt support (Modern Web Guidance)
  const deferredInstallRef = useRef<BeforeInstallPromptEvent | null>(null);
  const [canInstallPwa, setCanInstallPwa] = useState(() =>
    typeof Navigator !== 'undefined' && typeof (Navigator.prototype as unknown as { install?: unknown }).install === 'function'
  );

  const sessionRef = useRef<SessionConfig | null>(session);
  sessionRef.current = session;
  const stompRef = useRef<F2StompManager | null>(null);
  const outboxRef = useRef<OutboxItem[]>(outbox);
  outboxRef.current = outbox;
  const outboxSingleFlightRef = useRef(createSessionSingleFlight(() => sessionGenRef.current));
  const reconcileSingleFlightRef = useRef(createSessionSingleFlight(() => sessionGenRef.current));
  const runOutboxFlushRef = useRef<() => Promise<void>>(async () => {});

  // Per-lane STOMP live-update coalescer (microtask-leading + 75ms trailing) to prevent inbound worker races on bursts (E2E5-1)
  const liveCoalescerRef = useRef<LaneLiveUpdateCoalescer | null>(null);
  if (!liveCoalescerRef.current) {
    liveCoalescerRef.current = new LaneLiveUpdateCoalescer({
      windowMs: 75,
      canPublish: () => Boolean(effectiveOnlineRef.current && stompRef.current?.isConnected),
      isStale: (entry) =>
        sessionGenRef.current !== entry.reqGen ||
        latestHeatByIdRef.current[entry.heatId]?.timer.status === 'SCHEDULED',
      onBeforePublish: (entry) => {
        // Refresh anti-flicker guard when trailing frame actually leaves so earlier echoes cannot roll back (E2E5-1)
        lastLocalTapAtRef.current[entry.key] = Date.now();
      },
      publish: (entry) =>
        Boolean(stompRef.current?.publishLaneUpdate(entry.heatId, entry.laneNumber, entry.payload)),
      onPublishSuccess: (entry) => {
        const liveOutboxKey = `live:${entry.heatId}:${entry.laneNumber}`;
        if (outboxRef.current.some((i) => i.key === liveOutboxKey)) {
          void removeOutboxItem(liveOutboxKey).then(async () => {
            if (sessionGenRef.current !== entry.reqGen) return;
            const refreshed = await listOutbox();
            if (sessionGenRef.current !== entry.reqGen) return;
            outboxRef.current = refreshed;
            setOutbox(refreshed);
          });
        }
      },
      onFallback: (entry) => {
        if (
          sessionGenRef.current !== entry.reqGen ||
          latestHeatByIdRef.current[entry.heatId]?.timer.status === 'SCHEDULED'
        ) {
          return;
        }
        void enqueueLiveUpdate(entry.heatId, entry.laneNumber, entry.label, entry.payload).then(
          async () => {
            if (sessionGenRef.current !== entry.reqGen) return;
            const refreshed = await listOutbox();
            if (sessionGenRef.current !== entry.reqGen) return;
            outboxRef.current = refreshed;
            setOutbox(refreshed);
          }
        );
      },
    });
  }

  const resetSessionPipelines = useCallback(() => {
    sessionGenRef.current += 1;
    setSessionGen(sessionGenRef.current);
    liveCoalescerRef.current?.cancelAll();
    reconcileSingleFlightRef.current.reset();
    outboxSingleFlightRef.current.reset();
    setRefreshing(false);
    setSyncingOutbox(false);
  }, []);

  const api = useMemo(
    () =>
      session
        ? new F2ApiClient({
            serverUrl: session.serverUrl,
            apiKey: session.apiKey,
            judgeCode: session.judgeCode,
          })
        : null,
    [session]
  );

  const navigate = useCallback((next: Route, replace = false) => {
    liveCoalescerRef.current?.flushAll();
    setRoute(next);
    const path = routeToPath(next);
    if (window.location.pathname !== path) {
      if (replace) window.history.replaceState(null, '', path);
      else window.history.pushState(null, '', path);
    }
  }, []);

  // Sync document language attribute with active locale (AUD-23.6)
  useEffect(() => {
    if (typeof document !== 'undefined') {
      document.documentElement.lang = locale;
    }
  }, [locale]);

  // Browser back/forward sync
  useEffect(() => {
    const onPopState = () => {
      liveCoalescerRef.current?.flushAll();
      const parsed = parseRoute(window.location.pathname);
      setRoute(session ? parsed : { name: 'login' });
    };
    window.addEventListener('popstate', onPopState);
    return () => window.removeEventListener('popstate', onPopState);
  }, [session]);

  // Cross-tab theme storage sync & online/offline events & PWA install capture
  useEffect(() => {
    const onOnline = () => {
      setIsBrowserOnline(true);
      setServerReachable(true);
    };
    const onOffline = () => {
      setIsBrowserOnline(false);
      setServerReachable(false);
      effectiveOnlineRef.current = false;
      // Immediately tear down half-open WebSocket and enqueue any pending coalesced live update (E2E2-1, E2E5-1)
      stompRef.current?.disconnect();
      liveCoalescerRef.current?.flushAllToFallback();
    };
    const onPageHide = () => {
      liveCoalescerRef.current?.flushAll();
    };
    const onStorage = (e: StorageEvent) => {
      if (e.key === 'f2.color-scheme') {
        const next = getStoredThemePreference();
        setThemePrefState(next);
        applyThemePreference(next);
      }
    };
    const onBeforeInstall = (e: Event) => {
      e.preventDefault();
      deferredInstallRef.current = e as BeforeInstallPromptEvent;
      setCanInstallPwa(true);
    };

    window.addEventListener('online', onOnline);
    window.addEventListener('offline', onOffline);
    window.addEventListener('pagehide', onPageHide);
    window.addEventListener('storage', onStorage);
    window.addEventListener('beforeinstallprompt', onBeforeInstall);
    return () => {
      window.removeEventListener('online', onOnline);
      window.removeEventListener('offline', onOffline);
      window.removeEventListener('pagehide', onPageHide);
      window.removeEventListener('storage', onStorage);
      window.removeEventListener('beforeinstallprompt', onBeforeInstall);
    };
  }, []);

  // Hydrate offline IndexedDB bundle + outbox + receipts + fallback timers on boot
  useEffect(() => {
    Promise.all([
      loadCachedBundle(),
      listOutbox(),
      loadLocalReceipts(),
      loadLocalFallbackTimers(),
    ]).then(([bundle, queued, recs, savedFallbacks]) => {
      if (bundle.eventConfig) {
        setEventConfig((cur) => {
          if (cur) return cur;
          applyEventBrandColor(bundle.eventConfig!.brandPrimaryColor);
          return bundle.eventConfig;
        });
      }
      if (bundle.arenas.length) setArenas((cur) => (cur.length > 0 ? cur : bundle.arenas));
      if (bundle.workouts.length) {
        if (workoutsRef.current.length === 0) workoutsRef.current = bundle.workouts;
        setWorkouts((cur) => (cur.length > 0 ? cur : bundle.workouts));
      }
      if (bundle.heats.length) {
        for (const h of bundle.heats) {
          if (!latestHeatByIdRef.current[h.id]) latestHeatByIdRef.current[h.id] = h;
        }
        setHeats((cur) => (cur.length > 0 ? cur : bundle.heats));
      }
      if (bundle.judges.length) setJudges((cur) => (cur.length > 0 ? cur : bundle.judges));
      if (bundle.judgeNotes.length) {
        for (const n of bundle.judgeNotes) seenNoteIdsRef.current.add(n.id);
        setJudgeNotes((cur) => (cur.length > 0 ? cur : bundle.judgeNotes));
      }
      if (bundle.lastSyncedAt) setLastSyncedAt((cur) => cur ?? bundle.lastSyncedAt);
      if (Object.keys(savedFallbacks).length > 0) {
        setLocalFallbackTimers((cur) => ({ ...savedFallbacks, ...cur }));
      }
      setOutbox(queued);
      setReceipts(recs);
    });
  }, []);

  const clearDeferredPromotionTimer = useCallback((heatId: number) => {
    const id = deferredPromotionTimersRef.current[heatId];
    if (id != null) {
      window.clearTimeout(id);
      delete deferredPromotionTimersRef.current[heatId];
    }
  }, []);

  const clearAllDeferredPromotionTimers = useCallback(() => {
    for (const id of Object.values(deferredPromotionTimersRef.current)) {
      window.clearTimeout(id);
    }
    deferredPromotionTimersRef.current = {};
  }, []);

  const clearAllHeatCacheTimers = useCallback(() => {
    for (const id of Object.values(heatCacheFlushTimersRef.current)) {
      window.clearTimeout(id);
    }
    heatCacheFlushTimersRef.current = {};
  }, []);

  const schedulePersistHeatInCache = useCallback((heat: HeatResponse, immediate: boolean) => {
    const existingTimer = heatCacheFlushTimersRef.current[heat.id];
    if (immediate) {
      if (existingTimer != null) {
        window.clearTimeout(existingTimer);
        delete heatCacheFlushTimersRef.current[heat.id];
      }
      persistHeatInCachedBundle(heat, judgesRef.current).catch(() => {});
      return;
    }
    if (existingTimer != null) {
      window.clearTimeout(existingTimer);
    }
    const targetHeatId = heat.id;
    const reqGen = sessionGenRef.current;
    heatCacheFlushTimersRef.current[targetHeatId] = window.setTimeout(() => {
      delete heatCacheFlushTimersRef.current[targetHeatId];
      if (sessionGenRef.current !== reqGen) return;
      const latest = latestHeatByIdRef.current[targetHeatId];
      if (!latest) return;
      persistHeatInCachedBundle(latest, judgesRef.current).catch(() => {});
    }, 450);
  }, []);

  // Cleanup any deferred countdown-finish promotion, heat-cache, and coalescer timers on unmount
  useEffect(() => {
    return () => {
      liveCoalescerRef.current?.flushAll();
      liveCoalescerRef.current?.cancelAll();
      clearAllDeferredPromotionTimers();
      clearAllHeatCacheTimers();
    };
  }, [clearAllDeferredPromotionTimers, clearAllHeatCacheTimers]);

  const promoteFallbackProgressForHeat = useCallback(
    async (incoming: HeatResponse, options?: { skipAutoFlush?: boolean }) => {
      const reqGen = sessionGenRef.current;
      const serverStarted =
        incoming.timer.status !== 'SCHEDULED' && incoming.timer.status !== 'WARMUP';
      if (!serverStarted) {
        // Heat was reset back to SCHEDULED/WARMUP: cancel any pending countdown timer (AUD3-1)
        clearDeferredPromotionTimer(incoming.id);
        return;
      }
      if (incoming.timer.status === 'PAUSED') {
        clearDeferredPromotionTimer(incoming.id);
      }
      if (promotingFallbackHeatsRef.current.has(incoming.id)) return;

      promotingFallbackHeatsRef.current.add(incoming.id);
      try {
        const persistedFallbacks = await loadLocalFallbackTimers();
        if (sessionGenRef.current !== reqGen) return;
        const hadFallback = Boolean(
          localFallbackTimersRef.current[incoming.id] || persistedFallbacks[incoming.id]
        );
        if (!hadFallback) {
          clearDeferredPromotionTimer(incoming.id);
          return;
        }

        const candidates = await loadFallbackPromotionCandidates(incoming, localCursorsRef.current);
        if (sessionGenRef.current !== reqGen) return;
        const currentHeat = latestHeatByIdRef.current[incoming.id] ?? incoming;
        if (currentHeat.timer.status === 'SCHEDULED' || currentHeat.timer.status === 'WARMUP') {
          clearDeferredPromotionTimer(incoming.id);
          return;
        }
        const canSyncLive = ['COUNTDOWN', 'RUNNING', 'PAUSED', 'FINISHED'].includes(
          currentHeat.timer.status
        );

        if (candidates.length > 0) {
          // Ensure localCursors holds the recovered drafts immediately (even if hydrated from IDB after reload)
          setLocalCursors((prev) => {
            const next = { ...prev };
            for (const { key, cursor } of candidates) {
              next[key] = cursor;
            }
            localCursorsRef.current = next;
            return next;
          });
        }

        if (canSyncLive && candidates.length > 0) {
          const countdownCheck = isCountdownBlockingFinish(
            currentHeat.timer,
            Date.now(),
            clockOffsetMsRef.current,
            candidates.map((c) => c.cursor)
          );
          if (countdownCheck.blocked) {
            // Defer promotion until server countdown reaches 00:00 so backend doesn't reject FINISHED with HTTP 400 (AUD2-1, AUD3-1)
            clearDeferredPromotionTimer(incoming.id);
            if (currentHeat.timer.status === 'COUNTDOWN') {
              const targetHeatId = incoming.id;
              deferredPromotionTimersRef.current[targetHeatId] = window.setTimeout(() => {
                delete deferredPromotionTimersRef.current[targetHeatId];
                if (sessionGenRef.current !== reqGen) return;
                const latest = latestHeatByIdRef.current[targetHeatId];
                if (!latest) return;
                promoteFallbackProgressForHeat(latest);
              }, countdownCheck.retryDelayMs);
            }
            return;
          }

          const judgeCode = sessionRef.current?.judgeCode || undefined;
          await Promise.all(
            candidates.map(({ lane, cursor }) =>
              enqueueLiveUpdate(
                incoming.id,
                lane.laneNumber,
                `H${incoming.heatNumber} · L${lane.laneNumber} (${lane.participantName || ''})`,
                {
                  liveStatus: cursor.liveStatus,
                  currentBlockIndex: cursor.currentBlockIndex,
                  currentRound: cursor.currentRound,
                  currentMovementIndex: cursor.currentMovementIndex,
                  currentReps: cursor.currentReps,
                  noRepCount: cursor.noRepCount,
                  currentWeight: cursor.currentWeight,
                  tiebreakSeconds: cursor.lastTiebreakSeconds,
                  finishTimeSeconds: cursor.liveStatus === 'FINISHED' ? cursor.finishTimeSeconds : null,
                  judgeCode,
                }
              )
            )
          );
          if (sessionGenRef.current !== reqGen) return;
          // Synchronize outboxRef BEFORE clearing localFallbackTimers so no STOMP frame can wipe localCursors (AUD2-1)
          const updatedQueue = await listOutbox();
          if (sessionGenRef.current !== reqGen) return;
          outboxRef.current = updatedQueue;
          setOutbox(updatedQueue);
        }

        clearDeferredPromotionTimer(incoming.id);

        const nextFallbacks = { ...persistedFallbacks, ...localFallbackTimersRef.current };
        delete nextFallbacks[incoming.id];
        localFallbackTimersRef.current = nextFallbacks;
        await saveLocalFallbackTimers(nextFallbacks);
        if (sessionGenRef.current !== reqGen) return;
        setLocalFallbackTimers(nextFallbacks);

        if (canSyncLive && candidates.length > 0 && !options?.skipAutoFlush) {
          runOutboxFlushRef.current();
        }
      } catch {
        // keep fallback timer intact so next reconnect retries cleanly
      } finally {
        promotingFallbackHeatsRef.current.delete(incoming.id);
      }
    },
    [clearDeferredPromotionTimer]
  );

  const purgeResetHeatsState = useCallback(async (candidates: HeatResponse[]) => {
    const scheduled = candidates.filter((h) => h.timer.status === 'SCHEDULED');
    if (scheduled.length === 0) return;

    const persistedFallbacks = await loadLocalFallbackTimers();
    const toReset = scheduled.filter(
      (h) => !localFallbackTimersRef.current[h.id] && !persistedFallbacks[h.id]
    );
    if (toReset.length === 0) return;

    setLocalCursors((prev) => {
      let changed = false;
      const next = { ...prev };
      for (const h of toReset) {
        for (const l of h.lanes) {
          const key = `${h.id}:${l.laneNumber}`;
          if (next[key]) {
            next[key] = laneToCursor(l);
            changed = true;
          }
        }
      }
      if (changed) localCursorsRef.current = next;
      return changed ? next : prev;
    });

    setLocalBlockCursors((prev) => {
      let changed = false;
      const next = { ...prev };
      for (const h of toReset) {
        for (const l of h.lanes) {
          const key = `${h.id}:${l.laneNumber}`;
          if (next[key]) {
            delete next[key];
            changed = true;
          }
        }
      }
      if (changed) localBlockCursorsRef.current = next;
      return changed ? next : prev;
    });

    const outboxKeysToDrop: string[] = [];
    for (const h of toReset) {
      clearDeferredPromotionTimer(h.id);
      liveCoalescerRef.current?.cancelForHeat(h.id);
      for (const l of h.lanes) {
        const key = `${h.id}:${l.laneNumber}`;
        kvDelete(`laneDraft:${key}`).catch(() => {});
        kvDelete(`laneBlocks:${key}`).catch(() => {});
        outboxKeysToDrop.push(`live:${key}`);
      }
    }

    const existingOutbox = await listOutbox();
    const matched = outboxKeysToDrop.filter((k) => existingOutbox.some((i) => i.key === k));
    if (matched.length > 0) {
      await Promise.all(matched.map((k) => removeOutboxItem(k)));
      const refreshed = await listOutbox();
      outboxRef.current = refreshed;
      setOutbox(refreshed);
    }
  }, [clearDeferredPromotionTimer]);

  const mergeHeatFromServer = useCallback(
    (incoming: HeatResponse) => {
      const nextOffset = computeClockOffsetMs(incoming.timer.serverTime, Date.now());
      clockOffsetMsRef.current = nextOffset;
      setClockOffsetMs(nextOffset);
      const prevHeat = latestHeatByIdRef.current[incoming.id];
      const merged = mergeHeatPreservingJudgeCodes(prevHeat, incoming, judgesRef.current);
      latestHeatByIdRef.current[incoming.id] = merged;
      setHeats((prev) => {
        const existing = prev.find((h) => h.id === incoming.id);
        const nextHeat = existing
          ? mergeHeatPreservingJudgeCodes(existing, incoming, judgesRef.current)
          : merged;
        return existing ? prev.map((h) => (h.id === incoming.id ? nextHeat : h)) : [...prev, nextHeat];
      });

      const timerChanged =
        !prevHeat ||
        prevHeat.timer.status !== merged.timer.status ||
        prevHeat.timer.timerStartedAt !== merged.timer.timerStartedAt ||
        prevHeat.timer.timerPausedAt !== merged.timer.timerPausedAt ||
        prevHeat.timer.timerStoppedAt !== merged.timer.timerStoppedAt ||
        prevHeat.timer.accumulatedPausedMillis !== merged.timer.accumulatedPausedMillis;
      schedulePersistHeatInCache(merged, timerChanged);

      const hadFallback = Boolean(
        localFallbackTimersRef.current[incoming.id] ||
          promotingFallbackHeatsRef.current.has(incoming.id)
      );
      const now = Date.now();
      const isReset = incoming.timer.status === 'SCHEDULED' && !hadFallback;
      if (isReset) {
        liveCoalescerRef.current?.cancelForHeat(incoming.id);
      }

      // Update local lane cursors unless the judge tapped locally within 900ms,
      // has a pending coalesced publish, a queued offline update, or unsynced local fallback progress (AUD-5, AUD3-3, E2E5-1)
      const heatWorkout = workoutsRef.current.find((w) => w.id === incoming.workoutId) ?? null;
      setLocalCursors((prev) => {
        let changed = false;
        const next = { ...prev };
        for (const l of incoming.lanes) {
          const key = `${incoming.id}:${l.laneNumber}`;
          const hasQueued = outboxRef.current.some((i) => i.key === `live:${key}`);
          const hasPendingPublish = Boolean(liveCoalescerRef.current?.hasPending(key));
          const recentTap = now - (lastLocalTapAtRef.current[key] ?? 0) < 900;
          const preserveFallback = shouldPreserveLocalFallbackCursor(
            incoming.timer.status,
            hadFallback,
            prev[key],
            l
          );
          if (preserveFallback) continue;
          if (isReset || (!hasQueued && !recentTap && !hasPendingPublish)) {
            next[key] = isReset
              ? laneToCursor(l)
              : reconcileServerLaneCursor(l, heatWorkout, localBlockCursorsRef.current[key]);
            changed = true;
          }
        }
        if (changed) localCursorsRef.current = next;
        return changed ? next : prev;
      });

      if (isReset) {
        purgeResetHeatsState([incoming]).catch(() => {});
      }

      // Preserve/enqueue local fallback progress and clear fallback timer once server starts heat
      promoteFallbackProgressForHeat(incoming);
    },
    [promoteFallbackProgressForHeat, purgeResetHeatsState, schedulePersistHeatInCache]
  );

  // Full offline prefetch of event data; returns true when LAN server responded (even if partial)
  const refreshAllData = useCallback(async (): Promise<boolean> => {
    if (!api) return false;
    const reqGen = sessionGenRef.current;
    setRefreshing(true);
    try {
      const [cfgRes, arenasRes, workoutsRes, heatsRes, judgesRes, notesRes] =
        await Promise.allSettled([
          api.getEventConfig(),
          api.getArenas(true),
          api.getWorkouts(true),
          api.getHeats(),
          api.getJudges(true),
          api.getJudgeNotes(),
        ]);
      if (sessionGenRef.current !== reqGen) return false;

      const patch: Partial<Omit<CachedEventBundle, 'lastSyncedAt'>> = {};

      if (cfgRes.status === 'fulfilled') {
        patch.eventConfig = cfgRes.value;
        setEventConfig(cfgRes.value);
        applyEventBrandColor(cfgRes.value.brandPrimaryColor);
      }
      if (arenasRes.status === 'fulfilled') {
        patch.arenas = arenasRes.value;
        setArenas(arenasRes.value);
      }
      if (workoutsRes.status === 'fulfilled') {
        workoutsRef.current = workoutsRes.value;
        patch.workouts = workoutsRes.value;
        setWorkouts(workoutsRes.value);
      }
      if (heatsRes.status === 'fulfilled') {
        clearAllHeatCacheTimers();
        for (const h of heatsRes.value) {
          latestHeatByIdRef.current[h.id] = h;
        }
        patch.heats = heatsRes.value;
        setHeats(heatsRes.value);
        if (heatsRes.value[0]?.timer?.serverTime) {
          const nextOffset = computeClockOffsetMs(heatsRes.value[0].timer.serverTime, Date.now());
          clockOffsetMsRef.current = nextOffset;
          setClockOffsetMs(nextOffset);
        }
        // Await reset-heat purge and fallback promotion BEFORE refreshAllData returns so subsequent outbox flush never races (E2E3-1, E2E3-2)
        await purgeResetHeatsState(heatsRes.value);
        if (sessionGenRef.current !== reqGen) return false;
        await Promise.all(
          heatsRes.value.map((h) => promoteFallbackProgressForHeat(h, { skipAutoFlush: true }))
        );
        if (sessionGenRef.current !== reqGen) return false;

        // Reconcile cached localCursors for non-SCHEDULED heats so lanes updated by other judges aren't masked (AUD3-7)
        const now = Date.now();
        setLocalCursors((prev) => {
          let changed = false;
          const next = { ...prev };
          for (const h of heatsRes.value) {
            if (h.timer.status === 'SCHEDULED') continue;
            const hadFallback = Boolean(
              localFallbackTimersRef.current[h.id] ||
                promotingFallbackHeatsRef.current.has(h.id)
            );
            const heatWorkout = workoutsRef.current.find((w) => w.id === h.workoutId) ?? null;
            for (const l of h.lanes) {
              const key = `${h.id}:${l.laneNumber}`;
              if (!next[key]) continue;
              const hasQueued = outboxRef.current.some((i) => i.key === `live:${key}`);
              const hasPendingPublish = Boolean(liveCoalescerRef.current?.hasPending(key));
              const recentTap = now - (lastLocalTapAtRef.current[key] ?? 0) < 900;
              const preserveFallback = shouldPreserveLocalFallbackCursor(
                h.timer.status,
                hadFallback,
                prev[key],
                l
              );
              if (hasQueued || recentTap || hasPendingPublish || preserveFallback) continue;
              next[key] = reconcileServerLaneCursor(
                l,
                heatWorkout,
                localBlockCursorsRef.current[key]
              );
              changed = true;
            }
          }
          if (changed) localCursorsRef.current = next;
          return changed ? next : prev;
        });
      }
      if (judgesRes.status === 'fulfilled') {
        patch.judges = judgesRes.value;
        setJudges(judgesRes.value);
      }
      if (notesRes.status === 'fulfilled') {
        for (const n of notesRes.value) seenNoteIdsRef.current.add(n.id);
        patch.judgeNotes = notesRes.value;
        setJudgeNotes(notesRes.value);
      }

      const results = [cfgRes, arenasRes, workoutsRes, heatsRes, judgesRes, notesRes];
      const any401 = results.some(
        (r) => r.status === 'rejected' && r.reason instanceof ApiError && r.reason.status === 401
      );
      if (any401) {
        authRequiredRef.current = true;
        setAuthRequired(true);
      } else if (notesRes.status === 'fulfilled') {
        authRequiredRef.current = false;
        setAuthRequired(false);
      }

      const syncedAt = new Date().toISOString();
      const merged = await mergeAndSaveCachedBundle(patch, syncedAt);
      if (sessionGenRef.current !== reqGen) return false;
      if (merged?.lastSyncedAt) {
        setLastSyncedAt(merged.lastSyncedAt);
        setServerReachable(true);
        return true;
      }
      const allNetworkErrors = results.every(
        (r) => r.status === 'rejected' && (!(r.reason instanceof ApiError) || r.reason.isNetworkError)
      );
      if (allNetworkErrors) {
        setServerReachable(false);
        return false;
      }
      // Server responded with an HTTP error (e.g. 401/403), meaning LAN server IS reachable
      setServerReachable(true);
      return true;
    } finally {
      if (sessionGenRef.current === reqGen) {
        setRefreshing(false);
      }
    }
  }, [api, clearAllHeatCacheTimers, promoteFallbackProgressForHeat, purgeResetHeatsState]);

  // Drain offline outbox queue (isolated per session generation so a stalled prior session never blocks a new one — AUD4-2)
  const runOutboxFlush = useCallback(async () => {
    if (!api) return;
    const reqGen = sessionGenRef.current;
    return outboxSingleFlightRef.current.run(reqGen, async () => {
      try {
        const currentQueue = await listOutbox();
        if (sessionGenRef.current !== reqGen) return;
        if (!currentQueue.some((i) => i.status === 'pending')) {
          setOutbox(currentQueue);
          return;
        }
        setSyncingOutbox(true);
        const res = await flushOutbox(api, {
          isStale: () => sessionGenRef.current !== reqGen,
        });
        if (sessionGenRef.current !== reqGen) return;
        if (res.authRequired) {
          authRequiredRef.current = true;
          setAuthRequired(true);
          outboxSingleFlightRef.current.reset();
        } else if (res.syncedCount > 0) {
          authRequiredRef.current = false;
          setAuthRequired(false);
        }
        for (const h of res.updatedHeats) {
          mergeHeatFromServer(h);
        }
        if (res.postedNotes.length > 0) {
          for (const n of res.postedNotes) seenNoteIdsRef.current.add(n.id);
          setJudgeNotes((prev) => {
            const ids = new Set(prev.map((n) => n.id));
            return [...res.postedNotes.filter((n) => !ids.has(n.id)), ...prev];
          });
        }
        const [updatedQueue, updatedReceipts] = await Promise.all([
          listOutbox(),
          loadLocalReceipts(),
        ]);
        if (sessionGenRef.current !== reqGen) return;
        outboxRef.current = updatedQueue;
        setOutbox(updatedQueue);
        setReceipts(updatedReceipts);
      } finally {
        if (sessionGenRef.current === reqGen) {
          setSyncingOutbox(false);
        }
      }
    });
  }, [api, mergeHeatFromServer]);

  runOutboxFlushRef.current = runOutboxFlush;
  const mergeHeatFromServerRef = useRef(mergeHeatFromServer);
  mergeHeatFromServerRef.current = mergeHeatFromServer;

  // Unified reconnect pipeline: refresh server state (awaiting reset purges + fallback promotion) BEFORE flushing outbox (E2E3-1, E2E3-2, AUD3-4, AUD4-2)
  const reconcileAndFlush = useCallback(async () => {
    if (!api) return;
    const reqGen = sessionGenRef.current;
    return reconcileSingleFlightRef.current.run(reqGen, async () => {
      const reachable = await refreshAllData();
      if (sessionGenRef.current !== reqGen) return;
      if (!reachable || sessionRef.current?.offlineOnly || authRequiredRef.current) return;
      await runOutboxFlush();
    });
  }, [api, refreshAllData, runOutboxFlush]);

  const reconcileAndFlushRef = useRef(reconcileAndFlush);
  reconcileAndFlushRef.current = reconcileAndFlush;

  const ensureStompConnected = useCallback(() => {
    const curSession = sessionRef.current;
    if (!curSession || curSession.offlineOnly || authRequiredRef.current) return;
    if (stompRef.current && !stompRef.current.isActive) {
      stompRef.current.connect(curSession.serverUrl, curSession.apiKey, curSession.judgeCode);
    }
  }, []);

  const probeOfflineSessionAuth = useCallback(
    (currentSession: SessionConfig, currentApi: F2ApiClient, cancelledFn?: () => boolean) => {
      currentApi
        .getAuthMe()
        .then((me) => {
          if (cancelledFn?.()) return;
          setServerReachable(true);
          if (!me.securityEnabled && me.canJudge) {
            const upgraded: SessionConfig = {
              ...currentSession,
              offlineOnly: false,
              securityEnabled: false,
              role: me.role,
              canJudge: me.canJudge,
              canHeadJudge: me.canHeadJudge,
              canAdmin: me.canAdmin,
            };
            saveSession(upgraded);
            sessionRef.current = upgraded;
            resetSessionPipelines();
            setSession(upgraded);
            authRequiredRef.current = false;
            setAuthRequired(false);
          } else {
            authRequiredRef.current = true;
            setAuthRequired(true);
          }
        })
        .catch((err) => {
          if (cancelledFn?.()) return;
          if (err instanceof ApiError && !err.isNetworkError) {
            setServerReachable(true);
            authRequiredRef.current = true;
            setAuthRequired(true);
          } else {
            setServerReachable(false);
          }
        });
    },
    [resetSessionPipelines]
  );

  // Connect STOMP + initial prefetch when session becomes active (or re-authenticated via sessionGen — AUD2-5)
  useEffect(() => {
    if (!session) {
      stompRef.current?.disconnect();
      stompRef.current = null;
      setAuthRequired(false);
      return;
    }

    // Offline-cached session has no API key: probe Open-LAN upgrade or prompt for key without STOMP error loops (AUD-12, AUD2-5)
    if (session.offlineOnly) {
      stompRef.current?.disconnect();
      stompRef.current = null;
      if (api) {
        let cancelled = false;
        probeOfflineSessionAuth(session, api, () => cancelled);
        return () => {
          cancelled = true;
        };
      }
      return;
    }

    const mgr = new F2StompManager({
      onStatusChange: (st) => {
        setWsState(st);
        if (st === 'connected') {
          setServerReachable(true);
          setAuthRequired(false);
          reconcileAndFlushRef.current();
        }
      },
      onHeatUpdate: (heat) => {
        mergeHeatFromServerRef.current(heat);
      },
      onJudgeNote: (note) => {
        const alreadySeen = seenNoteIdsRef.current.has(note.id);
        seenNoteIdsRef.current.add(note.id);
        setJudgeNotes((prev) => (prev.some((n) => n.id === note.id) ? prev : [note, ...prev]));
        if (!alreadySeen && !notesOpenRef.current) {
          setUnreadNotes((u) => u + 1);
        }
      },
      onAuthError: () => {
        authRequiredRef.current = true;
        setAuthRequired(true);
        liveCoalescerRef.current?.flushAllToFallback();
      },
      onTransportDrop: () => {
        // Server stopped or unreachable while Wi-Fi may still be up: expose OFFLINE + preserve pending coalesced taps (AUD2-4, E2E5-1)
        setServerReachable(false);
        effectiveOnlineRef.current = false;
        liveCoalescerRef.current?.flushAllToFallback();
      },
    });
    stompRef.current = mgr;
    // Always attempt LAN server connection & initial refresh even when navigator.onLine is false (E2E-2)
    mgr.connect(session.serverUrl, session.apiKey, session.judgeCode);
    reconcileAndFlushRef.current();

    return () => {
      mgr.disconnect();
      stompRef.current = null;
    };
  }, [session?.serverUrl, session?.apiKey, session?.judgeCode, session?.offlineOnly, sessionGen]);

  // Reconnect STOMP & run ordered refresh -> purge/promote -> flush when browser or LAN server becomes reachable (E2E3-1, E2E3-2, AUD3-4)
  useEffect(() => {
    if (!session || (!isBrowserOnline && !serverReachable)) return;
    if (session.offlineOnly) {
      if (api) {
        let cancelled = false;
        probeOfflineSessionAuth(session, api, () => cancelled);
        return () => {
          cancelled = true;
        };
      }
      return;
    }
    if (authRequiredRef.current) return;
    const wasInactive = Boolean(stompRef.current && !stompRef.current.isActive);
    if (wasInactive) {
      stompRef.current!.connect(session.serverUrl, session.apiKey, session.judgeCode);
    }
    if (isBrowserOnline || wasInactive) {
      reconcileAndFlushRef.current();
    }
  }, [api, isBrowserOnline, probeOfflineSessionAuth, serverReachable, session]);

  // Periodic background outbox retry every 12s while pending items exist
  useEffect(() => {
    if (!session || !effectiveOnline || session.offlineOnly || authRequired) return;
    const id = window.setInterval(() => {
      if (outboxRef.current.some((i) => i.status === 'pending')) {
        runOutboxFlush();
      }
    }, 12_000);
    return () => window.clearInterval(id);
  }, [authRequired, effectiveOnline, runOutboxFlush, session]);

  // Watch active heat topic over STOMP
  const activeHeatId =
    route.name === 'lane' || route.name === 'scorecard' || route.name === 'head'
      ? route.heatId
      : null;

  useEffect(() => {
    stompRef.current?.watchHeat(activeHeatId);
    if (activeHeatId != null && api && effectiveOnline) {
      let cancelled = false;
      const reqGen = sessionGenRef.current;
      api
        .getHeat(activeHeatId)
        .then((h) => {
          if (cancelled || sessionGenRef.current !== reqGen) return;
          setServerReachable(true);
          mergeHeatFromServer(h);
        })
        .catch((err) => {
          if (cancelled || sessionGenRef.current !== reqGen) return;
          if (err instanceof ApiError && err.isNetworkError) {
            setServerReachable(false);
          }
        });
      return () => {
        cancelled = true;
      };
    }
  }, [activeHeatId, api, effectiveOnline, mergeHeatFromServer]);

  const activeHeat = useMemo(
    () => (activeHeatId != null ? heats.find((h) => h.id === activeHeatId) ?? null : null),
    [activeHeatId, heats]
  );
  const activeHeatStatus = activeHeat?.timer.status ?? null;

  // Hydrate persisted lane draft when opening a lane
  const activeLaneKey =
    route.name === 'lane' || route.name === 'scorecard'
      ? `${route.heatId}:${route.laneNumber}`
      : null;
  const activeLaneNumber =
    route.name === 'lane' || route.name === 'scorecard' ? route.laneNumber : null;

  useEffect(() => {
    if (!activeLaneKey || activeHeatId == null || activeLaneNumber == null) return;
    let cancelled = false;
    const hydrationStartedAt = Date.now();
    Promise.all([
      kvGet<LaneLiveCursor>(`laneDraft:${activeLaneKey}`),
      kvGet<Record<number, LaneLiveCursor>>(`laneBlocks:${activeLaneKey}`),
      listOutbox(),
      loadLocalFallbackTimers(),
      latestHeatByIdRef.current[activeHeatId] ? Promise.resolve(null) : loadCachedBundle(),
    ]).then(([draft, blockDrafts, queued, savedFallbacks, cachedBundle]) => {
      if (cancelled) return;
      if (blockDrafts && Object.keys(blockDrafts).length > 0) {
        setLocalBlockCursors((prev) => {
          const updated = {
            ...prev,
            [activeLaneKey]: { ...blockDrafts, ...(prev[activeLaneKey] ?? {}) },
          };
          localBlockCursorsRef.current = updated;
          return updated;
        });
      }
      if (!draft) return;
      // Do not clobber a tap that happened while IDB hydration was in flight
      if ((lastLocalTapAtRef.current[activeLaneKey] ?? 0) >= hydrationStartedAt) return;
      const hasQueued = queued.some((i) => i.key === `live:${activeLaneKey}`);
      const hasFallback = Boolean(
        savedFallbacks[activeHeatId] || localFallbackTimersRef.current[activeHeatId]
      );
      let offlineAheadDraft = false;
      let completedFallbackDraft = false;
      if (!hasQueued && !hasFallback) {
        const cachedHeat =
          latestHeatByIdRef.current[activeHeatId] ??
          cachedBundle?.heats.find((h) => h.id === activeHeatId);
        const cachedLane = cachedHeat?.lanes.find((l) => l.laneNumber === activeLaneNumber);
        if (cachedHeat && cachedLane) {
          if (
            cachedHeat.timer.status === 'COMPLETED' &&
            hasUnsyncedLocalFallbackProgress(draft, cachedLane)
          ) {
            completedFallbackDraft = true;
          } else if (
            !effectiveOnlineRef.current &&
            cachedHeat.timer.status !== 'SCHEDULED' &&
            isDraftAheadOfCachedLane(draft, cachedLane)
          ) {
            offlineAheadDraft = true;
          }
        }
      }
      if (hasQueued || hasFallback || offlineAheadDraft || completedFallbackDraft) {
        setLocalCursors((prev) => {
          const existing = prev[activeLaneKey];
          if (!hasQueued && !hasFallback && existing) {
            if (completedFallbackDraft) {
              if (!hasUnsyncedLocalFallbackProgress(draft, existing)) return prev;
            } else if (!isDraftAheadOfCachedLane(draft, existing)) {
              return prev;
            }
          }
          const next = { ...prev, [activeLaneKey]: draft };
          localCursorsRef.current = next;
          return next;
        });
      }
    });
    return () => {
      cancelled = true;
    };
  }, [activeLaneKey, activeHeatId, activeLaneNumber, effectiveOnline, activeHeatStatus]);

  const activeWorkout = useMemo(
    () => (activeHeat ? workouts.find((w) => w.id === activeHeat.workoutId) ?? null : null),
    [activeHeat, workouts]
  );

  const activeLane = useMemo(() => {
    if (!activeHeat || (route.name !== 'lane' && route.name !== 'scorecard')) return null;
    return activeHeat.lanes.find((l) => l.laneNumber === route.laneNumber) ?? null;
  }, [activeHeat, route]);

  const activeCursor: LaneLiveCursor | null = useMemo(() => {
    if (!activeHeat || !activeLane) return null;
    const key = `${activeHeat.id}:${activeLane.laneNumber}`;
    const base = localCursors[key] ?? activeLane;
    return reconcileServerLaneCursor(base, activeWorkout, localBlockCursors[key]);
  }, [activeHeat, activeLane, activeWorkout, localBlockCursors, localCursors]);

  // Compute next heat on the same lane when Lane Lock is enabled (AUD-17)
  const nextLockedHeat = useMemo(
    () => findNextLockedHeat(heats, activeHeat, prefs.laneLock),
    [activeHeat, heats, prefs.laneLock]
  );

  const activeBlockCursors: Record<number, LaneLiveCursor> = useMemo(() => {
    if (!activeHeat || !activeLane) return {};
    const key = `${activeHeat.id}:${activeLane.laneNumber}`;
    return localBlockCursors[key] ?? {};
  }, [activeHeat, activeLane, localBlockCursors]);

  // Handle every live rep / no-rep / weight / tiebreak / finish tap
  const handleLaneCursorUpdate = useCallback(
    async (
      next: LaneLiveCursor,
      allowBackendSync: boolean,
      blockSnapshots?: Record<number, LaneLiveCursor>
    ) => {
      if (!activeHeat || !activeLane || !session) return;
      const key = `${activeHeat.id}:${activeLane.laneNumber}`;
      lastLocalTapAtRef.current[key] = Date.now();
      setLocalCursors((prev) => {
        const updated = { ...prev, [key]: next };
        localCursorsRef.current = updated;
        return updated;
      });
      kvSet(`laneDraft:${key}`, next).catch(() => {});

      const sortedBlocks = sortBlocks(activeWorkout);
      const currentBlock = sortedBlocks[next.currentBlockIndex];
      if (currentBlock || (blockSnapshots && Object.keys(blockSnapshots).length > 0)) {
        setLocalBlockCursors((prev) => {
          const laneMap: Record<number, LaneLiveCursor> = {
            ...(prev[key] ?? {}),
            ...(blockSnapshots ?? {}),
            ...(currentBlock ? { [currentBlock.id]: next } : {}),
          };
          kvSet(`laneBlocks:${key}`, laneMap).catch(() => {});
          const updated = { ...prev, [key]: laneMap };
          localBlockCursorsRef.current = updated;
          return updated;
        });
      }

      if (!allowBackendSync) return;

      const payload: LiveLaneUpdateRequest = {
        liveStatus: next.liveStatus,
        currentBlockIndex: next.currentBlockIndex,
        currentRound: next.currentRound,
        currentMovementIndex: next.currentMovementIndex,
        currentReps: next.currentReps,
        noRepCount: next.noRepCount,
        currentWeight: next.currentWeight,
        tiebreakSeconds: next.lastTiebreakSeconds,
        finishTimeSeconds: next.liveStatus === 'FINISHED' ? next.finishTimeSeconds : null,
        judgeCode: session.judgeCode || undefined,
      };

      // Coalesce burst taps per lane before publishing over STOMP (microtask-leading + 75ms trailing;
      // milestones flush immediately; offline/drop enqueues to IndexedDB outbox) (E2E2-1, E2E5-1)
      const label = `H${activeHeat.heatNumber} · L${activeLane.laneNumber} (${activeLane.participantName || ''})`;
      liveCoalescerRef.current?.enqueue({
        key,
        heatId: activeHeat.id,
        laneNumber: activeLane.laneNumber,
        label,
        payload,
        reqGen: sessionGenRef.current,
      });
    },
    [activeHeat, activeLane, activeWorkout, session]
  );

  // Guard leaving an active heat lane accidentally
  function requestNavigate(target: Route) {
    if (
      route.name === 'lane' &&
      target.name === 'heats' &&
      activeHeat &&
      (activeHeat.timer.status === 'RUNNING' ||
        activeHeat.timer.status === 'COUNTDOWN' ||
        activeHeat.timer.status === 'PAUSED')
    ) {
      setLeaveGuardTarget(target);
      return;
    }
    navigate(target);
  }

  async function handleSendJudgeNote(message: string, pinned: boolean) {
    if (!session) return;
    const payload = {
      workoutId: activeHeat?.workoutId ?? null,
      heatId: activeHeat?.id ?? null,
      message,
      pinned,
      authorName: session.judgeName || undefined,
      judgeCode: session.judgeCode || undefined,
    };

    if (api && !session.offlineOnly) {
      try {
        const created = await api.postJudgeNote(payload);
        seenNoteIdsRef.current.add(created.id);
        setServerReachable(true);
        setJudgeNotes((prev) => (prev.some((n) => n.id === created.id) ? prev : [created, ...prev]));
        return;
      } catch (err) {
        if (err instanceof ApiError && (err.isNetworkError || err.status >= 500 || err.status === 429)) {
          if (err.isNetworkError) {
            setServerReachable(false);
            effectiveOnlineRef.current = false;
          }
        } else if (err instanceof ApiError && err.status === 401) {
          setAuthRequired(true);
        } else {
          throw err;
        }
      }
    }

    await enqueueJudgeNote(
      activeHeat ? `Note · H${activeHeat.heatNumber}` : 'Judge Note',
      payload
    );
    setOutbox(await listOutbox());
  }

  async function handleInstallPwa() {
    const navInstall = (navigator as unknown as { install?: () => Promise<void> }).install;
    if (typeof navInstall === 'function') {
      try {
        await navInstall.call(navigator);
        setCanInstallPwa(false);
      } catch {
        // user canceled
      }
      return;
    }
    if (deferredInstallRef.current) {
      const prompt = deferredInstallRef.current;
      deferredInstallRef.current = null;
      await prompt.prompt();
      await prompt.userChoice;
      setCanInstallPwa(false);
    }
  }

  function updatePrefs(patch: Partial<TerminalPreferences>) {
    setPrefs((prev) => {
      const next = { ...prev, ...patch };
      savePreferences(next);
      return next;
    });
  }

  const pendingCount = outbox.filter((i) => i.status === 'pending').length;
  const conflictCount = outbox.filter((i) => i.status === 'conflict').length;

  const showBack = route.name !== 'login' && route.name !== 'heats';
  const headerTitle =
    route.name === 'lane' && activeHeat
      ? `${t(locale, 'heat')} ${activeHeat.heatNumber} · ${t(locale, 'lane')} ${route.laneNumber}`
      : route.name === 'scorecard' && activeHeat
        ? `${t(locale, 'scorecard')} · L${route.laneNumber}`
        : route.name === 'head' && activeHeat
          ? `${t(locale, 'headConsoleTitle')} · H${activeHeat.heatNumber}`
          : undefined;
  const headerSubtitle =
    route.name !== 'login' && route.name !== 'heats' && activeHeat
      ? `${activeHeat.arenaName} · E${activeHeat.eventNumber} ${activeHeat.workoutName}`
      : undefined;

  return (
    <div class="flex min-h-dvh flex-col bg-[var(--bg-canvas)] text-[var(--ink-primary)]">
      <TopBar
        locale={locale}
        eventConfig={eventConfig}
        session={session}
        wsState={wsState}
        isBrowserOnline={effectiveOnline}
        pendingCount={pendingCount}
        conflictCount={conflictCount}
        themePref={themePref}
        showBack={showBack}
        onBack={() => {
          if (route.name === 'scorecard') {
            navigate({ name: 'lane', heatId: route.heatId, laneNumber: route.laneNumber });
          } else {
            requestNavigate({ name: 'heats' });
          }
        }}
        titleOverride={headerTitle}
        subtitleOverride={headerSubtitle}
        showNotesButton={Boolean(session)}
        unreadNotesCount={unreadNotes}
        onOpenNotes={() => {
          setUnreadNotes(0);
          setNotesOpen(true);
        }}
        onOpenSync={() => setSyncOpen(true)}
        onToggleTheme={() => setThemePrefState((cur) => toggleQuickTheme(cur))}
        onOpenSettings={() => setSettingsOpen(true)}
      />

      {authRequired && session && route.name !== 'login' && (
        <div
          role="alert"
          class="border-b border-[var(--signal-warn)] bg-[var(--signal-warn-soft)] px-3 py-2 text-xs text-[var(--signal-warn)]"
        >
          <div class="mx-auto flex max-w-6xl flex-wrap items-center justify-between gap-2">
            <span class="font-medium">{t(locale, 'authRequiredBanner')}</span>
            <button
              type="button"
              onClick={() => navigate({ name: 'login' })}
              class="btn-tactile h-8 rounded-md bg-[var(--accent)] px-3 text-xs font-bold text-[var(--accent-ink)]"
            >
              {t(locale, 'reauthenticateBtn')}
            </button>
          </div>
        </div>
      )}

      {route.name === 'login' || !session ? (
        <LoginView
          locale={locale}
          cachedEvent={eventConfig}
          hasCachedSession={Boolean(eventConfig && heats.length > 0)}
          onAuthenticated={(newSession, loadedJudges) => {
            clearAllDeferredPromotionTimers();
            clearAllHeatCacheTimers();
            resetSessionPipelines();
            saveSession(newSession);
            sessionRef.current = newSession;
            setSession(newSession);
            setServerReachable(true);
            authRequiredRef.current = false;
            setAuthRequired(false);
            if (loadedJudges.length > 0) setJudges(loadedJudges);
            navigate({ name: 'heats' }, true);
          }}
          onContinueOffline={() => {
            const offlineSession: SessionConfig = session ?? {
              serverUrl: '',
              apiKey: '',
              judgeCode: '',
              judgeName: 'Offline Judge',
              role: 'JUDGE',
              securityEnabled: true,
              canJudge: true,
              canHeadJudge: false,
              canAdmin: false,
              offlineOnly: true,
            };
            saveSession(offlineSession);
            setSession(offlineSession);
            navigate({ name: 'heats' }, true);
          }}
        />
      ) : route.name === 'heats' ? (
        <HeatsView
          locale={locale}
          session={session}
          arenas={arenas}
          heats={heats}
          laneLock={prefs.laneLock}
          lastSyncedAt={lastSyncedAt}
          refreshing={refreshing}
          onRefresh={() => {
            ensureStompConnected();
            reconcileAndFlush();
          }}
          onSetLaneLock={(lock: LaneLockConfig | null) => updatePrefs({ laneLock: lock })}
          onSelectLane={(heatId, laneNumber) => navigate({ name: 'lane', heatId, laneNumber })}
          onOpenHeadConsole={(heatId) => navigate({ name: 'head', heatId })}
        />
      ) : route.name === 'head' && activeHeat && api && session.canHeadJudge ? (
        <HeadJudgeView
          key={activeHeat.id}
          locale={locale}
          heat={activeHeat}
          allHeats={heats}
          workout={activeWorkout}
          clockOffsetMs={clockOffsetMs}
          trackNoReps={prefs.trackNoReps}
          api={api}
          onHeatUpdated={mergeHeatFromServer}
          onHeatsUpdated={(list) => list.forEach(mergeHeatFromServer)}
          onJumpToLane={(laneNumber) =>
            navigate({ name: 'lane', heatId: activeHeat.id, laneNumber })
          }
          onSendTimerViaWs={(action, countdown) =>
            Boolean(stompRef.current?.publishTimerCommand(activeHeat.id, action, countdown))
          }
        />
      ) : route.name === 'scorecard' && activeHeat && activeLane && activeCursor && api ? (
        <ScorecardView
          key={`${activeHeat.id}:${activeLane.laneNumber}`}
          locale={locale}
          heat={activeHeat}
          lane={activeLane}
          workout={activeWorkout}
          eventConfig={eventConfig}
          session={session}
          liveCursor={activeCursor}
          blockCursors={activeBlockCursors}
          trackNoReps={prefs.trackNoReps}
          isOnline={effectiveOnline}
          api={api}
          nextLockedHeat={nextLockedHeat}
          onSubmitted={async () => {
            setOutbox(await listOutbox());
            setReceipts(await loadLocalReceipts());
          }}
          onAuthRequired={() => setAuthRequired(true)}
          onBackToLane={() =>
            navigate({ name: 'lane', heatId: activeHeat.id, laneNumber: activeLane.laneNumber })
          }
          onGoNextLockedHeat={(heatId, laneNumber) =>
            navigate({ name: 'lane', heatId, laneNumber })
          }
        />
      ) : route.name === 'lane' && activeHeat && activeLane && activeCursor ? (
        <JudgeLaneView
          key={`${activeHeat.id}:${activeLane.laneNumber}`}
          locale={locale}
          heat={activeHeat}
          lane={activeLane}
          workout={activeWorkout}
          cursor={activeCursor}
          blockCursors={activeBlockCursors}
          clockOffsetMs={clockOffsetMs}
          prefs={prefs}
          isOnline={effectiveOnline}
          canHeadJudge={session.canHeadJudge}
          localFallbackTimer={localFallbackTimers[activeHeat.id] ?? null}
          nextLockedHeat={nextLockedHeat}
          onUpdateCursor={handleLaneCursorUpdate}
          onStartLocalFallback={() =>
            setLocalFallbackTimers((prev) => {
              const next = {
                ...prev,
                [activeHeat.id]: {
                  heatId: activeHeat.id,
                  startedAtMs: Date.now(),
                  stoppedAtMs: null,
                },
              };
              saveLocalFallbackTimers(next).catch(() => {});
              return next;
            })
          }
          onStopLocalFallback={() =>
            setLocalFallbackTimers((prev) => {
              const cur = prev[activeHeat.id];
              if (!cur) return prev;
              const next = {
                ...prev,
                [activeHeat.id]: { ...cur, stoppedAtMs: Date.now() },
              };
              saveLocalFallbackTimers(next).catch(() => {});
              return next;
            })
          }
          onOpenScorecard={() =>
            navigate({ name: 'scorecard', heatId: activeHeat.id, laneNumber: activeLane.laneNumber })
          }
          onOpenHeadConsole={() => navigate({ name: 'head', heatId: activeHeat.id })}
          onGoNextLockedHeat={(heatId, laneNumber) =>
            navigate({ name: 'lane', heatId, laneNumber })
          }
          onToggleAudio={() => updatePrefs({ audioEnabled: !prefs.audioEnabled })}
        />
      ) : (
        <main class="mx-auto flex max-w-md flex-1 flex-col items-center justify-center gap-3 p-6 text-center">
          <p class="text-sm text-[var(--ink-secondary)]">{t(locale, 'noHeatsFound')}</p>
          <button
            type="button"
            onClick={() => navigate({ name: 'heats' })}
            class="btn-tactile h-10 rounded-md bg-[var(--accent)] px-4 text-sm font-semibold text-[var(--accent-ink)]"
          >
            {t(locale, 'heatsTitle')}
          </button>
        </main>
      )}

      {/* Drawers */}
      <JudgeNotesDrawer
        open={notesOpen}
        onClose={() => setNotesOpen(false)}
        locale={locale}
        notes={judgeNotes}
        heatId={activeHeat?.id ?? null}
        workoutId={activeHeat?.workoutId ?? null}
        canPin={Boolean(session?.canHeadJudge)}
        onSendNote={handleSendJudgeNote}
      />

      <SyncQueueDrawer
        open={syncOpen}
        onClose={() => setSyncOpen(false)}
        locale={locale}
        outbox={outbox}
        receipts={receipts}
        syncing={syncingOutbox}
        onSyncNow={() => {
          ensureStompConnected();
          reconcileAndFlush();
        }}
        onRetryItem={async (key) => {
          await markOutboxItemPending(key);
          setOutbox(await listOutbox());
          runOutboxFlush();
        }}
        onDiscardItem={async (key) => {
          await removeOutboxItem(key);
          setOutbox(await listOutbox());
        }}
        onFixScorePin={async (key, newPin) => {
          await updateQueuedScorePinAndRetry(key, newPin);
          setOutbox(await listOutbox());
          runOutboxFlush();
        }}
        onExportBackup={buildBackupExportJson}
      />

      <SettingsDrawer
        open={settingsOpen}
        onClose={() => setSettingsOpen(false)}
        locale={locale}
        onSetLocale={(l) => {
          setLocaleState(l);
          saveLocale(l);
        }}
        themePref={themePref}
        onSetThemePref={(p) => {
          setThemePrefState(p);
          applyThemePreference(p);
        }}
        prefs={prefs}
        onUpdatePrefs={updatePrefs}
        session={session}
        canInstallPwa={canInstallPwa}
        onInstallPwa={handleInstallPwa}
        onDisconnect={() => {
          clearSession();
          clearAllDeferredPromotionTimers();
          clearAllHeatCacheTimers();
          latestHeatByIdRef.current = {};
          resetSessionPipelines();
          sessionRef.current = null;
          setSession(null);
          authRequiredRef.current = false;
          setAuthRequired(false);
          setUnreadNotes(0);
          seenNoteIdsRef.current.clear();
          localCursorsRef.current = {};
          setLocalCursors({});
          localBlockCursorsRef.current = {};
          setLocalBlockCursors({});
          navigate({ name: 'login' }, true);
        }}
      />

      {/* Active Heat Accidental-Exit Confirmation Dialog */}
      <NativeDialog
        open={leaveGuardTarget != null}
        onClose={() => setLeaveGuardTarget(null)}
        titleId="leave-heat-title"
      >
        <div class="p-5">
          <h1 id="leave-heat-title" class="text-lg font-semibold text-[var(--ink-primary)]">
            {t(locale, 'leaveHeatTitle')}
          </h1>
          <p class="mt-2 text-sm text-[var(--ink-secondary)]">{t(locale, 'leaveHeatBody')}</p>
          <div class="mt-5 flex justify-end gap-2">
            <button
              type="button"
              autofocus
              onClick={() => setLeaveGuardTarget(null)}
              class="btn-tactile h-10 rounded-md border border-[var(--border-strong)] bg-[var(--bg-elevated)] px-4 text-sm font-semibold text-[var(--ink-primary)]"
            >
              {t(locale, 'stayHere')}
            </button>
            <button
              type="button"
              onClick={() => {
                const target = leaveGuardTarget;
                setLeaveGuardTarget(null);
                if (target) navigate(target);
              }}
              class="btn-tactile h-10 rounded-md bg-[var(--signal-warn)] px-4 text-sm font-bold text-[var(--signal-warn-ink)]"
            >
              {t(locale, 'leaveAnyway')}
            </button>
          </div>
        </div>
      </NativeDialog>
    </div>
  );
}
