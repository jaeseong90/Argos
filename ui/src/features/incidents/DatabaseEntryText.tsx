// SPDX-License-Identifier: Apache-2.0
//
// A database row of an incident's timeline (docs/26 §2.4, ADR-0011 C-326): a role change, plan
// cost change, setting change, deadlock, cloud event or alert of a database the incident touches
// (its linked alerts' databases and the databases its applications call). The row names the
// database (a link to it) and, for a plan cost change, opens the query. Names are collected text
// (SafeText); the kinds and values come from the server's closed lists.
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import type { IncidentTimelineEntry } from '../../api/incidents';
import { SafeText } from '../../components/SafeText';
import { useFormat } from '../../i18n/format';
import { databasePath, databaseQueryPath, withParam } from '../databases/dbm/paths';

const KINDS = [
  'role_change',
  'plan_cost_change',
  'aws_event',
  'setting_change',
  'deadlock',
  'alert',
] as const;

type DatabaseKind = (typeof KINDS)[number];

function kindOf(kind: string): DatabaseKind | null {
  return (KINDS as readonly string[]).includes(kind) ? (kind as DatabaseKind) : null;
}

/** Where the row leads: the query of a plan cost change, the deadlocks, or the database. */
export function databaseEntryHref(entry: IncidentTimelineEntry): string | null {
  const entity = entry.detail.entity_id;
  if (entity === undefined || !/^\d{1,20}$/.test(entity)) {
    return null;
  }
  const signature = entry.detail.signature;
  if (entry.kind === 'plan_cost_change' && signature !== undefined) {
    return databaseQueryPath(entity, signature);
  }
  const db = databasePath(entity);
  if (entry.kind === 'deadlock') {
    return withParam(
      withParam(withParam(db, 'tab', 'sessions'), 'view', 'history'),
      'focus',
      'deadlocks',
    );
  }
  if (entry.kind === 'alert') {
    return db;
  }
  return withParam(db, 'tab', 'events');
}

export function DatabaseEntryText({ entry }: { readonly entry: IncidentTimelineEntry }) {
  const { t } = useTranslation(['common', 'incidents']);
  const format = useFormat();
  const kind = kindOf(entry.kind);
  const d = entry.detail;
  const href = databaseEntryHref(entry);
  const name = entry.title === null ? (d.entity_id ?? '—') : <SafeText value={entry.title} />;
  let what: string;
  switch (kind) {
    case 'role_change':
      what = t('incidents:timeline.database.role_change', {
        from: d.from ?? '—',
        to: d.to ?? '—',
      });
      break;
    case 'plan_cost_change': {
      const ratio = d.cost_ratio === undefined ? Number.NaN : Number(d.cost_ratio);
      what = t('incidents:timeline.database.plan_cost_change', {
        factor: Number.isFinite(ratio) ? `×${format.number(ratio, ratio >= 10 ? 0 : 2)}` : '—',
      });
      break;
    }
    case 'alert':
      what = t('incidents:timeline.database.alert', { state: entry.to_state ?? '' });
      break;
    case null:
      what = entry.kind;
      break;
    default:
      what = t(`incidents:timeline.database.${kind}`);
  }
  return (
    <span data-testid="incident-database-entry" data-kind={entry.kind}>
      {what}
      {kind === 'alert' && entry.rule_name !== null && (
        <>
          {' '}
          <SafeText value={entry.rule_name} />
        </>
      )}
      {kind === 'aws_event' && d.category !== undefined && (
        <>
          {' '}
          <SafeText value={d.category} />
        </>
      )}
      {' · '}
      {href === null ? name : <Link to={href}>{name}</Link>}
    </span>
  );
}
