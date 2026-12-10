// SPDX-License-Identifier: Apache-2.0
//
// The queries of every database `/databases/queries` (docs/26 §2.1.3, ADR-0011 C-326): the top
// queries of the monitored databases in scope over the global time range, by total time first
// (calls, average, rows and errors on demand), with the share of the scope's time and the number of
// databases a query ran on. Filters: logical database, user, statement text; the scope bar adds
// engine, calling application, tag, cluster and one database. "By database" splits each query per
// database (a replica or shard that takes more than its share); grouping (≤ 3 of engine, database
// entity, logical database, user) shows at most 50 groups of 5 queries. At most 200 rows and the
// row of every other query. A row opens the query detail of its database; a query that ran on
// several databases asks which one first. Statements are masked text (SEC-131). The samples view
// (FleetSamplesView) explores the activity samples of the same scope.
import { useMemo, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import {
  useDbmFleetQueries,
  type DbmFleetQueryRow,
  type DbmFleetScope,
} from '../../../api/dbmFleet';
import { untrusted } from '../../../api/untrusted';
import { Card } from '../../../components/Card';
import { EmptyState } from '../../../components/EmptyState';
import { Notice } from '../../../components/Notice';
import { PageHeader } from '../../../components/PageHeader';
import { SafeText } from '../../../components/SafeText';
import { Segmented } from '../../../components/Segmented';
import { Select } from '../../../components/Select';
import { useFormat } from '../../../i18n/format';
import { hrefWithState } from '../../../routes/navigation';
import { DatabasesQueriesQ } from '../../../state/urlState';
import { useTimeRange } from '../../../state/useTimeRange';
import { useUrlState } from '../../../state/useUrlState';
import { ReadState } from '../dbm/parts';
import { databaseQueryPath } from '../dbm/paths';

import { AREA_ENGINES, AreaScopeBar, useAreaScope } from './areaScope';
import { FleetSamplesView } from './FleetSamplesView';
import './area.css';

/** The sort keys of the screen (the server's sort fields). */
export const FLEET_QUERY_SORTS = ['total_time_ms', 'calls', 'avg_ms', 'rows', 'errors'] as const;
export type FleetQuerySort = (typeof FLEET_QUERY_SORTS)[number];

/** The group keys (the server's group keys), in the order the picker lists them. */
export const FLEET_GROUP_KEYS = ['engine', 'db', 'database', 'user'] as const;

/** Test ids of the flat table and of each group's table. */
const ROWS_TABLE_TEST_ID = 'db-queries-rows';
const GROUP_TABLE_TEST_ID = 'db-queries-group-table';

function isFleetGroupKey(k: string): k is (typeof FLEET_GROUP_KEYS)[number] {
  return (FLEET_GROUP_KEYS as readonly string[]).includes(k);
}

function isAreaEngine(v: string): v is (typeof AREA_ENGINES)[number] {
  return (AREA_ENGINES as readonly string[]).includes(v);
}

/** Rows asked for (the server's limit is 200). */
export const FLEET_QUERY_ROWS = 100;

/** The sort of the URL `sort` (`total_time_ms:desc` by default). */
export function fleetSortOf(sort: string | undefined): { key: FleetQuerySort; desc: boolean } {
  const [key, dir] = (sort ?? '').split(':');
  const known = (FLEET_QUERY_SORTS as readonly string[]).includes(key ?? '');
  return {
    key: known ? (key as FleetQuerySort) : 'total_time_ms',
    desc: dir !== 'asc',
  };
}

/** The group keys of the URL `group` (unknown keys dropped, at most 3). */
export function fleetGroupOf(group: string | undefined): string[] {
  if (group === undefined) {
    return [];
  }
  const out: string[] = [];
  for (const k of group.split(',')) {
    if ((FLEET_GROUP_KEYS as readonly string[]).includes(k) && !out.includes(k) && out.length < 3) {
      out.push(k);
    }
  }
  return out;
}

/** The database a row opens directly, or null when the user picks one (several databases). */
export function rowTarget(row: DbmFleetQueryRow): string | null {
  if (row.other) {
    return null;
  }
  if (row.entity_id !== null) {
    return row.entity_id;
  }
  return row.databases === 1 ? (row.first_entity_id ?? null) : null;
}

export function DatabasesQueriesPage() {
  const { t } = useTranslation(['common', 'databases', 'dbm']);
  const format = useFormat();
  const { state, set } = useUrlState(DatabasesQueriesQ);
  const time = useTimeRange();
  const range = time.queryRange;
  const { scope, ready } = useAreaScope(state);
  const sort = fleetSortOf(state.sort);
  const group = useMemo(() => fleetGroupOf(state.group), [state.group]);
  const [typed, setTyped] = useState(state.q === undefined ? '' : String(state.q));
  const params = useMemo(
    () => ({
      sort: `${sort.key}:${sort.desc ? 'desc' : 'asc'}`,
      limit: FLEET_QUERY_ROWS,
      ...(state.database === undefined ? {} : { database: String(state.database) }),
      ...(state.user === undefined ? {} : { user: String(state.user) }),
      ...(state.q === undefined ? {} : { q: String(state.q) }),
      split: state.split,
      group,
    }),
    [sort.key, sort.desc, state.database, state.user, state.q, state.split, group],
  );
  const queries = useDbmFleetQueries(scope, range, params, ready && state.view === 'metrics');
  // The filter boxes show what the user typed into the URL (an input's value, not markup).
  const databaseText: string = state.database ?? '';
  const userText: string = state.user ?? '';
  const data = queries.data?.data;
  const [choosing, setChoosing] = useState<string | null>(null);
  const queryHref = (entityId: string, signature: string): string =>
    hrefWithState(databaseQueryPath(entityId, signature), state);

  const sortHeader = (key: FleetQuerySort, label: string) => {
    const active = sort.key === key;
    return (
      <th scope="col" aria-sort={active ? (sort.desc ? 'descending' : 'ascending') : 'none'}>
        <button
          type="button"
          className="db-area-sort"
          onClick={() => {
            set({ sort: `${key}:${active && sort.desc ? 'asc' : 'desc'}` });
          }}
          data-testid={`db-queries-sort-${key}`}
        >
          {label}
        </button>
      </th>
    );
  };

  const rowsTable = (rows: readonly DbmFleetQueryRow[], testId: string) => (
    <table className="db-tags db-queries-table" data-testid={testId}>
      <caption className="visually-hidden">{t('dbm:area.queries.title')}</caption>
      <thead>
        <tr>
          <th scope="col">{t('dbm:area.queries.col.query')}</th>
          {state.split && <th scope="col">{t('dbm:area.col.database')}</th>}
          {sortHeader('total_time_ms', t('dbm:area.queries.col.total'))}
          <th scope="col">{t('dbm:area.queries.col.share')}</th>
          {sortHeader('calls', t('dbm:area.queries.col.calls'))}
          {sortHeader('avg_ms', t('dbm:area.queries.col.avg'))}
          {sortHeader('rows', t('dbm:area.queries.col.rows'))}
          {sortHeader('errors', t('dbm:area.queries.col.errors'))}
          <th scope="col">{t('dbm:area.queries.col.databases')}</th>
        </tr>
      </thead>
      <tbody>
        {rows.map((row) => (
          <QueryRowView
            key={`${row.signature}-${row.entity_id ?? ''}-${row.database ?? ''}-${row.user ?? ''}`}
            row={row}
            split={state.split}
            queryHref={queryHref}
            choosing={choosing === row.signature}
            onChoose={(sig) => {
              setChoosing((c) => (c === sig ? null : sig));
            }}
            chooser={
              <DatabaseChooser
                scope={scope}
                range={range}
                signature={row.signature}
                queryHref={queryHref}
              />
            }
          />
        ))}
      </tbody>
    </table>
  );
  return (
    <section
      className="db-area db-queries"
      aria-labelledby="db-queries-title"
      data-testid="db-queries-page"
      aria-busy={queries.isFetching}
    >
      <PageHeader
        title={t('dbm:area.queries.title')}
        titleId="db-queries-title"
        description={t('dbm:area.queries.description')}
        actions={
          <Segmented<'metrics' | 'samples'>
            ariaLabel={t('dbm:area.queries.view')}
            value={state.view}
            options={[
              { value: 'metrics', label: t('dbm:area.queries.metrics') },
              { value: 'samples', label: t('dbm:area.queries.samples') },
            ]}
            onChange={(view) => {
              set({ view });
            }}
            data-testid="db-queries-view"
          />
        }
      />
      <AreaScopeBar state={state} set={(next) => set(next)} />
      {state.view === 'samples' ? (
        <FleetSamplesView
          scope={scope}
          ready={ready}
          range={range}
          state={state}
          set={(patch) => set(patch)}
        />
      ) : (
        <>
          <div className="db-area-filters" role="group" aria-label={t('dbm:area.queries.filters')}>
            <form
              className="db-area-search"
              onSubmit={(e) => {
                e.preventDefault();
                const next = typed.trim();
                set({ q: next === '' ? undefined : untrusted(next) });
              }}
            >
              <input
                type="search"
                className="control-input"
                value={typed}
                placeholder={t('dbm:area.queries.search')}
                aria-label={t('dbm:area.queries.search')}
                maxLength={200}
                onChange={(e) => {
                  setTyped(e.target.value);
                }}
                data-testid="db-queries-search"
              />
            </form>
            <TextFilter
              label={t('dbm:area.queries.database')}
              value={databaseText}
              onChange={(v) => {
                set({ database: v === '' ? undefined : untrusted(v) });
              }}
              testId="db-queries-database"
            />
            <TextFilter
              label={t('dbm:area.queries.user')}
              value={userText}
              onChange={(v) => {
                set({ user: v === '' ? undefined : untrusted(v) });
              }}
              testId="db-queries-user"
            />
            <label className="db-area-check">
              <input
                type="checkbox"
                checked={state.split}
                disabled={group.length > 0}
                onChange={(e) => {
                  set({ split: e.target.checked });
                }}
                data-testid="db-queries-split"
              />
              {t('dbm:area.queries.split')}
            </label>
            <Select<string>
              ariaLabel={t('dbm:area.queries.group')}
              value={group.join(',')}
              options={[
                { value: '', label: t('dbm:area.queries.groupNone') },
                ...FLEET_GROUP_KEYS.map((k) => ({
                  value: k,
                  label: t(`dbm:area.queries.groupKey.${k}`),
                })),
                { value: 'engine,database', label: t('dbm:area.queries.groupEngineDatabase') },
                { value: 'db,user', label: t('dbm:area.queries.groupDbUser') },
              ]}
              width="md"
              onChange={(v) => {
                set({ group: v === '' ? undefined : v, split: false });
              }}
              data-testid="db-queries-group"
            />
          </div>
          {queries.data?.truncated === true && (
            <Notice tone="info" data-testid="db-queries-truncated">
              {t('dbm:area.queries.truncated', { count: data?.signatures ?? 0 })}
            </Notice>
          )}
          <Card title={t('dbm:area.queries.top')} data-testid="db-queries-card">
            <ReadState query={queries} variant="table" data-testid="db-queries-read">
              {() => {
                if (data === undefined || (data.rows.length === 0 && data.groups.length === 0)) {
                  return (
                    <EmptyState
                      title={t('dbm:area.queries.none')}
                      description={t('dbm:area.queries.noneHint')}
                      data-testid="db-queries-empty"
                    />
                  );
                }
                if (group.length > 0) {
                  return (
                    <div className="db-queries-groups" data-testid="db-queries-groups">
                      {data.groups.map((g) => (
                        <section
                          key={JSON.stringify(g.key)}
                          className="db-queries-group"
                          data-testid="db-queries-group"
                        >
                          <h3 className="db-queries-group__title">
                            {Object.entries(g.key).map(([k, v]) => (
                              <span key={k} className="db-queries-group__key">
                                {isFleetGroupKey(k) ? t(`dbm:area.queries.groupKey.${k}`) : k}:{' '}
                                {k === 'db' && g.entity_name !== null ? (
                                  <SafeText value={g.entity_name} />
                                ) : k === 'engine' && isAreaEngine(v) ? (
                                  t(`databases:vendor.${v}`)
                                ) : (
                                  <SafeText value={untrusted(v === '' ? '—' : v)} />
                                )}
                              </span>
                            ))}
                            <span className="dbm-muted dbm-num">
                              {t('dbm:area.queries.groupTotals', {
                                time: format.duration(g.total_time_ms),
                                share: g.share === null ? '—' : format.number(g.share * 100, 1),
                              })}
                            </span>
                          </h3>
                          {rowsTable(g.queries, GROUP_TABLE_TEST_ID)}
                          {g.more > 0 && (
                            <p className="dbm-muted">
                              {t('dbm:area.queries.groupMore', { count: g.more })}
                            </p>
                          )}
                        </section>
                      ))}
                    </div>
                  );
                }
                return (
                  <>
                    <p className="dbm-muted" data-testid="db-queries-summary">
                      {t('dbm:area.queries.summary', {
                        signatures: data.signatures,
                        dbs: data.databases,
                        time: format.duration(data.total_time_ms),
                      })}
                    </p>
                    {rowsTable(data.rows, ROWS_TABLE_TEST_ID)}
                  </>
                );
              }}
            </ReadState>
          </Card>
        </>
      )}
    </section>
  );
}

/** One query row (with the database chooser of a query on several databases). */
function QueryRowView({
  row,
  split,
  queryHref,
  choosing,
  onChoose,
  chooser,
}: {
  readonly row: DbmFleetQueryRow;
  readonly split: boolean;
  readonly queryHref: (entityId: string, signature: string) => string;
  readonly choosing: boolean;
  readonly onChoose: (signature: string) => void;
  /** The database list of a query on several databases (rendered while choosing). */
  readonly chooser: ReactNode;
}) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  const target = rowTarget(row);
  const text = row.text === null ? null : row.text;
  const label = row.other ? (
    t('dbm:area.queries.other')
  ) : text === null ? (
    row.signature
  ) : (
    <SafeText value={text} mono />
  );
  return (
    <tr
      data-testid="db-queries-row"
      data-signature={row.signature}
      data-other={row.other ? 'true' : undefined}
    >
      <td className="dbm-lock__text">
        {row.other ? (
          <span className="dbm-muted">{label}</span>
        ) : target !== null ? (
          <Link to={queryHref(target, row.signature)} data-testid="db-queries-row-link">
            {label}
          </Link>
        ) : (
          <>
            <button
              type="button"
              className="db-area-link-button"
              aria-expanded={choosing}
              onClick={() => {
                onChoose(row.signature);
              }}
              data-testid="db-queries-row-choose"
            >
              {label}
            </button>
            {choosing && (
              <div className="db-queries-choose" data-testid="db-queries-chooser">
                <p className="dbm-muted">
                  {t('dbm:area.queries.choose', { count: row.databases })}
                </p>
                {chooser}
              </div>
            )}
          </>
        )}
      </td>
      {split && <td>{row.entity_name === null ? '—' : <SafeText value={row.entity_name} />}</td>}
      <td className="dbm-num">{format.duration(row.total_time_ms)}</td>
      <td className="dbm-num">
        {row.share === null ? '—' : `${format.number(row.share * 100, 1)}%`}
      </td>
      <td className="dbm-num">{format.number(row.calls)}</td>
      <td className="dbm-num">{row.avg_ms === null ? '—' : format.duration(row.avg_ms)}</td>
      <td className="dbm-num">{format.number(row.rows)}</td>
      <td className="dbm-num">{row.errors === null ? '—' : format.number(row.errors)}</td>
      <td className="dbm-num" data-testid="db-queries-row-dbs">
        {row.other ? '—' : format.number(row.databases)}
      </td>
    </tr>
  );
}

/** The databases a query ran on in the range, by its time there: each opens its query detail. */
function DatabaseChooser({
  scope,
  range,
  signature,
  queryHref,
}: {
  readonly scope: DbmFleetScope;
  readonly range: { readonly from: number; readonly to: number };
  readonly signature: string;
  readonly queryHref: (entityId: string, signature: string) => string;
}) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  const split = useDbmFleetQueries(scope, range, {
    sig: signature,
    split: true,
    limit: 50,
    sort: 'total_time_ms:desc',
  });
  return (
    <ReadState query={split} variant="block">
      {() => (
        <ul className="db-queries-choose__list" data-testid="db-queries-chooser-list">
          {(split.data?.data.rows ?? [])
            .filter((r) => !r.other && r.entity_id !== null)
            .map((r) => (
              <li key={r.entity_id ?? ''}>
                <Link
                  to={queryHref(r.entity_id ?? '', signature)}
                  data-testid="db-queries-chooser-db"
                >
                  {r.entity_name === null ? r.entity_id : <SafeText value={r.entity_name} />}
                </Link>{' '}
                <span className="dbm-muted dbm-num">
                  {t('dbm:area.queries.chooseRow', {
                    time: format.duration(r.total_time_ms),
                    calls: format.number(r.calls),
                  })}
                </span>
              </li>
            ))}
        </ul>
      )}
    </ReadState>
  );
}

/** A text filter that applies on Enter or when the field loses focus. */
function TextFilter({
  label,
  value,
  onChange,
  testId,
}: {
  readonly label: string;
  readonly value: string;
  readonly onChange: (value: string) => void;
  readonly testId: string;
}) {
  const [typed, setTyped] = useState(value);
  const apply = (): void => {
    if (typed.trim() !== value) {
      onChange(typed.trim());
    }
  };
  return (
    <input
      type="text"
      className="control-input db-area-text"
      value={typed}
      placeholder={label}
      aria-label={label}
      maxLength={128}
      onChange={(e) => {
        setTyped(e.target.value);
      }}
      onBlur={apply}
      onKeyDown={(e) => {
        if (e.key === 'Enter') {
          apply();
        }
      }}
      data-testid={testId}
    />
  );
}
