// SPDX-License-Identifier: Apache-2.0
//
// Alert sound, desktop notification and the assertive line of the shell and the kiosk (docs/15
// §3.2, §3.4, §9.9a; ADR-0011 C-313, C-314). Mounted once per page by Shell (normal and kiosk
// layout); renders the visually hidden `aria-live="assertive"` line only.
//
//   - Reads the user's settings (GET /auth/me/preferences; the defaults keep everything off) and,
//     in the kiosk, the `alert_sound=on|off` key of the URL (that screen only).
//   - While the sound or the desktop notification is on (always in the kiosk) it subscribes to the
//     `alert` topic (every environment) and decides each transition with decide.ts. One tab sounds
//     and notifies (tabs.ts); every tab refreshes the bell count and announces.
//   - Repeats the critical sound every `repeat_s` seconds while unacknowledged critical alerts in
//     the scope remain (GET /overview/alerts?state=FIRING&severity=critical, refreshed by every
//     push and every 30 s), until they are acknowledged or resolved, or the device is muted.
//   - A gesture anywhere on the page (pointer or key) unlocks a blocked AudioContext and plays the
//     sound that waited once; the tab the user acts in takes the lead.
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router';

import {
  DEFAULT_PREFERENCES,
  listCriticalFiring,
  usePreferences,
  type UserPreferences,
} from '../../../api/preferences';
import { useTeams } from '../../../api/teams';
import { formatAlertNumber, normalizeAlertUnit } from '../../../components/AlertValue';
import { ruleDisplayName } from '../../../components/ruleName';
import { SafeText } from '../../../components/SafeText';
import type { PushFrame } from '../../../realtime/frames';
import { useTopic } from '../../../realtime/hooks';
import { teamAppIds } from '../../../state/teamFilter';

import {
  announces,
  notifies,
  parseAlertPush,
  repeatIntervalMs,
  soundOf,
  unackedCritical,
  type AlertPush,
  type ScopeApps,
} from './decide';
import { showDesktopNotification } from './desktop';
import { alarmPlayer, unlockAudio, useAlertSoundStore } from './store';
import { TabCoordinator } from './tabs';

/** Query key of the unacknowledged critical alerts (the repeat, the kiosk badge). */
export const UNACKED_CRITICAL_KEY = ['alerts', 'sound', 'critical-firing'] as const;
/** Most inhibited event ids remembered. */
const MAX_INHIBITED = 500;
/** How often the repeat checks its interval, ms. */
const REPEAT_TICK_MS = 1_000;

/** The settings in effect: the user's, with the kiosk's `alert_sound` key over the sound switch. */
export function effectivePreferences(
  stored: UserPreferences,
  kiosk: boolean,
  urlSound: 'on' | 'off' | undefined,
): UserPreferences {
  if (!kiosk || urlSound === undefined) {
    return stored;
  }
  return { ...stored, alert_sound: { ...stored.alert_sound, enabled: urlSound === 'on' } };
}

/** The deep link of a desktop notification (docs/15 §9.9a). */
export function alertLink(eventId: string): string {
  return `/alerts?alert=${encodeURIComponent(eventId)}`;
}

function prefersReducedMotion(): boolean {
  try {
    return window.matchMedia('(prefers-reduced-motion: reduce)').matches;
  } catch {
    // No matchMedia (old browsers, some test environments): motion is allowed.
    return false;
  }
}

/** The assertive line: "Critical alert: <rule>" for the last announced transition. */
function AlertAnnouncer() {
  const { t } = useTranslation(['common', 'shell']);
  const { t: tc } = useTranslation();
  const announcement = useAlertSoundStore((s) => s.announcement);
  return (
    <div
      className="visually-hidden"
      aria-live="assertive"
      aria-atomic="true"
      data-testid="alert-sound-live"
    >
      {announcement !== null && (
        <span key={announcement.id} data-severity={announcement.severity}>
          {announcement.severity === 'critical'
            ? t('shell:alertSound.announce.critical')
            : t('shell:alertSound.announce.warn')}{' '}
          <SafeText
            value={
              announcement.ruleName === null ? null : ruleDisplayName(tc, announcement.ruleName)
            }
            peek={false}
          />
        </span>
      )}
    </div>
  );
}

export interface AlertSoundControllerProps {
  /** The kiosk layout (docs/15 §3.4): always subscribed, the badge counts. */
  readonly kiosk: boolean;
  /** The kiosk's `alert_sound` URL key (ignored outside the kiosk). */
  readonly urlSound?: 'on' | 'off' | undefined;
}

export function AlertSoundController({ kiosk, urlSound }: AlertSoundControllerProps) {
  const { t, i18n } = useTranslation(['common', 'shell']);
  const { t: tc } = useTranslation();
  const queryClient = useQueryClient();
  const navigate = useNavigate();
  const stored = usePreferences();
  const prefs = useMemo(
    () => effectivePreferences(stored.data ?? DEFAULT_PREFERENCES, kiosk, urlSound),
    [stored.data, kiosk, urlSound],
  );
  const soundOn = prefs.alert_sound.enabled;
  const desktopOn = prefs.desktop_notify.enabled;
  const active = soundOn || desktopOn || kiosk;

  const teams = useTeams();
  const scopeApps: ScopeApps = useMemo(() => {
    if (prefs.alert_scope !== 'my_teams') {
      return null;
    }
    // While the teams load, "my teams" holds nothing (never every application by mistake).
    return teamAppIds('mine', teams.data?.data ?? null) ?? new Set<number>();
  }, [prefs.alert_scope, teams.data]);

  const muted = useAlertSoundStore((s) => s.muted);
  const setEnabled = useAlertSoundStore((s) => s.setEnabled);
  const setAudio = useAlertSoundStore((s) => s.setAudio);
  const setPending = useAlertSoundStore((s) => s.setPending);
  const setUnackedCritical = useAlertSoundStore((s) => s.setUnackedCritical);
  const announce = useAlertSoundStore((s) => s.announce);
  const setMutedRaw = useAlertSoundStore.setState;

  useEffect(() => {
    setEnabled(soundOn);
  }, [soundOn, setEnabled]);

  // The device mute of another tab (the storage event).
  useEffect(() => {
    const onStorage = (event: StorageEvent): void => {
      if (event.key === 'argos.ui.alertMute') {
        setMutedRaw({ muted: event.newValue === '1' });
      }
    };
    globalThis.addEventListener('storage', onStorage);
    return () => {
      globalThis.removeEventListener('storage', onStorage);
    };
  }, [setMutedRaw]);

  // The tab coordination while anything may sound or notify.
  const coordinatorRef = useRef<TabCoordinator | null>(null);
  const [leader, setLeader] = useState(false);
  useEffect(() => {
    if (!soundOn && !desktopOn) {
      return undefined;
    }
    const coordinator = new TabCoordinator();
    coordinatorRef.current = coordinator;
    let live = true;
    const off = coordinator.onLeaderChange(setLeader);
    // The first state (without Web Locks every tab leads at once; with them the lock answers).
    void Promise.resolve().then(() => {
      if (live) {
        setLeader(coordinator.isLeader());
      }
    });
    return () => {
      live = false;
      off();
      coordinator.dispose();
      if (coordinatorRef.current === coordinator) {
        coordinatorRef.current = null;
      }
      setLeader(false);
    };
  }, [soundOn, desktopOn]);

  // The AudioContext: created while the sound is on, to learn whether autoplay is blocked.
  useEffect(() => {
    if (!soundOn || muted) {
      return undefined;
    }
    const player = alarmPlayer();
    setAudio(player.prepare());
    return player.subscribe(() => {
      setAudio(player.state());
    });
  }, [soundOn, muted, setAudio]);

  // A gesture anywhere: this tab leads, and a blocked context starts (playing what waited).
  const volume = prefs.alert_sound.volume;
  useEffect(() => {
    if (!soundOn && !desktopOn) {
      return undefined;
    }
    const onGesture = (): void => {
      coordinatorRef.current?.takeOver();
      const s = useAlertSoundStore.getState();
      if (soundOn && !s.muted && s.audio === 'blocked') {
        void unlockAudio(volume);
      }
    };
    globalThis.addEventListener('pointerdown', onGesture, true);
    globalThis.addEventListener('keydown', onGesture, true);
    return () => {
      globalThis.removeEventListener('pointerdown', onGesture, true);
      globalThis.removeEventListener('keydown', onGesture, true);
    };
  }, [soundOn, desktopOn, volume]);

  // Unacknowledged critical alerts (the repeat and the kiosk badge).
  const repeatMs = repeatIntervalMs(prefs);
  const critical = useQuery({
    queryKey: UNACKED_CRITICAL_KEY,
    queryFn: listCriticalFiring,
    enabled: kiosk || repeatMs !== null,
    refetchInterval: 30_000,
    staleTime: 10_000,
    retry: false,
  });
  // The firing events whose push named an inhibition (GET /overview/alerts does not say).
  const [inhibited, setInhibited] = useState<ReadonlySet<string>>(() => new Set());
  const unacked = useMemo(
    () => unackedCritical(critical.data ?? [], scopeApps, inhibited),
    [critical.data, scopeApps, inhibited],
  );
  const unackedCount = unacked.length;
  useEffect(() => {
    setUnackedCritical(unackedCount);
  }, [unackedCount, setUnackedCritical]);

  // When the critical sound last played (set when the first unacknowledged alert appears).
  const lastCriticalAt = useRef(0);

  /** Sound and desktop notification of one transition (the leading tab only). */
  const act = useCallback(
    (push: AlertPush): void => {
      const coordinator = coordinatorRef.current;
      if (coordinator === null || !coordinator.isLeader() || !coordinator.claim(push.eventId)) {
        return;
      }
      const kind = soundOf(push, prefs, scopeApps);
      if (kind !== null && !useAlertSoundStore.getState().muted) {
        const player = alarmPlayer();
        const result = player.play(kind, prefs.alert_sound.volume);
        setAudio(player.state());
        if (result === 'blocked') {
          setPending(kind);
        }
        if (kind === 'critical') {
          lastCriticalAt.current = Date.now();
        }
      }
      if (notifies(push, prefs, scopeApps)) {
        const severity =
          push.reason === 'escalated' || push.severity === 'critical' ? 'critical' : 'warn';
        const severityText =
          severity === 'critical'
            ? t('shell:alertSound.desktop.critical')
            : t('shell:alertSound.desktop.warn');
        const title =
          push.appId === null
            ? t('shell:alertSound.desktop.titleServer', { severity: severityText })
            : t('shell:alertSound.desktop.title', {
                severity: severityText,
                app: push.appName ?? String(push.appId),
                env: push.env ?? '',
              });
        const rule = push.ruleName === null ? '' : ruleDisplayName(tc, push.ruleName);
        const unit = normalizeAlertUnit(push.unit);
        const body =
          push.value === null
            ? rule
            : push.threshold === null
              ? t('shell:alertSound.desktop.bodyValue', {
                  rule,
                  value: formatAlertNumber(push.value, unit, i18n.language),
                })
              : t('shell:alertSound.desktop.body', {
                  rule,
                  value: formatAlertNumber(push.value, unit, i18n.language),
                  threshold: formatAlertNumber(push.threshold, unit, i18n.language),
                });
        showDesktopNotification({
          title,
          body,
          tag: push.eventId,
          requireInteraction: severity === 'critical',
          onClick: () => {
            void navigate(alertLink(push.eventId));
          },
        });
      }
    },
    [prefs, scopeApps, setAudio, setPending, t, tc, i18n.language, navigate],
  );

  const handle = useCallback(
    (data: unknown, shared: boolean): void => {
      const push = parseAlertPush(data);
      if (push === null) {
        return;
      }
      if (!shared) {
        // Every tab: the bell count and the repeat list follow the transition.
        void queryClient.invalidateQueries({ queryKey: ['alerts', 'firing-count'] });
        void queryClient.invalidateQueries({ queryKey: UNACKED_CRITICAL_KEY });
        if (push.inhibitedBy !== null) {
          setInhibited((current) => {
            const next = new Set(current.size >= MAX_INHIBITED ? [] : current);
            next.add(push.eventId);
            return next;
          });
        }
        const severity = announces(push, prefs, scopeApps);
        if (severity !== null) {
          announce(severity, push.ruleName);
        }
      }
      const coordinator = coordinatorRef.current;
      if (coordinator === null) {
        return;
      }
      if (!coordinator.isLeader()) {
        if (!shared) {
          coordinator.share(data);
        }
        return;
      }
      act(push);
    },
    [queryClient, prefs, scopeApps, announce, act],
  );

  useTopic('alert', active ? {} : null, {
    onData: (frame: PushFrame) => {
      handle(frame.data, false);
    },
    onResync: () => {
      void queryClient.invalidateQueries({ queryKey: UNACKED_CRITICAL_KEY });
    },
  });

  // Pushes other tabs forwarded (the leader handles each event once).
  useEffect(() => {
    if (!leader) {
      return undefined;
    }
    return coordinatorRef.current?.onShared((data) => {
      handle(data, true);
    });
  }, [leader, handle]);

  // The repeat of unacknowledged critical alerts (C-314).
  useEffect(() => {
    if (repeatMs === null || !leader || muted || unackedCount === 0) {
      return undefined;
    }
    const timer = setInterval(() => {
      const now = Date.now();
      if (now - lastCriticalAt.current < repeatMs) {
        return;
      }
      lastCriticalAt.current = now;
      const coordinator = coordinatorRef.current;
      if (
        coordinator === null ||
        !coordinator.claim(`repeat:${String(Math.floor(now / repeatMs))}`)
      ) {
        return;
      }
      const player = alarmPlayer();
      const result = player.play('repeat', volume);
      setAudio(player.state());
      if (result === 'blocked') {
        setPending('repeat');
      }
    }, REPEAT_TICK_MS);
    return () => {
      clearInterval(timer);
    };
  }, [repeatMs, leader, muted, unackedCount, volume, setAudio, setPending]);

  // The repeat counts from now when the first unacknowledged critical alert appears.
  const hadUnacked = useRef(false);
  useEffect(() => {
    if (unackedCount > 0 && !hadUnacked.current) {
      lastCriticalAt.current = Date.now();
    }
    hadUnacked.current = unackedCount > 0;
  }, [unackedCount]);

  return <AlertAnnouncer />;
}

/** Whether the kiosk badge inverts its colours for an announcement (not with reduced motion). */
export function flashAllowed(): boolean {
  return !prefersReducedMotion();
}
