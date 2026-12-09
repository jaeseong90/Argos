// SPDX-License-Identifier: Apache-2.0
//
// Instance / app status badge (docs/15 §6.4, C-8, T-UI-008). The label text is always shown next to
// the coloured dot, so the colour never carries the meaning alone (docs/15 §13, WO-04 C-9). The
// labels are the one status vocabulary (STATUS_LABEL_KEYS) the overview and dashboard pills share.
// ADR-0011 C-320/C-321 (2026-12-08): STALE is shown as "Suspected down" (connection lost) and the
// additive BUSY as "Busy" (purple, hourglass: alive but paused by GC or a stall); the tooltip names
// the liveness cause (`state_cause`), how long ago it began (`state_since`) and the seconds left
// before the server judges DOWN; an unknown value is "Unknown".
import { HourglassOutlined } from '@ant-design/icons';
import { Tooltip } from 'antd';
import { useTranslation } from 'react-i18next';

import { useClock } from '../state/useTimeRange';

import './badges.css';

/** Status values of docs/14 (overview status, instance state; BUSY is additive, C-320). */
export const INSTANCE_STATUSES = ['UP', 'STALE', 'DOWN', 'WARN', 'BUSY'] as const;
export type InstanceStatus = (typeof INSTANCE_STATUSES)[number];

/**
 * Reasons the server gives for WARN (docs/15 §6.4, docs/12 §4.2, ADR-0010 C-216 (2)): clock skew,
 * drops, outdated agent (`old_version`; `outdated_agent` is the older spelling), module disabled,
 * kill switch, configuration drift, context leak.
 */
export const WARN_REASONS = [
  'clock_skew',
  'drops',
  'old_version',
  'outdated_agent',
  'module_disabled',
  'kill_switch',
  'config_drift',
  'context_leak',
  'liveness_flap',
] as const;
export type WarnReason = (typeof WARN_REASONS)[number];

/** The i18n keys (namespace common) of the WARN reason labels. */
export type WarnReasonKey =
  | 'component.status.warnReason.clockSkew'
  | 'component.status.warnReason.drops'
  | 'component.status.warnReason.outdatedAgent'
  | 'component.status.warnReason.moduleDisabled'
  | 'component.status.warnReason.killSwitch'
  | 'component.status.warnReason.configDrift'
  | 'component.status.warnReason.contextLeak'
  | 'component.status.warnReason.livenessFlap'
  | 'component.status.warnReason.other';

/** The i18n key (namespace common) of a WARN reason code; unknown codes are "Other". */
export function warnReasonKey(reason: string): WarnReasonKey {
  switch (reason.trim().toLowerCase()) {
    case 'clock_skew':
      return 'component.status.warnReason.clockSkew';
    case 'drops':
      return 'component.status.warnReason.drops';
    case 'old_version':
    case 'outdated_agent':
      return 'component.status.warnReason.outdatedAgent';
    case 'module_disabled':
      return 'component.status.warnReason.moduleDisabled';
    case 'kill_switch':
      return 'component.status.warnReason.killSwitch';
    case 'config_drift':
      return 'component.status.warnReason.configDrift';
    case 'context_leak':
      return 'component.status.warnReason.contextLeak';
    case 'liveness_flap':
      return 'component.status.warnReason.livenessFlap';
    default:
      return 'component.status.warnReason.other';
  }
}

/**
 * The one status vocabulary of every screen (StatusBadge, the overview and dashboard pills, the
 * map), sentence case (docs/15 §13.1): Up, Warning, Busy, Suspected down, Down, Unknown.
 */
export const STATUS_LABEL_KEYS = {
  UP: 'common:component.status.up',
  WARN: 'common:component.status.warn',
  BUSY: 'common:component.status.busy',
  STALE: 'common:component.status.stale',
  DOWN: 'common:component.status.down',
  UNKNOWN: 'common:component.status.unknown',
} as const satisfies Record<InstanceStatus | 'UNKNOWN', string>;

const STATUS_CLASS: Record<InstanceStatus | 'UNKNOWN', string> = {
  UP: 'status-badge--up',
  STALE: 'status-badge--stale',
  DOWN: 'status-badge--down',
  WARN: 'status-badge--warn',
  BUSY: 'status-badge--busy',
  UNKNOWN: 'status-badge--unknown',
};

/**
 * Worst-first order of the states (docs/15 §6.4, C-321): DOWN > STALE > BUSY > WARN > UP; an
 * unknown value ranks like DOWN (never hide a state the UI does not know).
 */
export const STATUS_RANK: Readonly<Record<InstanceStatus | 'UNKNOWN', number>> = {
  UP: 0,
  WARN: 1,
  BUSY: 2,
  STALE: 3,
  DOWN: 4,
  UNKNOWN: 4,
};

/** The worst of some states (C-321); DOWN for none. */
export function worstStatus(values: readonly (string | null | undefined)[]): InstanceStatus {
  let worst: InstanceStatus | null = null;
  for (const value of values) {
    const status = normalizeStatus(value);
    const known: InstanceStatus = status === 'UNKNOWN' ? 'DOWN' : status;
    if (worst === null || STATUS_RANK[known] > STATUS_RANK[worst]) {
      worst = known;
    }
  }
  return worst ?? 'DOWN';
}

/** Whether a state counts as up (UP or WARN; BUSY collects nothing while paused, C-321). */
export function countsAsUp(value: string | null | undefined): boolean {
  const status = normalizeStatus(value);
  return status === 'UP' || status === 'WARN';
}

/**
 * The server's liveness timings of docs/12 §4.2 (defaults; C-320): DOWN 15 s after a stream end,
 * 20 s without a heartbeat (STALE at 12 s), 60 s while busy (BUSY at 12 s).
 */
export const LIVENESS_DEFAULTS = {
  suspectAfterS: 12,
  downAfterS: 20,
  downAfterCloseS: 15,
  busyMaxS: 60,
} as const;

/** The liveness evidence of an instance (docs/14 §4.3 `liveness`, C-320). */
export interface LivenessValues {
  readonly gc_pause_max_ms_10m?: number | null;
  readonly heap_after_gc_pct?: number | null;
  readonly stall_max_ms_10m?: number | null;
  readonly heartbeat_interval_s?: number | null;
}

/** Normalises an API status string (case-insensitive); anything else is UNKNOWN. */
export function normalizeStatus(value: string | null | undefined): InstanceStatus | 'UNKNOWN' {
  const upper = (value ?? '').trim().toUpperCase();
  return (INSTANCE_STATUSES as readonly string[]).includes(upper)
    ? (upper as InstanceStatus)
    : 'UNKNOWN';
}

/**
 * Abbreviated labels of the same words for the dense overview table (audit A-02): "Suspect" for
 * "Suspected down" in English; Korean labels are short already. The full label stays the tooltip
 * and the text for assistive technology.
 */
export const STATUS_SHORT_LABEL_KEYS = {
  UP: 'common:component.status.short.up',
  WARN: 'common:component.status.short.warn',
  BUSY: 'common:component.status.short.busy',
  STALE: 'common:component.status.short.stale',
  DOWN: 'common:component.status.short.down',
  UNKNOWN: 'common:component.status.short.unknown',
} as const satisfies Record<InstanceStatus | 'UNKNOWN', string>;

export interface StatusBadgeProps {
  /** Status from the API (UP, WARN, BUSY, STALE, DOWN; any case). */
  readonly status: string | null | undefined;
  /** WARN reasons for the tooltip; unknown reason codes are listed as "Other". */
  readonly warnReasons?: readonly string[];
  /** The abbreviated label (STATUS_SHORT_LABEL_KEYS) on screen, the full one for screen readers. */
  readonly short?: boolean;
  /** `state_cause` of the API (C-320): why the instance is STALE, BUSY or DOWN. */
  readonly cause?: string | null;
  /** `state_since` of the API: when the instance entered its state (ISO time). */
  readonly since?: string | null;
  /** `liveness` of the API: the busy evidence for the BUSY tooltip. */
  readonly liveness?: LivenessValues | null;
  /** The time the tooltip counts from (tests); the render time by default. */
  readonly now?: number;
  readonly 'data-testid'?: string;
}

/** Whole seconds from `since` to `now`, or null when `since` is missing or invalid. */
function secondsSince(since: string | null | undefined, now: number): number | null {
  if (since === null || since === undefined) {
    return null;
  }
  const at = Date.parse(since);
  return Number.isFinite(at) ? Math.max(0, Math.floor((now - at) / 1000)) : null;
}

/** One decimal of a millisecond value in seconds ("14.2"). */
function seconds1(ms: number): string {
  return (Math.round(ms / 100) / 10).toFixed(1);
}

/** Coloured dot plus the status label, with the C-8 explanation as tooltip. */
export function StatusBadge({
  status,
  warnReasons = [],
  short = false,
  cause = null,
  since = null,
  liveness = null,
  now,
  'data-testid': testId,
}: StatusBadgeProps) {
  const { t } = useTranslation(['common']);
  const normalized = normalizeStatus(status);
  const label = t(STATUS_LABEL_KEYS[normalized]);
  const shown = short ? t(STATUS_SHORT_LABEL_KEYS[normalized]) : label;
  const reasonLabel = (reason: string): string => t(warnReasonKey(reason));
  // A ticking clock (10 s steps) rather than Date.now() in render (react-hooks/purity).
  const clock = useClock();
  const elapsed = secondsSince(since, now ?? clock);
  const description = describe();

  /** The tooltip text of the state (docs/15 §6.4). */
  function describe(): string {
    switch (normalized) {
      case 'UP':
        return t('component.status.tooltip.up');
      case 'WARN':
        return [
          t('component.status.tooltip.warn'),
          ...[...new Set(warnReasons.map(reasonLabel))],
        ].join(' · ');
      case 'STALE': {
        const parts: string[] = [];
        if (cause === 'stream_closed') {
          parts.push(
            elapsed === null
              ? t('component.status.tooltip.staleClosed')
              : t('component.status.tooltip.staleClosedAgo', { count: elapsed }),
          );
          if (elapsed !== null) {
            parts.push(
              t('component.status.tooltip.downIn', {
                count: Math.max(0, LIVENESS_DEFAULTS.downAfterCloseS - elapsed),
              }),
            );
          }
        } else if (cause === 'heartbeat_missed') {
          parts.push(
            t('component.status.tooltip.staleMissed', {
              count: LIVENESS_DEFAULTS.suspectAfterS + (elapsed ?? 0),
            }),
          );
          if (elapsed !== null) {
            parts.push(
              t('component.status.tooltip.downIn', {
                count: Math.max(
                  0,
                  LIVENESS_DEFAULTS.downAfterS - LIVENESS_DEFAULTS.suspectAfterS - elapsed,
                ),
              }),
            );
          }
        } else {
          parts.push(t('component.status.tooltip.stale'));
        }
        return parts.join(' · ');
      }
      case 'BUSY': {
        const parts: string[] = [
          t('component.status.tooltip.busy', {
            count: LIVENESS_DEFAULTS.suspectAfterS + (elapsed ?? 0),
          }),
        ];
        if (cause === 'command') {
          parts.push(t('component.status.tooltip.busyCommand'));
        } else if (cause === 'stall') {
          const stall = liveness?.stall_max_ms_10m;
          if (stall !== null && stall !== undefined && stall > 0) {
            parts.push(t('component.status.tooltip.busyStall', { seconds: seconds1(stall) }));
          }
        } else {
          const pause = liveness?.gc_pause_max_ms_10m;
          const heap = liveness?.heap_after_gc_pct;
          if (pause !== null && pause !== undefined && pause > 0) {
            parts.push(t('component.status.tooltip.busyGcPause', { seconds: seconds1(pause) }));
          }
          if (heap !== null && heap !== undefined && heap > 0) {
            parts.push(t('component.status.tooltip.busyHeap', { percent: Math.round(heap) }));
          }
        }
        if (elapsed !== null) {
          parts.push(
            t('component.status.tooltip.downIn', {
              count: Math.max(
                0,
                LIVENESS_DEFAULTS.busyMaxS - LIVENESS_DEFAULTS.suspectAfterS - elapsed,
              ),
            }),
          );
        }
        return parts.join(' · ');
      }
      case 'DOWN':
        switch (cause) {
          case 'stream_closed':
            return t('component.status.tooltip.downClosed');
          case 'heartbeat_missed':
            return t('component.status.tooltip.downMissed');
          case 'busy_timeout':
            return t('component.status.tooltip.downBusy');
          case 'no_reconnect_after_restart':
            return t('component.status.tooltip.downRestart');
          case 'agent_bye':
            return t('component.status.tooltip.downBye');
          default:
            return t('component.status.tooltip.down');
        }
      default:
        return t('component.status.tooltip.unknown');
    }
  }

  return (
    <Tooltip title={description}>
      <span
        className={`status-badge ${STATUS_CLASS[normalized]}`}
        data-status={normalized}
        data-testid={testId ?? 'status-badge'}
      >
        {normalized === 'BUSY' ? (
          <HourglassOutlined className="status-badge__hourglass" aria-hidden="true" />
        ) : (
          <span className="status-badge__dot" aria-hidden="true" />
        )}
        {shown === label ? (
          <span className="status-badge__label">{label}</span>
        ) : (
          <>
            <span className="status-badge__label" aria-hidden="true">
              {shown}
            </span>
            <span className="visually-hidden">{label}</span>
          </>
        )}
        <span className="visually-hidden">{description}</span>
      </span>
    </Tooltip>
  );
}
