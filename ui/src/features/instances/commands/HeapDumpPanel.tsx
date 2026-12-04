// SPDX-License-Identifier: Apache-2.0
//
// The heap dump panel of the commands tab (F-A39, ADR-0010 C-282 (3), SEC-94, docs/15 §9.8):
// administrators only (the tab renders it for `commands.heap-dump`). A confirmation warns before
// the request (the application pauses for seconds to tens of seconds, the file is as large as the
// used heap, it holds every value in memory and cannot be masked); the instance's heap dumps follow
// with their state (writing, uploading with progress, available, failed with the reason, too large
// with the path the agent kept), a download link and deletion. A dump the agent refused because its
// local `diagnostics.heap-dump.enabled` is off says how to turn it on. The screen does not analyse
// heap dumps: it points to Eclipse MAT and VisualVM.
//
// Collected values (the requester's name, the agent's file path) are rendered as text only, never
// in a title attribute (docs/16 §9.1).
import { useQueryClient } from '@tanstack/react-query';
import { useEffect, useId, useState } from 'react';
import { useTranslation } from 'react-i18next';

import { commandKeys, useRequestCommand, type CommandInstance } from '../../../api/commands';
import { errorInfo, isApiError } from '../../../api/errors';
import {
  heapDumpDownloadHref,
  heapDumpError,
  heapDumpKeys,
  isDeletableHeapDump,
  isHeapDumpStatus,
  isRunningHeapDump,
  useDeleteHeapDump,
  useHeapDumps,
  type HeapDump,
} from '../../../api/heapDumps';
import { DataTable, type DataTableColumn } from '../../../components/DataTable';
import { ErrorState } from '../../../components/ErrorState';
import { LoadingState } from '../../../components/LoadingState';
import { Notice } from '../../../components/Notice';
import { safeHref } from '../../../components/safeHref';
import { SafeText } from '../../../components/SafeText';
import { useFormat } from '../../../i18n/format';
import { MISSING_DASH } from '../../../utils/missing';

import { CommandDialog } from './CommandDialog';

import './commands.css';

export interface HeapDumpPanelProps {
  readonly instance: CommandInstance;
  /** Epoch ms until which the server's 30-minute cooldown holds the next heap dump back. */
  readonly availableAt: number | null;
}

/** The notice of a heap dump that the agent did not write, by its failure code. */
const NOTICE_OF: Readonly<Record<string, 'disabledNotice' | 'unsupportedNotice' | 'spaceNotice'>> =
  {
    disabled: 'disabledNotice',
    unsupported: 'unsupportedNotice',
    insufficient_space: 'spaceNotice',
  };

export function HeapDumpPanel({ instance, availableAt }: HeapDumpPanelProps) {
  const { t } = useTranslation(['common', 'commands']);
  const format = useFormat();
  const headingId = useId();
  const client = useQueryClient();
  const instanceId = instance.instance_id;
  const list = useHeapDumps(instanceId);
  const request = useRequestCommand(instanceId);
  const remove = useDeleteHeapDump(instanceId);
  const [confirming, setConfirming] = useState(false);
  const [deleting, setDeleting] = useState<HeapDump | null>(null);
  // The cooldown ends while the page is open: re-render once at its end.
  const [now, setNow] = useState(() => Date.now());
  useEffect(() => {
    if (availableAt === null) {
      return undefined;
    }
    const id = setTimeout(
      () => {
        setNow(Date.now());
      },
      Math.max(0, availableAt - Date.now()) + 50,
    );
    return () => {
      clearTimeout(id);
    };
  }, [availableAt]);

  const data = list.data;
  const items = data?.items ?? [];
  const running = items.some(isRunningHeapDump);
  const cooling = availableAt !== null && availableAt > now;
  const full = data !== undefined && data.used_bytes >= data.max_total_bytes;
  const latest = items[0];
  const latestError = latest?.status === 'failed' ? heapDumpError(latest.error_code) : null;
  const noticeKey = latestError === null ? undefined : NOTICE_OF[latestError];

  const take = async (): Promise<void> => {
    try {
      await request.mutateAsync({ type: 'heap_dump' });
    } catch {
      // The error stays on the mutation and is shown below.
    }
    setConfirming(false);
    void client.invalidateQueries({ queryKey: heapDumpKeys.instance(instanceId) });
    void client.invalidateQueries({ queryKey: commandKeys.cooldowns(instanceId) });
  };

  const statusText = (row: HeapDump): string => {
    if (row.status === 'uploading' && row.progress !== null) {
      return t('commands:heapDump.status.uploadingPercent', {
        percent: `${String(Math.floor(row.progress * 100))}%`,
      });
    }
    const label = isHeapDumpStatus(row.status)
      ? t(`commands:heapDump.status.${row.status}`)
      : row.status;
    const error = heapDumpError(row.error_code);
    return row.status === 'failed' && error !== null
      ? `${label}: ${t(`commands:heapDump.error.${error}`)}`
      : label;
  };

  const columns: DataTableColumn<HeapDump>[] = [
    {
      id: 'requested_at',
      header: t('commands:heapDump.column.requestedAt'),
      value: (row) => Date.parse(row.requested_at),
      kind: 'datetime',
      render: (row) => {
        const ms = Date.parse(row.requested_at);
        return <time dateTime={row.requested_at}>{format.dateTime(ms)}</time>;
      },
    },
    {
      id: 'requester',
      header: t('commands:heapDump.column.requester'),
      value: (row) => row.requested_by_name ?? null,
      width: 120,
      render: (row) => (
        <SafeText
          value={row.requested_by_name ?? null}
          showTitle={false}
          data-testid={`heap-dump-requester-${row.command_id}`}
        />
      ),
    },
    {
      id: 'state',
      header: t('commands:heapDump.column.state'),
      value: (row) => statusText(row),
      width: 220,
      render: (row) => (
        <span
          className={`cmd-status cmd-status--${row.status}`}
          data-testid={`heap-dump-status-${row.command_id}`}
          data-status={row.status}
          data-reason={row.error_code ?? undefined}
        >
          {statusText(row)}
          {row.status === 'uploading' && row.progress !== null ? (
            <progress
              className="cmd-progress"
              max={1}
              value={row.progress}
              aria-label={t('commands:heapDump.status.uploading')}
              data-testid={`heap-dump-progress-${row.command_id}`}
            />
          ) : null}
        </span>
      ),
    },
    {
      id: 'size',
      header: t('commands:heapDump.column.size'),
      value: (row) => row.stored_bytes ?? null,
      kind: 'bytes',
      width: 100,
    },
    {
      id: 'expires',
      header: t('commands:heapDump.column.expires'),
      value: (row) => (row.expires_at === null ? null : Date.parse(row.expires_at)),
      kind: 'datetime',
    },
    {
      id: 'actions',
      header: t('commands:heapDump.column.actions'),
      value: () => null,
      sortable: false,
      width: 180,
      render: (row) => (
        <span className="cmd-actions">
          {row.status === 'available' ? (
            <a
              href={safeHref(heapDumpDownloadHref(row.command_id))}
              download
              data-testid={`heap-dump-download-${row.command_id}`}
            >
              {t('commands:heapDump.download')}
            </a>
          ) : null}
          {isDeletableHeapDump(row) ? (
            <button
              type="button"
              className="cmd-link-button"
              onClick={() => {
                remove.reset();
                setDeleting(row);
              }}
              data-testid={`heap-dump-delete-${row.command_id}`}
            >
              {t('commands:heapDump.delete')}
            </button>
          ) : null}
          {row.status !== 'available' && !isDeletableHeapDump(row) ? (
            <span className="cmd-muted">{MISSING_DASH}</span>
          ) : null}
        </span>
      ),
    },
  ];

  const tooLarge = latest?.status === 'too_large' ? latest : undefined;
  const keptLocal =
    latest?.status === 'available' && latest.agent_path !== null ? latest : undefined;

  return (
    <section
      className="cmd-panel"
      aria-labelledby={headingId}
      data-testid="heap-dump-panel"
      data-running={String(running)}
    >
      <h2 id={headingId} className="cmd-panel__title">
        {t('commands:heapDump.title')}
      </h2>
      <p className="cmd-muted" data-testid="heap-dump-intro">
        {t('commands:heapDump.intro')}
      </p>
      <div className="cmd-buttons">
        <button
          type="button"
          className="control-button"
          disabled={running || cooling || full || request.isPending}
          onClick={() => {
            request.reset();
            setConfirming(true);
          }}
          data-testid="heap-dump-take"
          data-cooldown-until={cooling ? String(availableAt) : undefined}
        >
          {t('commands:heapDump.take')}
        </button>
        {cooling ? (
          <span className="cmd-muted" data-testid="heap-dump-cooldown">
            {t('commands:tab.cooldownUntil', { time: format.time(availableAt) })}
          </span>
        ) : null}
      </div>
      {running ? (
        <Notice tone="info" data-testid="heap-dump-running">
          {t('commands:heapDump.running')}
        </Notice>
      ) : null}
      {full ? (
        <Notice tone="warn" data-testid="heap-dump-storage-full">
          {t('commands:heapDump.storageFull')}
        </Notice>
      ) : null}
      {request.error !== null && request.error !== undefined ? (
        <Notice tone="error" data-testid="heap-dump-request-error">
          {t('commands:heapDump.requestFailed')}
          {isApiError(request.error) && errorInfo(request.error).code !== undefined ? (
            <code className="cmd-code"> {errorInfo(request.error).code}</code>
          ) : null}
        </Notice>
      ) : null}
      {noticeKey === undefined ? null : (
        <Notice tone="warn" data-testid={`heap-dump-notice-${latestError ?? ''}`}>
          {t(`commands:heapDump.${noticeKey}`)}
        </Notice>
      )}
      {tooLarge === undefined ? null : (
        <Notice tone="warn" data-testid="heap-dump-too-large">
          {t('commands:heapDump.tooLargeNotice')}{' '}
          <SafeText
            value={tooLarge.agent_path ?? null}
            mono
            maxLines={0}
            showTitle={false}
            data-testid="heap-dump-agent-path"
          />
        </Notice>
      )}
      {keptLocal === undefined ? null : (
        <p className="cmd-muted" data-testid="heap-dump-kept-local">
          {t('commands:heapDump.keptLocal')}{' '}
          <SafeText value={keptLocal.agent_path ?? null} mono maxLines={0} showTitle={false} />
        </p>
      )}
      {data === undefined ? null : (
        <p className="cmd-muted" data-testid="heap-dump-storage">
          {t('commands:heapDump.storage', {
            used: format.bytes(data.used_bytes),
            max: format.bytes(data.max_total_bytes),
            days: data.retention_days,
          })}
        </p>
      )}
      {list.isPending ? (
        <LoadingState variant="table" rows={2} slowHint="wait" />
      ) : list.isError ? (
        <ErrorState
          compact
          error={errorInfo(list.error)}
          onRetry={() => {
            void list.refetch();
          }}
        />
      ) : (
        <DataTable<HeapDump>
          tableId="instance-heap-dumps"
          caption={t('commands:heapDump.caption')}
          columns={columns}
          rows={items}
          rowKey={(row) => row.command_id}
          dataComplete
          density="dense"
          maxHeight={280}
          empty={{
            title: t('commands:heapDump.empty'),
            description: t('commands:heapDump.emptyHint'),
          }}
          rowAttributes={(row) => ({
            'data-testid': `heap-dump-row-${row.command_id}`,
            'data-status': row.status,
          })}
        />
      )}
      <p className="cmd-muted" data-testid="heap-dump-analysis">
        {t('commands:heapDump.analysis')}
      </p>

      <CommandDialog
        open={confirming}
        title={t('commands:heapDump.dialogTitle')}
        onClose={() => {
          setConfirming(false);
        }}
        data-testid="heap-dump-dialog"
        footer={
          <>
            <button
              type="button"
              className="control-button"
              onClick={() => {
                setConfirming(false);
              }}
              data-testid="heap-dump-dialog-cancel"
            >
              {t('commands:dialog.cancel')}
            </button>
            <button
              type="button"
              className="control-button control-button--primary"
              disabled={request.isPending}
              onClick={() => {
                void take();
              }}
              data-testid="heap-dump-dialog-confirm"
            >
              {t('commands:heapDump.confirm')}
            </button>
          </>
        }
      >
        <Notice tone="warn" data-testid="heap-dump-warning-pause">
          {t('commands:heapDump.warningPause')}
        </Notice>
        <p data-testid="heap-dump-warning-size">{t('commands:heapDump.warningSize')}</p>
        <Notice tone="warn" data-testid="heap-dump-warning-secrets">
          {t('commands:heapDump.warningSecrets', { days: data?.retention_days ?? 7 })}
        </Notice>
        <p className="cmd-muted">{t('commands:heapDump.cooldown')}</p>
      </CommandDialog>

      <CommandDialog
        open={deleting !== null}
        title={t('commands:heapDump.deleteTitle')}
        onClose={() => {
          setDeleting(null);
        }}
        data-testid="heap-dump-delete-dialog"
        footer={
          <>
            <button
              type="button"
              className="control-button"
              onClick={() => {
                setDeleting(null);
              }}
              data-testid="heap-dump-delete-cancel"
            >
              {t('commands:dialog.cancel')}
            </button>
            <button
              type="button"
              className="control-button control-button--danger"
              disabled={remove.isPending}
              onClick={() => {
                if (deleting === null) {
                  return;
                }
                remove.mutate(deleting.command_id, {
                  onSuccess: () => {
                    setDeleting(null);
                  },
                });
              }}
              data-testid="heap-dump-delete-confirm"
            >
              {t('commands:heapDump.deleteConfirm')}
            </button>
          </>
        }
      >
        <p>{t('commands:heapDump.deleteBody')}</p>
        {remove.isError ? (
          <Notice tone="error" data-testid="heap-dump-delete-error">
            {t('commands:heapDump.deleteFailed')}
          </Notice>
        ) : null}
      </CommandDialog>
    </section>
  );
}
