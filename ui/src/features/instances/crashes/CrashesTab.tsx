// SPDX-License-Identifier: Apache-2.0
//
// The "Crashes" tab of the instance detail (F-A38, ADR-0010 C-282 (2), docs/15 §9.8): the JVM fatal
// error logs (hs_err_pid*.log) of earlier processes of this instance that its agent reported,
// newest crash first (viewer and above, application scope): crash time, first error line, pid,
// file name and size. Choosing a report shows its stored sections (operator and above: summary
// header, crashing thread and stack, VM arguments masked by the agent, heap and system summary)
// in a CodeBlock; other roles see why it is hidden. Every collected value renders as text only
// (SafeText, CodeBlock), never as a title or markup.
import { useId, useState } from 'react';
import { useTranslation } from 'react-i18next';

import { errorInfo } from '../../../api/errors';
import { useCrash, useCrashes, type CrashReport } from '../../../api/postmortem';
import { CodeBlock } from '../../../components/CodeBlock';
import { DataTable, type DataTableColumn } from '../../../components/DataTable';
import { ErrorState } from '../../../components/ErrorState';
import { LoadingState } from '../../../components/LoadingState';
import { Notice } from '../../../components/Notice';
import { SafeText } from '../../../components/SafeText';
import { useFormat } from '../../../i18n/format';
import { useCan } from '../../../state/permissions';

export interface CrashesTabProps {
  readonly instanceId: number;
}

export function CrashesTab({ instanceId }: CrashesTabProps) {
  const { t } = useTranslation(['common', 'instance']);
  const format = useFormat();
  const canReadBody = useCan('crashes.view-body');
  const listId = useId();
  const detailId = useId();
  const list = useCrashes(instanceId);
  const reports = list.data?.data ?? null;
  const [picked, setSelected] = useState<number | null>(null);
  // The newest report is open until another one is chosen.
  const selected = picked ?? reports?.[0]?.crash_id ?? null;
  const chosen = reports?.find((r) => r.crash_id === selected) ?? null;
  const detail = useCrash(instanceId, chosen === null ? null : chosen.crash_id, canReadBody);

  const columns: DataTableColumn<CrashReport>[] = [
    {
      id: 'ts',
      header: t('instance:crashes.column.ts'),
      value: (row) => row.ts,
      kind: 'datetime',
    },
    {
      id: 'summary',
      header: t('instance:crashes.column.summary'),
      value: (row) => row.summary,
      grow: 2,
      render: (row) => (
        <SafeText
          value={row.summary === '' ? null : row.summary}
          showTitle={false}
          className="crashes-tab__summary"
        />
      ),
    },
    {
      id: 'pid',
      header: t('instance:crashes.column.pid'),
      value: (row) => (row.pid === 0 ? null : row.pid),
      kind: 'none',
      width: 90,
    },
    {
      id: 'file',
      header: t('instance:crashes.column.file'),
      value: (row) => row.file_name,
      grow: 1,
      render: (row) => <SafeText value={row.file_name} mono showTitle={false} />,
    },
    {
      id: 'size',
      header: t('instance:crashes.column.size'),
      value: (row) => row.file_size,
      kind: 'bytes',
      width: 100,
    },
  ];

  if (list.isError && reports === null) {
    return (
      <ErrorState
        error={errorInfo(list.error)}
        onRetry={() => {
          void list.refetch();
        }}
        data-testid="crashes-error"
      />
    );
  }
  if (reports === null) {
    return <LoadingState variant="table" data-testid="crashes-loading" />;
  }
  return (
    <div className="crashes-tab" data-testid="instance-crashes">
      <section aria-labelledby={listId}>
        <h2 id={listId} className="instance-metrics__title">
          {t('instance:crashes.title')}
        </h2>
        <p className="instance-metrics__note">{t('instance:crashes.intro')}</p>
        <DataTable<CrashReport>
          tableId="instance-crashes"
          caption={t('instance:crashes.caption')}
          columns={columns}
          rows={reports}
          rowKey={(row) => String(row.crash_id)}
          dataComplete
          density="dense"
          onRowOpen={(row) => {
            setSelected(row.crash_id);
          }}
          openOnClick
          empty={{
            title: t('instance:crashes.empty'),
            description: t('instance:crashes.emptyHint'),
          }}
          rowAttributes={(row) => ({
            'data-testid': `crash-row-${String(row.crash_id)}`,
            'data-selected': row.crash_id === selected ? 'true' : undefined,
          })}
        />
      </section>
      {chosen === null ? null : (
        <section aria-labelledby={detailId} data-testid="crash-detail">
          <h2 id={detailId} className="instance-metrics__title">
            {t('instance:crashes.detailTitle')}
          </h2>
          <dl className="crashes-tab__meta">
            <dt>{t('instance:crashes.column.ts')}</dt>
            <dd>{format.dateTimeWithOffset(Date.parse(chosen.ts))}</dd>
            <dt>{t('instance:crashes.column.file')}</dt>
            <dd>
              <SafeText value={chosen.file_name} mono showTitle={false} />
            </dd>
            <dt>{t('instance:crashes.modified')}</dt>
            <dd>{format.dateTimeWithOffset(Date.parse(chosen.file_modified_at))}</dd>
            <dt>{t('instance:crashes.received')}</dt>
            <dd>{format.dateTimeWithOffset(Date.parse(chosen.received_at))}</dd>
          </dl>
          {chosen.truncated ? (
            <Notice tone="info" data-testid="crash-truncated">
              {t('instance:crashes.truncated')}
            </Notice>
          ) : null}
          {!canReadBody ? (
            <Notice tone="info" data-testid="crash-operator-only">
              {t('instance:crashes.operatorOnly')}
            </Notice>
          ) : detail.isError ? (
            <ErrorState
              compact
              error={errorInfo(detail.error)}
              onRetry={() => {
                void detail.refetch();
              }}
              data-testid="crash-body-error"
            />
          ) : detail.data === undefined ? (
            <LoadingState variant="block" data-testid="crash-body-loading" />
          ) : (
            <CodeBlock
              value={detail.data.data.body}
              label={t('instance:crashes.bodyLabel')}
              foldLines={60}
              data-testid="crash-body"
            />
          )}
          <p className="instance-metrics__note">{t('instance:crashes.never')}</p>
        </section>
      )}
    </div>
  );
}
