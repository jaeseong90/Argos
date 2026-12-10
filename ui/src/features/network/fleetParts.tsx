// SPDX-License-Identifier: Apache-2.0
//
// Parts shared by the network area screens (docs/26 §3.1, ADR-0011 C-327): the team names of the
// top bar's filter, an event line's words, a location line, an alert's severity and the severity
// of an event (a dot and a word, never colour alone, docs/15 §6.4). Device- and operator-typed
// strings render through SafeText only (SEC-124).
import { useMemo, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import type { NetworkFleetEvent, NetworkLocation } from '../../api/networkFleet';
import { SafeText } from '../../components/SafeText';
import { useTeamFilter } from '../../state/teamFilter';

import { teamNamesOf } from './NetworkListPage';
import { devicePath, facilityRackPath, interfacePath } from './paths';

import '../../components/badges.css';

/** The team names the area reads narrow to: none for "All teams" (and while the list loads). */
export function useNetworkTeams(): { readonly ready: boolean; readonly names: readonly string[] } {
  const team = useTeamFilter();
  return useMemo(
    () => ({
      ready: team.ready,
      names: (teamNamesOf(team.param, team.teams) ?? []).slice(0, 20),
    }),
    [team.ready, team.param, team.teams],
  );
}

const SEVERITY_TONE = { critical: 'down', warning: 'warn', info: 'unknown' } as const;

/** An event or alert severity: Critical (red), Warning (orange), Info (grey). */
export function SeverityTag({
  severity,
  'data-testid': testId,
}: {
  readonly severity: string;
  readonly 'data-testid'?: string;
}) {
  const { t } = useTranslation(['common', 'network']);
  const value = severity === 'warn' ? 'warning' : severity;
  const known = value === 'critical' || value === 'warning' || value === 'info';
  return (
    <span
      className={`status-badge status-badge--${known ? SEVERITY_TONE[value] : 'unknown'}`}
      data-severity={value}
      data-testid={testId}
    >
      <span className="status-badge__dot" aria-hidden="true" />
      {known ? t(`network:traps.severity.${value}`) : value}
    </span>
  );
}

/** "Site / Room / Rack U12", linked to the rack when asked. */
export function LocationText({
  location,
  link = false,
}: {
  readonly location: NetworkLocation | null | undefined;
  readonly link?: boolean;
}) {
  const { t } = useTranslation(['common', 'network']);
  if (location === null || location === undefined) {
    return <span className="ndm-muted">{t('network:area.noLocation')}</span>;
  }
  const text = (
    <>
      <SafeText value={location.site} /> / <SafeText value={location.room} /> /{' '}
      <SafeText value={location.rack} />{' '}
      <span className="ndm-num">{t('network:area.unit', { u: location.u_start })}</span>
    </>
  );
  return link ? (
    <Link to={facilityRackPath(location.rack_id)} data-testid="netarea-location-link">
      {text}
    </Link>
  ) : (
    <span data-testid="netarea-location">{text}</span>
  );
}

/** What an event line says: the state change, the trap or the alert, with its links. */
export function FleetEventWhat({ event }: { readonly event: NetworkFleetEvent }): ReactNode {
  const { t } = useTranslation(['common', 'network']);
  if (event.kind === 'trap') {
    return (
      <span className="netarea-event__what">
        <span className="pill">{t('network:area.kind.trap')}</span>{' '}
        {event.trap_name === null ? (
          <span className="ndm-mono">
            <SafeText value={event.trap_oid ?? ''} />
          </span>
        ) : (
          <SafeText value={event.trap_name} />
        )}
        {event.repeat_count !== null && event.repeat_count > 1 && (
          <span className="ndm-muted ndm-num"> ×{event.repeat_count}</span>
        )}
        {event.source !== null && (
          <span className="ndm-muted">
            {' '}
            {t('network:area.unmatchedFrom')} <SafeText value={event.source} />
          </span>
        )}
      </span>
    );
  }
  if (event.kind === 'alert') {
    return (
      <span className="netarea-event__what">
        <span className="pill">{t('network:area.kind.alert')}</span>{' '}
        {event.type === 'resolved'
          ? t('network:area.alertResolved')
          : t('network:area.alertFiring')}
        {': '}
        {event.alert_event_id === null ? (
          <SafeText value={event.rule_name ?? ''} />
        ) : (
          <Link
            to={`/alerts?alert=${encodeURIComponent(event.alert_event_id)}`}
            data-testid="netarea-event-alert-link"
          >
            <SafeText value={event.rule_name ?? ''} />
          </Link>
        )}
        {event.interface !== null && (
          <span className="ndm-muted">
            {' '}
            <SafeText value={event.interface} />
          </span>
        )}
      </span>
    );
  }
  // An unknown state event type (a newer server) shows as sent.
  const label = t(`network:event.${event.type}`, { defaultValue: event.type });
  return (
    <span className="netarea-event__what">
      <span className="pill">{t('network:area.kind.state')}</span> {label}
      {event.interface !== null && (
        <>
          {' '}
          {event.interface_entity_id === null ? (
            <SafeText value={event.interface} />
          ) : (
            <Link to={interfacePath(event.interface_entity_id)}>
              <SafeText value={event.interface} />
            </Link>
          )}
        </>
      )}
      {event.from !== null && event.to !== null && (
        <span className="ndm-muted ndm-mono">
          {' '}
          {event.from} → {event.to}
        </span>
      )}
      {event.detail !== null && event.detail !== '' && (
        <span className="ndm-muted">
          {' '}
          <SafeText value={event.detail} />
        </span>
      )}
    </span>
  );
}

/** The device of a line, linked; "Unmatched" for a trap without one. */
export function FleetDevice({
  device,
}: {
  // The same reference type as NetworkOpenAlert['device'].
  readonly device: NetworkFleetEvent['device'];
}) {
  const { t } = useTranslation(['common', 'network']);
  if (device === null) {
    return <span className="ndm-muted">{t('network:traps.unmatched')}</span>;
  }
  return (
    <Link to={devicePath(device.entity_id)} data-testid="netarea-device-link">
      <SafeText value={device.name} />
    </Link>
  );
}

/** The highest severity of a set of alerts, or null. */
export function worstSeverity(severities: readonly string[]): 'critical' | 'warn' | null {
  if (severities.includes('critical')) return 'critical';
  return severities.length > 0 ? 'warn' : null;
}
