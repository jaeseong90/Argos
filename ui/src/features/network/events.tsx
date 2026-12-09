// SPDX-License-Identifier: Apache-2.0
//
// Device and interface events in words (docs/24 §12, ADR-0011 C-307): the event type badge and the
// change an event records. Apart from the device tabs so that the interface page does not load the
// metrics explorer the device's metrics tab uses.
import { useTranslation } from 'react-i18next';

import type { NetworkEvent } from '../../api/network';
import { MISSING_DASH } from '../../utils/missing';

import { EVENT_TYPES, eventTone, formatSpeed, type StateTone } from './model';

/** The longest range the events API takes (docs/14 §4.27). */
export const EVENTS_MAX_RANGE_MS = 90 * 24 * 60 * 60 * 1000;

export const EVENT_KEYS = Object.fromEntries(
  EVENT_TYPES.map((type) => [type, `network:event.${type}` as const]),
) as Readonly<
  Record<(typeof EVENT_TYPES)[number], `network:event.${(typeof EVENT_TYPES)[number]}`>
>;

export function EventTypeBadge({ type }: { readonly type: string }) {
  const { t } = useTranslation(['common', 'network']);
  const tone: StateTone = eventTone(type);
  const label = type in EVENT_KEYS ? t(EVENT_KEYS[type as keyof typeof EVENT_KEYS]) : type;
  return (
    <span
      className={`status-badge status-badge--${tone}`}
      data-event-type={type}
      data-testid="ndm-event-type"
    >
      <span className="status-badge__dot" aria-hidden="true" />
      {label}
    </span>
  );
}

const INTERFACE_STATE_WORDS = ['up', 'down', 'degraded', 'off', 'absent', 'unknown'] as const;

/** The change an event records ("up → down", a speed, a profile name), or nothing. */
export function EventChange({ event }: { readonly event: NetworkEvent }) {
  const { t } = useTranslation(['common', 'network']);
  const word = (value: string | null): string | null => {
    if (value === null) return null;
    if (event.type === 'if_state' && (INTERFACE_STATE_WORDS as readonly string[]).includes(value)) {
      return t(`network:state.interface.${value as (typeof INTERFACE_STATE_WORDS)[number]}`);
    }
    if (event.type === 'speed_change' && /^\d+$/.test(value)) {
      return formatSpeed(Number(value)) ?? value;
    }
    return value;
  };
  const from = word(event.from);
  const to = word(event.to);
  if (from === null && to === null && event.detail === null) {
    return null;
  }
  return (
    <span className="ndm-event-change" data-testid="ndm-event-change">
      {(from !== null || to !== null) && (
        <span className="ndm-mono">
          {from ?? MISSING_DASH} → {to ?? MISSING_DASH}
        </span>
      )}
      {event.detail !== null && <span className="ndm-muted"> {event.detail}</span>}
    </span>
  );
}
