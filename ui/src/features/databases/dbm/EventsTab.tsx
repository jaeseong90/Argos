// SPDX-License-Identifier: Apache-2.0
//
// The events of a database (docs/21 §8 (2) "이벤트", ADR-0011 C-323): role changes (failovers:
// which member moved from which role to which), plan cost changes (a query's plan whose estimated
// cost jumped, with the ratio and a link to the query page on the new plan) and cloud events (RDS
// events, when the AWS integration reads them), newest first over the global time range (at most
// 90 days, the newest part of a longer range). The type filter is in the URL (`etype=`); a type
// the screen does not know yet is listed by its name. Collected names and texts are SafeText.
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import { getDbmEvents, useDbmRead, type DbmEvent, type DbmRange } from '../../../api/dbm';
import { SafeText } from '../../../components/SafeText';
import { Segmented } from '../../../components/Segmented';
import { useFormat } from '../../../i18n/format';
import { PLAN_SIGNATURE_PATTERN } from '../../../state/urlState';

import { useRoleLabel } from './ClusterFacts';
import { isWriterRole } from './clusters';
import { ClampNote, ReadState } from './parts';
import { databasePath, withParam } from './paths';

/** The event types of the filter, in order (`all` first). */
export const EVENT_TYPES = ['role_change', 'plan_cost_change', 'aws_event'] as const;
export type EventFilter = 'all' | (typeof EVENT_TYPES)[number];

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
  range,
  type,
  onTypeChange,
  queryHref,
  hrefOf,
}: {
  readonly entityId: string;
  readonly range: DbmRange;
  readonly type: EventFilter;
  readonly onTypeChange: (type: EventFilter) => void;
  readonly queryHref: (signature: string) => string;
  /** A database page link that keeps the screen state. */
  readonly hrefOf: (path: string) => string;
}) {
  const { t, i18n } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  const roleLabel = useRoleLabel();
  const events = useDbmRead(
    entityId,
    'events',
    { from: String(range.from), to: String(range.to), limit: String(EVENT_LIMIT) },
    (id, signal) => getDbmEvents(id, range, null, signal),
  );
  const typeLabel = (k: string): string =>
    i18n.exists(`dbm:events.type.${k}`) ? t(`dbm:events.type.${k}` as never) : k;
  return (
    <ReadState query={events} variant="table" data-testid="dbm-events">
      {() => {
        const all = events.data?.data ?? [];
        const counts = new Map<string, number>();
        for (const e of all) {
          counts.set(e.type, (counts.get(e.type) ?? 0) + 1);
        }
        const shown = eventsOfType(all, type);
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
            {events.data?.truncated === true && (
              <p className="dbm-muted" data-testid="dbm-events-truncated">
                {t('dbm:events.truncated', { count: all.length })}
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
                  {shown.map((e) => (
                    <tr key={e.id} data-testid="dbm-event" data-type={e.type}>
                      <td className="dbm-num">{format.dateTime(e.ts)}</td>
                      <td>{typeLabel(e.type)}</td>
                      <td>
                        {e.entity_id === entityId ? (
                          e.entity_name === null ? (
                            t('dbm:events.thisInstance')
                          ) : (
                            <SafeText value={e.entity_name} />
                          )
                        ) : (
                          <Link
                            to={hrefOf(databasePath(e.entity_id))}
                            data-testid="dbm-event-entity"
                          >
                            {e.entity_name === null ? (
                              e.entity_id
                            ) : (
                              <SafeText value={e.entity_name} />
                            )}
                          </Link>
                        )}
                      </td>
                      <td data-testid="dbm-event-change">{changeOf(e)}</td>
                      <td className="dbm-lock__text">{queryOf(e)}</td>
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
