// SPDX-License-Identifier: Apache-2.0
//
// Related transactions of a statistics detail (docs/15 §9.7, 05 §2.5-3/-4/-5): the server's sample
// of transactions in the raw window (`related_tx`, `recent_tx`), newest first. Each row opens the
// transaction detail with its start as the `ts` hint (C-50, ADR-0010 C-206 (1)). SQL and external
// details say "profiled transactions only" (`stats-related-note`, the card's one muted line): the
// server finds them through profile data, not through every transaction.
import { useMemo, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router';

import type { RelatedTransaction } from '../../../api/stats';
import { untrusted, type Untrusted } from '../../../api/untrusted';
import { Card } from '../../../components/Card';
import { COLUMN_WIDTH, DataTable, type DataTableColumn } from '../../../components/DataTable';
import { formatRowTime } from '../../explore/model/rowTime';

import { linkColumn, numberColumn } from './columns';
import { transactionHref } from './links';

export interface RelatedTxListProps {
  readonly appId: number;
  /** DataTable id (`stats-related-tx`, `stats-recent-tx`). */
  readonly tableId: string;
  readonly title: string;
  readonly rows: readonly RelatedTransaction[];
  /** Shows the "profiled transactions only" note. */
  readonly profiledOnly: boolean;
  readonly emptyText: string;
  /** Instance names by id (the instance column falls back to the id). */
  readonly instanceNames?: ReadonlyMap<number, Untrusted>;
  /** Controls at the right of the card header ("Show all transactions in XLog"). */
  readonly actions?: ReactNode;
}

export function RelatedTxList({
  appId,
  tableId,
  title,
  rows,
  profiledOnly,
  emptyText,
  instanceNames,
  actions,
}: RelatedTxListProps) {
  const { t, i18n } = useTranslation(['common', 'stats']);
  const locale = i18n.resolvedLanguage ?? 'en';
  const navigate = useNavigate();
  // Four columns, all shown: no column chooser above a ten-row sample.
  const columns = useMemo<
    DataTableColumn<RelatedTransaction>[]
  >((): DataTableColumn<RelatedTransaction>[] => {
    const all: DataTableColumn<RelatedTransaction>[] = [
      linkColumn({
        id: 'ts',
        header: t('stats:related.ts'),
        value: (row) => {
          const ms = Date.parse(row.ts);
          // The explorer's list format ("Dec 3 10:32:01"): one date-time form for transaction lists.
          return Number.isFinite(ms) ? formatRowTime(ms, locale) : row.ts;
        },
        href: (row) => transactionHref(appId, row.tx_id, row.ts),
        onNavigate: (path) => {
          void navigate(path);
        },
        hideable: false,
        // Local times: the header names the zone ("Time UTC+9", audit X-06).
        timeZone: true,
        width: COLUMN_WIDTH.datetime,
      }),
      {
        id: 'service',
        header: t('stats:columns.service'),
        value: (row) => row.service,
        mono: true,
        width: 160,
        grow: 2,
      },
      numberColumn({
        id: 'elapsed_ms',
        header: t('stats:related.elapsed'),
        unit: 'ms',
        value: (row) => row.elapsed_ms,
        sortable: true,
        rangeFilter: false,
      }),
      {
        id: 'instance_id',
        header: t('stats:related.instance'),
        value: (row) => instanceNames?.get(row.instance_id) ?? untrusted(String(row.instance_id)),
        width: 140,
        grow: 1,
      },
    ];
    return all.map((column) => ({ ...column, hideable: false }));
  }, [appId, locale, t, navigate, instanceNames]);
  return (
    <Card
      title={title}
      description={
        profiledOnly ? (
          <span data-testid="stats-related-note">{t('stats:related.profiledOnly')}</span>
        ) : undefined
      }
      actions={actions}
      flush
      className="stats-detail-card"
      data-testid={`${tableId}-section`}
    >
      <DataTable
        tableId={tableId}
        caption={title}
        columns={columns}
        rows={rows}
        rowKey={(row) => row.tx_id}
        dataComplete
        density="dense"
        showRowCount={false}
        onRowOpen={(row) => {
          void navigate(transactionHref(appId, row.tx_id, row.ts));
        }}
        empty={{ title: emptyText }}
      />
    </Card>
  );
}
