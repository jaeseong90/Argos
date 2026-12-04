// SPDX-License-Identifier: Apache-2.0
//
// The "GC events" table of the instance metrics tab (F-A38, ADR-0010 C-282 (1), docs/15 §9.8): one
// row per garbage collection of the range (newest first, at most 500 per call): start, collector,
// cause, pause or cycle duration, bytes reclaimed and heap after. A stop-the-world pause of 1 s or
// more is highlighted (row `data-long-pause`, a "Long pause" badge); the switch "Long pauses only"
// asks the server for events of 1 s or more. The summary line holds the totals of the whole
// range. Collector, cause and pool names come from the agent: SafeText only, never a title.
import { useId, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';

import { errorInfo } from '../../../api/errors';
import { isLongPause, LONG_PAUSE_MS, type GcEvent, type GcEvents } from '../../../api/postmortem';
import type { ChartMarker } from '../../../charts/chartModel';
import { DataTable, type DataTableColumn } from '../../../components/DataTable';
import { ErrorState, type ApiErrorInfo } from '../../../components/ErrorState';
import { LoadingState } from '../../../components/LoadingState';
import { SafeText } from '../../../components/SafeText';
import { Switch } from '../../../components/Switch';
import { useFormat } from '../../../i18n/format';

/** GC markers drawn on a chart at most (the longest and the major ones). */
export const MAX_GC_MARKERS = 200;

/**
 * Chart markers of the GC events (ADR-0010 C-282 (1)): major collections and pauses of 1 s or
 * more only, a long pause in the critical colour; at most {@link MAX_GC_MARKERS}, the longest
 * first.
 */
export function gcEventMarkers(events: readonly GcEvent[] | null | undefined): ChartMarker[] {
  const chosen = (events ?? [])
    .filter((event) => event.major || isLongPause(event))
    .slice()
    .sort((a, b) => b.duration_ms - a.duration_ms)
    .slice(0, MAX_GC_MARKERS);
  const markers: ChartMarker[] = [];
  for (const event of chosen) {
    const ts = Date.parse(event.ts);
    if (!Number.isFinite(ts)) {
      continue;
    }
    markers.push({
      id: `gc-${event.collector}-${String(event.gc_id)}-${String(ts)}`,
      ts,
      type: 'gc',
      title: `${event.collector} · ${event.cause}`,
      severity: isLongPause(event) ? 'critical' : null,
    });
  }
  return markers.sort((a, b) => a.ts - b.ts);
}

export interface GcEventsPanelProps {
  readonly answer: GcEvents | null;
  readonly truncated: boolean;
  readonly error: ApiErrorInfo | null;
  readonly onRetry: () => void;
  /** Long pauses only (min_ms = 1,000). */
  readonly longOnly: boolean;
  readonly onLongOnlyChange: (value: boolean) => void;
}

export function GcEventsPanel({
  answer,
  truncated,
  error,
  onRetry,
  longOnly,
  onLongOnlyChange,
}: GcEventsPanelProps) {
  const { t } = useTranslation(['common', 'instance']);
  const format = useFormat();
  const titleId = useId();

  const columns: DataTableColumn<GcEvent>[] = [
    {
      id: 'ts',
      header: t('instance:gcEvents.column.ts'),
      value: (row) => row.ts,
      kind: 'datetime',
    },
    {
      id: 'collector',
      header: t('instance:gcEvents.column.collector'),
      value: (row) => row.collector,
      grow: 1,
      render: (row) => <SafeText value={row.collector} showTitle={false} />,
    },
    {
      id: 'cause',
      header: t('instance:gcEvents.column.cause'),
      value: (row) => row.cause,
      grow: 1,
      render: (row) => <SafeText value={row.cause} showTitle={false} />,
    },
    {
      id: 'duration',
      header: t('instance:gcEvents.column.duration'),
      value: (row) => row.duration_ms,
      kind: 'ms',
      width: 150,
      render: (row): ReactNode => (
        <span className="gc-events__duration">
          <span>{format.duration(row.duration_ms)}</span>{' '}
          <span className="gc-events__kind">
            {row.pause ? t('instance:gcEvents.pause') : t('instance:gcEvents.cycle')}
          </span>
          {isLongPause(row) ? (
            <span className="gc-events__badge" data-testid="gc-event-long-pause">
              {t('instance:gcEvents.longPause')}
            </span>
          ) : null}
        </span>
      ),
    },
    {
      id: 'reclaimed',
      header: t('instance:gcEvents.column.reclaimed'),
      value: (row) => row.reclaimed_bytes,
      kind: 'bytes',
      width: 110,
    },
    {
      id: 'heap_after',
      header: t('instance:gcEvents.column.heapAfter'),
      value: (row) => row.heap_after_bytes,
      kind: 'bytes',
      width: 110,
    },
  ];

  const summary = answer?.summary;
  return (
    <section
      className="instance-metrics__panel gc-events"
      aria-labelledby={titleId}
      data-testid="gc-events"
      data-state={error !== null ? 'error' : answer === null ? 'loading' : 'ready'}
    >
      <div className="gc-events__header">
        <h2 id={titleId} className="instance-metrics__title">
          {t('instance:gcEvents.title')}
        </h2>
        <Switch
          checked={longOnly}
          onChange={onLongOnlyChange}
          label={t('instance:gcEvents.longOnly', { ms: format.number(LONG_PAUSE_MS) })}
          data-testid="gc-events-long-only"
        />
      </div>
      {summary === undefined ? null : (
        <p className="instance-metrics__note" data-testid="gc-events-summary">
          {t('instance:gcEvents.summary', {
            events: format.number(summary.events),
            longPauses: format.number(summary.long_pauses),
            maxPause: format.duration(summary.max_pause_ms),
            pause: format.duration(summary.pause_ms),
            reclaimed: format.bytes(summary.reclaimed_bytes),
          })}
        </p>
      )}
      {error !== null && answer === null ? (
        <ErrorState compact error={error} onRetry={onRetry} data-testid="gc-events-error" />
      ) : answer === null ? (
        <LoadingState variant="table" data-testid="gc-events-loading" />
      ) : null}
      {answer === null ? null : (
        <DataTable<GcEvent>
          tableId="instance-gc-events"
          caption={t('instance:gcEvents.caption')}
          columns={columns}
          rows={answer.events}
          rowKey={(row) => `${row.collector}-${String(row.gc_id)}-${row.ts}`}
          dataComplete
          density="dense"
          maxHeight={420}
          truncated={truncated}
          empty={{
            title: t('instance:gcEvents.empty'),
            description: t('instance:gcEvents.emptyHint'),
          }}
          rowAttributes={(row) => ({
            'data-testid': 'gc-event-row',
            'data-long-pause': isLongPause(row) ? 'true' : undefined,
          })}
        />
      )}
    </section>
  );
}

/** The error of a GC events query as the panel shows it. */
export function gcEventsError(error: unknown): ApiErrorInfo | null {
  return error === null || error === undefined ? null : errorInfo(error);
}
