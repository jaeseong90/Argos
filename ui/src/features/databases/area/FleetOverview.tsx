// SPDX-License-Identifier: Apache-2.0
//
// The top of the Database Monitoring overview `/databases` (docs/26 §2.1.1, ADR-0011 C-326): the
// status band (critical, warning, ok, collection failed, unmonitored; a click filters the list),
// the load of the 10 most loaded databases over the global time range with each one's alert
// intervals (or the load of those 10 summed by wait group), and the changes of the last 24 hours
// (role changes, plan cost changes, setting changes, deadlocks, cloud events; a click opens the
// changes screen). Severity is never colour alone: each band and count carries its word.
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import type { DbmRange } from '../../../api/dbm';
import {
  DBM_FLEET_STATUSES,
  useDbmFleetLoad,
  useDbmFleetStatus,
  type DbmFleetLoadSeries,
  type DbmFleetScope,
  type DbmFleetStatusKey,
} from '../../../api/dbmFleet';
import { TimeSeriesChart } from '../../../charts/TimeSeriesChart';
import { Card } from '../../../components/Card';
import { SafeText } from '../../../components/SafeText';
import { Segmented } from '../../../components/Segmented';
import { useFormat } from '../../../i18n/format';
import { ReadState } from '../dbm/parts';
import { databasePath, withParam } from '../dbm/paths';
import { WAIT_GROUPS, type WaitLoad } from '../dbm/waitGroups';
import { WaitLoadChart } from '../dbm/WaitLoadChart';

import { AlertStrip } from './AlertStrip';
import { CHANGE_TYPES, DATABASE_EVENTS_PATH } from './changes';

import './area.css';

/** The status filter of the list: a status or the unmonitored databases. */
export type FleetStatusFilter = 'all' | DbmFleetStatusKey | 'unmonitored';

/** The wait-group load of the answer as the load chart's model. */
/** The buckets before the load has been read (one array, so the memo below holds). */
const NO_BUCKETS: readonly number[] = [];

export function waitLoadOfFleet(
  buckets: readonly number[],
  byGroup: Readonly<Record<string, readonly (number | null | undefined)[]>>,
): WaitLoad {
  const groups = {} as Record<(typeof WAIT_GROUPS)[number], (number | null)[]>;
  for (const g of WAIT_GROUPS) {
    groups[g] = buckets.map((_, i) => {
      const v = byGroup[g]?.[i];
      return v === null || v === undefined || !Number.isFinite(v) ? null : v;
    });
  }
  return { ts: [...buckets], groups };
}

export function FleetOverview({
  scope,
  range,
  enabled,
  status,
  onStatus,
  unmonitored,
}: {
  readonly scope: DbmFleetScope;
  readonly range: DbmRange;
  readonly enabled: boolean;
  readonly status: FleetStatusFilter;
  readonly onStatus: (status: FleetStatusFilter) => void;
  /** The unmonitored databases of the list (the catalog's count, the server's when absent). */
  readonly unmonitored: number | null;
}) {
  const { t } = useTranslation(['common', 'databases', 'dbm']);
  const format = useFormat();
  const statusRead = useDbmFleetStatus(scope, enabled);
  const load = useDbmFleetLoad(scope, range, enabled);
  const [view, setView] = useState<'databases' | 'waits'>('databases');
  const counts = statusRead.data?.data;
  const changes = counts?.changes;
  const series = load.data?.data.databases ?? [];
  const buckets = load.data?.data.buckets ?? NO_BUCKETS;
  const waitLoad = useMemo(
    () => waitLoadOfFleet(buckets, load.data?.data.load_by_wait_group ?? {}),
    [buckets, load.data],
  );
  // An open alert band ends when the load was read (not Date.now() in render, react-hooks/purity).
  const now = load.dataUpdatedAt > 0 ? load.dataUpdatedAt : range.to;
  const band = (key: Exclude<FleetStatusFilter, 'all'>, count: number | null) => (
    <button
      key={key}
      type="button"
      className={`db-status-band__item db-status-band__item--${key}`}
      aria-pressed={status === key}
      onClick={() => {
        onStatus(status === key ? 'all' : key);
      }}
      data-testid={`db-status-${key}`}
      data-count={count ?? undefined}
    >
      <span className="db-status-band__count dbm-num">
        {count === null ? '—' : format.number(count)}
      </span>
      <span className="db-status-band__label">{t(`dbm:area.status.${key}`)}</span>
    </button>
  );
  return (
    <div className="db-fleet" data-testid="db-fleet">
      <div
        className="db-status-band"
        role="group"
        aria-label={t('dbm:area.status.label')}
        data-testid="db-status-band"
      >
        {DBM_FLEET_STATUSES.map((key) => band(key, counts?.statuses[key] ?? null))}
        {band('unmonitored', unmonitored ?? counts?.unmonitored ?? null)}
        {counts !== undefined &&
          counts.longest_blocking_seconds !== null &&
          counts.longest_blocking_entity_id !== null && (
            <Link
              className="db-status-band__blocking"
              to={withParam(databasePath(counts.longest_blocking_entity_id), 'tab', 'sessions')}
              data-testid="db-status-longest-blocking"
            >
              {t('dbm:area.status.longestBlocking', {
                time: format.duration(counts.longest_blocking_seconds * 1000),
              })}{' '}
              <SafeText value={counts.longest_blocking_name} />
            </Link>
          )}
      </div>
      {statusRead.data?.truncated === true && (
        <p className="dbm-muted" data-testid="db-fleet-truncated">
          {t('dbm:area.truncated')}
        </p>
      )}
      <Card
        title={t('dbm:area.load.title')}
        actions={
          <Segmented<'databases' | 'waits'>
            ariaLabel={t('dbm:area.load.view')}
            value={view}
            options={[
              { value: 'databases', label: t('dbm:area.load.byDatabase') },
              { value: 'waits', label: t('dbm:area.load.byWait') },
            ]}
            onChange={setView}
            data-testid="db-load-view"
          />
        }
        data-testid="db-load-card"
      >
        <ReadState query={load} variant="chart" data-testid="db-load-read">
          {() =>
            series.length === 0 ? (
              <p className="dbm-muted" data-testid="db-load-none">
                {t('dbm:area.load.none')}
              </p>
            ) : view === 'waits' ? (
              <WaitLoadChart
                title={t('dbm:area.load.byWaitTitle', { count: series.length })}
                load={waitLoad}
                range={range}
                data-testid="db-load-waits"
              />
            ) : (
              <>
                <TimeSeriesChart
                  title={t('dbm:area.load.title')}
                  ts={buckets}
                  range={range}
                  series={series.map((s) => ({
                    key: s.entity_id,
                    label: String(s.name),
                    unit: 'count',
                    values: s.values,
                  }))}
                  markers={series.flatMap((s) =>
                    s.alert_bands.map((b, i) => ({
                      id: `${s.entity_id}-${String(i)}`,
                      ts: Math.max(b.from, range.from),
                      type: 'alert' as const,
                      title: String(s.name),
                      severity:
                        b.severity === 'critical' ? ('critical' as const) : ('warn' as const),
                    })),
                  )}
                  source={load.data?.meta?.source ?? null}
                  height={220}
                  data-testid="db-load-chart"
                />
                <LoadLegend series={series} range={range} now={now} />
              </>
            )
          }
        </ReadState>
      </Card>
      <div
        className="db-change-band"
        role="group"
        aria-label={t('dbm:area.changes.label')}
        data-testid="db-change-band"
      >
        <span className="db-change-band__title">{t('dbm:area.changes.title')}</span>
        {CHANGE_TYPES.map(([field, type]) => {
          const n = changes?.[field] ?? null;
          return (
            <Link
              key={type}
              className="db-change-band__item"
              to={withParam(DATABASE_EVENTS_PATH, 'type', type)}
              data-testid={`db-change-${type}`}
              data-count={n ?? undefined}
            >
              <span className="dbm-num">{n === null ? '—' : format.number(n)}</span>{' '}
              {t(`dbm:area.changes.${type}`)}
            </Link>
          );
        })}
      </div>
    </div>
  );
}

/** The databases of the load chart: name (opens its overview), average, peak and alert bands. */
function LoadLegend({
  series,
  range,
  now,
}: {
  readonly series: readonly DbmFleetLoadSeries[];
  readonly range: DbmRange;
  readonly now: number;
}) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  return (
    <table className="db-tags db-load-legend" data-testid="db-load-legend">
      <caption className="visually-hidden">{t('dbm:area.load.legend')}</caption>
      <thead>
        <tr>
          <th scope="col">{t('dbm:area.col.database')}</th>
          <th scope="col">{t('dbm:area.load.avg')}</th>
          <th scope="col">{t('dbm:area.load.peak')}</th>
          <th scope="col">{t('dbm:area.load.alerts')}</th>
        </tr>
      </thead>
      <tbody>
        {series.map((s) => (
          <tr key={s.entity_id} data-testid="db-load-db" data-entity={s.entity_id}>
            <th scope="row">
              <Link to={databasePath(s.entity_id)} data-testid="db-load-db-link">
                <SafeText value={s.name} />
              </Link>
            </th>
            <td className="dbm-num">{s.load === null ? '—' : format.number(s.load, 2)}</td>
            <td className="dbm-num">{s.peak === null ? '—' : format.number(s.peak, 2)}</td>
            <td className="db-alert-strip-cell">
              <AlertStrip bands={s.alert_bands} range={range} now={now} />
            </td>
          </tr>
        ))}
      </tbody>
    </table>
  );
}
