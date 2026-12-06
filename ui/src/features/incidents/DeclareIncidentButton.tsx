// SPDX-License-Identifier: Apache-2.0
//
// "Declare incident" (docs/15 §9.20, ADR-0010 C-285 (8)): a button that opens the declaration
// dialog, for operators and administrators only (the server answers 403 to anybody else). From an
// alert (the alert history row, the alert detail) the dialog starts with the rule's name as title,
// critical as SEV2 and warn as SEV3, the alert's application, and links the alert. Fields: title,
// severity with its fixed meaning, applications (at most 20 of the ones the user sees), commander
// (default: the user), impact, channels to notify (at most 10). On success the incident opens.
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useId, useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router';

import { listChannels } from '../../api/alerts';
import { listApps } from '../../api/apps';
import { errorInfo, isApiError } from '../../api/errors';
import {
  APPS_MAX,
  CHANNELS_MAX,
  declareIncident,
  IMPACT_MAX,
  incidentKeys,
  INCIDENT_SEVERITIES,
  limitField,
  listCommanders,
  TITLE_MAX,
  type IncidentSeverity,
} from '../../api/incidents';
import { queryKeys } from '../../api/queryKeys';
import { NavIcon } from '../../components/NavIcon';
import { Notice } from '../../components/Notice';
import { SafeText } from '../../components/SafeText';
import { Segmented } from '../../components/Segmented';
import { Select } from '../../components/Select';
import { useCan } from '../../state/permissions';
import { AlertDialog } from '../alerts/common/AlertDialog';

import { charCount, fits, severityOfAlert } from './model';

/** The alert an incident is declared from. */
export interface DeclareFromAlert {
  readonly eventId: string;
  /** The rule's name (the default title). */
  readonly ruleName: string;
  /** `warn` or `critical` (critical is SEV2, warn SEV3). */
  readonly severity: string | null;
  /** The alert's application, or null for a server alert. */
  readonly appId: number | null;
}

export interface DeclareIncidentButtonProps {
  /** Declared from this alert (prefilled and linked). */
  readonly alert?: DeclareFromAlert | undefined;
  /** The primary style (the incident list header). */
  readonly primary?: boolean;
  /** The dense style (a table row). */
  readonly dense?: boolean;
  readonly 'data-testid'?: string;
}

export function DeclareIncidentButton({
  alert,
  primary = false,
  dense = false,
  'data-testid': testId = 'declare-incident',
}: DeclareIncidentButtonProps) {
  const { t } = useTranslation(['common', 'incidents']);
  const allowed = useCan('incidents.manage');
  const [open, setOpen] = useState(false);
  if (!allowed) {
    return null;
  }
  const classes = ['control-button'];
  if (primary) {
    classes.push('control-button--primary');
  }
  if (dense) {
    classes.push('control-button--dense');
  }
  return (
    <>
      <button
        type="button"
        className={classes.join(' ')}
        onClick={() => {
          setOpen(true);
        }}
        data-testid={testId}
      >
        {t('incidents:declare.button')}
      </button>
      {open ? (
        <DeclareIncidentDialog
          alert={alert}
          onClose={() => {
            setOpen(false);
          }}
        />
      ) : null}
    </>
  );
}

export function DeclareIncidentDialog({
  alert,
  onClose,
}: {
  readonly alert?: DeclareFromAlert | undefined;
  readonly onClose: () => void;
}) {
  const { t } = useTranslation(['common', 'incidents']);
  const ids = useId();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const [title, setTitle] = useState(alert?.ruleName ?? '');
  const [severity, setSeverity] = useState<IncidentSeverity>(
    alert === undefined ? 'SEV3' : severityOfAlert(alert.severity),
  );
  const [appIds, setAppIds] = useState<number[]>(
    alert?.appId === null || alert?.appId === undefined ? [] : [alert.appId],
  );
  const [commander, setCommander] = useState<string>('');
  const [impact, setImpact] = useState('');
  const [channels, setChannels] = useState<string[]>([]);
  const apps = useQuery({
    queryKey: queryKeys.apps.list(),
    queryFn: () => listApps(),
    staleTime: 60_000,
  });
  const commanders = useQuery({
    queryKey: incidentKeys.commanders(),
    queryFn: ({ signal }) => listCommanders(signal),
    staleTime: 60_000,
  });
  const channelList = useQuery({
    queryKey: queryKeys.alerts.channels(),
    queryFn: ({ signal }) => listChannels(signal),
    staleTime: 60_000,
  });
  const appRows = useMemo(() => apps.data?.data ?? [], [apps.data]);
  const appOptions = useMemo(
    () =>
      [...appRows]
        .filter((a) => !appIds.includes(a.app_id))
        .sort((a, b) => a.name.localeCompare(b.name) || a.env.localeCompare(b.env))
        .map((a) => ({
          value: a.app_id,
          label: (
            <span>
              <SafeText value={a.name} />{' '}
              <span className="incidents-muted">
                <SafeText value={a.env} />
              </span>
            </span>
          ),
          search: `${a.name}\u0000${a.env}`.toLowerCase(),
        })),
    [appRows, appIds],
  );
  const titleOk = title.trim() !== '' && fits(title.trim(), TITLE_MAX);
  const impactOk = fits(impact, IMPACT_MAX);
  const declare = useMutation({
    mutationFn: () =>
      declareIncident({
        title: title.trim(),
        severity,
        appIds,
        commanderId: commander === '' ? undefined : commander,
        impact,
        channelIds: channels,
        alertEventId: alert?.eventId,
      }),
    onSuccess: (incident) => {
      void queryClient.invalidateQueries({ queryKey: incidentKeys.all() });
      onClose();
      void navigate(`/incidents/${encodeURIComponent(incident.incident_id)}`);
    },
  });
  const error = declare.isError ? declareError(declare.error) : null;
  return (
    <AlertDialog
      open
      title={t('incidents:declare.title')}
      onClose={onClose}
      data-testid="declare-incident-dialog"
      footer={
        <>
          <button type="button" className="control-button" onClick={onClose}>
            {t('incidents:common.cancel')}
          </button>
          <button
            type="button"
            className="control-button control-button--primary"
            disabled={!titleOk || !impactOk || declare.isPending}
            onClick={() => {
              declare.mutate();
            }}
            data-testid="declare-incident-submit"
          >
            {declare.isPending ? t('incidents:declare.busy') : t('incidents:declare.submit')}
          </button>
        </>
      }
    >
      <div className="incident-form">
        {alert !== undefined ? (
          <p className="incidents-muted" data-testid="declare-incident-from-alert">
            {t('incidents:declare.fromAlert')} <SafeText value={alert.ruleName} />
          </p>
        ) : null}
        <label className="incident-field" htmlFor={`${ids}-title`}>
          <span className="incident-field__label">{t('incidents:declare.fields.title')}</span>
          <input
            id={`${ids}-title`}
            className="incident-input"
            value={title}
            maxLength={TITLE_MAX + 50}
            onChange={(e) => {
              setTitle(e.target.value);
            }}
            data-testid="declare-incident-title"
          />
          <span className="incidents-muted">
            {t('incidents:common.chars', { count: charCount(title.trim()), max: TITLE_MAX })}
          </span>
        </label>
        <div className="incident-field">
          <span className="incident-field__label">{t('incidents:declare.fields.severity')}</span>
          <Segmented
            ariaLabel={t('incidents:declare.fields.severity')}
            value={severity}
            options={INCIDENT_SEVERITIES.map((s) => ({
              value: s,
              label: s,
              'data-testid': `declare-incident-severity-${s}`,
            }))}
            onChange={setSeverity}
            data-testid="declare-incident-severity"
          />
          <span className="incidents-muted" data-testid="declare-incident-severity-meaning">
            {t(`incidents:severity.meaning.${severity}`)}
          </span>
        </div>
        <div className="incident-field">
          <span className="incident-field__label">{t('incidents:declare.fields.apps')}</span>
          <ul className="incident-chips" data-testid="declare-incident-apps">
            {appIds.map((id) => {
              const app = appRows.find((a) => a.app_id === id);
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
                    data-testid={`declare-incident-app-remove-${String(id)}`}
                  >
                    <NavIcon name="close" />
                  </button>
                </li>
              );
            })}
          </ul>
          {appIds.length < APPS_MAX ? (
            <Select
              ariaLabel={t('incidents:declare.addApp')}
              value={null}
              placeholder={t('incidents:declare.addApp')}
              options={appOptions}
              searchable
              width="lg"
              onChange={(value) => {
                setAppIds([...appIds, value]);
              }}
              data-testid="declare-incident-app-add"
            />
          ) : null}
          <span className="incidents-muted">{t('incidents:declare.appsHint')}</span>
        </div>
        <div className="incident-field">
          <span className="incident-field__label">{t('incidents:declare.fields.commander')}</span>
          <Select
            ariaLabel={t('incidents:declare.fields.commander')}
            value={commander}
            options={[
              { value: '', label: t('incidents:declare.commanderMe') },
              ...(commanders.data ?? []).map((c) => ({
                value: c.id,
                label: <SafeText value={c.name} />,
                search: c.name.toLowerCase(),
              })),
            ]}
            searchable
            width="lg"
            onChange={setCommander}
            data-testid="declare-incident-commander"
          />
        </div>
        <label className="incident-field" htmlFor={`${ids}-impact`}>
          <span className="incident-field__label">{t('incidents:declare.fields.impact')}</span>
          <textarea
            id={`${ids}-impact`}
            className="incident-textarea"
            rows={3}
            value={impact}
            placeholder={t('incidents:declare.impactPlaceholder')}
            onChange={(e) => {
              setImpact(e.target.value);
            }}
            data-testid="declare-incident-impact"
          />
          <span className={impactOk ? 'incidents-muted' : 'incident-field__error'}>
            {t('incidents:common.chars', { count: charCount(impact), max: IMPACT_MAX })}
          </span>
        </label>
        <fieldset className="incident-field incident-fieldset">
          <legend className="incident-field__label">
            {t('incidents:declare.fields.channels')}
          </legend>
          {(channelList.data?.data ?? []).filter((c) => c.enabled).length === 0 ? (
            <span className="incidents-muted">{t('incidents:declare.noChannels')}</span>
          ) : (
            (channelList.data?.data ?? [])
              .filter((c) => c.enabled)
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
                    data-testid={`declare-incident-channel-${c.channel_id}`}
                  />
                  <SafeText value={c.name} />
                </label>
              ))
          )}
          <span className="incidents-muted">{t('incidents:declare.channelsHint')}</span>
        </fieldset>
        {error === null ? null : (
          <Notice tone="error" live="assertive" data-testid="declare-incident-error">
            {t(error)}
          </Notice>
        )}
      </div>
    </AlertDialog>
  );
}

type DeclareErrorKey =
  | 'incidents:declare.errors.tooManyOpen'
  | 'incidents:declare.errors.allRequired'
  | 'incidents:declare.errors.notFound'
  | 'incidents:declare.errors.invalid'
  | 'incidents:declare.errors.rateLimited'
  | 'incidents:declare.errors.failed';

/** The message key of a failed declaration. */
function declareError(error: unknown): DeclareErrorKey {
  const limit = limitField(error);
  if (limit === 'incidents') {
    return 'incidents:declare.errors.tooManyOpen';
  }
  if (isApiError(error) && error.status === 403) {
    return 'incidents:declare.errors.allRequired';
  }
  if (isApiError(error) && error.status === 404) {
    return 'incidents:declare.errors.notFound';
  }
  if (isApiError(error) && error.status === 400) {
    return 'incidents:declare.errors.invalid';
  }
  return errorInfo(error).status === 429
    ? 'incidents:declare.errors.rateLimited'
    : 'incidents:declare.errors.failed';
}
