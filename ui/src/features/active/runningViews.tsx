// SPDX-License-Identifier: Apache-2.0
//
// "What is stuck right now" views of the active transactions screen (docs/15 §9.6 "실행 중 상세",
// JENNIFER P0 (5), ADR-0011 C-319): a segment `All | Running SQL | Running external calls` (URL
// `view=all|sql|http`). Running SQL lists the SQL, fetch and connection-wait rows with the step
// time (coloured like the elapsed time), the stage (executing, reading N rows, waiting for a
// connection), the statement, the database, the request's time and its SQL count so far (an "N+1
// suspected" badge from 20 on); running external calls list the HTTP rows with the host and
// "METHOD /path". Both offer a grouping by statement or host (count and longest, the rule of the
// statistics screen's "running now" card). Bind values are never part of a row: only the
// single-transaction detail carries them. Every collected string renders through SafeText.
import type { TFunction } from 'i18next';

import type { ActiveInstance, ActiveItem } from '../../api/active';
import type { Untrusted } from '../../api/untrusted';
import type { DataTableColumn } from '../../components/DataTable';
import { InstanceName } from '../../components/InstanceName';
import { SafeText } from '../../components/SafeText';
import type { Formatter } from '../../i18n/format';

import { instanceName, StateCell } from './columns';
import { activeState } from './labels';
import { bandOf, type Thresholds } from './model';

/** The views of the segment (URL `view`). */
export const ACTIVE_VIEWS = ['all', 'sql', 'http'] as const;
export type ActiveView = (typeof ACTIVE_VIEWS)[number];

/** SQL statements a request ran so far from which "N+1 suspected" shows (docs/15 §9.6). */
export const N_PLUS_ONE_SQL_COUNT = 20;

/** The rows a view shows: SQL, fetch and connection wait; HTTP; or every row. */
export function viewItems(items: readonly ActiveItem[], view: ActiveView): readonly ActiveItem[] {
  if (view === 'all') {
    return items;
  }
  return items.filter((item) => {
    const state = activeState(item.state);
    return view === 'sql'
      ? state === 'SQL' || state === 'FETCH' || state === 'DBC'
      : state === 'HTTP';
  });
}

/** Whether no row of the view carries the step detail (an agent before C-319). */
export function lacksStepDetail(items: readonly ActiveItem[]): boolean {
  return items.length > 0 && items.every((item) => item.step_elapsed_ms == null);
}

/** One group of the grouping toggle: a statement or a host. */
export interface RunningGroup {
  readonly key: string;
  readonly label: Untrusted | null;
  readonly count: number;
  /** The longest step time of the group (else the longest request time). */
  readonly longestMs: number;
  readonly instances: readonly number[];
}

/** The rows grouped by statement (SQL view) or host (HTTP view), most rows first. */
export function groupRunning(items: readonly ActiveItem[], view: 'sql' | 'http'): RunningGroup[] {
  const groups = new Map<string, { label: Untrusted | null; rows: ActiveItem[] }>();
  for (const item of items) {
    const label = view === 'sql' ? item.state_detail : (item.step_target ?? item.state_detail);
    const key = label ?? '';
    const entry = groups.get(key);
    if (entry === undefined) {
      groups.set(key, { label, rows: [item] });
    } else {
      entry.rows.push(item);
    }
  }
  return [...groups.entries()]
    .map(([key, { label, rows }]) => ({
      key,
      label,
      count: rows.length,
      longestMs: Math.max(...rows.map((row) => row.step_elapsed_ms ?? row.elapsed_ms)),
      instances: [...new Set(rows.map((row) => row.instance_id))].sort((a, b) => a - b),
    }))
    .sort((a, b) => b.count - a.count || b.longestMs - a.longestMs);
}

export interface RunningColumnContext {
  readonly t: TFunction<['common', 'active']>;
  readonly format: Formatter;
  readonly thresholds: Thresholds;
  readonly instances: ReadonlyMap<number, ActiveInstance>;
}

function cellId(name: string, item: ActiveItem): string {
  return `active-cell-${name}-${item.tx_id}`;
}

/** The step time, coloured with the elapsed bands; a dash when the agent does not send it. */
function StepElapsed({
  item,
  context,
}: {
  readonly item: ActiveItem;
  readonly context: RunningColumnContext;
}) {
  const ms = item.step_elapsed_ms;
  if (ms == null) {
    return <SafeText value={null} data-testid={cellId('step-elapsed', item)} />;
  }
  const band = bandOf(ms, context.thresholds);
  return (
    <span
      className={`active-elapsed active-elapsed--band-${String(band)}`}
      data-band={band}
      data-value={ms}
      data-testid={cellId('step-elapsed', item)}
    >
      <span className="active-elapsed__swatch" aria-hidden="true" />
      {context.format.duration(ms)}
    </span>
  );
}

/** The stage of an SQL row: executing, reading N rows, waiting for a connection. */
function Stage({ item, t }: { readonly item: ActiveItem; readonly t: RunningColumnContext['t'] }) {
  const state = activeState(item.state);
  let text: string;
  if (state === 'FETCH') {
    text = t('active:running.stage.fetch', { count: item.step_rows ?? 0 });
  } else if (state === 'DBC') {
    text = t('active:running.stage.wait');
  } else {
    text = t('active:running.stage.exec');
  }
  return (
    <span data-stage={state ?? 'UNKNOWN'} data-testid={cellId('stage', item)}>
      {text}
    </span>
  );
}

function instanceColumn(context: RunningColumnContext): DataTableColumn<ActiveItem> {
  const { t, instances } = context;
  return {
    id: 'instance',
    header: t('active:table.instance'),
    value: (item) => instanceName(instances, item.instance_id) ?? `#${String(item.instance_id)}`,
    width: 120,
    render: (item) => {
      const name = instanceName(instances, item.instance_id);
      return name === null ? (
        <span data-testid={cellId('instance', item)}>
          {t('active:bars.unnamed', { id: item.instance_id })}
        </span>
      ) : (
        <InstanceName name={name} data-testid={cellId('instance', item)} />
      );
    },
  };
}

function common(context: RunningColumnContext) {
  const { t, format } = context;
  const stepElapsed: DataTableColumn<ActiveItem> = {
    id: 'step_elapsed_ms',
    header: t('active:running.stepElapsed'),
    value: (item) => item.step_elapsed_ms ?? null,
    kind: 'ms',
    width: 90,
    render: (item) => <StepElapsed item={item} context={context} />,
  };
  const txElapsed: DataTableColumn<ActiveItem> = {
    id: 'elapsed_ms',
    header: t('active:running.txElapsed'),
    value: (item) => item.elapsed_ms,
    kind: 'ms',
    width: 90,
    render: (item) => (
      <span data-value={item.elapsed_ms} data-testid={cellId('elapsed', item)}>
        {format.duration(item.elapsed_ms)}
      </span>
    ),
  };
  const service: DataTableColumn<ActiveItem> = {
    id: 'service',
    header: t('active:table.service'),
    value: (item) => item.service,
    width: 150,
    grow: 1,
    render: (item) => <SafeText value={item.service} data-testid={cellId('service', item)} />,
  };
  return { stepElapsed, txElapsed, service };
}

/** Columns of the running SQL view (docs/15 §9.6). */
export function sqlColumns(context: RunningColumnContext): DataTableColumn<ActiveItem>[] {
  const { t } = context;
  const { stepElapsed, txElapsed, service } = common(context);
  return [
    stepElapsed,
    {
      id: 'stage',
      header: t('active:running.stage.header'),
      value: (item) => item.state,
      width: 130,
      render: (item) => <Stage item={item} t={t} />,
    },
    {
      id: 'statement',
      header: t('active:running.statement'),
      value: (item) => item.state_detail,
      width: 240,
      grow: 2,
      render: (item) => (
        <SafeText
          value={activeState(item.state) === 'DBC' ? null : item.state_detail}
          mono
          className="active-running__statement"
          data-testid={cellId('statement', item)}
        />
      ),
    },
    {
      id: 'step_target',
      header: t('active:running.database'),
      value: (item) => item.step_target ?? null,
      width: 130,
      render: (item) => (
        <SafeText
          value={item.step_target ?? (activeState(item.state) === 'DBC' ? item.state_detail : null)}
          data-testid={cellId('target', item)}
        />
      ),
    },
    txElapsed,
    {
      id: 'sql_count',
      header: t('active:running.sqlCount'),
      value: (item) => item.sql_count ?? null,
      kind: 'count',
      width: 110,
      render: (item) => {
        const count = item.sql_count ?? null;
        if (count === null) {
          return <SafeText value={null} data-testid={cellId('sql-count', item)} />;
        }
        return (
          <span data-value={count} data-testid={cellId('sql-count', item)}>
            {context.format.number(count)}
            {count >= N_PLUS_ONE_SQL_COUNT ? (
              <span
                className="active-running__badge"
                title={t('active:running.nPlusOneTitle', { count })}
                data-testid={`active-nplus1-${item.tx_id}`}
              >
                {t('active:running.nPlusOne')}
              </span>
            ) : null}
          </span>
        );
      },
    },
    service,
    instanceColumn(context),
  ];
}

/** Columns of the running external calls view (docs/15 §9.6). */
export function httpColumns(context: RunningColumnContext): DataTableColumn<ActiveItem>[] {
  const { t } = context;
  const { stepElapsed, txElapsed, service } = common(context);
  return [
    stepElapsed,
    {
      id: 'host',
      header: t('active:running.host'),
      value: (item) => item.step_target ?? item.state_detail,
      width: 180,
      render: (item) => (
        <SafeText
          value={item.step_target ?? item.state_detail}
          data-testid={cellId('host', item)}
        />
      ),
    },
    {
      id: 'http_detail',
      header: t('active:running.call'),
      value: (item) => item.http_detail ?? null,
      width: 240,
      grow: 2,
      render: (item) => (
        <SafeText
          value={item.http_detail ?? null}
          mono
          className="active-running__statement"
          data-testid={cellId('call', item)}
        />
      ),
    },
    txElapsed,
    service,
    instanceColumn(context),
  ];
}

/** The state column of the "all" view stays the screen's own ({@link StateCell}). */
export { StateCell };
