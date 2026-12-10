// SPDX-License-Identifier: Apache-2.0
//
// The tabs of one incident (docs/15 §9.20, ADR-0010 C-285 (8)): Timeline (entry type filter, the
// merged entries in time order, the note form), Linked alerts, What changed and Postmortem. Note
// texts, the incident's texts and every collected name are rendered as text with their line
// breaks (white-space: pre-wrap), never as HTML.
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import type { TFunction } from 'i18next';
import { useId, useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import { errorInfo, isApiError } from '../../api/errors';
import {
  addIncidentNote,
  deleteIncidentNote,
  detachIncidentAlert,
  getIncidentAlerts,
  getIncidentChanges,
  getIncidentTimeline,
  getPostmortemDraft,
  incidentKeys,
  limitField,
  LONG_TEXT_MAX,
  NOTE_MAX,
  postmortemDownloadHref,
  updateIncident,
  type Incident,
  type IncidentChange,
  type IncidentLinkedAlert,
  type IncidentTimelineEntry,
} from '../../api/incidents';
import { Card } from '../../components/Card';
import { DataTable, type DataTableColumn } from '../../components/DataTable';
import { EmptyState } from '../../components/EmptyState';
import { ErrorState } from '../../components/ErrorState';
import { LoadingState } from '../../components/LoadingState';
import { Notice } from '../../components/Notice';
import { safeHref } from '../../components/safeHref';
import { SafeText } from '../../components/SafeText';
import { useFormat } from '../../i18n/format';
import { useAuthStore } from '../../state/authStore';
import { useCan } from '../../state/permissions';

import { DatabaseEntryText } from './DatabaseEntryText';
import {
  charCount,
  countByType,
  filterTimeline,
  fits,
  fromLocalInput,
  TIMELINE_TYPES,
  withDraft,
  type TimelineType,
} from './model';

// --- timeline -------------------------------------------------------------------------------------

export function TimelineTab({ incident }: { readonly incident: Incident }) {
  const { t } = useTranslation(['common', 'incidents']);
  const format = useFormat();
  const canNote = useCan('incidents.manage');
  const [types, setTypes] = useState<ReadonlySet<TimelineType>>(new Set());
  const timeline = useQuery({
    queryKey: incidentKeys.timeline(incident.incident_id),
    queryFn: ({ signal }) => getIncidentTimeline(incident.incident_id, signal),
    refetchInterval: incident.status === 'resolved' ? false : 30_000,
  });
  const entries = useMemo(() => timeline.data?.data ?? [], [timeline.data]);
  const counts = useMemo(() => countByType(entries), [entries]);
  const shown = useMemo(() => filterTimeline(entries, types), [entries, types]);
  const meta = timeline.data?.meta;
  return (
    <Card
      title={t('incidents:detail.tabs.timeline')}
      description={
        meta?.from !== undefined && meta.to !== undefined
          ? t('incidents:timeline.window', {
              from: format.dateTime(Date.parse(meta.from)),
              to: format.dateTime(Date.parse(meta.to)),
            })
          : undefined
      }
      data-testid="incident-timeline"
    >
      <div
        className="incident-filter"
        role="group"
        aria-label={t('incidents:timeline.filter')}
        data-testid="incident-timeline-filter"
      >
        {TIMELINE_TYPES.map((type) => {
          const pressed = types.has(type);
          return (
            <button
              key={type}
              type="button"
              className={
                pressed
                  ? 'incident-filter__chip incident-filter__chip--on'
                  : 'incident-filter__chip'
              }
              aria-pressed={pressed}
              onClick={() => {
                const next = new Set(types);
                if (pressed) {
                  next.delete(type);
                } else {
                  next.add(type);
                }
                setTypes(next);
              }}
              data-testid={`incident-timeline-type-${type}`}
            >
              {t(`incidents:timeline.types.${type}`)}
              <span className="incident-filter__count">{format.number(counts[type])}</span>
            </button>
          );
        })}
      </div>
      {canNote ? <NoteForm incident={incident} /> : null}
      {timeline.isPending ? (
        <LoadingState variant="table" rows={6} />
      ) : timeline.isError ? (
        <ErrorState
          error={errorInfo(timeline.error)}
          onRetry={() => {
            void timeline.refetch();
          }}
        />
      ) : shown.length === 0 ? (
        <EmptyState title={t('incidents:timeline.empty')} compact />
      ) : (
        <ol className="incident-timeline" data-testid="incident-timeline-list">
          {shown.map((entry) => (
            <TimelineItem
              key={`${entry.type}:${entry.entry_id}`}
              incident={incident}
              entry={entry}
            />
          ))}
        </ol>
      )}
      {meta?.truncated === true ? (
        <Notice tone="info">{t('incidents:timeline.truncated')}</Notice>
      ) : null}
    </Card>
  );
}

function TimelineItem({
  incident,
  entry,
}: {
  readonly incident: Incident;
  readonly entry: IncidentTimelineEntry;
}) {
  const { t } = useTranslation(['common', 'incidents']);
  const format = useFormat();
  const queryClient = useQueryClient();
  const me = useAuthStore((s) => s.user?.id ?? null);
  const admin = useCan('incidents.delete');
  const remove = useMutation({
    mutationFn: () => deleteIncidentNote(incident.incident_id, entry.entry_id),
    onSuccess: () => {
      void queryClient.invalidateQueries({ queryKey: incidentKeys.timeline(incident.incident_id) });
      void queryClient.invalidateQueries({ queryKey: incidentKeys.detail(incident.incident_id) });
    },
  });
  const canDelete = entry.type === 'note' && (admin || (me !== null && me === entry.author_id));
  return (
    <li
      className={`incident-timeline__item incident-timeline__item--${entry.type}`}
      data-testid="incident-timeline-entry"
      data-type={entry.type}
      data-kind={entry.kind}
    >
      <time className="incident-timeline__time" dateTime={entry.ts}>
        {format.dateTime(Date.parse(entry.ts))}
      </time>
      <span className="incident-timeline__type">
        {t(`incidents:timeline.types.${typeKey(entry.type)}`)}
      </span>
      <div className="incident-timeline__body">
        <EntryText entry={entry} />
        {entry.type === 'note' && entry.text !== null ? (
          <p className="incident-text" data-testid="incident-note-text">
            {entry.text}
          </p>
        ) : null}
        <span className="incidents-muted">
          {entry.app_name === null ? null : <SafeText value={entry.app_name} />}
          {entry.instance_name === null ? null : (
            <>
              {' '}
              <SafeText value={entry.instance_name} />
            </>
          )}
          {entry.actor === null ? null : (
            <>
              {' '}
              {t('incidents:timeline.by')} <SafeText value={entry.actor} />
            </>
          )}
        </span>
      </div>
      {canDelete ? (
        <button
          type="button"
          className="control-button control-button--dense"
          disabled={remove.isPending}
          onClick={() => {
            remove.mutate();
          }}
          data-testid="incident-note-delete"
        >
          {t('incidents:timeline.note.delete')}
        </button>
      ) : null}
    </li>
  );
}

function typeKey(type: string): TimelineType {
  return (TIMELINE_TYPES as readonly string[]).includes(type) ? (type as TimelineType) : 'event';
}

/** The one-line description of an entry (server values and names only). */
function EntryText({ entry }: { readonly entry: IncidentTimelineEntry }) {
  const { t } = useTranslation(['common', 'incidents']);
  const d = entry.detail;
  switch (entry.type) {
    case 'note':
      return null;
    case 'incident':
      switch (entry.kind) {
        case 'declared':
          return (
            <span>{t('incidents:timeline.entry.declared', { severity: d.severity ?? '' })}</span>
          );
        case 'status':
          return (
            <span>
              {t('incidents:timeline.entry.status', {
                to: t(`incidents:status.${statusKey(d.to)}`),
              })}
            </span>
          );
        case 'severity':
          return (
            <span>
              {t('incidents:timeline.entry.severity', { from: d.from ?? '', to: d.to ?? '' })}
            </span>
          );
        case 'commander':
          return (
            <span>
              {t('incidents:timeline.entry.commander')} <SafeText value={d.to_name ?? null} />
            </span>
          );
        case 'apps':
          return <span>{t('incidents:timeline.entry.apps')}</span>;
        case 'alert_attached':
          return (
            <span>
              {d.auto === 'true'
                ? t('incidents:timeline.entry.alertAttachedAuto')
                : t('incidents:timeline.entry.alertAttached')}
            </span>
          );
        case 'alert_detached':
          return <span>{t('incidents:timeline.entry.alertDetached')}</span>;
        case 'notification':
          return (
            <span>
              {t('incidents:timeline.entry.notification', {
                sent: Number(d.channels_sent ?? 0) + Number(d.emails_sent ?? 0),
                failed: Number(d.channels_failed ?? 0) + Number(d.emails_failed ?? 0),
              })}
            </span>
          );
        default:
          return <span>{entry.kind}</span>;
      }
    case 'alert':
      return (
        <span>
          {t('incidents:timeline.entry.alert')} <SafeText value={entry.rule_name} />{' '}
          <span className={`alerts-severity--${entry.severity ?? 'warn'}`}>{entry.to_state}</span>
        </span>
      );
    case 'event':
      return <span>{eventText(t, entry)}</span>;
    case 'command':
      return (
        <span>
          {t('incidents:timeline.entry.command', { kind: entry.kind, status: entry.status ?? '' })}
        </span>
      );
    case 'database':
      return <DatabaseEntryText entry={entry} />;
    case 'evidence':
      return (
        <span>
          {d.skip_reason === undefined
            ? t('incidents:timeline.entry.evidence', { kind: entry.kind })
            : t('incidents:timeline.entry.evidenceSkipped', {
                kind: entry.kind,
                reason: d.skip_reason,
              })}
        </span>
      );
    default:
      return <span>{entry.kind}</span>;
  }
}

function statusKey(value: string | undefined): 'active' | 'stable' | 'resolved' {
  return value === 'stable' || value === 'resolved' ? value : 'active';
}

type Translate = TFunction<['common', 'incidents']>;

function eventText(t: Translate, entry: IncidentTimelineEntry): string {
  switch (entry.kind) {
    case 'deploy':
      return entry.version === null
        ? t('incidents:timeline.event.deploy')
        : t('incidents:timeline.event.deployVersion', { version: entry.version });
    case 'config':
      return t('incidents:timeline.event.config');
    case 'kill_switch':
      return t('incidents:timeline.event.killSwitch');
    case 'crash':
      return t('incidents:timeline.event.crash');
    case 'state':
      return t('incidents:timeline.event.state', { to: entry.detail.to ?? '' });
    case 'start':
      return entry.instance_id === null
        ? t('incidents:timeline.event.serverStart')
        : t('incidents:timeline.event.agentStart');
    case 'stop':
      return entry.instance_id === null
        ? t('incidents:timeline.event.serverStop')
        : t('incidents:timeline.event.agentStop');
    case 'maintenance':
      return t('incidents:timeline.event.maintenance');
    case 'retention_emergency':
      return t('incidents:timeline.event.retentionEmergency');
    default:
      return t('incidents:timeline.event.other');
  }
}

function NoteForm({ incident }: { readonly incident: Incident }) {
  const { t } = useTranslation(['common', 'incidents']);
  const ids = useId();
  const queryClient = useQueryClient();
  const [text, setText] = useState('');
  const [time, setTime] = useState('');
  const ok = text.trim() !== '' && fits(text, NOTE_MAX);
  const add = useMutation({
    mutationFn: () =>
      addIncidentNote(incident.incident_id, text, fromLocalInput(time) ?? undefined),
    onSuccess: () => {
      setText('');
      setTime('');
      void queryClient.invalidateQueries({ queryKey: incidentKeys.timeline(incident.incident_id) });
      void queryClient.invalidateQueries({ queryKey: incidentKeys.detail(incident.incident_id) });
    },
  });
  const error = add.isError
    ? limitField(add.error) === 'notes'
      ? t('incidents:timeline.note.limit')
      : isApiError(add.error) && add.error.status === 400
        ? t('incidents:timeline.note.invalid')
        : t('incidents:common.failed')
    : null;
  return (
    <form
      className="incident-note-form"
      onSubmit={(event) => {
        event.preventDefault();
        if (ok) {
          add.mutate();
        }
      }}
      data-testid="incident-note-form"
    >
      <label className="incident-field incident-field--grow" htmlFor={`${ids}-note`}>
        <span className="incident-field__label">{t('incidents:timeline.note.add')}</span>
        <textarea
          id={`${ids}-note`}
          className="incident-textarea"
          rows={2}
          value={text}
          placeholder={t('incidents:timeline.note.placeholder')}
          onChange={(e) => {
            setText(e.target.value);
          }}
          data-testid="incident-note-text-input"
        />
        <span className={fits(text, NOTE_MAX) ? 'incidents-muted' : 'incident-field__error'}>
          {t('incidents:common.chars', { count: charCount(text), max: NOTE_MAX })}
        </span>
      </label>
      <label className="incident-field" htmlFor={`${ids}-time`}>
        <span className="incident-field__label">{t('incidents:timeline.note.time')}</span>
        <input
          id={`${ids}-time`}
          type="datetime-local"
          className="incident-input"
          value={time}
          onChange={(e) => {
            setTime(e.target.value);
          }}
          data-testid="incident-note-time"
        />
      </label>
      <button
        type="submit"
        className="control-button control-button--primary"
        disabled={!ok || add.isPending}
        data-testid="incident-note-submit"
      >
        {t('incidents:timeline.note.submit')}
      </button>
      {error === null ? null : (
        <Notice tone="error" live="assertive" data-testid="incident-note-error">
          {error}
        </Notice>
      )}
    </form>
  );
}

// --- linked alerts --------------------------------------------------------------------------------

export function LinkedAlertsTab({ incident }: { readonly incident: Incident }) {
  const { t } = useTranslation(['common', 'incidents']);
  const format = useFormat();
  const canEdit = useCan('incidents.manage');
  const queryClient = useQueryClient();
  const alerts = useQuery({
    queryKey: incidentKeys.alerts(incident.incident_id),
    queryFn: ({ signal }) => getIncidentAlerts(incident.incident_id, signal),
  });
  const detach = useMutation({
    mutationFn: (eventId: string) => detachIncidentAlert(incident.incident_id, eventId),
    onSuccess: () => {
      void queryClient.invalidateQueries({ queryKey: incidentKeys.alerts(incident.incident_id) });
      void queryClient.invalidateQueries({ queryKey: incidentKeys.timeline(incident.incident_id) });
      void queryClient.invalidateQueries({ queryKey: incidentKeys.detail(incident.incident_id) });
    },
  });
  const columns: DataTableColumn<IncidentLinkedAlert>[] = [
    {
      id: 'rule',
      header: t('incidents:alerts.columns.rule'),
      value: (row) => row.rule_name ?? '',
      width: 260,
      render: (row) => (
        <Link
          to={`/alerts?alert=${encodeURIComponent(row.event_id)}`}
          data-testid="incident-alert-link"
        >
          <SafeText value={row.rule_name ?? row.rule_id} />
        </Link>
      ),
    },
    {
      id: 'severity',
      header: t('incidents:alerts.columns.severity'),
      value: (row) => row.severity ?? '',
      width: 100,
      render: (row) =>
        row.severity === null ? null : (
          <span className={`alerts-severity--${row.severity}`}>
            {t(`incidents:alerts.severity.${row.severity}`)}
          </span>
        ),
    },
    {
      id: 'app',
      header: t('incidents:alerts.columns.app'),
      value: (row) => row.app_name ?? '',
      width: 180,
      render: (row) => (
        <span>
          <SafeText value={row.app_name ?? null} />
          {row.target_kind === 'instance' && row.target_name !== null ? (
            <span className="incidents-muted">
              {' '}
              <SafeText value={row.target_name} />
            </span>
          ) : null}
        </span>
      ),
    },
    {
      id: 'fired',
      header: t('incidents:alerts.columns.fired'),
      value: (row) => Date.parse(row.event_ts),
      sortable: true,
      width: 170,
      timeZone: true,
      render: (row) => (
        <time dateTime={row.event_ts}>{format.dateTime(Date.parse(row.event_ts))}</time>
      ),
    },
    {
      id: 'state',
      header: t('incidents:alerts.columns.state'),
      value: (row) => row.current_state ?? '',
      width: 110,
      render: (row) => row.current_state ?? '',
    },
    {
      id: 'linked',
      header: t('incidents:alerts.columns.linked'),
      value: (row) => (row.auto ? 1 : 0),
      width: 130,
      render: (row) =>
        row.auto ? (
          <span>{t('incidents:alerts.auto')}</span>
        ) : (
          <span>
            {t('incidents:alerts.manual')}
            {row.attached_by_name === null ? null : (
              <span className="incidents-muted">
                {' '}
                <SafeText value={row.attached_by_name} />
              </span>
            )}
          </span>
        ),
    },
    ...(canEdit
      ? [
          {
            id: 'actions',
            header: t('incidents:alerts.columns.actions'),
            value: () => null,
            width: 100,
            render: (row: IncidentLinkedAlert) => (
              <button
                type="button"
                className="control-button control-button--dense"
                disabled={detach.isPending}
                onClick={() => {
                  detach.mutate(row.event_id);
                }}
                data-testid={`incident-alert-detach-${row.event_id}`}
              >
                {t('incidents:alerts.detach')}
              </button>
            ),
          } satisfies DataTableColumn<IncidentLinkedAlert>,
        ]
      : []),
  ];
  return (
    <Card
      title={t('incidents:detail.tabs.alerts', { count: incident.alert_count })}
      description={t('incidents:alerts.hint')}
      flush={(alerts.data ?? []).length > 0}
      data-testid="incident-alerts"
    >
      <DataTable
        tableId="incident-alerts"
        caption={t('incidents:alerts.caption')}
        columns={columns}
        rows={alerts.data ?? []}
        rowKey={(row) => row.event_id}
        loading={alerts.isPending}
        error={alerts.isError ? errorInfo(alerts.error) : null}
        onRetry={() => {
          void alerts.refetch();
        }}
        empty={{ title: t('incidents:alerts.empty'), compact: true }}
      />
    </Card>
  );
}

// --- what changed ---------------------------------------------------------------------------------

export function ChangesTab({ incident }: { readonly incident: Incident }) {
  const { t } = useTranslation(['common', 'incidents']);
  const format = useFormat();
  const changes = useQuery({
    queryKey: incidentKeys.changes(incident.incident_id),
    queryFn: ({ signal }) => getIncidentChanges(incident.incident_id, signal),
  });
  const rows = changes.data?.data ?? [];
  return (
    <Card
      title={t('incidents:detail.tabs.changes')}
      description={t('incidents:changes.hint')}
      data-testid="incident-changes"
    >
      {changes.isPending ? (
        <LoadingState variant="table" rows={4} />
      ) : changes.isError ? (
        <ErrorState
          error={errorInfo(changes.error)}
          onRetry={() => {
            void changes.refetch();
          }}
        />
      ) : rows.length === 0 ? (
        <EmptyState title={t('incidents:changes.empty')} compact />
      ) : (
        <ol className="incident-changes" data-testid="incident-changes-list">
          {rows.map((c) => (
            <li
              key={c.change_id}
              className="incident-changes__item"
              data-testid="incident-change"
              data-kind={c.kind}
            >
              <span className="incident-changes__before">
                {t('incidents:changes.before', {
                  time: format.duration(c.seconds_before * 1000),
                })}
              </span>
              <time className="incidents-muted" dateTime={c.ts}>
                {format.dateTime(Date.parse(c.ts))}
              </time>
              <span className="incident-changes__what">
                <ChangeText change={c} />
              </span>
            </li>
          ))}
        </ol>
      )}
    </Card>
  );
}

function ChangeText({ change }: { readonly change: IncidentChange }) {
  const { t } = useTranslation(['common', 'incidents']);
  return (
    <>
      <strong>{t(`incidents:changes.kind.${change.kind}`)}</strong>
      {change.kind === 'deploy' && change.version !== null ? (
        <>
          {' '}
          <SafeText value={change.version} mono />
        </>
      ) : null}
      {change.rule_name === null ? null : (
        <>
          {' '}
          <SafeText value={change.rule_name} />
        </>
      )}
      {change.app_name === null ? null : (
        <span className="incidents-muted">
          {' '}
          <SafeText value={change.app_name} />
        </span>
      )}
      {change.instance_name === null ? null : (
        <span className="incidents-muted">
          {' '}
          <SafeText value={change.instance_name} />
        </span>
      )}
      {change.actor === null ? null : (
        <span className="incidents-muted">
          {' '}
          {t('incidents:timeline.by')} <SafeText value={change.actor} />
        </span>
      )}
    </>
  );
}

// --- postmortem -----------------------------------------------------------------------------------

export function PostmortemTab({ incident }: { readonly incident: Incident }) {
  const { t } = useTranslation(['common', 'incidents']);
  const canEdit = useCan('incidents.manage');
  const queryClient = useQueryClient();
  const [summary, setSummary] = useState(incident.summary ?? '');
  const [rootCause, setRootCause] = useState(incident.root_cause ?? '');
  const [postmortem, setPostmortem] = useState(incident.postmortem ?? '');
  const dirty =
    summary !== (incident.summary ?? '') ||
    rootCause !== (incident.root_cause ?? '') ||
    postmortem !== (incident.postmortem ?? '');
  const valid =
    fits(summary, LONG_TEXT_MAX) &&
    fits(rootCause, LONG_TEXT_MAX) &&
    fits(postmortem, LONG_TEXT_MAX);
  const draft = useMutation({
    mutationFn: () => getPostmortemDraft(incident.incident_id),
    onSuccess: (text) => {
      setPostmortem((current) => withDraft(current, text));
    },
  });
  const save = useMutation({
    mutationFn: () =>
      updateIncident(incident.incident_id, {
        summary,
        root_cause: rootCause,
        postmortem,
      }),
    onSuccess: (updated) => {
      queryClient.setQueryData(incidentKeys.detail(incident.incident_id), updated);
    },
  });
  return (
    <Card
      title={t('incidents:detail.tabs.postmortem')}
      description={t('incidents:postmortem.hint')}
      actions={
        <span className="incident-actions">
          {canEdit ? (
            <button
              type="button"
              className="control-button"
              disabled={draft.isPending}
              onClick={() => {
                draft.mutate();
              }}
              data-testid="incident-postmortem-draft"
            >
              {t('incidents:postmortem.fillDraft')}
            </button>
          ) : null}
          <a
            className="control-button"
            href={safeHref(postmortemDownloadHref(incident.incident_id))}
            download
            data-testid="incident-postmortem-download"
          >
            {t('incidents:postmortem.download')}
          </a>
        </span>
      }
      data-testid="incident-postmortem"
    >
      <div className="incident-form">
        <TextBlock
          label={t('incidents:postmortem.summary')}
          value={summary}
          onChange={setSummary}
          rows={4}
          editable={canEdit}
          data-testid="incident-summary-text"
        />
        <TextBlock
          label={t('incidents:postmortem.rootCause')}
          value={rootCause}
          onChange={setRootCause}
          rows={4}
          editable={canEdit}
          data-testid="incident-root-cause-text"
        />
        <TextBlock
          label={t('incidents:postmortem.body')}
          value={postmortem}
          onChange={setPostmortem}
          rows={16}
          editable={canEdit}
          data-testid="incident-postmortem-text"
        />
        {canEdit ? (
          <div className="incident-actions">
            <button
              type="button"
              className="control-button control-button--primary"
              disabled={!dirty || !valid || save.isPending}
              onClick={() => {
                save.mutate();
              }}
              data-testid="incident-postmortem-save"
            >
              {save.isPending ? t('incidents:common.saving') : t('incidents:common.save')}
            </button>
            {save.isSuccess && !dirty ? (
              <span className="incidents-muted" role="status">
                {t('incidents:postmortem.saved')}
              </span>
            ) : null}
          </div>
        ) : null}
        {save.isError || draft.isError ? (
          <Notice tone="error" live="assertive" data-testid="incident-postmortem-error">
            {t('incidents:common.failed')}
          </Notice>
        ) : null}
      </div>
    </Card>
  );
}

/** One long text of the postmortem: an editor for operators, the text for everybody else. */
function TextBlock({
  label,
  value,
  onChange,
  rows,
  editable,
  'data-testid': testId,
}: {
  readonly label: string;
  readonly value: string;
  readonly onChange: (value: string) => void;
  readonly rows: number;
  readonly editable: boolean;
  readonly 'data-testid': string;
}) {
  const { t } = useTranslation(['common', 'incidents']);
  const id = useId();
  return (
    <label className="incident-field incident-field--grow" htmlFor={id}>
      <span className="incident-field__label">{label}</span>
      {editable ? (
        <>
          <textarea
            id={id}
            className="incident-textarea incident-textarea--mono"
            rows={rows}
            value={value}
            onChange={(e) => {
              onChange(e.target.value);
            }}
            data-testid={testId}
          />
          <span
            className={fits(value, LONG_TEXT_MAX) ? 'incidents-muted' : 'incident-field__error'}
          >
            {t('incidents:common.chars', { count: charCount(value), max: LONG_TEXT_MAX })}
          </span>
        </>
      ) : value.trim() === '' ? (
        <span id={id} className="incidents-muted">
          {t('incidents:postmortem.empty')}
        </span>
      ) : (
        <p id={id} className="incident-text" data-testid={testId}>
          {value}
        </p>
      )}
    </label>
  );
}
