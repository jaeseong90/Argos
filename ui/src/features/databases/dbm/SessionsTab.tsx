// SPDX-License-Identifier: Apache-2.0
//
// Sessions and locks of a database (docs/26 §2.2 tab 2, ADR-0011 C-326): the former sessions,
// blocking and deadlocks tabs in one place. "Now / point in time" is the lock chains and the
// session table of the newest snapshot or of a chosen one (ActivityTab); "History" is the
// blocking summary over the global range (time blocked, blocked sessions and the longest blocking
// per bucket, root blockers, the queries that waited) and the deadlocks of every engine: the
// engine's deadlock counter per bucket (`db_deadlocks`, every engine counts them) and, where the
// engine reports them (SQL Server), each deadlock with its sessions, resources and graph.
// `focus=deadlocks` scrolls the history view to the deadlocks (the old deadlocks tab's links).
import { useEffect, useMemo, useRef } from 'react';
import { useTranslation } from 'react-i18next';

import type { DatabaseVendor } from '../../../api/databases';
import type { DbmRange } from '../../../api/dbm';
import { metricRequest, useMetricQuery } from '../../../api/metrics';
import { Card } from '../../../components/Card';
import { Segmented } from '../../../components/Segmented';
import { useFormat } from '../../../i18n/format';
import { BlockedMinutes } from '../analysis/DetailBlocks';

import { ActivityTab, type ActivityTabProps } from './ActivityTab';
import { DEADLOCK_METRIC, deadlockBuckets } from './deadlocks';
import { DeadlocksTab } from './InfoTabs';
import { DB_INSTANCE_KEY, resultOf, summedValues } from './overview';
import { ReadState } from './parts';
import { BlockingTab } from './QueryTabs';

/** The views of the tab (`view=` in the URL; anything else is "now"). */
export type SessionsView = 'now' | 'history';

/** Engines whose deadlocks are reported one by one (the others only count them). */
const REPORTING_VENDORS: ReadonlySet<DatabaseVendor> = new Set(['sqlserver']);

/** The id of the deadlock counter series in the metrics read. */
const DEADLOCK_SERIES = 'deadlocks';

export function SessionsTab({
  view,
  onView,
  focus,
  vendor,
  address,
  onOpenSnapshot,
  ...activity
}: ActivityTabProps & {
  readonly view: SessionsView;
  readonly onView: (view: SessionsView) => void;
  readonly focus: 'none' | 'deadlocks';
  readonly vendor: DatabaseVendor;
  readonly address: string;
  /** Opens the "now" view at a snapshot in one URL change (a blocked minute's snapshot). */
  readonly onOpenSnapshot?: (ts: number) => void;
}) {
  const { t } = useTranslation(['common', 'dbm']);
  return (
    <div className="dbm-panel" data-testid="dbm-sessions" data-view={view}>
      <div className="dbm-toolbar">
        <Segmented
          ariaLabel={t('dbm:sessions.view')}
          value={view}
          options={[
            { value: 'now', label: t('dbm:sessions.now') },
            { value: 'history', label: t('dbm:sessions.history') },
          ]}
          onChange={onView}
          dense
          data-testid="dbm-sessions-view"
        />
      </div>
      {view === 'now' ? (
        <ActivityTab {...activity} />
      ) : (
        <>
          <BlockingTab
            entityId={activity.entityId}
            range={activity.range}
            queryHref={activity.queryHref}
          />
          <BlockedMinutes
            entityId={activity.entityId}
            range={activity.range}
            onOpenSnapshot={(ts) => {
              if (onOpenSnapshot === undefined) {
                activity.onAtChange(ts);
                onView('now');
              } else {
                onOpenSnapshot(ts);
              }
            }}
          />
          <DeadlocksSection
            entityId={activity.entityId}
            vendor={vendor}
            address={address}
            range={activity.range}
            queryHref={activity.queryHref}
            focus={focus === 'deadlocks'}
          />
        </>
      )}
    </div>
  );
}

/**
 * The deadlocks of the range for every engine: the counter's buckets (when and how many) and, for
 * engines that report them, the reports. An engine that only counts says where the details are.
 */
function DeadlocksSection({
  entityId,
  vendor,
  address,
  range,
  queryHref,
  focus,
}: {
  readonly entityId: string;
  readonly vendor: DatabaseVendor;
  readonly address: string;
  readonly range: DbmRange;
  readonly queryHref: (signature: string) => string;
  readonly focus: boolean;
}) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  const ref = useRef<HTMLDivElement | null>(null);
  useEffect(() => {
    const section = ref.current;
    // jsdom has no scrollIntoView.
    if (focus && section !== null && typeof section.scrollIntoView === 'function') {
      section.scrollIntoView({ block: 'start' });
    }
  }, [focus]);
  const body = useMemo(
    () =>
      metricRequest(range, [
        {
          id: DEADLOCK_SERIES,
          name: DEADLOCK_METRIC,
          filters: { [DB_INSTANCE_KEY]: [address] },
          time_aggregation: 'sum',
          space_aggregation: 'sum',
        },
      ]),
    [range, address],
  );
  const counter = useMetricQuery(body);
  const reports = REPORTING_VENDORS.has(vendor);
  return (
    <div ref={ref} id="dbm-deadlocks-section" data-testid="dbm-deadlocks-section">
      <Card title={t('dbm:deadlocks.title')} data-testid="dbm-deadlock-counts">
        <ReadState query={counter} variant="table">
          {() => {
            const { ts, values } = summedValues(
              resultOf(counter.data?.data.results, DEADLOCK_SERIES),
            );
            const buckets = deadlockBuckets(ts, values);
            const total = buckets.reduce((sum, b) => sum + b.count, 0);
            return (
              <div className="dbm-panel">
                <div className="dbm-facts">
                  <span className="dbm-fact">
                    <span className="dbm-fact__label">{t('dbm:sessions.deadlockTotal')}</span>
                    <span className="dbm-num" data-testid="dbm-deadlock-total">
                      {format.number(total)}
                    </span>
                  </span>
                  {!reports && (
                    <span className="dbm-muted" data-testid="dbm-deadlock-count-only">
                      {t('dbm:sessions.countOnly')}
                    </span>
                  )}
                </div>
                {buckets.length === 0 ? (
                  <p className="dbm-muted" data-testid="dbm-deadlock-counts-none">
                    {t('dbm:deadlocks.none')}
                  </p>
                ) : (
                  <table className="db-tags">
                    <caption className="visually-hidden">
                      {t('dbm:sessions.deadlockBuckets')}
                    </caption>
                    <thead>
                      <tr>
                        <th scope="col">{t('dbm:deadlocks.when')}</th>
                        <th scope="col">{t('dbm:sessions.deadlockCount')}</th>
                      </tr>
                    </thead>
                    <tbody>
                      {buckets.slice(0, 50).map((b) => (
                        <tr key={b.ts} data-testid="dbm-deadlock-bucket">
                          <td className="dbm-num">{format.dateTime(b.ts)}</td>
                          <td className="dbm-num">{format.number(b.count)}</td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                )}
              </div>
            );
          }}
        </ReadState>
      </Card>
      {reports && (
        <Card title={t('dbm:sessions.deadlockReports')} data-testid="dbm-deadlock-reports">
          <DeadlocksTab entityId={entityId} range={range} queryHref={queryHref} />
        </Card>
      )}
    </div>
  );
}
