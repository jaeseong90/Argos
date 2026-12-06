// SPDX-License-Identifier: Apache-2.0
//
// Edit an incident (docs/15 §9.20, ADR-0010 C-285 (8), operators): title, impact, start, customer
// impact range, the applications the user sees (hidden ones stay linked and are counted) and the
// channels to notify. Severity, status and commander have their own controls in the header.
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useId, useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';

import { listChannels } from '../../api/alerts';
import { listApps } from '../../api/apps';
import { isApiError } from '../../api/errors';
import {
  APPS_MAX,
  CHANNELS_MAX,
  IMPACT_MAX,
  incidentKeys,
  TITLE_MAX,
  updateIncident,
  type Incident,
  type IncidentPatch,
} from '../../api/incidents';
import { queryKeys } from '../../api/queryKeys';
import { NavIcon } from '../../components/NavIcon';
import { Notice } from '../../components/Notice';
import { SafeText } from '../../components/SafeText';
import { Select } from '../../components/Select';
import { AlertDialog } from '../alerts/common/AlertDialog';

import { charCount, fits, fromLocalInput, toLocalInput } from './model';

export function EditIncidentDialog({
  incident,
  onClose,
}: {
  readonly incident: Incident;
  readonly onClose: () => void;
}) {
  const { t } = useTranslation(['common', 'incidents']);
  const ids = useId();
  const queryClient = useQueryClient();
  const [title, setTitle] = useState(incident.title);
  const [impact, setImpact] = useState(incident.impact ?? '');
  const [started, setStarted] = useState(toLocalInput(incident.started_at));
  const [impactFrom, setImpactFrom] = useState(toLocalInput(incident.customer_impact_start));
  const [impactTo, setImpactTo] = useState(toLocalInput(incident.customer_impact_end));
  const [appIds, setAppIds] = useState<number[]>(incident.apps.map((a) => a.app_id));
  const [channels, setChannels] = useState<string[]>(incident.channels.map((c) => c.channel_id));
  const apps = useQuery({
    queryKey: queryKeys.apps.list(),
    queryFn: () => listApps(),
    staleTime: 60_000,
  });
  const channelList = useQuery({
    queryKey: queryKeys.alerts.channels(),
    queryFn: ({ signal }) => listChannels(signal),
    staleTime: 60_000,
  });
  const appRows = useMemo(() => apps.data?.data ?? [], [apps.data]);
  const titleOk = title.trim() !== '' && fits(title.trim(), TITLE_MAX);
  const impactOk = fits(impact, IMPACT_MAX);
  const save = useMutation({
    mutationFn: () => {
      const patch: IncidentPatch = {
        title: title.trim(),
        impact,
        customer_impact_start: fromLocalInput(impactFrom) ?? '',
        customer_impact_end: fromLocalInput(impactTo) ?? '',
        app_ids: appIds,
        channel_ids: channels,
      };
      const start = fromLocalInput(started);
      if (start !== null && started !== toLocalInput(incident.started_at)) {
        patch.started_at = start;
      }
      return updateIncident(incident.incident_id, patch);
    },
    onSuccess: (updated) => {
      queryClient.setQueryData(incidentKeys.detail(incident.incident_id), updated);
      void queryClient.invalidateQueries({ queryKey: incidentKeys.all() });
      onClose();
    },
  });
  const error = save.isError
    ? isApiError(save.error) && save.error.status === 403
      ? t('incidents:declare.errors.allRequired')
      : isApiError(save.error) && save.error.status === 400
        ? t('incidents:common.invalid')
        : t('incidents:common.failed')
    : null;
  return (
    <AlertDialog
      open
      title={t('incidents:edit.title', { name: incident.name })}
      onClose={onClose}
      data-testid="incident-edit-dialog"
      footer={
        <>
          <button type="button" className="control-button" onClick={onClose}>
            {t('incidents:common.cancel')}
          </button>
          <button
            type="button"
            className="control-button control-button--primary"
            disabled={!titleOk || !impactOk || save.isPending}
            onClick={() => {
              save.mutate();
            }}
            data-testid="incident-edit-submit"
          >
            {save.isPending ? t('incidents:common.saving') : t('incidents:common.save')}
          </button>
        </>
      }
    >
      <div className="incident-form">
        <label className="incident-field" htmlFor={`${ids}-title`}>
          <span className="incident-field__label">{t('incidents:declare.fields.title')}</span>
          <input
            id={`${ids}-title`}
            className="incident-input"
            value={title}
            onChange={(e) => {
              setTitle(e.target.value);
            }}
            data-testid="incident-edit-title"
          />
        </label>
        <label className="incident-field" htmlFor={`${ids}-impact`}>
          <span className="incident-field__label">{t('incidents:declare.fields.impact')}</span>
          <textarea
            id={`${ids}-impact`}
            className="incident-textarea"
            rows={3}
            value={impact}
            onChange={(e) => {
              setImpact(e.target.value);
            }}
            data-testid="incident-edit-impact"
          />
          <span className={impactOk ? 'incidents-muted' : 'incident-field__error'}>
            {t('incidents:common.chars', { count: charCount(impact), max: IMPACT_MAX })}
          </span>
        </label>
        <div className="incident-row">
          <label className="incident-field" htmlFor={`${ids}-started`}>
            <span className="incident-field__label">{t('incidents:detail.started')}</span>
            <input
              id={`${ids}-started`}
              type="datetime-local"
              className="incident-input"
              value={started}
              onChange={(e) => {
                setStarted(e.target.value);
              }}
              data-testid="incident-edit-started"
            />
          </label>
          <label className="incident-field" htmlFor={`${ids}-from`}>
            <span className="incident-field__label">{t('incidents:edit.customerFrom')}</span>
            <input
              id={`${ids}-from`}
              type="datetime-local"
              className="incident-input"
              value={impactFrom}
              onChange={(e) => {
                setImpactFrom(e.target.value);
              }}
              data-testid="incident-edit-impact-from"
            />
          </label>
          <label className="incident-field" htmlFor={`${ids}-to`}>
            <span className="incident-field__label">{t('incidents:edit.customerTo')}</span>
            <input
              id={`${ids}-to`}
              type="datetime-local"
              className="incident-input"
              value={impactTo}
              onChange={(e) => {
                setImpactTo(e.target.value);
              }}
              data-testid="incident-edit-impact-to"
            />
          </label>
        </div>
        <div className="incident-field">
          <span className="incident-field__label">{t('incidents:declare.fields.apps')}</span>
          <ul className="incident-chips" data-testid="incident-edit-apps">
            {appIds.map((id) => {
              const app =
                appRows.find((a) => a.app_id === id) ?? incident.apps.find((a) => a.app_id === id);
              return (
                <li key={id} className="incident-chip">
                  {app === undefined ? (
                    t('incidents:declare.appId', { id })
                  ) : (
                    <SafeText value={app.name} />
                  )}
                  <button
                    type="button"
                    className="incident-chip__remove"
                    aria-label={t('incidents:declare.removeApp')}
                    onClick={() => {
                      setAppIds(appIds.filter((a) => a !== id));
                    }}
                    data-testid={`incident-edit-app-remove-${String(id)}`}
                  >
                    <NavIcon name="close" />
                  </button>
                </li>
              );
            })}
          </ul>
          {appIds.length + incident.restricted_apps < APPS_MAX ? (
            <Select
              ariaLabel={t('incidents:declare.addApp')}
              value={null}
              placeholder={t('incidents:declare.addApp')}
              options={appRows
                .filter((a) => !appIds.includes(a.app_id))
                .map((a) => ({
                  value: a.app_id,
                  label: <SafeText value={a.name} />,
                  search: `${a.name}\u0000${a.env}`.toLowerCase(),
                }))}
              searchable
              width="lg"
              onChange={(value) => {
                setAppIds([...appIds, value]);
              }}
              data-testid="incident-edit-app-add"
            />
          ) : null}
          {incident.restricted_apps > 0 ? (
            <span className="incidents-muted">
              {t('incidents:edit.restrictedStay', { count: incident.restricted_apps })}
            </span>
          ) : null}
        </div>
        <fieldset className="incident-field incident-fieldset">
          <legend className="incident-field__label">
            {t('incidents:declare.fields.channels')}
          </legend>
          {(channelList.data?.data ?? [])
            .filter((c) => c.enabled || channels.includes(c.channel_id))
            .map((c) => (
              <label key={c.channel_id} className="incident-check">
                <input
                  type="checkbox"
                  checked={channels.includes(c.channel_id)}
                  disabled={!channels.includes(c.channel_id) && channels.length >= CHANNELS_MAX}
                  onChange={() => {
                    setChannels(
                      channels.includes(c.channel_id)
                        ? channels.filter((x) => x !== c.channel_id)
                        : [...channels, c.channel_id],
                    );
                  }}
                  data-testid={`incident-edit-channel-${c.channel_id}`}
                />
                <SafeText value={c.name} />
              </label>
            ))}
        </fieldset>
        {error === null ? null : (
          <Notice tone="error" live="assertive" data-testid="incident-edit-error">
            {error}
          </Notice>
        )}
      </div>
    </AlertDialog>
  );
}
