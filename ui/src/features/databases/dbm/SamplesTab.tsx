// SPDX-License-Identifier: Apache-2.0
//
// The sample explorer of a database (docs/21 §1 "샘플 탐색", §8 (2), ADR-0011 C-323): every session
// sample of the range (at most 24 hours, the newest part of a longer range) with its facets on the
// left (wait group, session state, user, database, application, client, query; each value with
// its count, a click filters on it and a second click lifts the filter) and four views of what
// matches: the list (newest or longest first, each sample opening its own page), the count over
// time by wait group, the top values of a dimension (by count, average or longest elapsed time)
// and the statement elapsed time percentiles. Filters and the view are in the URL, so a link
// opens the same question. Collected values are SafeText; the series chart draws numbers only.
import { useId, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import {
  DBM_SAMPLE_DIMENSIONS,
  getDbmSampleExplorer,
  useDbmRead,
  type DbmRange,
  type DbmSample,
  type DbmSampleDimension,
  type DbmSampleExplorer,
  type DbmSampleFacetValue,
  type DbmSampleFilters,
} from '../../../api/dbm';
import { COLUMN_WIDTH, DataTable, type DataTableColumn } from '../../../components/DataTable';
import { SafeText } from '../../../components/SafeText';
import { Segmented } from '../../../components/Segmented';
import { Select } from '../../../components/Select';
import { useFormat } from '../../../i18n/format';

import { sessionWaitGroup, textOrNull } from './adapters';
import { ClampNote, Kpi, ReadState } from './parts';
import { parseSessionState } from './sessions';

export type SampleView = 'list' | 'series' | 'top' | 'percentiles';
export type SampleTopBy = 'count' | 'avg_elapsed' | 'max_elapsed';

/** Facet values shown per dimension (the server sends its top 20). */
const FACET_VALUES = 8;
/** Samples the list reads (the API's maximum). */
const LIST_LIMIT = 200;
/** The wait groups of the series, stacking order (bottom first); `none` is "no wait". */
const SERIES_GROUPS = ['cpu', 'io', 'lock', 'commit_log', 'network', 'other', 'none'] as const;

/** Whether a filter is set on any dimension. */
export function hasSampleFilter(filters: DbmSampleFilters): boolean {
  return DBM_SAMPLE_DIMENSIONS.some((d) => {
    const v = filters[d];
    return v !== undefined && v !== null && v !== '';
  });
}

export function SamplesTab({
  entityId,
  range,
  filters,
  onFilter,
  onClear,
  view,
  onView,
  top,
  onTop,
  by,
  onBy,
  sampleHref,
  queryHref,
}: {
  readonly entityId: string;
  readonly range: DbmRange;
  readonly filters: DbmSampleFilters;
  /** Sets (value) or lifts (null) the filter of a dimension. */
  readonly onFilter: (dimension: DbmSampleDimension, value: string | null) => void;
  readonly onClear: () => void;
  readonly view: SampleView;
  readonly onView: (view: SampleView) => void;
  readonly top: DbmSampleDimension;
  readonly onTop: (top: DbmSampleDimension) => void;
  readonly by: SampleTopBy;
  readonly onBy: (by: SampleTopBy) => void;
  readonly sampleHref: (sample: DbmSample) => string;
  readonly queryHref: (signature: string) => string;
}) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  const [sort, setSort] = useState<'ts' | 'elapsed'>('ts');
  const params: Record<string, string> = {
    from: String(range.from),
    to: String(range.to),
    sort,
  };
  for (const d of DBM_SAMPLE_DIMENSIONS) {
    const v = filters[d];
    if (v !== undefined && v !== null && v !== '') {
      params[d] = v;
    }
  }
  if (view === 'top') {
    params.top = top;
    params.top_by = by;
  }
  const explorer = useDbmRead(entityId, 'sample-explorer', params, (id, signal) =>
    getDbmSampleExplorer(
      id,
      range,
      { ...filters, sort, limit: LIST_LIMIT, ...(view === 'top' ? { top, topBy: by } : {}) },
      signal,
    ),
  );
  const dimLabel = (d: DbmSampleDimension): string => t(`dbm:explorer.dim.${d}`);
  /** The shown name of a facet value: wait groups and states translated, the rest as collected. */
  const valueLabel = (d: DbmSampleDimension, v: Pick<DbmSampleFacetValue, 'value' | 'text'>) => {
    if (d === 'wait_group') {
      return v.value === 'none'
        ? t('dbm:explorer.noWait')
        : t(`dbm:waitGroup.${sessionWaitGroup(v.value) ?? 'other'}`);
    }
    if (d === 'state') {
      return t(`dbm:sessionState.${parseSessionState(v.value)}`);
    }
    if (d === 'signature') {
      const text = textOrNull(v.text);
      return text === null ? (
        v.value === '0' ? (
          t('dbm:explorer.noQuery')
        ) : (
          <SafeText value={v.value} mono />
        )
      ) : (
        <SafeText value={text} mono maxLines={1} />
      );
    }
    const value = textOrNull(v.value);
    return value === null ? t('dbm:explorer.empty') : <SafeText value={value} maxLines={1} />;
  };
  const any = hasSampleFilter(filters);
  const loaded = explorer.data?.data;
  return (
    <div className="dbm-explorer" data-testid="dbm-explorer">
      <nav className="dbm-facets" aria-label={t('dbm:explorer.facets')} data-testid="dbm-facets">
        {loaded === undefined
          ? null
          : DBM_SAMPLE_DIMENSIONS.map((d) => {
              const values = loaded.facets[d].slice(0, FACET_VALUES);
              const selected = filters[d] ?? null;
              return (
                <section key={d} className="dbm-facet" data-testid="dbm-facet" data-dimension={d}>
                  <h3 className="dbm-facet__title">{dimLabel(d)}</h3>
                  {values.length === 0 ? (
                    <span className="dbm-muted">—</span>
                  ) : (
                    values.map((v) => {
                      const on = selected !== null && selected === v.value;
                      return (
                        <button
                          key={v.value}
                          type="button"
                          className="dbm-facet__value"
                          aria-pressed={on}
                          onClick={() => {
                            onFilter(d, on ? null : v.value);
                          }}
                          data-testid="dbm-facet-value"
                        >
                          <span className="dbm-facet__text">{valueLabel(d, v)}</span>
                          <span className="dbm-num" data-testid="dbm-facet-count">
                            {format.number(v.count)}
                          </span>
                        </button>
                      );
                    })
                  )}
                </section>
              );
            })}
      </nav>
      <div className="dbm-panel">
        <div className="dbm-toolbar">
          <Segmented
            ariaLabel={t('dbm:explorer.view')}
            value={view}
            options={[
              { value: 'list', label: t('dbm:explorer.views.list') },
              { value: 'series', label: t('dbm:explorer.views.series') },
              { value: 'top', label: t('dbm:explorer.views.top') },
              { value: 'percentiles', label: t('dbm:explorer.views.percentiles') },
            ]}
            onChange={onView}
            dense
            data-testid="dbm-explorer-view"
          />
          {loaded !== undefined && (
            <span className="dbm-muted" data-testid="dbm-explorer-total">
              {t('dbm:explorer.total', { count: loaded.total })}
            </span>
          )}
          <span className="dbm-toolbar__spacer" />
          {any && (
            <button
              type="button"
              className="dbm-text-button"
              onClick={onClear}
              data-testid="dbm-explorer-clear"
            >
              {t('dbm:explorer.clear')}
            </button>
          )}
        </div>
        <ClampNote clamped={explorer.data?.clamped ?? null} />
        <ReadState query={explorer} variant="table" data-testid="dbm-explorer-read">
          {() => {
            const data = explorer.data?.data;
            if (data === undefined) {
              return null;
            }
            switch (view) {
              case 'list':
                return listView(data, explorer.data?.truncated === true);
              case 'series':
                return <SampleSeriesChart data={data} />;
              case 'top':
                return topView(data);
              case 'percentiles':
                return percentilesView(data);
            }
          }}
        </ReadState>
      </div>
    </div>
  );

  function listView(data: DbmSampleExplorer, truncated: boolean) {
    const columns: DataTableColumn<DbmSample>[] = [
      {
        id: 'ts',
        header: t('dbm:samples.time'),
        value: (s) => s.ts,
        kind: 'datetime',
        sortable: false,
        render: (s) => (
          <Link to={sampleHref(s)} data-testid="dbm-explorer-sample">
            {format.dateTime(s.ts)}
          </Link>
        ),
      },
      {
        id: 'session',
        header: t('dbm:activity.session'),
        value: (s) => s.session_id,
        sortable: false,
        width: 90,
        render: (s) => <SafeText value={s.session_id} mono />,
      },
      {
        id: 'state',
        header: t('dbm:activity.state'),
        value: (s) => s.state,
        sortable: false,
        width: 120,
        render: (s) => t(`dbm:sessionState.${parseSessionState(s.state)}`),
      },
      {
        id: 'wait',
        header: t('dbm:activity.wait'),
        value: (s) => textOrNull(s.wait_event) ?? s.wait_group,
        sortable: false,
        width: 150,
        render: (s) => {
          const g = sessionWaitGroup(s.wait_group) ?? (s.state === 'active' ? 'cpu' : null);
          const event = textOrNull(s.wait_event);
          return (
            <span className="dbm-legend-item" data-group={g ?? undefined}>
              {g !== null && <span className={`dbm-swatch dbm-wait-bg--${g}`} aria-hidden="true" />}
              {event !== null ? (
                <SafeText value={event} mono />
              ) : g === null ? (
                '—'
              ) : (
                t(`dbm:waitGroup.${g}`)
              )}
            </span>
          );
        },
      },
      {
        id: 'elapsed',
        header: t('dbm:activity.duration'),
        value: (s) => s.statement_elapsed_ms,
        sortable: false,
        kind: 'ms',
        align: 'end',
      },
      {
        id: 'user',
        header: t('dbm:activity.user'),
        value: (s) => s.user,
        sortable: false,
        width: 100,
        render: (s) => {
          const v = textOrNull(s.user);
          return v === null ? '—' : <SafeText value={v} />;
        },
      },
      {
        id: 'database',
        header: t('dbm:queries.database'),
        value: (s) => s.database,
        sortable: false,
        width: 100,
        render: (s) => {
          const v = textOrNull(s.database);
          return v === null ? '—' : <SafeText value={v} />;
        },
      },
      {
        id: 'client',
        header: t('dbm:explorer.dim.client'),
        value: (s) => s.client_addr,
        sortable: false,
        width: 110,
        render: (s) => {
          const v = textOrNull(s.client_addr);
          return v === null ? '—' : <SafeText value={v} mono />;
        },
      },
      {
        id: 'statement',
        header: t('dbm:activity.statement'),
        value: (s) => s.text,
        sortable: false,
        grow: 2,
        minWidth: COLUMN_WIDTH.text,
        render: (s) => {
          const text = textOrNull(s.text);
          if (text === null) {
            return '—';
          }
          return s.signature === null ? (
            <SafeText value={text} mono maxLines={1} />
          ) : (
            <Link to={queryHref(s.signature)} className="dbm-sql-cell">
              <SafeText value={text} mono maxLines={1} />
            </Link>
          );
        },
      },
    ];
    return (
      <div className="dbm-panel">
        <div className="dbm-toolbar">
          <Segmented
            ariaLabel={t('dbm:explorer.sort')}
            value={sort}
            options={[
              { value: 'ts', label: t('dbm:explorer.newest') },
              { value: 'elapsed', label: t('dbm:explorer.longest') },
            ]}
            onChange={setSort}
            dense
            data-testid="dbm-explorer-sort"
          />
          {truncated && (
            <span className="dbm-muted" data-testid="dbm-explorer-truncated">
              {t('dbm:explorer.firstN', { count: data.samples.length, total: data.total })}
            </span>
          )}
        </div>
        <div data-testid="dbm-explorer-list">
          <DataTable
            tableId="dbm-explorer-samples"
            caption={t('dbm:explorer.title')}
            columns={columns}
            rows={data.samples}
            rowKey={(s) => `${s.session_id}-${String(s.ts)}`}
            empty={{ title: t('dbm:explorer.none'), compact: true }}
          />
        </div>
      </div>
    );
  }

  function topView(data: DbmSampleExplorer) {
    const answer = data.top;
    return (
      <div className="dbm-panel" data-testid="dbm-explorer-top">
        <div className="dbm-toolbar">
          <Select
            ariaLabel={t('dbm:explorer.topOf')}
            value={top}
            options={DBM_SAMPLE_DIMENSIONS.map((d) => ({ value: d, label: dimLabel(d) }))}
            onChange={onTop}
            dense
            data-testid="dbm-explorer-top-dimension"
          />
          <Segmented
            ariaLabel={t('dbm:explorer.topBy')}
            value={by}
            options={[
              { value: 'count', label: t('dbm:explorer.by.count') },
              { value: 'avg_elapsed', label: t('dbm:explorer.by.avg_elapsed') },
              { value: 'max_elapsed', label: t('dbm:explorer.by.max_elapsed') },
            ]}
            onChange={onBy}
            dense
            data-testid="dbm-explorer-top-by"
          />
        </div>
        {answer === null || answer.values.length === 0 ? (
          <p className="dbm-muted" data-testid="dbm-explorer-top-none">
            {t('dbm:explorer.none')}
          </p>
        ) : (
          <table className="db-tags" data-testid="dbm-explorer-top-table">
            <caption className="visually-hidden">
              {t('dbm:explorer.topCaption', { dimension: dimLabel(answer.dimension) })}
            </caption>
            <thead>
              <tr>
                <th scope="col">{dimLabel(answer.dimension)}</th>
                <th scope="col">{t('dbm:explorer.count')}</th>
                <th scope="col">{t('dbm:explorer.share')}</th>
                <th scope="col">{t('dbm:explorer.avg')}</th>
                <th scope="col">{t('dbm:explorer.p90')}</th>
                <th scope="col">{t('dbm:explorer.max')}</th>
              </tr>
            </thead>
            <tbody>
              {answer.values.map((v) => (
                <tr key={v.value} data-testid="dbm-explorer-top-row">
                  <td>
                    <button
                      type="button"
                      className="dbm-text-button"
                      onClick={() => {
                        onFilter(answer.dimension, v.value);
                      }}
                      data-testid="dbm-explorer-top-value"
                    >
                      {valueLabel(answer.dimension, v)}
                    </button>
                  </td>
                  <td className="dbm-num">{format.number(v.count)}</td>
                  <td className="dbm-num">{`${format.number(v.share * 100, 1)}%`}</td>
                  <td className="dbm-num">
                    {v.avg_elapsed_ms === null ? '—' : format.duration(v.avg_elapsed_ms)}
                  </td>
                  <td className="dbm-num">
                    {v.p90_elapsed_ms === null ? '—' : format.duration(v.p90_elapsed_ms)}
                  </td>
                  <td className="dbm-num">
                    {v.max_elapsed_ms === null ? '—' : format.duration(v.max_elapsed_ms)}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        )}
      </div>
    );
  }

  function percentilesView(data: DbmSampleExplorer) {
    const e = data.elapsed;
    const ms = (v: number | null): string => (v === null ? '—' : format.duration(v));
    return (
      <div className="dbm-panel" data-testid="dbm-explorer-percentiles">
        <p className="dbm-muted">
          {t('dbm:explorer.elapsedOf', { count: e.count, total: data.total })}
        </p>
        <div className="dbm-pcts">
          <Kpi label={t('dbm:explorer.p50')} value={ms(e.p50)} data-testid="dbm-explorer-p50" />
          <Kpi label={t('dbm:explorer.p75')} value={ms(e.p75)} data-testid="dbm-explorer-p75" />
          <Kpi label={t('dbm:explorer.p90')} value={ms(e.p90)} data-testid="dbm-explorer-p90" />
          <Kpi label={t('dbm:explorer.p99')} value={ms(e.p99)} data-testid="dbm-explorer-p99" />
          <Kpi label={t('dbm:explorer.max')} value={ms(e.max)} data-testid="dbm-explorer-max" />
          <Kpi label={t('dbm:explorer.avg')} value={ms(e.avg)} data-testid="dbm-explorer-avg" />
        </div>
      </div>
    );
  }
}

/** The sample count per step, stacked by wait group; a step without samples is an empty slot. */
export function SampleSeriesChart({ data }: { readonly data: DbmSampleExplorer }) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  const id = useId();
  const { buckets, counts, by_wait_group: groups } = data.series;
  const n = Math.max(1, buckets.length);
  const peak = counts.reduce((m, c) => Math.max(m, c), 0);
  const top = Math.max(1, peak);
  const name = (g: (typeof SERIES_GROUPS)[number]): string =>
    g === 'none' ? t('dbm:explorer.noWait') : t(`dbm:waitGroup.${g}`);
  const totals = SERIES_GROUPS.map((g) => ({
    group: g,
    total: (groups[g] ?? []).reduce((a, b) => a + b, 0),
  })).filter((x) => x.total > 0);
  const first = buckets[0];
  const last = buckets[buckets.length - 1];
  return (
    <div className="dbm-panel" data-testid="dbm-explorer-series">
      <svg
        className="dbm-series"
        viewBox={`0 0 ${String(n)} 100`}
        preserveAspectRatio="none"
        width="100%"
        height={140}
        role="img"
        aria-labelledby={`${id}-title`}
      >
        <title id={`${id}-title`}>
          {t('dbm:explorer.seriesSummary', {
            buckets: buckets.length,
            peak,
            total: counts.reduce((a, b) => a + b, 0),
          })}
        </title>
        {buckets.map((ts, i) => {
          let y = 100;
          return (
            <g key={ts} data-testid="dbm-series-column" data-count={counts[i] ?? 0}>
              {SERIES_GROUPS.map((g) => {
                const v = groups[g]?.[i] ?? 0;
                if (v <= 0) {
                  return null;
                }
                const h = (v / top) * 100;
                y -= h;
                return (
                  <rect
                    key={g}
                    className={`dbm-wait--${g}`}
                    x={i + 0.1}
                    y={y}
                    width={0.8}
                    height={h}
                  />
                );
              })}
            </g>
          );
        })}
      </svg>
      <div className="dbm-toolbar dbm-muted">
        <span>{first === undefined ? '—' : format.dateTime(first)}</span>
        <span className="dbm-toolbar__spacer" />
        <span>
          {t('dbm:explorer.peak', {
            count: peak,
            step: format.duration(data.series.step_seconds * 1000),
          })}
        </span>
        <span className="dbm-toolbar__spacer" />
        <span>{last === undefined ? '—' : format.dateTime(last)}</span>
      </div>
      <ul className="dbm-series-legend" aria-label={t('dbm:explorer.legend')}>
        {totals.map(({ group, total }) => (
          <li
            key={group}
            className="dbm-legend-item"
            data-testid="dbm-series-legend"
            data-group={group}
          >
            <span className={`dbm-swatch dbm-wait-bg--${group}`} aria-hidden="true" />
            {name(group)} {format.number(total)}
          </li>
        ))}
      </ul>
    </div>
  );
}
