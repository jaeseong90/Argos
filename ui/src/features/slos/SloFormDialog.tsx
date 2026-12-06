// SPDX-License-Identifier: Apache-2.0
//
// The SLO editor (docs/15 §9.19, ADR-0010 C-285 (9)): name, description, application (fixed when
// editing: the server refuses another one), one service of the application or all of them (the
// services seen in the last 24 hours), the SLI (availability, or latency at Apdex T or 4 T: the
// thresholds the rollups count), the target (90 to 99.99, two decimals), the rolling window (7, 28
// or 30 days) and the owner team. The form checks what it can and maps the server's field errors
// (409 name taken, 400 limits) to messages. Application and service names are collected strings:
// SafeText in the options, plain text only in the search keys.
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';

import { listApps } from '../../api/apps';
import { isApiError } from '../../api/errors';
import { queryKeys } from '../../api/queryKeys';
import {
  createSlo,
  SLO_DESCRIPTION_MAX,
  SLO_NAME_MAX,
  SLO_WINDOWS,
  sloKeys,
  updateSlo,
  type Slo,
} from '../../api/slos';
import { listServiceStats } from '../../api/stats';
import { useTeams } from '../../api/teams';
import { SafeText } from '../../components/SafeText';
import { Select, type SelectOption } from '../../components/Select';
import { AlertDialog } from '../alerts/common/AlertDialog';

import { emptyForm, formOf, inputOf, invalidField, type SloForm } from './model';

import './slos.css';

/** Services offered for an SLO: the busiest of the last 24 hours. */
const SERVICE_LIMIT = 500;

/** The message keys of the server errors of a save. */
export type SaveErrorKey =
  | 'slos:form.errors.taken'
  | 'slos:form.errors.tooMany'
  | 'slos:form.errors.tooManyForApp'
  | 'slos:form.errors.rule_threshold_above_max_burn_rate'
  | 'slos:form.errors.service_not_found'
  | 'slos:form.errors.team_not_found'
  | 'slos:form.errors.generic';

/** A message key of a server error of a save, or null for the generic message. */
export function saveErrorKey(error: unknown): SaveErrorKey | null {
  if (!isApiError(error)) {
    return null;
  }
  for (const detail of error.details) {
    if (detail.reason === 'taken') {
      return 'slos:form.errors.taken';
    }
    if (detail.reason === 'too_many') {
      return 'slos:form.errors.tooMany';
    }
    if (detail.reason === 'too_many_for_app') {
      return 'slos:form.errors.tooManyForApp';
    }
    if (detail.reason === 'rule_threshold_above_max_burn_rate') {
      return 'slos:form.errors.rule_threshold_above_max_burn_rate';
    }
    if (detail.field === 'service_id' && detail.reason === 'not_found') {
      return 'slos:form.errors.service_not_found';
    }
    if (detail.field === 'team_id' && detail.reason === 'not_found') {
      return 'slos:form.errors.team_not_found';
    }
  }
  return null;
}

export interface SloFormDialogProps {
  /** The SLO to edit, or null for a new one. */
  readonly slo: Slo | null;
  /** The application a new SLO starts with. */
  readonly defaultAppId?: number | null;
  readonly onClose: () => void;
  readonly onSaved: (slo: Slo) => void;
}

export function SloFormDialog({ slo, defaultAppId = null, onClose, onSaved }: SloFormDialogProps) {
  const { t } = useTranslation(['common', 'slos']);
  const client = useQueryClient();
  const [form, setForm] = useState<SloForm>(() =>
    slo === null ? emptyForm(defaultAppId) : formOf(slo),
  );
  const [showInvalid, setShowInvalid] = useState(false);
  const apps = useQuery({
    queryKey: queryKeys.apps.list(),
    queryFn: () => listApps(),
    staleTime: 60_000,
  });
  const teams = useTeams();
  const services = useQuery({
    queryKey: ['slos', 'services', form.appId],
    queryFn: ({ signal }) => {
      const now = Date.now();
      return listServiceStats(
        {
          appId: form.appId ?? 0,
          range: { from: now - 86_400_000, to: now },
          kind: 'HTTP',
          limit: SERVICE_LIMIT,
          splitVersion: false,
        },
        signal,
      );
    },
    enabled: form.appId !== null,
    staleTime: 300_000,
  });
  const save = useMutation({
    mutationFn: async () => {
      const input = inputOf(form);
      if (input === null) {
        throw new Error('invalid form');
      }
      return slo === null ? createSlo(input) : updateSlo(slo.id, input);
    },
    onSuccess: (saved) => {
      void client.invalidateQueries({ queryKey: sloKeys.all() });
      onSaved(saved);
    },
  });

  const invalid = invalidField(form);
  const appOptions: SelectOption<number>[] = useMemo(
    () =>
      [...(apps.data?.data ?? [])]
        .sort((a, b) => a.name.localeCompare(b.name) || a.env.localeCompare(b.env))
        .map((app) => ({
          value: app.app_id,
          label: (
            <span>
              <SafeText value={app.name} peek={false} />{' '}
              <span className="slo-muted">
                <SafeText value={app.env} peek={false} />
              </span>
            </span>
          ),
          search: `${app.name} ${app.env}`.toLowerCase(),
        })),
    [apps.data],
  );
  const serviceOptions: SelectOption<string>[] = useMemo(() => {
    const rows = services.data?.data ?? [];
    const options: SelectOption<string>[] = [{ value: '', label: t('slos:form.allServices') }];
    for (const row of rows) {
      options.push({
        value: row.service_id,
        label: <SafeText value={row.service} peek={false} />,
        search: row.service.toLowerCase(),
      });
    }
    // An SLO of a service without traffic in the last 24 hours keeps its service selectable.
    if (form.serviceId !== null && !rows.some((row) => row.service_id === form.serviceId)) {
      options.push({
        value: form.serviceId,
        label: <SafeText value={slo?.service_name ?? form.serviceId} peek={false} />,
      });
    }
    return options;
  }, [services.data, form.serviceId, slo, t]);
  const teamOptions: SelectOption<string>[] = useMemo(
    () => [
      { value: '', label: t('slos:form.noTeam') },
      ...(teams.data?.data ?? []).map((team) => ({
        value: team.id,
        label: <SafeText value={team.name} peek={false} />,
        search: team.name.toLowerCase(),
      })),
    ],
    [teams.data, t],
  );

  const update = (patch: Partial<SloForm>) => {
    setForm((current) => ({ ...current, ...patch }));
  };
  const submit = () => {
    if (invalid !== null) {
      setShowInvalid(true);
      return;
    }
    save.mutate();
  };
  const errorKey: SaveErrorKey | null = save.isError
    ? (saveErrorKey(save.error) ?? 'slos:form.errors.generic')
    : null;

  return (
    <AlertDialog
      open
      title={slo === null ? t('slos:form.createTitle') : t('slos:form.editTitle')}
      onClose={onClose}
      data-testid="slo-form"
      footer={
        <>
          <button
            type="button"
            className="control-button"
            onClick={onClose}
            data-testid="slo-form-cancel"
          >
            {t('slos:form.cancel')}
          </button>
          <button
            type="button"
            className="control-button control-button--primary"
            disabled={save.isPending}
            onClick={submit}
            data-testid="slo-form-save"
          >
            {save.isPending ? t('slos:form.saving') : t('slos:form.save')}
          </button>
        </>
      }
    >
      <form
        className="slo-form"
        noValidate
        onSubmit={(event) => {
          event.preventDefault();
          submit();
        }}
      >
        <label className="slo-field">
          <span className="slo-field__label">{t('slos:form.name')}</span>
          <input
            className="slo-input"
            type="text"
            autoComplete="off"
            maxLength={SLO_NAME_MAX}
            value={form.name}
            onChange={(e) => {
              update({ name: e.target.value });
            }}
            aria-invalid={showInvalid && invalid === 'name'}
            data-testid="slo-form-name"
          />
          <span className="slo-field__help">{t('slos:form.nameHelp')}</span>
        </label>
        <div className="slo-field">
          <span className="slo-field__label">{t('slos:form.app')}</span>
          <Select
            ariaLabel={t('slos:form.app')}
            value={form.appId}
            options={appOptions}
            searchable
            width="block"
            disabled={slo !== null}
            onChange={(appId) => {
              update({ appId, serviceId: null });
            }}
            data-testid="slo-form-app"
          />
          {slo !== null ? <span className="slo-field__help">{t('slos:form.appFixed')}</span> : null}
        </div>
        <div className="slo-field">
          <span className="slo-field__label">{t('slos:form.service')}</span>
          <Select
            ariaLabel={t('slos:form.service')}
            value={form.serviceId ?? ''}
            options={serviceOptions}
            searchable
            width="block"
            disabled={form.appId === null}
            placeholder={services.isFetching ? t('slos:form.servicesLoading') : undefined}
            onChange={(value) => {
              update({ serviceId: value === '' ? null : value });
            }}
            data-testid="slo-form-service"
          />
          <span className="slo-field__help">{t('slos:form.serviceHelp')}</span>
        </div>
        <div className="slo-form__row">
          <label className="slo-field">
            <span className="slo-field__label">{t('slos:form.sliType')}</span>
            <select
              className="slo-input"
              value={form.sliType}
              onChange={(e) => {
                update({ sliType: e.target.value === 'latency' ? 'latency' : 'availability' });
              }}
              data-testid="slo-form-sli"
            >
              <option value="availability">{t('slos:sli.availability')}</option>
              <option value="latency">{t('slos:sli.latency')}</option>
            </select>
          </label>
          {form.sliType === 'latency' ? (
            <label className="slo-field">
              <span className="slo-field__label">{t('slos:form.latencyThreshold')}</span>
              <select
                className="slo-input"
                value={form.latencyThreshold}
                onChange={(e) => {
                  update({
                    latencyThreshold: e.target.value === 'apdex_4t' ? 'apdex_4t' : 'apdex_t',
                  });
                }}
                data-testid="slo-form-threshold"
              >
                <option value="apdex_t">{t('slos:sli.apdex_t')}</option>
                <option value="apdex_4t">{t('slos:sli.apdex_4t')}</option>
              </select>
              <span className="slo-field__help">{t('slos:form.latencyHelp')}</span>
            </label>
          ) : null}
        </div>
        <div className="slo-form__row">
          <label className="slo-field">
            <span className="slo-field__label">{t('slos:form.target')}</span>
            <input
              className="slo-input slo-input--number"
              type="text"
              inputMode="decimal"
              autoComplete="off"
              value={form.target}
              onChange={(e) => {
                update({ target: e.target.value });
              }}
              aria-invalid={showInvalid && invalid === 'target'}
              data-testid="slo-form-target"
            />
            <span className="slo-field__help">{t('slos:form.targetHelp')}</span>
          </label>
          <label className="slo-field">
            <span className="slo-field__label">{t('slos:form.window')}</span>
            <select
              className="slo-input"
              value={form.windowDays}
              onChange={(e) => {
                const days = Number(e.target.value);
                const window = SLO_WINDOWS.find((w) => w === days);
                if (window !== undefined) {
                  update({ windowDays: window });
                }
              }}
              data-testid="slo-form-window"
            >
              {SLO_WINDOWS.map((days) => (
                <option key={days} value={days}>
                  {t('slos:window', { days })}
                </option>
              ))}
            </select>
          </label>
        </div>
        <div className="slo-field">
          <span className="slo-field__label">{t('slos:form.team')}</span>
          <Select
            ariaLabel={t('slos:form.team')}
            value={form.teamId ?? ''}
            options={teamOptions}
            searchable
            width="block"
            onChange={(value) => {
              update({ teamId: value === '' ? null : value });
            }}
            data-testid="slo-form-team"
          />
        </div>
        <label className="slo-field">
          <span className="slo-field__label">{t('slos:form.description')}</span>
          <textarea
            className="slo-input slo-textarea"
            rows={3}
            maxLength={SLO_DESCRIPTION_MAX}
            value={form.description}
            onChange={(e) => {
              update({ description: e.target.value });
            }}
            data-testid="slo-form-description"
          />
          <span className="slo-field__help">{t('slos:form.descriptionHelp')}</span>
        </label>
        {showInvalid && invalid !== null ? (
          <p className="slo-error" role="alert" data-testid="slo-form-invalid">
            {t(`slos:form.invalid.${invalid}`)}
          </p>
        ) : null}
        {errorKey !== null ? (
          <p className="slo-error" role="alert" data-testid="slo-form-error">
            {t(errorKey)}
          </p>
        ) : null}
      </form>
    </AlertDialog>
  );
}
