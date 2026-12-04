// SPDX-License-Identifier: Apache-2.0
//
// Columns and filter fields of the external calls list (docs/15 §9.7, 05 §2.5-1/-4, docs/14 §4.8
// ExternalStats): the host (collected text, `scheme://host:port`), the path pattern (not stored:
// the statistics key is the host only, always null and shown as the dash, ADR-0010 C-178 (3),
// C-223 (5)), counts
// (calls, errors, timeouts, connection failures), the bucket-estimated percentiles with the
// estimated badge (C-14), total, average and max time, with the change of count and p95 (relative)
// and of the error rate (percentage points, on the errors column). Value include/exclude:
// `f.host=<host key>` (client side: the API has no host parameter, WO-36 plan PM question 2).
import type { TFunction } from 'i18next';

import { isSortField, type ExternalStats } from '../../../api/stats';
import type { DataTableColumn } from '../../../components/DataTable';
import { SafeLink } from '../../../components/SafeLink';
import { countSample } from '../common/cells';
import { numberColumn } from '../common/columns';
import type { FilterAccessors } from '../common/model';
import { renderHostName } from '../common/names';

/** The counts of both ranges behind a row's changes (few → the change is shown muted). */
function rowSample(row: ExternalStats) {
  return countSample(row.count, row.delta?.count);
}

type NumberField =
  | 'count'
  | 'errors'
  | 'timeouts'
  | 'connect_failures'
  | 'sum_ms'
  | 'avg_ms'
  | 'max_ms'
  | 'p50_ms'
  | 'p95_ms'
  | 'p99_ms';

const NUMBER_FIELDS: readonly NumberField[] = [
  'count',
  'errors',
  'timeouts',
  'connect_failures',
  'sum_ms',
  'avg_ms',
  'max_ms',
  'p50_ms',
  'p95_ms',
  'p99_ms',
];

/** Row key of the external list: the host key (the WO-36 data-testid contract). */
export function externalRowKey(row: ExternalStats): string {
  return row.host_id;
}

/** Filter fields of the external list (all applied to the received rows). */
export const EXTERNAL_ACCESSORS: FilterAccessors<ExternalStats> = {
  host: { key: (row) => row.host_id, text: (row) => row.host },
  path_pattern: { text: (row) => row.path_pattern },
  ...Object.fromEntries(
    NUMBER_FIELDS.map((field) => [field, { number: (row: ExternalStats) => row[field] }]),
  ),
};

export interface ExternalColumnsOptions {
  /** Detail link of a row. */
  readonly href: (row: ExternalStats) => string;
  readonly onNavigate: (path: string) => void;
  /** Some row's percentiles are bucket estimates (C-14). */
  readonly estimated: boolean;
  /** Total time of the listed rows (the share bar of the total-time column). */
  readonly totalMs?: number;
  readonly shareText?: (share: number) => string;
  /**
   * The window is narrower than WIDE_SCREEN (1366): the host and the total time take their
   * narrow widths, so the eight columns 05 §2.5-4 names fit without a sideways scroll (round 4
   * review: the default sort column was off screen).
   */
  readonly narrow?: boolean;
}

/** Host column width: wide, and narrow (the scheme then leaves the cell, the port stays). */
const HOST_WIDTH = { wide: 260, narrow: 232 } as const;
/** Total time column width: with a long share bar, and the header's own width (short bar). */
const SUM_WIDTH = { wide: 168, narrow: 116 } as const;

/**
 * Columns hidden by default on narrow screens (StatsListShell narrowHidden): at 1366 the host,
 * count, errors, timeouts, connection failures, p50, p95 and total time fill the width (05 §2.5-4
 * names them for this list, p50 included); average and max come back from 1600px or the Columns
 * menu. The host and the total time narrow instead (ExternalColumnsOptions.narrow).
 */
export const EXTERNAL_NARROW_HIDDEN: readonly string[] = ['avg_ms', 'max_ms'];

/** The columns of the external calls list. */
export function externalColumns(
  t: TFunction<['common', 'stats']>,
  { href, onNavigate, estimated, totalMs = 0, shareText, narrow = false }: ExternalColumnsOptions,
): DataTableColumn<ExternalStats>[] {
  const sortable = (field: string): boolean => isSortField('external', field);
  return [
    {
      // The host first: the scheme is a muted prefix, so a narrow column cuts the scheme's
      // neighbour last, not the host (round 3 review P1 2).
      id: 'host',
      header: t('stats:columns.host'),
      value: (row) => row.host,
      mono: true,
      filterable: true,
      filterField: 'host',
      filterValue: (row) => row.host_id,
      filter: { type: 'text' },
      sortable: false,
      hideable: false,
      width: narrow ? HOST_WIDTH.narrow : HOST_WIDTH.wide,
      grow: 2,
      render: (row) =>
        renderHostName(row.host, {
          link: (name) => (
            <SafeLink href={href(row)} onNavigate={onNavigate}>
              {name}
            </SafeLink>
          ),
        }),
    },
    {
      id: 'path_pattern',
      header: t('stats:columns.path_pattern'),
      // Always null, not stored (host key only, C-178 (3), C-223 (5)): the missing dash, hidden by
      // default (a column of dashes says nothing).
      value: (row) => row.path_pattern,
      mono: true,
      sortable: false,
      width: 160,
      defaultHidden: true,
    },
    numberColumn({
      id: 'count',
      header: t('stats:columns.countCalls'),
      unit: 'count',
      value: (row) => row.count,
      sortable: sortable('count'),
      delta: {
        value: (row) => row.delta?.count,
        mode: 'relative',
        goodWhen: 'neutral',
        sample: rowSample,
      },
    }),
    numberColumn({
      id: 'errors',
      header: t('stats:columns.errors'),
      unit: 'count',
      value: (row) => row.errors,
      sortable: sortable('errors'),
      // A count without the error-rate change in points next to it (two quantities in one cell
      // read as one); the headline says the rate and its change.
    }),
    numberColumn({
      id: 'timeouts',
      header: t('stats:columns.timeouts'),
      unit: 'count',
      value: (row) => row.timeouts,
      sortable: sortable('timeouts'),
    }),
    numberColumn({
      id: 'connect_failures',
      // "Conn. failures": the full words took 176 px of the 1366 width (round 4 review).
      header: t('stats:columns.connect_failuresShort'),
      unit: 'count',
      value: (row) => row.connect_failures,
      sortable: sortable('connect_failures'),
    }),
    numberColumn({
      id: 'p50_ms',
      header: t('stats:columns.p50_ms'),
      unit: 'ms',
      value: (row) => row.p50_ms,
      sortable: sortable('p50_ms'),
      estimated,
    }),
    numberColumn({
      id: 'p95_ms',
      header: t('stats:columns.p95_ms'),
      unit: 'ms',
      value: (row) => row.p95_ms,
      sortable: sortable('p95_ms'),
      estimated,
      delta: {
        value: (row) => row.delta?.p95_ms,
        mode: 'relative',
        goodWhen: 'down',
        sample: rowSample,
      },
    }),
    numberColumn({
      id: 'p99_ms',
      header: t('stats:columns.p99_ms'),
      unit: 'ms',
      value: (row) => row.p99_ms,
      sortable: sortable('p99_ms'),
      estimated,
      defaultHidden: true,
    }),
    numberColumn({
      id: 'sum_ms',
      header: t('stats:columns.sum_ms'),
      unit: 'ms',
      value: (row) => row.sum_ms,
      sortable: sortable('sum_ms'),
      width: narrow ? SUM_WIDTH.narrow : SUM_WIDTH.wide,
      share: (row) => (totalMs > 0 ? row.sum_ms / totalMs : null),
      shareText,
    }),
    numberColumn({
      id: 'avg_ms',
      header: t('stats:columns.avg_ms'),
      unit: 'ms',
      value: (row) => row.avg_ms,
      sortable: sortable('avg_ms'),
    }),
    numberColumn({
      id: 'max_ms',
      header: t('stats:columns.max_ms'),
      unit: 'ms',
      value: (row) => row.max_ms,
      sortable: sortable('max_ms'),
    }),
  ];
}
