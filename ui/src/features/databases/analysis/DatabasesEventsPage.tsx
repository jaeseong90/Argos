// SPDX-License-Identifier: Apache-2.0
//
// Changes and events of every database `/databases/events` (docs/26 §2.1.4, ADR-0011 C-326): what
// changed on the monitored databases in scope over the global time range (at most 30 days), latest
// first: role changes (failovers), plan cost changes, setting changes, deadlocks, cloud (RDS)
// events, collection status changes, deploys of the applications that call them and the
// databases' alerts firing and resolving. A density band counts every event per bucket (the
// critical and warning parts marked in words in the bucket's label); a bucket narrows the list to
// its time. Filters: type and severity here, engine, tag, team, calling application, cluster and
// one database in the scope bar. Each line opens the query detail (a plan cost change) or the
// database (its events tab, the deadlocks of the sessions history, the collection status). At most
// 1,000 lines; the total says how many the range held.
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import {
  DBM_EVENTS_LIMIT,
  useDbmFleetEvents,
  type DbmFleetEvent,
  type DbmFleetEventBucket,
} from '../../../api/dbmAnalysis';
import { Card } from '../../../components/Card';
import { EmptyState } from '../../../components/EmptyState';
import { Notice } from '../../../components/Notice';
import { PageHeader } from '../../../components/PageHeader';
import { SafeText } from '../../../components/SafeText';
import { Select } from '../../../components/Select';
import { useFormat } from '../../../i18n/format';
import { hrefWithState } from '../../../routes/navigation';
import { DATABASE_EVENT_TYPES, DatabasesEventsQ } from '../../../state/urlState';
import { useTimeRange } from '../../../state/useTimeRange';
import { useUrlState } from '../../../state/useUrlState';
import { AreaScopeBar, useAreaScope } from '../area/areaScope';
import { ReadState } from '../dbm/parts';

import { EventWhat, eventTarget, SeverityTag } from './parts';
import '../area/area.css';
import './analysis.css';

/** The events of one density bucket (its start, inclusive, to the next start). */
export function inBucket(e: DbmFleetEvent, bucket: number, stepMs: number): boolean {
  return e.ts >= bucket && e.ts < bucket + stepMs;
}

export function DensityBand({
  buckets,
  stepMs,
  picked,
  onPick,
}: {
  readonly buckets: readonly DbmFleetEventBucket[];
  readonly stepMs: number;
  readonly picked: number | null;
  readonly onPick: (bucket: number | null) => void;
}) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  const max = buckets.reduce((m, b) => Math.max(m, b.total), 0);
  return (
    <div
      className="db-density"
      role="group"
      aria-label={t('dbm:analysis.events.density')}
      data-testid="db-events-density"
      data-buckets={buckets.length}
    >
      {buckets.map((b) => {
        const label = t('dbm:analysis.events.bucket', {
          at: format.dateTime(b.ts),
          total: b.total,
          critical: b.critical,
          warning: b.warning,
        });
        const height = max > 0 ? Math.max(b.total > 0 ? 8 : 0, (b.total / max) * 100) : 0;
        const criticalShare = b.total > 0 ? (b.critical / b.total) * 100 : 0;
        const warningShare = b.total > 0 ? (b.warning / b.total) * 100 : 0;
        return (
          <button
            key={b.ts}
            type="button"
            className="db-density__bucket"
            aria-label={label}
            aria-pressed={picked === b.ts}
            title={label}
            disabled={b.total === 0}
            onClick={() => {
              onPick(picked === b.ts ? null : b.ts);
            }}
            data-testid="db-events-bucket"
            data-ts={b.ts}
            data-total={b.total}
            data-step={stepMs}
          >
            <span className="db-density__bar" style={{ height: `${String(height)}%` }}>
              {b.critical > 0 && (
                <span
                  className="db-density__part db-density__part--critical"
                  style={{ height: `${String(criticalShare)}%` }}
                />
              )}
              {b.warning > 0 && (
                <span
                  className="db-density__part db-density__part--warning"
                  style={{ height: `${String(warningShare)}%` }}
                />
              )}
            </span>
          </button>
        );
      })}
    </div>
  );
}

export function DatabasesEventsPage() {
  const { t } = useTranslation(['common', 'databases', 'dbm']);
  const format = useFormat();
  const { state, set } = useUrlState(DatabasesEventsQ);
  const time = useTimeRange();
  const range = time.queryRange;
  const { scope, ready } = useAreaScope(state);
  const [picked, setPicked] = useState<number | null>(null);
  const params = useMemo(
    () => ({
      ...(state.type === 'all' ? {} : { type: [state.type] }),
      ...(state.sev === 'all' ? {} : { severity: [state.sev] }),
      limit: DBM_EVENTS_LIMIT,
    }),
    [state.type, state.sev],
  );
  const events = useDbmFleetEvents(scope, range, params, ready);
  const data = events.data?.data;
  const stepMs = (data?.step_s ?? 60) * 1000;
  const rows = useMemo(() => {
    const items = data?.items ?? [];
    return picked === null ? items : items.filter((e) => inBucket(e, picked, stepMs));
  }, [data, picked, stepMs]);
  const dbName =
    state.db === undefined
      ? null
      : (data?.items.find((e) => e.entity_id === state.db)?.entity_name ?? null);
  const dbRow = dbName === null ? null : { name: dbName };
  return (
    <section
      className="db-area db-events"
      aria-labelledby="db-events-title"
      data-testid="db-events-page"
      aria-busy={events.isFetching}
    >
      <PageHeader
        title={t('dbm:analysis.events.title')}
        titleId="db-events-title"
        description={t('dbm:analysis.events.description')}
      />
      <AreaScopeBar
        state={state}
        set={(next) => {
          setPicked(null);
          set(next);
        }}
        db={dbRow}
      />
      <div className="db-area-filters" role="group" aria-label={t('dbm:analysis.events.filters')}>
        <Select<string>
          ariaLabel={t('dbm:analysis.events.type')}
          value={state.type}
          options={[
            { value: 'all', label: t('dbm:analysis.events.typeAll') },
            ...DATABASE_EVENT_TYPES.map((type) => ({
              value: type,
              label: t(`dbm:analysis.events.types.${type}`),
            })),
          ]}
          width="md"
          onChange={(next) => {
            setPicked(null);
            set({ type: next as (typeof DATABASE_EVENT_TYPES)[number] | 'all' });
          }}
          data-testid="db-events-type"
        />
        <Select<string>
          ariaLabel={t('dbm:analysis.severity')}
          value={state.sev}
          options={[
            { value: 'all', label: t('dbm:analysis.severityAll') },
            ...(['critical', 'warning', 'info'] as const).map((s) => ({
              value: s,
              label: t(`dbm:recommendations.severity.${s}`),
            })),
          ]}
          width="sm"
          onChange={(next) => {
            setPicked(null);
            set({ sev: next as 'all' | 'critical' | 'warning' | 'info' });
          }}
          data-testid="db-events-severity"
        />
      </div>
      {data?.scope_truncated === true && (
        <Notice tone="info" data-testid="db-events-scope-truncated">
          {t('dbm:analysis.scopeTruncated')}
        </Notice>
      )}
      <Card title={t('dbm:analysis.events.list')} data-testid="db-events-card">
        <ReadState query={events} variant="table" data-testid="db-events-read">
          {() => {
            if (data === undefined) {
              return null;
            }
            if (data.items.length === 0) {
              return (
                <EmptyState
                  compact
                  title={t('dbm:analysis.events.none')}
                  description={t('dbm:analysis.events.noneHint', { count: data.databases })}
                  data-testid="db-events-none"
                />
              );
            }
            return (
              <>
                <DensityBand
                  buckets={data.density}
                  stepMs={stepMs}
                  picked={picked}
                  onPick={setPicked}
                />
                <p className="db-area-status" data-testid="db-events-summary">
                  {t('dbm:analysis.events.summary', {
                    shown: rows.length,
                    total: data.total,
                    databases: data.databases,
                  })}
                  {picked !== null && (
                    <>
                      {' '}
                      <button
                        type="button"
                        className="db-area-link-button"
                        onClick={() => {
                          setPicked(null);
                        }}
                        data-testid="db-events-bucket-clear"
                      >
                        {t('dbm:analysis.events.clearBucket', { at: format.dateTime(picked) })}
                      </button>
                    </>
                  )}
                </p>
                {data.items.length < data.total && (
                  <Notice tone="info" data-testid="db-events-truncated">
                    {t('dbm:analysis.events.truncated', {
                      shown: data.items.length,
                      total: data.total,
                    })}
                  </Notice>
                )}
                <table className="db-tags db-events-table" data-testid="db-events-table">
                  <caption className="visually-hidden">{t('dbm:analysis.events.list')}</caption>
                  <thead>
                    <tr>
                      <th scope="col">{t('dbm:analysis.col.time')}</th>
                      <th scope="col">{t('dbm:analysis.col.severity')}</th>
                      <th scope="col">{t('dbm:analysis.col.type')}</th>
                      <th scope="col">{t('dbm:area.col.database')}</th>
                      <th scope="col">{t('dbm:analysis.col.what')}</th>
                    </tr>
                  </thead>
                  <tbody>
                    {rows.map((e) => (
                      <tr
                        key={e.id}
                        data-testid="db-event-row"
                        data-type={e.type}
                        data-severity={e.severity}
                        data-entity={e.entity_id}
                        data-ts={e.ts}
                      >
                        <td className="dbm-num">
                          <Link
                            to={hrefWithState(eventTarget(e), state)}
                            data-testid="db-event-link"
                          >
                            {format.dateTime(e.ts)}
                          </Link>
                        </td>
                        <td>
                          <SeverityTag severity={e.severity} data-testid="db-event-severity" />
                        </td>
                        <td>{t(`dbm:analysis.events.types.${e.type}`)}</td>
                        <td>
                          <SafeText value={e.entity_name} />{' '}
                          <span className="dbm-muted">
                            {t(`databases:vendor.${e.engine}` as never)}
                          </span>
                        </td>
                        <td className="dbm-lock__text">
                          <EventWhat event={e} />
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </>
            );
          }}
        </ReadState>
      </Card>
    </section>
  );
}
