// SPDX-License-Identifier: Apache-2.0
//
// Report schedules (docs/15 §9.17, ADR-0010 C-275 (4)): every schedule (at most 50) with its scope,
// kind and send time in the server's display time zone, its channels, the next send and the
// delivery state of its last report. Operators and administrators create, edit, switch on and off
// and delete schedules (the editor: name, scope, environment of all applications, daily or
// weekly, send time, weekday of a weekly report, 1 to 10 alert channels, enabled); viewers read
// them. A schedule's deliveries open below the list. Names of schedules, applications and channels
// are entered or collected strings: SafeText only.
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useId, useMemo, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';

import { listChannels, REPORT_CHANNEL_TYPES } from '../../api/alerts';
import type { App } from '../../api/apps';
import { errorInfo } from '../../api/errors';
import {
  createReportSchedule,
  deleteReportSchedule,
  isScheduleLimit,
  listReportSchedules,
  listScheduleDeliveries,
  reportKeys,
  updateReportSchedule,
  type ReportSchedule,
} from '../../api/reports';
import { Card } from '../../components/Card';
import { DataTable, type DataTableColumn } from '../../components/DataTable';
import { EmptyState } from '../../components/EmptyState';
import { ErrorState } from '../../components/ErrorState';
import { LoadingState } from '../../components/LoadingState';
import { Notice } from '../../components/Notice';
import { RowActions } from '../../components/RowActions';
import { SafeText } from '../../components/SafeText';
import { Segmented } from '../../components/Segmented';
import { Select, type SelectOption } from '../../components/Select';
import { Switch } from '../../components/Switch';
import { useFormat } from '../../i18n/format';
import { useCan } from '../../state/permissions';

import {
  deliveryState,
  draftOf,
  draftProblems,
  emptyDraft,
  MAX_SCHEDULES,
  scheduleInput,
  type ScheduleDraft,
} from './model';

const WEEKDAYS = [1, 2, 3, 4, 5, 6, 7] as const;

/** The catalog key of an ISO day of week (1 = Monday; anything else reads as Monday). */
function weekdayKey(day: number) {
  switch (day) {
    case 2:
      return 'reports:weekday.2' as const;
    case 3:
      return 'reports:weekday.3' as const;
    case 4:
      return 'reports:weekday.4' as const;
    case 5:
      return 'reports:weekday.5' as const;
    case 6:
      return 'reports:weekday.6' as const;
    case 7:
      return 'reports:weekday.7' as const;
    default:
      return 'reports:weekday.1' as const;
  }
}

export interface SchedulesTabProps {
  readonly apps: readonly App[];
  readonly appOptions: readonly SelectOption<number>[];
  readonly envOptions: readonly SelectOption<string>[];
}

export function SchedulesTab({ apps, appOptions, envOptions }: SchedulesTabProps) {
  const { t } = useTranslation(['common', 'reports']);
  const format = useFormat();
  const queryClient = useQueryClient();
  const canEdit = useCan('reports.schedules.edit');
  const schedules = useQuery({
    queryKey: reportKeys.schedules(),
    queryFn: ({ signal }) => listReportSchedules(signal),
  });
  const [editing, setEditing] = useState<{ id: string | null; draft: ScheduleDraft } | null>(null);
  const [opened, setOpened] = useState<ReportSchedule | null>(null);
  const [actionError, setActionError] = useState<string | null>(null);
  // The table's column chooser sits in the card header (one row less above the table).
  const [toolbar, setToolbar] = useState<HTMLElement | null>(null);
  const rows = useMemo(() => schedules.data?.data ?? [], [schedules.data]);
  const appNames = useMemo(() => new Map(apps.map((a) => [a.app_id, a])), [apps]);

  const invalidate = (): void => {
    void queryClient.invalidateQueries({ queryKey: reportKeys.schedules() });
  };
  const save = useMutation({
    mutationFn: (value: { id: string | null; draft: ScheduleDraft }) =>
      value.id === null
        ? createReportSchedule(scheduleInput(value.draft))
        : updateReportSchedule(value.id, scheduleInput(value.draft)),
    onSuccess: () => {
      setEditing(null);
      setActionError(null);
      invalidate();
    },
  });
  const toggle = useMutation({
    mutationFn: (row: ReportSchedule) =>
      updateReportSchedule(
        row.schedule_id,
        scheduleInput({ ...draftOf(row), enabled: !row.enabled }),
      ),
    onSuccess: () => {
      setActionError(null);
      invalidate();
    },
    onError: () => {
      setActionError(t('reports:schedules.errors.actionFailed'));
    },
  });
  const remove = useMutation({
    mutationFn: (row: ReportSchedule) => deleteReportSchedule(row.schedule_id),
    onSuccess: () => {
      setActionError(null);
      setOpened(null);
      invalidate();
    },
    onError: () => {
      setActionError(t('reports:schedules.errors.actionFailed'));
    },
  });

  const timing = (row: ReportSchedule): string =>
    row.kind === 'weekly'
      ? t('reports:schedules.timingWeekly', {
          day: t(weekdayKey(row.weekday)),
          time: row.send_time,
        })
      : t('reports:schedules.timingDaily', { time: row.send_time });

  const columns: DataTableColumn<ReportSchedule>[] = [
    {
      id: 'name',
      header: t('reports:schedules.columns.name'),
      value: (row) => row.name,
      sortable: true,
      width: 180,
      grow: 1,
      render: (row) => (
        <span className="report-list__name">
          <SafeText value={row.name} maxLines={2} />
          {row.app_deleted ? (
            <span className="report-muted">{t('reports:schedules.appDeleted')}</span>
          ) : null}
        </span>
      ),
    },
    {
      id: 'scope',
      header: t('reports:schedules.columns.scope'),
      value: (row) => row.app_id ?? 0,
      width: 148,
      grow: 1,
      render: (row) => scopeName(row, appNames, t('reports:scope.all')),
    },
    {
      id: 'timing',
      header: t('reports:schedules.columns.timing'),
      value: (row) => `${row.kind} ${row.send_time}`,
      width: 148,
      // The schedule's own time zone under its time (it can differ from the browser's).
      render: (row) => (
        <span className="report-list__name">
          <span>{timing(row)}</span>
          <span className="report-muted">{row.timezone}</span>
        </span>
      ),
    },
    {
      id: 'channels',
      header: t('reports:schedules.columns.channels'),
      value: (row) => row.channels.length,
      width: 148,
      grow: 1,
      render: (row) => (
        <span className="report-list__name">
          {row.channels.map((c) => (
            <span key={c.channel_id} className={c.available ? undefined : 'report-muted'}>
              {c.name === null ? (
                t('reports:schedules.channelDeleted')
              ) : (
                <SafeText value={c.name} />
              )}
            </span>
          ))}
        </span>
      ),
    },
    {
      id: 'next',
      header: t('reports:schedules.columns.next'),
      value: (row) => (row.next_send_at === null ? null : Date.parse(row.next_send_at)),
      sortable: true,
      width: 148,
      // Shown in the browser's time zone: the header says which (audit X-06).
      timeZone: true,
      render: (row) =>
        row.next_send_at === null ? (
          <span className="report-muted">{t('reports:schedules.off')}</span>
        ) : (
          <time dateTime={row.next_send_at}>{format.dateTime(Date.parse(row.next_send_at))}</time>
        ),
    },
    {
      id: 'last',
      header: t('reports:schedules.columns.last'),
      value: (row) => deliveryState(row.last_delivery),
      width: 120,
      render: (row) => {
        const state = deliveryState(row.last_delivery);
        return (
          <span
            className={`report-pill report-pill--${state}`}
            data-testid="report-schedule-last"
            data-state={state}
          >
            {t(`reports:schedules.state.${state}`)}
          </span>
        );
      },
    },
    {
      id: 'enabled',
      header: t('reports:schedules.columns.enabled'),
      value: (row) => (row.enabled ? 1 : 0),
      width: 64,
      render: (row) => (
        <Switch
          checked={row.enabled}
          label={<span className="report-sr-only">{t('reports:schedules.columns.enabled')}</span>}
          disabled={!canEdit || toggle.isPending}
          dense
          onChange={() => {
            toggle.mutate(row);
          }}
          data-testid="report-schedule-enabled"
        />
      ),
    },
    {
      id: 'actions',
      header: t('reports:schedules.columns.actions'),
      value: () => null,
      width: 132,
      hideable: false,
      render: (row) => (
        <RowActions
          // A schedule name is entered text: never in an attribute (SEC-60). The row names it.
          label={t('reports:schedules.rowActions')}
          primary={{
            label: t('reports:schedules.deliveries'),
            onClick: () => {
              setOpened(row);
            },
            'data-testid': 'report-schedule-deliveries',
          }}
          items={
            canEdit
              ? [
                  {
                    label: t('reports:schedules.edit'),
                    onClick: () => {
                      save.reset();
                      setEditing({ id: row.schedule_id, draft: draftOf(row) });
                    },
                    'data-testid': 'report-schedule-edit',
                  },
                  {
                    label: t('reports:schedules.delete'),
                    danger: true,
                    onClick: () => {
                      remove.mutate(row);
                    },
                    'data-testid': 'report-schedule-delete',
                  },
                ]
              : []
          }
        />
      ),
    },
  ];

  return (
    <div className="reports" data-testid="report-schedules">
      {canEdit ? null : (
        <Notice tone="muted" data-testid="report-schedules-readonly">
          {t('reports:schedules.readOnly')}
        </Notice>
      )}
      {actionError === null ? null : (
        <Notice tone="error" live="assertive">
          {actionError}
        </Notice>
      )}
      {editing === null ? null : (
        <ScheduleEditor
          key={editing.id ?? 'new'}
          initial={editing.draft}
          creating={editing.id === null}
          appOptions={appOptions}
          envOptions={envOptions}
          busy={save.isPending}
          error={
            save.isError
              ? isScheduleLimit(save.error)
                ? t('reports:schedules.errors.limit', { max: MAX_SCHEDULES })
                : t('reports:schedules.errors.saveFailed')
              : null
          }
          onCancel={() => {
            setEditing(null);
          }}
          onSave={(draft) => {
            save.mutate({ id: editing.id, draft });
          }}
        />
      )}
      <Card
        title={t('reports:schedules.title')}
        description={t('reports:schedules.hint')}
        actions={
          <span className="report-toolbar">
            <span className="report-muted" data-testid="report-schedules-count">
              {t('reports:schedules.count', { count: rows.length, max: MAX_SCHEDULES })}
            </span>
            <span ref={setToolbar} className="report-toolbar__table" />
            {canEdit ? (
              <button
                type="button"
                className="control-button control-button--primary"
                data-testid="report-schedule-new"
                disabled={rows.length >= MAX_SCHEDULES}
                onClick={() => {
                  save.reset();
                  // A listed user has no "all applications" option: its first application.
                  setEditing({
                    id: null,
                    draft: appOptions.some((o) => o.value === 0)
                      ? emptyDraft()
                      : { ...emptyDraft(), appId: appOptions[0]?.value ?? null },
                  });
                }}
              >
                {t('reports:schedules.new')}
              </button>
            ) : null}
          </span>
        }
        flush={rows.length > 0}
      >
        {schedules.isPending ? (
          <LoadingState variant="table" rows={3} slowHint="wait" />
        ) : schedules.isError ? (
          <ErrorState
            error={errorInfo(schedules.error)}
            onRetry={() => {
              void schedules.refetch();
            }}
          />
        ) : rows.length === 0 ? (
          <EmptyState
            compact
            title={t('reports:schedules.empty.title')}
            description={t('reports:schedules.empty.description')}
            data-testid="report-schedules-empty"
          />
        ) : (
          <DataTable
            tableId="report-schedules"
            caption={t('reports:schedules.title')}
            columns={columns}
            rows={rows}
            rowKey={(row) => row.schedule_id}
            dataComplete
            maxHeight={480}
            showRowCount={false}
            toolbarTarget={toolbar}
          />
        )}
      </Card>
      {opened === null ? null : (
        <DeliveriesCard
          schedule={opened}
          onClose={() => {
            setOpened(null);
          }}
        />
      )}
    </div>
  );
}

/**
 * "shop (prod)", "All applications", "All applications (prod)": a render function, so that the
 * collected names only ever reach SafeText.
 */
function scopeName(
  row: ReportSchedule,
  apps: ReadonlyMap<number, App>,
  allLabel: string,
): ReactNode {
  if (row.app_id === null) {
    return (
      <span>
        {allLabel}
        {row.env === null ? null : (
          <span className="report-muted">
            {' '}
            <SafeText value={row.env} />
          </span>
        )}
      </span>
    );
  }
  const app = apps.get(row.app_id);
  return app === undefined ? (
    <span className="report-muted">#{row.app_id}</span>
  ) : (
    <span>
      <SafeText value={app.name} />{' '}
      <span className="report-muted">
        <SafeText value={app.env} />
      </span>
    </span>
  );
}

function ScheduleEditor({
  initial,
  creating,
  appOptions,
  envOptions,
  busy,
  error,
  onCancel,
  onSave,
}: {
  readonly initial: ScheduleDraft;
  readonly creating: boolean;
  readonly appOptions: readonly SelectOption<number>[];
  readonly envOptions: readonly SelectOption<string>[];
  readonly busy: boolean;
  readonly error: string | null;
  readonly onCancel: () => void;
  readonly onSave: (draft: ScheduleDraft) => void;
}) {
  const { t } = useTranslation(['common', 'reports']);
  const ids = useId();
  const [draft, setDraft] = useState<ScheduleDraft>(initial);
  const [touched, setTouched] = useState(false);
  const channels = useQuery({
    queryKey: ['reports', 'channels'] as const,
    queryFn: ({ signal }) => listChannels(signal),
    staleTime: 60_000,
  });
  const problems = draftProblems(draft);
  const set = (patch: Partial<ScheduleDraft>): void => {
    setDraft({ ...draft, ...patch });
  };
  const channelRows = (channels.data?.data ?? []).filter((c) =>
    REPORT_CHANNEL_TYPES.includes(c.type),
  );
  return (
    <Card
      title={creating ? t('reports:editor.newTitle') : t('reports:editor.editTitle')}
      description={t('reports:editor.hint')}
      data-testid="report-schedule-editor"
    >
      <form
        className="report-editor"
        onSubmit={(event) => {
          event.preventDefault();
          setTouched(true);
          if (problems.length === 0) {
            onSave(draft);
          }
        }}
      >
        <label className="report-field" htmlFor={`${ids}-name`}>
          <span className="report-field__label">{t('reports:editor.name')}</span>
          <input
            id={`${ids}-name`}
            className="report-input"
            value={draft.name}
            maxLength={120}
            data-testid="report-editor-name"
            onChange={(event) => {
              set({ name: event.target.value });
            }}
          />
        </label>
        <div className="report-field">
          <span className="report-field__label">{t('reports:editor.scope')}</span>
          <Select
            ariaLabel={t('reports:editor.scope')}
            value={draft.appId ?? 0}
            options={appOptions}
            searchable
            width="block"
            onChange={(value) => {
              set({ appId: value === 0 ? null : value, env: '' });
            }}
            data-testid="report-editor-scope"
          />
        </div>
        {draft.appId === null ? (
          <div className="report-field">
            <span className="report-field__label">{t('reports:editor.env')}</span>
            <Select
              ariaLabel={t('reports:editor.env')}
              value={draft.env}
              options={envOptions}
              width="block"
              onChange={(value) => {
                set({ env: value });
              }}
              data-testid="report-editor-env"
            />
          </div>
        ) : null}
        <div className="report-field">
          <span className="report-field__label">{t('reports:editor.kind')}</span>
          <Segmented
            ariaLabel={t('reports:editor.kind')}
            value={draft.kind}
            options={[
              { value: 'daily', label: t('reports:kind.daily') },
              { value: 'weekly', label: t('reports:kind.weekly') },
            ]}
            onChange={(value) => {
              set({ kind: value });
            }}
            data-testid="report-editor-kind"
          />
        </div>
        <label className="report-field" htmlFor={`${ids}-time`}>
          <span className="report-field__label">{t('reports:editor.sendTime')}</span>
          <input
            id={`${ids}-time`}
            type="time"
            className="report-input"
            value={draft.sendTime}
            data-testid="report-editor-time"
            onChange={(event) => {
              set({ sendTime: event.target.value });
            }}
          />
        </label>
        {draft.kind === 'weekly' ? (
          <div className="report-field">
            <span className="report-field__label">{t('reports:editor.weekday')}</span>
            <Select
              ariaLabel={t('reports:editor.weekday')}
              value={draft.weekday}
              options={WEEKDAYS.map((d) => ({
                value: d,
                label: t(weekdayKey(d)),
              }))}
              width="block"
              onChange={(value) => {
                set({ weekday: value });
              }}
              data-testid="report-editor-weekday"
            />
          </div>
        ) : null}
        <div className="report-field">
          <span className="report-field__label">{t('reports:editor.enabled')}</span>
          <Switch
            checked={draft.enabled}
            label={draft.enabled ? t('reports:editor.on') : t('reports:editor.off')}
            onChange={(checked) => {
              set({ enabled: checked });
            }}
            data-testid="report-editor-enabled"
          />
        </div>
        <fieldset className="report-field report-editor__wide">
          <legend className="report-field__label">{t('reports:editor.channels')}</legend>
          {channels.isPending ? (
            <LoadingState variant="table" rows={1} />
          ) : channelRows.length === 0 ? (
            <Notice tone="muted" data-testid="report-editor-no-channels">
              {t('reports:editor.noChannels')}
            </Notice>
          ) : (
            <ul className="report-channels">
              {channelRows.map((c) => {
                const checked = draft.channelIds.includes(c.channel_id);
                const id = `${ids}-${c.channel_id}`;
                return (
                  <li key={c.channel_id}>
                    <label htmlFor={id}>
                      <input
                        id={id}
                        type="checkbox"
                        checked={checked}
                        data-testid={`report-editor-channel-${c.channel_id}`}
                        onChange={() => {
                          set({
                            channelIds: checked
                              ? draft.channelIds.filter((x) => x !== c.channel_id)
                              : [...draft.channelIds, c.channel_id],
                          });
                        }}
                      />
                      <SafeText value={c.name} />
                      <span className="report-muted">{t(`reports:channelType.${c.type}`)}</span>
                    </label>
                  </li>
                );
              })}
            </ul>
          )}
        </fieldset>
        {touched && problems.length > 0 ? (
          <ul className="report-problems report-editor__wide" data-testid="report-editor-problems">
            {problems.map((p) => (
              <li key={p}>{t(`reports:editor.problem.${p}`)}</li>
            ))}
          </ul>
        ) : null}
        {error === null ? null : (
          <Notice tone="error" className="report-editor__wide" live="assertive">
            {error}
          </Notice>
        )}
        <div className="report-editor__actions report-editor__wide">
          <button type="button" className="control-button" onClick={onCancel}>
            {t('reports:editor.cancel')}
          </button>
          <button
            type="submit"
            className="control-button control-button--primary"
            disabled={busy}
            data-testid="report-editor-save"
          >
            {t('reports:editor.save')}
          </button>
        </div>
      </form>
    </Card>
  );
}

function DeliveriesCard({
  schedule,
  onClose,
}: {
  readonly schedule: ReportSchedule;
  readonly onClose: () => void;
}) {
  const { t } = useTranslation(['common', 'reports']);
  const format = useFormat();
  const deliveries = useQuery({
    queryKey: reportKeys.deliveries(schedule.schedule_id),
    queryFn: ({ signal }) => listScheduleDeliveries(schedule.schedule_id, signal),
  });
  const rows = deliveries.data ?? [];
  return (
    <Card
      title={
        <span>
          {t('reports:deliveries.titleOf')} <SafeText value={schedule.name} />
        </span>
      }
      actions={
        <button type="button" className="control-button" onClick={onClose}>
          {t('reports:deliveries.close')}
        </button>
      }
      flush={rows.length > 0}
      data-testid="report-schedule-deliveries-card"
    >
      {deliveries.isPending ? (
        <LoadingState variant="table" rows={3} />
      ) : deliveries.isError ? (
        <ErrorState
          error={errorInfo(deliveries.error)}
          onRetry={() => {
            void deliveries.refetch();
          }}
        />
      ) : rows.length === 0 ? (
        <Notice tone="muted">{t('reports:deliveries.none')}</Notice>
      ) : (
        <table className="report-table" data-testid="report-deliveries-table">
          <thead>
            <tr>
              <th>{t('reports:col.time')}</th>
              <th>{t('reports:deliveries.channel')}</th>
              <th>{t('reports:deliveries.status')}</th>
              <th className="report-num">{t('reports:deliveries.attempts')}</th>
            </tr>
          </thead>
          <tbody>
            {rows.map((d) => (
              <tr key={d.delivery_id}>
                <td>{format.dateTime(Date.parse(d.updated_at))}</td>
                <td className="report-name">
                  <SafeText value={d.channel_name ?? null} />
                </td>
                <td>
                  <span
                    className={`report-pill report-pill--${d.status === 'sent' ? 'sent' : d.status === 'pending' ? 'pending' : 'failed'}`}
                  >
                    {t(`reports:deliveries.state.${d.status}`)}
                  </span>
                  {d.error === null ? null : <span className="report-muted"> {d.error}</span>}
                </td>
                <td className="report-num">{d.attempt}</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </Card>
  );
}
