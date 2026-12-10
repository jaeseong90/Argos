// SPDX-License-Identifier: Apache-2.0
//
// Changes and events of a database (docs/26 §2.2 tab 9, ADR-0011 C-326; before that docs/21 §8
// (2) "이벤트", C-323): role changes (failovers: which member moved from which role to which),
// plan cost changes (a query's plan whose estimated cost jumped, with the ratio and a link to the
// query page on the new plan), setting changes (old and new value), deadlocks (the engine's
// counter per bucket, every engine; SQL Server's reports one by one, linked to the sessions and
// locks history) and cloud events (RDS events, when the AWS integration reads them), newest first
// over the global time range (each source's own range limit; the newest part of a longer range).
// The type filter is in the URL (`etype=`); a type the screen does not know yet is listed by its
// name. Collected names, values and texts are SafeText.
import { useMemo, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import type { DatabaseVendor } from '../../../api/databases';
import {
  getDbmDeadlocks,
  getDbmEvents,
  getDbmSettingsHistory,
  useDbmRead,
  type DbmDeadlock,
  type DbmEvent,
  type DbmRange,
  type DbmSettingChange,
} from '../../../api/dbm';
import { metricRequest, useMetricQuery } from '../../../api/metrics';
import { SafeText } from '../../../components/SafeText';
import { Segmented } from '../../../components/Segmented';
import { useFormat } from '../../../i18n/format';
import { PLAN_SIGNATURE_PATTERN } from '../../../state/urlState';

import { useRoleLabel } from './ClusterFacts';
import { isWriterRole } from './clusters';
import { DEADLOCK_METRIC, deadlockBuckets, type DeadlockBucket } from './deadlocks';
import { DB_INSTANCE_KEY, resultOf, summedValues } from './overview';
import { ClampNote, ReadState } from './parts';
import { databasePath, withParam } from './paths';

/** The event types of the filter, in order (`all` first). */
export const EVENT_TYPES = [
  'role_change',
  'plan_cost_change',
  'setting_change',
  'deadlock',
  'aws_event',
] as const;
export type EventFilter = 'all' | (typeof EVENT_TYPES)[number];

/** One row of the merged list. */
export interface ChangeRow {
  readonly key: string;
  readonly ts: number;
  readonly type: string;
  readonly event?: DbmEvent;
  readonly setting?: DbmSettingChange;
  readonly deadlock?: DbmDeadlock;
  readonly bucket?: DeadlockBucket;
}

/**
 * The merged rows of the sources, newest first: the DBM events, the setting changes and the
 * deadlocks (an engine's reports when it has them, else its counter buckets).
 */
export function changeRows(
  events: readonly DbmEvent[],
  settings: readonly DbmSettingChange[],
  reports: readonly DbmDeadlock[] | null,
  buckets: readonly DeadlockBucket[],
): ChangeRow[] {
  const rows: ChangeRow[] = [
    ...events.map((e) => ({ key: `e-${e.id}`, ts: e.ts, type: e.type, event: e })),
    ...settings.map((c, i) => ({
      key: `s-${String(c.changed_at)}-${String(i)}`,
      ts: c.changed_at,
      type: 'setting_change',
      setting: c,
    })),
    ...(reports === null
      ? buckets.map((b) => ({ key: `b-${String(b.ts)}`, ts: b.ts, type: 'deadlock', bucket: b }))
      : reports.map((d) => ({
          key: `d-${d.deadlock_id}`,
          ts: d.ts,
          type: 'deadlock',
          deadlock: d,
        }))),
  ];
  return rows.sort((a, b) => b.ts - a.ts || a.key.localeCompare(b.key));
}

/** How many events the tab reads (the API's limit). */
const EVENT_LIMIT = 500;

/** The events of a type (all: every event), newest first. */
export function eventsOfType(events: readonly DbmEvent[], type: EventFilter): DbmEvent[] {
  return events
    .filter((e) => type === 'all' || e.type === type)
    .sort((a, b) => b.ts - a.ts || a.id.localeCompare(b.id));
}

export function EventsTab({
  entityId,
  vendor,
  address,
  range,
  type,
  onTypeChange,
  queryHref,
  hrefOf,
  deadlocksHref,
}: {
  readonly entityId: string;
  readonly vendor: DatabaseVendor;
  readonly address: string;
  readonly range: DbmRange;
  readonly type: EventFilter;
  readonly onTypeChange: (type: EventFilter) => void;
  readonly queryHref: (signature: string) => string;
  /** A database page link that keeps the screen state. */
  readonly hrefOf: (path: string) => string;
  /** The sessions and locks history of this database, at its deadlocks. */
  readonly deadlocksHref: string;
}) {
  const { t, i18n } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  const roleLabel = useRoleLabel();
  const reporting = vendor === 'sqlserver';
  const events = useDbmRead(
    entityId,
    'events',
    { from: String(range.from), to: String(range.to), limit: String(EVENT_LIMIT) },
    (id, signal) => getDbmEvents(id, range, null, signal),
  );
  const settings = useDbmRead(
    entityId,
    'settings-history',
    { from: String(range.from), to: String(range.to) },
    (id, signal) => getDbmSettingsHistory(id, range, signal),
  );
  const reports = useDbmRead(
    entityId,
    'deadlocks',
    { from: String(range.from), to: String(range.to) },
    (id, signal) => getDbmDeadlocks(id, range, signal),
    { enabled: reporting },
  );
  const counterBody = useMemo(
    () =>
      reporting
        ? null
        : metricRequest(range, [
            {
              id: 'deadlocks',
              name: DEADLOCK_METRIC,
              filters: { [DB_INSTANCE_KEY]: [address] },
              time_aggregation: 'sum',
              space_aggregation: 'sum',
            },
          ]),
    [reporting, range, address],
  );
  const counter = useMetricQuery(counterBody);
  const typeLabel = (k: string): string =>
    i18n.exists(`dbm:events.type.${k}`) ? t(`dbm:events.type.${k}` as never) : k;
  const buckets = useMemo(() => {
    const { ts, values } = summedValues(resultOf(counter.data?.data.results, 'deadlocks'));
    return deadlockBuckets(ts, values);
  }, [counter.data]);
  return (
    <ReadState query={events} variant="table" data-testid="dbm-events">
      {() => {
        const all = changeRows(
          events.data?.data ?? [],
          settings.data?.data ?? [],
          reporting ? (reports.data?.data ?? []) : null,
          buckets,
        );
        const counts = new Map<string, number>();
        for (const e of all) {
          counts.set(e.type, (counts.get(e.type) ?? 0) + 1);
        }
        const shown = type === 'all' ? all : all.filter((r) => r.type === type);
        const truncated = events.data?.truncated === true || settings.data?.truncated === true;
        return (
          <div className="dbm-panel" data-testid="dbm-events">
            <div className="dbm-toolbar">
              <Segmented
                ariaLabel={t('dbm:events.filter')}
                value={type}
                options={[
                  { value: 'all', label: `${t('dbm:waits.all')} (${String(all.length)})` },
                  ...EVENT_TYPES.map((k) => ({
                    value: k,
                    label: `${typeLabel(k)} (${String(counts.get(k) ?? 0)})`,
                  })),
                ]}
                onChange={onTypeChange}
                dense
                data-testid="dbm-events-type"
              />
            </div>
            <ClampNote clamped={events.data?.clamped ?? null} />
            {truncated && (
              <p className="dbm-muted" data-testid="dbm-events-truncated">
                {t('dbm:events.truncated', { count: all.length })}
              </p>
            )}
            {(settings.isError || counter.isError || reports.isError) && (
              <p className="dbm-muted" data-testid="dbm-events-partial">
                {t('dbm:events.partial')}
              </p>
            )}
            {shown.length === 0 ? (
              <p className="dbm-muted" data-testid="dbm-events-none">
                {type === 'all' ? t('dbm:events.none') : t('dbm:events.noneOfType')}
              </p>
            ) : (
              <table className="db-tags" data-testid="dbm-events-table">
                <caption className="visually-hidden">{t('dbm:tab.events')}</caption>
                <thead>
                  <tr>
                    <th scope="col">{t('dbm:events.time')}</th>
                    <th scope="col">{t('dbm:events.typeColumn')}</th>
                    <th scope="col">{t('dbm:events.instance')}</th>
                    <th scope="col">{t('dbm:events.change')}</th>
                    <th scope="col">{t('dbm:events.query')}</th>
                  </tr>
                </thead>
                <tbody>
                  {shown.map((r) => (
                    <tr key={r.key} data-testid="dbm-event" data-type={r.type}>
                      <td className="dbm-num">{format.dateTime(r.ts)}</td>
                      <td>{typeLabel(r.type)}</td>
                      <td>{instanceOf(r)}</td>
                      <td data-testid="dbm-event-change">{rowChange(r)}</td>
                      <td className="dbm-lock__text">{rowQuery(r)}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            )}
          </div>
        );
      }}
    </ReadState>
  );

  function instanceOf(r: ChangeRow): ReactNode {
    const e = r.event;
    if (e === undefined) {
      return t('dbm:events.thisInstance');
    }
    if (e.entity_id === entityId) {
      return e.entity_name === null ? (
        t('dbm:events.thisInstance')
      ) : (
        <SafeText value={e.entity_name} />
      );
    }
    return (
      <Link to={hrefOf(databasePath(e.entity_id))} data-testid="dbm-event-entity">
        {e.entity_name === null ? e.entity_id : <SafeText value={e.entity_name} />}
      </Link>
    );
  }

  function rowChange(r: ChangeRow): ReactNode {
    if (r.event !== undefined) {
      return changeOf(r.event);
    }
    if (r.setting !== undefined) {
      const c = r.setting;
      return (
        <span className="dbm-event-change" data-testid="dbm-event-setting">
          <SafeText value={c.name} mono />
          {': '}
          {c.old_value === null ? '—' : <SafeText value={c.old_value} mono maxLines={1} />}
          {' → '}
          {c.new_value === null ? '—' : <SafeText value={c.new_value} mono maxLines={1} />}
        </span>
      );
    }
    if (r.deadlock !== undefined) {
      return (
        <Link to={deadlocksHref} data-testid="dbm-event-deadlock">
          {t('dbm:events.deadlockReport', { count: r.deadlock.processes.length })}
        </Link>
      );
    }
    if (r.bucket !== undefined) {
      return (
        <Link to={deadlocksHref} data-testid="dbm-event-deadlock">
          {t('dbm:events.deadlockCount', { count: r.bucket.count })}
        </Link>
      );
    }
    return '—';
  }

  function rowQuery(r: ChangeRow): ReactNode {
    return r.event === undefined ? '—' : queryOf(r.event);
  }

  function changeOf(e: DbmEvent) {
    if (e.type === 'role_change') {
      return (
        <span className="dbm-event-change">
          <span className="dbm-role">{roleLabel(e.from_role)}</span>
          {' → '}
          <span className={`dbm-role${isWriterRole(e.to_role) ? ' dbm-role--writer' : ''}`}>
            {roleLabel(e.to_role)}
          </span>
        </span>
      );
    }
    if (e.type === 'plan_cost_change') {
      return (
        <span className="dbm-event-change">
          {e.previous_cost === null ? '—' : format.number(e.previous_cost, 1)}
          {' → '}
          {e.cost === null ? '—' : format.number(e.cost, 1)}
          {e.cost_ratio !== null && (
            <strong className={e.cost_ratio >= 2 ? ' dbm-num--warn' : undefined}>
              {' '}
              {`×${format.number(e.cost_ratio, 1)}`}
            </strong>
          )}
        </span>
      );
    }
    const category = e.category;
    const message = e.message;
    return (
      <span>
        {category !== null && <SafeText value={category} mono />}
        {category !== null && message !== null && ' '}
        {message !== null && <SafeText value={message} maxLines={2} />}
        {category === null && message === null && '—'}
      </span>
    );
  }

  function queryOf(e: DbmEvent) {
    if (e.signature === null) {
      return e.database === null ? '—' : <SafeText value={e.database} mono />;
    }
    const plan = e.plan_signature;
    const href =
      plan !== null && PLAN_SIGNATURE_PATTERN.test(plan)
        ? withParam(queryHref(e.signature), 'plan', plan)
        : queryHref(e.signature);
    return (
      <Link to={href} className="dbm-sql-cell" data-testid="dbm-event-query">
        {e.text === null ? (
          t('dbm:events.openQuery')
        ) : (
          <SafeText value={e.text} maxLines={1} mono />
        )}
      </Link>
    );
  }
}
