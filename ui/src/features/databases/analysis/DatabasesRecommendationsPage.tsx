// SPDX-License-Identifier: Apache-2.0
//
// Recommendations of every database `/databases/recommendations` (docs/26 §2.1.6 and §2.6, ADR-0011
// C-326): what the recommendation monitor (every 5 minutes) stored for the monitored databases in
// scope, incident kinds first (long-running statements, blockers holding many sessions, disk queue
// depth, low storage), then by severity and the newest sighting. Columns: kind, severity, database,
// object or query, the numbers behind it, first found, last confirmed and state (open, or resolved
// with its time; resolved rows are kept 90 days). Filters: kind, severity and state here, engine,
// tag, team, calling application, cluster and one database in the scope bar. The open counts per
// kind come before the filters, and the evaluated and not yet evaluated databases are counted, so
// "nothing to do" is told apart from "not looked at". Names and statements are collected text
// (SafeText, SEC-131).
import { useMemo } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import { useDbmFleetRecommendations, type DbmFleetRecommendation } from '../../../api/dbmAnalysis';
import { untrusted } from '../../../api/untrusted';
import { Card } from '../../../components/Card';
import { EmptyState } from '../../../components/EmptyState';
import { Notice } from '../../../components/Notice';
import { PageHeader } from '../../../components/PageHeader';
import { SafeText } from '../../../components/SafeText';
import { Select } from '../../../components/Select';
import { useFormat } from '../../../i18n/format';
import { hrefWithState } from '../../../routes/navigation';
import { DATABASE_RECOMMENDATION_KINDS, DatabasesRecommendationsQ } from '../../../state/urlState';
import { useUrlState } from '../../../state/useUrlState';
import { AreaScopeBar, useAreaScope } from '../area/areaScope';
import { ReadState } from '../dbm/parts';
import { databasePath, databaseQueryPath, withParam } from '../dbm/paths';
import { recommendationDetails, type RecommendationDetail } from '../dbm/recommendations';

import { SeverityTag } from './parts';
import '../area/area.css';
import './analysis.css';

/** Rows asked for (the server's limit is 1,000). */
export const RECOMMENDATION_ROWS = 500;

/** Detail entries shown in the evidence column at most (the database tab shows them all). */
const DETAIL_SHOWN = 4;

/** One database's recommendations tab. */
function recommendationsTab(entityId: string): string {
  return withParam(databasePath(entityId), 'tab', 'recommendations');
}

/** The object a recommendation is about: database.schema.table or the index. */
export function recommendationObject(r: DbmFleetRecommendation): string[] {
  return [r.database, r.schema, r.table, r.index]
    .map((v) => (v === null || v === '' ? null : String(v)))
    .filter((v): v is string => v !== null);
}

export function DatabasesRecommendationsPage() {
  const { t, i18n } = useTranslation(['common', 'databases', 'dbm']);
  const format = useFormat();
  const { state, set } = useUrlState(DatabasesRecommendationsQ);
  const { scope, ready } = useAreaScope(state);
  const params = useMemo(
    () => ({
      ...(state.rkind === 'all' ? {} : { kind: [state.rkind] }),
      ...(state.sev === 'all' ? {} : { severity: [state.sev] }),
      state: state.rstate,
      limit: RECOMMENDATION_ROWS,
    }),
    [state.rkind, state.sev, state.rstate],
  );
  const recs = useDbmFleetRecommendations(scope, params, ready);
  const data = recs.data?.data;
  const kindLabel = (k: string): string =>
    i18n.exists(`dbm:recommendations.kind.${k}`) ? t(`dbm:recommendations.kind.${k}` as never) : k;
  const detailLabel = (key: string): string =>
    i18n.exists(`dbm:recommendations.detail.${key}`)
      ? t(`dbm:recommendations.detail.${key}` as never)
      : key;
  const detailValue = (d: RecommendationDetail): string => {
    if (d.kind === 'queries') {
      return format.number(d.value.length, 0);
    }
    if (typeof d.value === 'string') {
      return d.value;
    }
    switch (d.kind) {
      case 'seconds':
        return format.duration(d.value * 1000);
      case 'ms':
        return format.duration(d.value);
      case 'ratio':
        return `×${format.number(d.value, 1)}`;
      case 'percent':
        return `${format.number(d.value, 1)}%`;
      case 'share':
        return `${format.number(d.value * 100, 1)}%`;
      case 'bytes':
        return format.bytes(d.value);
      case 'count':
        return format.number(d.value, 0);
      default:
        return format.number(d.value, 2);
    }
  };
  const dbName =
    state.db === undefined
      ? null
      : (data?.items.find((r) => r.entity_id === state.db)?.entity_name ?? null);
  const dbRow = dbName === null ? null : { name: dbName };
  const openKinds = Object.entries(data?.open_by_kind ?? {}).filter(([, n]) => n > 0);
  return (
    <section
      className="db-area db-recs-page"
      aria-labelledby="db-recs-title"
      data-testid="db-recs-page"
      aria-busy={recs.isFetching}
    >
      <PageHeader
        title={t('dbm:analysis.recs.title')}
        titleId="db-recs-title"
        description={t('dbm:analysis.recs.description')}
      />
      <AreaScopeBar state={state} set={(next) => set(next)} db={dbRow} />
      <div className="db-area-filters" role="group" aria-label={t('dbm:analysis.recs.filters')}>
        <Select<string>
          ariaLabel={t('dbm:recommendations.filter')}
          value={state.rkind}
          options={[
            { value: 'all', label: t('dbm:analysis.recs.kindAll') },
            ...DATABASE_RECOMMENDATION_KINDS.map((k) => ({ value: k, label: kindLabel(k) })),
          ]}
          width="md"
          onChange={(next) => {
            set({ rkind: next as (typeof DATABASE_RECOMMENDATION_KINDS)[number] | 'all' });
          }}
          data-testid="db-recs-kind"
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
            set({ sev: next as 'all' | 'critical' | 'warning' | 'info' });
          }}
          data-testid="db-recs-severity"
        />
        <Select<string>
          ariaLabel={t('dbm:analysis.recs.state')}
          value={state.rstate}
          options={(['open', 'resolved', 'all'] as const).map((s) => ({
            value: s,
            label: t(`dbm:analysis.recs.states.${s}`),
            'data-testid': `db-recs-state-${s}`,
          }))}
          width="sm"
          onChange={(next) => {
            set({ rstate: next as 'open' | 'resolved' | 'all' });
          }}
          data-testid="db-recs-state"
        />
      </div>
      {data?.scope_truncated === true && (
        <Notice tone="info" data-testid="db-recs-scope-truncated">
          {t('dbm:analysis.scopeTruncated')}
        </Notice>
      )}
      <Card title={t('dbm:analysis.recs.list')} data-testid="db-recs-card">
        <ReadState query={recs} variant="table" data-testid="db-recs-read">
          {() => {
            if (data === undefined) {
              return null;
            }
            return (
              <>
                <p className="db-area-status" data-testid="db-recs-coverage">
                  {t('dbm:analysis.recs.coverage', {
                    evaluated: data.evaluated,
                    unevaluated: data.unevaluated,
                    databases: data.databases,
                  })}
                </p>
                {openKinds.length > 0 && (
                  <ul className="db-inline-list" data-testid="db-recs-open-by-kind">
                    {openKinds.map(([k, n]) => (
                      <li key={k}>
                        <button
                          type="button"
                          className="pill pill--info"
                          aria-pressed={state.rkind === k}
                          onClick={() => {
                            set({
                              rkind:
                                state.rkind === k
                                  ? 'all'
                                  : (k as (typeof DATABASE_RECOMMENDATION_KINDS)[number]),
                            });
                          }}
                          data-testid="db-recs-open-kind"
                          data-kind={k}
                          data-count={n}
                        >
                          {kindLabel(k)} {format.number(n, 0)}
                        </button>
                      </li>
                    ))}
                  </ul>
                )}
                {data.items.length === 0 ? (
                  <EmptyState
                    compact
                    title={t('dbm:analysis.recs.none')}
                    description={t('dbm:analysis.recs.noneHint')}
                    data-testid="db-recs-none"
                  />
                ) : (
                  <>
                    {recs.data?.truncated === true && (
                      <Notice tone="info" data-testid="db-recs-truncated">
                        {t('dbm:analysis.recs.truncated', { count: data.items.length })}
                      </Notice>
                    )}
                    <table className="db-tags db-recs-table" data-testid="db-recs-table">
                      <caption className="visually-hidden">{t('dbm:analysis.recs.list')}</caption>
                      <thead>
                        <tr>
                          <th scope="col">{t('dbm:analysis.col.kind')}</th>
                          <th scope="col">{t('dbm:analysis.col.severity')}</th>
                          <th scope="col">{t('dbm:area.col.database')}</th>
                          <th scope="col">{t('dbm:analysis.col.target')}</th>
                          <th scope="col">{t('dbm:analysis.col.evidence')}</th>
                          <th scope="col">{t('dbm:analysis.col.firstSeen')}</th>
                          <th scope="col">{t('dbm:analysis.col.lastSeen')}</th>
                          <th scope="col">{t('dbm:analysis.col.state')}</th>
                        </tr>
                      </thead>
                      <tbody>
                        {data.items.map((r) => {
                          const object = recommendationObject(r);
                          const details = recommendationDetails(r.detail)
                            .filter((d) => d.key !== 'source')
                            .slice(0, DETAIL_SHOWN);
                          const recsTab = recommendationsTab(r.entity_id);
                          return (
                            <tr
                              key={`${r.entity_id}-${r.kind}-${object.join('.')}-${r.signature ?? ''}-${String(r.first_seen)}`}
                              data-testid="db-rec-row"
                              data-kind={r.kind}
                              data-severity={r.severity}
                              data-state={r.state}
                              data-entity={r.entity_id}
                            >
                              <td>
                                <strong>{kindLabel(r.kind)}</strong>
                                {r.incident_related && (
                                  <span className="pill pill--warn" data-testid="db-rec-incident">
                                    {t('dbm:analysis.recs.incident')}
                                  </span>
                                )}
                              </td>
                              <td>
                                <SeverityTag severity={r.severity} data-testid="db-rec-severity" />
                              </td>
                              <td>
                                <Link
                                  to={hrefWithState(recsTab, state)}
                                  data-testid="db-rec-db-link"
                                >
                                  <SafeText value={r.entity_name} />
                                </Link>
                              </td>
                              <td className="dbm-lock__text">
                                {object.length > 0 && (
                                  <span data-testid="db-rec-object">
                                    <SafeText value={untrusted(object.join('.'))} mono />
                                  </span>
                                )}
                                {r.text !== null && (
                                  <div>
                                    {r.signature !== null ? (
                                      <Link
                                        to={hrefWithState(
                                          databaseQueryPath(r.entity_id, r.signature),
                                          state,
                                        )}
                                        className="dbm-sql-cell"
                                        data-testid="db-rec-query"
                                      >
                                        <SafeText value={r.text} maxLines={1} mono />
                                      </Link>
                                    ) : (
                                      <SafeText value={r.text} maxLines={1} mono />
                                    )}
                                  </div>
                                )}
                              </td>
                              <td>
                                {details.length === 0 ? (
                                  '—'
                                ) : (
                                  <dl className="dbm-rec__facts" data-testid="db-rec-evidence">
                                    {details.map((d) => (
                                      <div key={d.key} className="dbm-fact" data-key={d.key}>
                                        <dt className="dbm-fact__label">{detailLabel(d.key)}</dt>
                                        <dd className="dbm-num">
                                          {typeof d.value === 'string' ? (
                                            <SafeText
                                              value={untrusted(d.value)}
                                              mono
                                              maxLines={1}
                                            />
                                          ) : (
                                            detailValue(d)
                                          )}
                                        </dd>
                                      </div>
                                    ))}
                                  </dl>
                                )}
                              </td>
                              <td className="dbm-num" data-testid="db-rec-first-seen">
                                {format.dateTime(r.first_seen)}
                              </td>
                              <td className="dbm-num" data-testid="db-rec-last-seen">
                                {format.dateTime(r.last_seen)}
                              </td>
                              <td data-testid="db-rec-state">
                                {r.state === 'resolved'
                                  ? t('dbm:analysis.recs.resolvedAt', {
                                      at:
                                        r.resolved_at === null
                                          ? '—'
                                          : format.dateTime(r.resolved_at),
                                    })
                                  : t('dbm:analysis.recs.states.open')}
                              </td>
                            </tr>
                          );
                        })}
                      </tbody>
                    </table>
                  </>
                )}
              </>
            );
          }}
        </ReadState>
      </Card>
    </section>
  );
}
