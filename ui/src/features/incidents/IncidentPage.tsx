// SPDX-License-Identifier: Apache-2.0
//
// One incident /incidents/:incidentId (docs/15 §9.20, ADR-0010 C-285 (8)): the header with the
// severity, status and commander controls (operators), the applications (hidden ones counted, never
// named), times and impact; the tabs Timeline (notes and the incident's own changes merged with
// the linked alerts' transitions, the applications' events, commands and captured evidence, with a
// type filter and the note form), Linked alerts, What changed (concrete changes of the hour before
// the start, nearest first) and Postmortem (summary, root cause, postmortem with "Fill draft" and
// the Markdown download). Administrators delete. Every text is rendered as text, never as HTML.
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useId, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate, useParams } from 'react-router';

import { errorInfo, isApiError } from '../../api/errors';
import {
  deleteIncident,
  getIncident,
  incidentKeys,
  INCIDENT_SEVERITIES,
  invalidStateReason,
  limitField,
  listCommanders,
  updateIncident,
  type Incident,
  type IncidentPatch,
  type IncidentSeverity,
  type IncidentStatus,
} from '../../api/incidents';
import { Card } from '../../components/Card';
import { EmptyState } from '../../components/EmptyState';
import { ErrorState } from '../../components/ErrorState';
import { LoadingState } from '../../components/LoadingState';
import { Notice } from '../../components/Notice';
import { PageHeader } from '../../components/PageHeader';
import { SafeText } from '../../components/SafeText';
import { Segmented } from '../../components/Segmented';
import { Select } from '../../components/Select';
import { useFormat } from '../../i18n/format';
import { useAuthStore } from '../../state/authStore';
import { useCan } from '../../state/permissions';
import { AlertDialog } from '../alerts/common/AlertDialog';

import { AffectedEntities, IncidentTeams } from './AffectedEntities';
import { SeverityBadge, StatusBadge } from './badges';
import { EditIncidentDialog } from './EditIncidentDialog';
import { AppNames } from './IncidentsPage';
import { incidentDurationMs, statusActions, useNow } from './model';
import { ChangesTab, LinkedAlertsTab, PostmortemTab, TimelineTab } from './tabs';

import './incidents.css';

type Tab = 'timeline' | 'alerts' | 'changes' | 'postmortem';

export function IncidentPage() {
  const { t } = useTranslation(['common', 'incidents']);
  const { incidentId = '' } = useParams();
  const [tab, setTab] = useState<Tab>('timeline');
  const query = useQuery({
    queryKey: incidentKeys.detail(incidentId),
    queryFn: ({ signal }) => getIncident(incidentId, signal),
    refetchInterval: 30_000,
  });
  const back = (
    <Link to="/incidents" className="incidents-back" data-testid="incident-back">
      {t('incidents:detail.back')}
    </Link>
  );
  if (query.isPending) {
    return (
      <section className="incidents" data-testid="incident-page">
        {back}
        <LoadingState variant="block" />
      </section>
    );
  }
  if (query.isError) {
    const info = errorInfo(query.error);
    return (
      <section className="incidents" data-testid="incident-page">
        {back}
        {info.status === 404 ? (
          <EmptyState title={t('incidents:detail.notFound')} data-testid="incident-not-found" />
        ) : (
          <ErrorState
            error={info}
            onRetry={() => {
              void query.refetch();
            }}
          />
        )}
      </section>
    );
  }
  const incident = query.data;
  return (
    <section
      className="incidents"
      aria-labelledby="incident-title"
      data-testid="incident-page"
      data-status={incident.status}
    >
      {back}
      <PageHeader
        title={
          <span className="incident-heading">
            <span className="incident-heading__name">{incident.name}</span>{' '}
            <SafeText value={incident.title} />
          </span>
        }
        titleId="incident-title"
        meta={
          <span className="incident-heading__meta">
            <SeverityBadge severity={incident.severity} withMeaning />
            <StatusBadge status={incident.status} />
          </span>
        }
        actions={<HeaderActions incident={incident} />}
      />
      <Summary incident={incident} />
      <Segmented
        ariaLabel={t('incidents:detail.tabsLabel')}
        value={tab}
        options={[
          {
            value: 'timeline',
            label: t('incidents:detail.tabs.timeline'),
            'data-testid': 'incident-tab-timeline',
          },
          {
            value: 'alerts',
            label: t('incidents:detail.tabs.alerts', { count: incident.alert_count }),
            'data-testid': 'incident-tab-alerts',
          },
          {
            value: 'changes',
            label: t('incidents:detail.tabs.changes'),
            'data-testid': 'incident-tab-changes',
          },
          {
            value: 'postmortem',
            label: t('incidents:detail.tabs.postmortem'),
            'data-testid': 'incident-tab-postmortem',
          },
        ]}
        onChange={setTab}
        data-testid="incident-tabs"
      />
      {tab === 'timeline' ? <TimelineTab incident={incident} /> : null}
      {tab === 'alerts' ? <LinkedAlertsTab incident={incident} /> : null}
      {tab === 'changes' ? <ChangesTab incident={incident} /> : null}
      {tab === 'postmortem' ? <PostmortemTab incident={incident} /> : null}
    </section>
  );
}

/** Edit (operators) and delete (administrators). */
function HeaderActions({ incident }: { readonly incident: Incident }) {
  const { t } = useTranslation(['common', 'incidents']);
  const canEdit = useCan('incidents.manage');
  const canDelete = useCan('incidents.delete');
  const [editing, setEditing] = useState(false);
  const [deleting, setDeleting] = useState(false);
  return (
    <span className="incident-actions">
      {canEdit ? (
        <button
          type="button"
          className="control-button"
          onClick={() => {
            setEditing(true);
          }}
          data-testid="incident-edit"
        >
          {t('incidents:detail.edit')}
        </button>
      ) : null}
      {canDelete ? (
        <button
          type="button"
          className="control-button control-button--danger"
          onClick={() => {
            setDeleting(true);
          }}
          data-testid="incident-delete"
        >
          {t('incidents:detail.delete')}
        </button>
      ) : null}
      {editing ? (
        <EditIncidentDialog
          incident={incident}
          onClose={() => {
            setEditing(false);
          }}
        />
      ) : null}
      {deleting ? (
        <DeleteDialog
          incident={incident}
          onClose={() => {
            setDeleting(false);
          }}
        />
      ) : null}
    </span>
  );
}

function DeleteDialog({
  incident,
  onClose,
}: {
  readonly incident: Incident;
  readonly onClose: () => void;
}) {
  const { t } = useTranslation(['common', 'incidents']);
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const remove = useMutation({
    mutationFn: () => deleteIncident(incident.incident_id),
    onSuccess: () => {
      void queryClient.invalidateQueries({ queryKey: incidentKeys.all() });
      onClose();
      void navigate('/incidents');
    },
  });
  return (
    <AlertDialog
      open
      size="narrow"
      title={t('incidents:detail.delete')}
      onClose={onClose}
      data-testid="incident-delete-dialog"
      footer={
        <>
          <button type="button" className="control-button" onClick={onClose}>
            {t('incidents:common.cancel')}
          </button>
          <button
            type="button"
            className="control-button control-button--danger"
            disabled={remove.isPending}
            onClick={() => {
              remove.mutate();
            }}
            data-testid="incident-delete-submit"
          >
            {t('incidents:detail.deleteSubmit')}
          </button>
        </>
      }
    >
      <p>{t('incidents:detail.deleteConfirm', { name: incident.name })}</p>
      {remove.isError ? (
        <Notice tone="error" live="assertive">
          {t('incidents:common.failed')}
        </Notice>
      ) : null}
    </AlertDialog>
  );
}

/** The header card: controls, applications, times, impact. */
function Summary({ incident }: { readonly incident: Incident }) {
  const { t } = useTranslation(['common', 'incidents']);
  const format = useFormat();
  const ids = useId();
  const canEdit = useCan('incidents.manage');
  const queryClient = useQueryClient();
  const me = useAuthStore((s) => s.user?.id ?? null);
  const now = useNow();
  const commanders = useQuery({
    queryKey: incidentKeys.commanders(),
    queryFn: ({ signal }) => listCommanders(signal),
    enabled: canEdit,
    staleTime: 60_000,
  });
  const change = useMutation({
    mutationFn: (patch: IncidentPatch) => updateIncident(incident.incident_id, patch),
    onSuccess: (updated) => {
      queryClient.setQueryData(incidentKeys.detail(incident.incident_id), updated);
      void queryClient.invalidateQueries({ queryKey: incidentKeys.all() });
    },
    onError: () => {
      void queryClient.invalidateQueries({ queryKey: incidentKeys.detail(incident.incident_id) });
    },
  });
  const reason = change.isError ? invalidStateReason(change.error) : null;
  const errorKey =
    reason === 'reopen_window_passed'
      ? 'incidents:status.reopenPassed'
      : reason === 'not_allowed'
        ? 'incidents:status.notAllowed'
        : reason !== null
          ? 'incidents:common.conflict'
          : limitField(change.error) === 'incidents'
            ? 'incidents:declare.errors.tooManyOpen'
            : isApiError(change.error) && change.error.status === 400
              ? 'incidents:common.invalid'
              : change.isError
                ? 'incidents:common.failed'
                : null;
  const actions = statusActions(incident.status, incident.reopen_until, now);
  return (
    <Card compact data-testid="incident-summary">
      <dl className="incident-summary">
        <div className="incident-summary__item">
          <dt id={`${ids}-severity`}>{t('incidents:detail.severity')}</dt>
          <dd>
            {canEdit ? (
              <Select
                ariaLabel={t('incidents:detail.severity')}
                value={incident.severity}
                options={INCIDENT_SEVERITIES.map((s) => ({
                  value: s,
                  label: t('incidents:list.severityOption', {
                    severity: s,
                    meaning: t(`incidents:severity.meaning.${s}`),
                  }),
                }))}
                width="md"
                disabled={change.isPending}
                onChange={(severity: IncidentSeverity) => {
                  if (severity !== incident.severity) {
                    change.mutate({ severity });
                  }
                }}
                data-testid="incident-severity-select"
              />
            ) : (
              <SeverityBadge severity={incident.severity} withMeaning />
            )}
          </dd>
        </div>
        <div className="incident-summary__item">
          <dt>{t('incidents:detail.status')}</dt>
          <dd className="incident-summary__status">
            <StatusBadge status={incident.status} />
            {canEdit
              ? actions.map((a) => (
                  <button
                    key={a.action}
                    type="button"
                    className={
                      a.to === 'resolved'
                        ? 'control-button control-button--dense control-button--primary'
                        : 'control-button control-button--dense'
                    }
                    disabled={change.isPending}
                    onClick={() => {
                      change.mutate({ status: a.to satisfies IncidentStatus });
                    }}
                    data-testid={`incident-status-${a.action}`}
                  >
                    {t(`incidents:status.action.${a.action}`)}
                  </button>
                ))
              : null}
            {incident.status === 'resolved' && incident.reopen_until !== null ? (
              <span className="incidents-muted" data-testid="incident-reopen-until">
                {actions.length > 0
                  ? t('incidents:status.reopenUntil', {
                      time: format.dateTime(Date.parse(incident.reopen_until)),
                    })
                  : t('incidents:status.reopenPassed')}
              </span>
            ) : null}
          </dd>
        </div>
        <div className="incident-summary__item">
          <dt>{t('incidents:detail.commander')}</dt>
          <dd className="incident-summary__status">
            {canEdit ? (
              <>
                <Select
                  ariaLabel={t('incidents:detail.commander')}
                  value={incident.commander_id ?? ''}
                  placeholder={t('incidents:detail.unassigned')}
                  options={[
                    ...(incident.commander_id === null
                      ? [{ value: '', label: t('incidents:detail.unassigned') }]
                      : []),
                    ...(commanders.data ?? []).map((c) => ({
                      value: c.id,
                      label: <SafeText value={c.name} />,
                      search: c.name.toLowerCase(),
                    })),
                    ...(incident.commander_id !== null &&
                    !(commanders.data ?? []).some((c) => c.id === incident.commander_id)
                      ? [
                          {
                            value: incident.commander_id,
                            label: <SafeText value={incident.commander_name} />,
                          },
                        ]
                      : []),
                  ]}
                  searchable
                  width="md"
                  disabled={change.isPending}
                  onChange={(id: string) => {
                    if (id !== '' && id !== incident.commander_id) {
                      change.mutate({ commander_id: id });
                    }
                  }}
                  data-testid="incident-commander-select"
                />
                {me !== null && me !== incident.commander_id ? (
                  <button
                    type="button"
                    className="control-button control-button--dense"
                    disabled={change.isPending}
                    onClick={() => {
                      change.mutate({ commander_id: me });
                    }}
                    data-testid="incident-take-command"
                  >
                    {t('incidents:detail.takeCommand')}
                  </button>
                ) : null}
              </>
            ) : incident.commander_name === null ? (
              <span className="incidents-muted">{t('incidents:detail.unassigned')}</span>
            ) : (
              <SafeText value={incident.commander_name} />
            )}
          </dd>
        </div>
        <div className="incident-summary__item">
          <dt>{t('incidents:detail.apps')}</dt>
          <dd data-testid="incident-apps">
            <AppNames apps={incident.apps} restricted={incident.restricted_apps} />
          </dd>
        </div>
        {incident.teams.length === 0 && incident.affected_entities.length === 0 ? null : (
          <>
            <div className="incident-summary__item">
              <dt>{t('incidents:affected.teams')}</dt>
              <dd data-testid="incident-teams">
                <IncidentTeams teams={incident.teams} />
              </dd>
            </div>
            <div className="incident-summary__item incident-summary__item--wide">
              <dt>{t('incidents:affected.title')}</dt>
              <dd data-testid="incident-affected">
                <AffectedEntities entities={incident.affected_entities} />
              </dd>
            </div>
          </>
        )}
        <div className="incident-summary__item">
          <dt>{t('incidents:detail.started')}</dt>
          <dd>
            <time dateTime={incident.started_at}>
              {format.dateTimeWithOffset(Date.parse(incident.started_at))}
            </time>
          </dd>
        </div>
        <div className="incident-summary__item">
          <dt>{t('incidents:detail.duration')}</dt>
          <dd data-testid="incident-duration">
            {format.duration(incidentDurationMs(incident.started_at, incident.resolved_at, now))}
            {incident.resolved_at === null ? (
              <span className="incidents-muted"> {t('incidents:detail.ongoing')}</span>
            ) : null}
          </dd>
        </div>
        {incident.customer_impact_start !== null || incident.customer_impact_end !== null ? (
          <div className="incident-summary__item">
            <dt>{t('incidents:detail.customerImpact')}</dt>
            <dd>
              {t('incidents:detail.customerImpactRange', {
                from:
                  incident.customer_impact_start === null
                    ? t('incidents:detail.unknown')
                    : format.dateTime(Date.parse(incident.customer_impact_start)),
                to:
                  incident.customer_impact_end === null
                    ? t('incidents:detail.unknown')
                    : format.dateTime(Date.parse(incident.customer_impact_end)),
              })}
            </dd>
          </div>
        ) : null}
        <div className="incident-summary__item">
          <dt>{t('incidents:detail.source')}</dt>
          <dd>
            {incident.source === 'auto' ? (
              t('incidents:detail.declaredAuto')
            ) : (
              <>
                {t(`incidents:source.${incident.source}`)}
                {incident.declared_by_name === null ? null : (
                  <span className="incidents-muted">
                    {' '}
                    <SafeText value={incident.declared_by_name} />
                  </span>
                )}
              </>
            )}
          </dd>
        </div>
      </dl>
      {incident.impact === null ? null : (
        <div className="incident-impact" data-testid="incident-impact">
          <h3 className="incident-impact__title">{t('incidents:detail.impact')}</h3>
          <p className="incident-text">{incident.impact}</p>
        </div>
      )}
      {errorKey === null ? null : (
        <Notice tone="error" live="assertive" data-testid="incident-change-error">
          {t(errorKey)}
        </Notice>
      )}
    </Card>
  );
}
