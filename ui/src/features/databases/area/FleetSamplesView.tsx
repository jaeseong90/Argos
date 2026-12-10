// SPDX-License-Identifier: Apache-2.0
//
// The samples view of the area's queries screen (docs/26 §2.1.3 "샘플 보기", ADR-0011 C-326): the
// activity samples of every monitored database in scope over the global range (its last 24 hours
// at most), with the facets of one database's sample explorer plus the database itself, the
// statement elapsed percentiles and the samples (newest or longest running first, at most 100).
// A facet value filters the view (the database facet narrows the scope to that database); a sample
// opens its session detail at its time, a statement the query detail of its database. Every
// collected string is rendered as text (SafeText, SEC-131).
import { useMemo } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import type { DbmRange } from '../../../api/dbm';
import {
  FLEET_SAMPLES_RANGE_MAX,
  samplesRange,
  useDbmFleetSamples,
  type DbmFleetFacetValue,
  type DbmFleetSampleFilter,
  type DbmFleetSamples,
  type DbmFleetScope,
} from '../../../api/dbmFleet';
import { untrusted } from '../../../api/untrusted';
import { Card } from '../../../components/Card';
import { EmptyState } from '../../../components/EmptyState';
import { Notice } from '../../../components/Notice';
import { SafeText } from '../../../components/SafeText';
import { Segmented } from '../../../components/Segmented';
import { useFormat } from '../../../i18n/format';
import { hrefWithState } from '../../../routes/navigation';
import type { DatabasesQueriesState } from '../../../state/urlState';
import { ReadState } from '../dbm/parts';
import { databaseQueryPath, databaseSamplePath, withParam } from '../dbm/paths';
import { parseSessionState } from '../dbm/sessions';
import { parseWaitGroup } from '../dbm/waitGroups';

import './area.css';

/** Samples listed (the server's limit is 200). */
export const FLEET_SAMPLE_ROWS = 100;

/** The facets in the order the view lists them. */
export const FLEET_FACETS = [
  'db',
  'wait_group',
  'state',
  'signature',
  'user',
  'database',
  'application',
  'client',
] as const;
export type FleetFacet = (typeof FLEET_FACETS)[number];

/** The filter of the URL state as the read's parameters. */

/**
 * The entity id of a database facet value (digits only), for the row's data attribute; the other
 * facets carry collected strings, which never go into attributes (SEC-60).
 */
function facetEntity(facet: string, v: { readonly value: string }): string | undefined {
  return facet === 'db' && /^\d{1,20}$/.test(v.value) ? v.value : undefined;
}

/** The sample page of a row: the session's path (encoded) at the sample's time. */
function sampleHref(
  entityId: string,
  sample: { readonly session_id: string; readonly ts: string | number },
  state: DatabasesQueriesState,
): string {
  return withParam(
    hrefWithState(databaseSamplePath(entityId, sample.session_id), state),
    'ts',
    String(sample.ts),
  );
}

export function fleetSampleFilter(state: DatabasesQueriesState): DbmFleetSampleFilter {
  return {
    ...(state.wait === 'all' ? {} : { wait_group: state.wait }),
    ...(state.sstate === 'all' ? {} : { state: state.sstate }),
    ...(state.user === undefined ? {} : { user: String(state.user) }),
    ...(state.database === undefined ? {} : { database: String(state.database) }),
    ...(state.appname === undefined ? {} : { application: String(state.appname) }),
    ...(state.client === undefined ? {} : { client: String(state.client) }),
    ...(state.sig === undefined ? {} : { signature: state.sig }),
    sort: state.ssort,
    limit: FLEET_SAMPLE_ROWS,
  };
}

/** The URL change a facet value makes (the database facet narrows the scope). */
export function facetPatch(facet: FleetFacet, value: string): Partial<DatabasesQueriesState> {
  switch (facet) {
    case 'db':
      return { db: value };
    case 'wait_group':
      return { wait: value as DatabasesQueriesState['wait'] };
    case 'state':
      return { sstate: value as DatabasesQueriesState['sstate'] };
    case 'signature':
      return { sig: value };
    case 'user':
      return { user: untrusted(value) };
    case 'database':
      return { database: untrusted(value) };
    case 'application':
      return { appname: untrusted(value) };
    case 'client':
      return { client: untrusted(value) };
  }
}

/** The URL value a facet filters on now (undefined: not filtered). */
function facetValue(state: DatabasesQueriesState, facet: FleetFacet): string | undefined {
  switch (facet) {
    case 'db':
      return state.db;
    case 'wait_group':
      return state.wait === 'all' ? undefined : state.wait;
    case 'state':
      return state.sstate === 'all' ? undefined : state.sstate;
    case 'signature':
      return state.sig;
    case 'user':
      return state.user === undefined ? undefined : String(state.user);
    case 'database':
      return state.database === undefined ? undefined : String(state.database);
    case 'application':
      return state.appname === undefined ? undefined : String(state.appname);
    case 'client':
      return state.client === undefined ? undefined : String(state.client);
  }
}

/** The URL change that clears a facet's filter. */
function clearPatch(facet: FleetFacet): Partial<DatabasesQueriesState> {
  switch (facet) {
    case 'db':
      return { db: undefined };
    case 'wait_group':
      return { wait: 'all' };
    case 'state':
      return { sstate: 'all' };
    case 'signature':
      return { sig: undefined };
    case 'user':
      return { user: undefined };
    case 'database':
      return { database: undefined };
    case 'application':
      return { appname: undefined };
    case 'client':
      return { client: undefined };
  }
}

export function FleetSamplesView({
  scope,
  ready,
  range,
  state,
  set,
}: {
  readonly scope: DbmFleetScope;
  readonly ready: boolean;
  readonly range: DbmRange;
  readonly state: DatabasesQueriesState;
  readonly set: (patch: Partial<DatabasesQueriesState>) => void;
}) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  const filter = useMemo(() => fleetSampleFilter(state), [state]);
  const read = useDbmFleetSamples(scope, range, filter, ready);
  const clipped = range.to - range.from > FLEET_SAMPLES_RANGE_MAX;
  const shown = samplesRange(range);
  const filtered = FLEET_FACETS.some((f) => f !== 'db' && facetValue(state, f) !== undefined);
  return (
    <div className="db-area-samples" data-testid="db-queries-samples">
      {clipped && (
        <Notice tone="info" data-testid="db-samples-clipped">
          {t('dbm:area.samples.clipped', { from: format.dateTime(shown.from) })}
        </Notice>
      )}
      <ReadState query={read} variant="block" data-testid="db-samples-read">
        {() => {
          const data = read.data?.data;
          if (data === undefined) {
            return null;
          }
          return (
            <div className="db-samples-layout">
              <Card title={t('dbm:explorer.facets')} compact data-testid="db-samples-facets">
                {filtered && (
                  <button
                    type="button"
                    className="db-area-link-button"
                    onClick={() => {
                      set({
                        wait: 'all',
                        sstate: 'all',
                        sig: undefined,
                        user: undefined,
                        database: undefined,
                        appname: undefined,
                        client: undefined,
                      });
                    }}
                    data-testid="db-samples-clear"
                  >
                    {t('dbm:explorer.clear')}
                  </button>
                )}
                {FLEET_FACETS.map((facet) => (
                  <FacetList
                    key={facet}
                    facet={facet}
                    values={data.facets[facet]}
                    active={facetValue(state, facet)}
                    onPick={(value) => {
                      set(facetPatch(facet, value));
                    }}
                    onClear={() => {
                      set(clearPatch(facet));
                    }}
                  />
                ))}
              </Card>
              <Card
                title={t('dbm:explorer.title')}
                actions={
                  <Segmented<'ts' | 'elapsed'>
                    ariaLabel={t('dbm:explorer.sort')}
                    value={state.ssort}
                    options={[
                      { value: 'ts', label: t('dbm:explorer.newest') },
                      { value: 'elapsed', label: t('dbm:explorer.longest') },
                    ]}
                    onChange={(ssort) => {
                      set({ ssort });
                    }}
                    data-testid="db-samples-sort"
                  />
                }
                data-testid="db-samples-card"
              >
                <SamplesSummary data={data} />
                <SamplesTable data={data} state={state} />
              </Card>
            </div>
          );
        }}
      </ReadState>
    </div>
  );
}

function SamplesSummary({ data }: { readonly data: DbmFleetSamples }) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  const e = data.elapsed;
  const ms = (v: number | null | undefined) =>
    v === null || v === undefined ? '—' : format.duration(v);
  return (
    <p
      className="db-area-status"
      data-testid="db-samples-summary"
      data-total={data.total}
      data-databases={data.databases}
    >
      {t('dbm:area.samples.summary', {
        total: format.number(data.total),
        dbs: format.number(data.databases),
      })}
      {e.count > 0 && (
        <span data-testid="db-samples-percentiles">
          {' · '}
          {t('dbm:area.samples.percentiles', {
            p50: ms(e.p50),
            p75: ms(e.p75),
            p90: ms(e.p90),
            p99: ms(e.p99),
            max: ms(e.max),
          })}
        </span>
      )}
    </p>
  );
}

function FacetList({
  facet,
  values,
  active,
  onPick,
  onClear,
}: {
  readonly facet: FleetFacet;
  readonly values: readonly DbmFleetFacetValue[];
  readonly active: string | undefined;
  readonly onPick: (value: string) => void;
  readonly onClear: () => void;
}) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  const title = facet === 'db' ? t('dbm:area.col.database') : t(`dbm:explorer.dim.${facet}`);
  const label = (v: DbmFleetFacetValue) => {
    if (facet === 'wait_group') {
      return v.value === 'none'
        ? t('dbm:explorer.noWait')
        : t(`dbm:waitGroup.${parseWaitGroup(v.value)}`);
    }
    if (facet === 'state') {
      return t(`dbm:sessionState.${parseSessionState(v.value)}`);
    }
    if (facet === 'signature' && v.value === '0') {
      return t('dbm:explorer.noQuery');
    }
    return null;
  };
  return (
    <section className="db-samples-facet" data-testid={`db-samples-facet-${facet}`}>
      <h3 className="db-queries-group__title">
        {title}
        {active !== undefined && (
          <button
            type="button"
            className="db-area-chip__clear"
            aria-label={t('dbm:area.samples.clearFacet', { facet: title })}
            onClick={onClear}
            data-testid={`db-samples-clear-${facet}`}
          />
        )}
      </h3>
      {values.length === 0 ? (
        <p className="dbm-muted">—</p>
      ) : (
        <ul className="db-samples-facet__list">
          {values.map((v) => {
            const plain = label(v);
            const shown = v.label ?? (v.value === '' ? null : v.value);
            return (
              <li key={v.value}>
                <button
                  type="button"
                  className="db-area-link-button"
                  aria-pressed={active === v.value}
                  onClick={() => {
                    onPick(v.value);
                  }}
                  data-testid="db-samples-facet-value"
                  data-entity={facetEntity(facet, v)}
                  data-count={v.count}
                >
                  {plain !== null ? (
                    plain
                  ) : shown === null ? (
                    t('dbm:explorer.empty')
                  ) : (
                    <SafeText value={shown} mono={facet === 'signature'} />
                  )}
                </button>{' '}
                <span className="dbm-num dbm-muted">{format.number(v.count)}</span>
              </li>
            );
          })}
        </ul>
      )}
    </section>
  );
}

function SamplesTable({
  data,
  state,
}: {
  readonly data: DbmFleetSamples;
  readonly state: DatabasesQueriesState;
}) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  if (data.samples.length === 0) {
    return (
      <EmptyState
        title={t('dbm:explorer.none')}
        description={t('dbm:area.queries.noneHint')}
        data-testid="db-samples-none"
      />
    );
  }
  return (
    <>
      <table className="db-tags db-samples-table" data-testid="db-samples-table">
        <caption className="visually-hidden">{t('dbm:explorer.title')}</caption>
        <thead>
          <tr>
            <th scope="col">{t('dbm:samples.time')}</th>
            <th scope="col">{t('dbm:area.col.database')}</th>
            <th scope="col">{t('dbm:area.live.col.session')}</th>
            <th scope="col">{t('dbm:explorer.dim.state')}</th>
            <th scope="col">{t('dbm:explorer.dim.wait_group')}</th>
            <th scope="col">{t('dbm:area.live.col.statement')}</th>
            <th scope="col">{t('dbm:area.live.col.elapsed')}</th>
            <th scope="col">{t('dbm:explorer.dim.user')}</th>
            <th scope="col">{t('dbm:explorer.dim.application')}</th>
          </tr>
        </thead>
        <tbody>
          {data.samples.map((row, i) => {
            const s = row.sample;
            return (
              <tr
                key={`${row.entity_id}-${String(s.session_id)}-${String(s.ts)}-${String(i)}`}
                data-testid="db-samples-row"
                data-entity={row.entity_id}
              >
                <td className="dbm-num">
                  <Link to={sampleHref(row.entity_id, s, state)} data-testid="db-samples-open">
                    {format.dateTime(s.ts)}
                  </Link>
                </td>
                <td>
                  <SafeText value={row.entity_name} />
                </td>
                <td>
                  <SafeText value={s.session_id} mono />
                </td>
                <td>{t(`dbm:sessionState.${parseSessionState(s.state)}`)}</td>
                <td>
                  {s.wait_group === 'none'
                    ? t('dbm:explorer.noWait')
                    : t(`dbm:waitGroup.${parseWaitGroup(s.wait_group)}`)}
                </td>
                <td className="db-live-statement">
                  {s.signature === null ? (
                    <span className="dbm-muted">{t('dbm:explorer.noQuery')}</span>
                  ) : (
                    <Link
                      to={hrefWithState(databaseQueryPath(row.entity_id, s.signature), state)}
                      data-testid="db-samples-query"
                    >
                      <SafeText value={s.text ?? untrusted(s.signature)} mono />
                    </Link>
                  )}
                </td>
                <td className="dbm-num">
                  {s.statement_elapsed_ms === null ? '—' : format.duration(s.statement_elapsed_ms)}
                </td>
                <td>
                  <SafeText value={s.user} />
                </td>
                <td>
                  <SafeText value={s.application} />
                </td>
              </tr>
            );
          })}
        </tbody>
      </table>
      {data.total > data.samples.length && (
        <p className="dbm-muted" data-testid="db-samples-more">
          {t('dbm:explorer.firstN', { count: data.samples.length, total: data.total })}
        </p>
      )}
    </>
  );
}
