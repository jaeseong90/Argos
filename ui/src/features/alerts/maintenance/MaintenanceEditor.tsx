// SPDX-License-Identifier: Apache-2.0
//
// The maintenance window editor (ADR-0010 C-285 (2)): name and reason (operator text), the scope
// (every application for the 'all' scope only, applications, application groups, teams, and
// optional environments, instances and rules), and the schedule (one-off local start and end, or
// weekly days, start time in the server's display time zone, duration and an optional last day).
// The form is checked here against the server's limits (maintenanceModel.validate) and again by
// the server; a 404 means an application in scope is not visible, a 409 that the window changed.
import { useMutation, useQueryClient } from '@tanstack/react-query';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';

import {
  createMaintenance,
  MAINTENANCE_LIST_MAX,
  MAINTENANCE_NAME_MAX,
  MAINTENANCE_REASON_MAX,
  updateMaintenance,
  WEEKDAYS,
  type MaintenanceWindow,
} from '../../../api/alertMaintenance';
import { errorInfo } from '../../../api/errors';
import { queryKeys } from '../../../api/queryKeys';
import type { Untrusted } from '../../../api/untrusted';
import { ErrorState } from '../../../components/ErrorState';
import { SafeText } from '../../../components/SafeText';
import { AlertDialog } from '../common/AlertDialog';
import { ChipPicker } from '../common/ChipPicker';

import {
  emptyForm,
  formOf,
  requestOf,
  validate,
  type FormError,
  type MaintenanceForm,
} from './maintenanceModel';

export interface Choice<T extends string | number> {
  readonly value: T;
  readonly label: Untrusted;
}

/** The schedule errors shown under a one-off and a weekly schedule. */
const ONCE_ERRORS = ['start', 'end', 'tooLong', 'past'] as const satisfies readonly FormError[];
const WEEKLY_ERRORS = ['days', 'time', 'duration'] as const satisfies readonly FormError[];

export interface MaintenanceEditorProps {
  /** The window to change, or null to create one. */
  readonly window: MaintenanceWindow | null;
  readonly apps: readonly Choice<number>[];
  readonly teams: readonly Choice<string>[];
  readonly rules: readonly Choice<string>[];
  /** The user sees every application (may choose all_apps). */
  readonly seesAll: boolean;
  /** The server's display time zone (weekly start times). */
  readonly timeZone: string;
  readonly onClose: () => void;
  readonly now?: () => number;
}

export function MaintenanceEditor({
  window,
  apps,
  teams,
  rules,
  seesAll,
  timeZone,
  onClose,
  now = Date.now,
}: MaintenanceEditorProps) {
  const { t } = useTranslation(['common', 'alerts']);
  const queryClient = useQueryClient();
  const [form, setForm] = useState<MaintenanceForm>(() =>
    window === null ? emptyForm(now()) : formOf(window, now()),
  );
  const [touched, setTouched] = useState(false);
  const errors = validate(form, now(), window === null);
  const mutation = useMutation({
    mutationFn: () =>
      window === null
        ? createMaintenance(requestOf(form))
        : updateMaintenance(window.id, requestOf(form, window.version)),
    onSuccess: () => {
      void queryClient.invalidateQueries({ queryKey: queryKeys.alerts.all() });
      onClose();
    },
  });
  const set = (partial: Partial<MaintenanceForm>): void => {
    setForm((f) => ({ ...f, ...partial }));
  };
  const shown = (e: FormError): boolean => touched && errors.includes(e);
  return (
    <AlertDialog
      open
      title={
        window === null ? t('alerts:maintenance.editor.new') : t('alerts:maintenance.editor.edit')
      }
      onClose={onClose}
      data-testid="maintenance-editor"
      footer={
        <>
          <button type="button" className="control-button" onClick={onClose}>
            {t('alerts:common.cancel')}
          </button>
          <button
            type="button"
            className="control-button control-button--primary"
            disabled={mutation.isPending || (touched && errors.length > 0)}
            onClick={() => {
              setTouched(true);
              if (errors.length === 0) {
                mutation.mutate();
              }
            }}
            data-testid="maintenance-save"
          >
            {t('alerts:maintenance.editor.save')}
          </button>
        </>
      }
    >
      {window === null ? null : (
        <p className="alerts-dialog__subject">
          <SafeText value={window.name} maxLines={1} />
        </p>
      )}
      <label className="alerts-field">
        <span className="alerts-field__label">{t('alerts:maintenance.field.name')}</span>
        <input
          className="alerts-input"
          value={form.name}
          maxLength={MAINTENANCE_NAME_MAX}
          onChange={(e) => {
            set({ name: e.target.value });
          }}
          data-testid="maintenance-name"
        />
      </label>
      {shown('name') ? <FieldError text={t('alerts:maintenance.error.name')} /> : null}
      <label className="alerts-field">
        <span className="alerts-field__label">{t('alerts:maintenance.field.reason')}</span>
        <textarea
          className="alerts-textarea"
          rows={2}
          value={form.reason}
          maxLength={MAINTENANCE_REASON_MAX}
          onChange={(e) => {
            set({ reason: e.target.value });
          }}
          data-testid="maintenance-reason"
        />
      </label>
      <fieldset className="alerts-fieldset">
        <legend>{t('alerts:maintenance.field.scope')}</legend>
        {seesAll ? (
          <label className="alerts-check">
            <input
              type="checkbox"
              checked={form.allApps}
              onChange={(e) => {
                set({ allApps: e.target.checked });
              }}
              data-testid="maintenance-all-apps"
            />
            {t('alerts:maintenance.field.allApps')}
          </label>
        ) : null}
        {form.allApps ? null : (
          <>
            <ChipPicker<number>
              label={t('alerts:maintenance.field.apps')}
              values={form.appIds}
              options={apps}
              max={MAINTENANCE_LIST_MAX}
              onChange={(appIds) => {
                set({ appIds });
              }}
              data-testid="maintenance-apps"
            />
            <label className="alerts-field">
              <span className="alerts-field__label">{t('alerts:maintenance.field.groups')}</span>
              <input
                className="alerts-input"
                value={form.appGroups}
                onChange={(e) => {
                  set({ appGroups: e.target.value });
                }}
                placeholder={t('alerts:maintenance.field.listHint')}
                data-testid="maintenance-groups"
              />
            </label>
            <ChipPicker<string>
              label={t('alerts:maintenance.field.teams')}
              values={form.teamIds}
              options={teams}
              max={MAINTENANCE_LIST_MAX}
              onChange={(teamIds) => {
                set({ teamIds });
              }}
              data-testid="maintenance-teams"
            />
          </>
        )}
        {shown('scope') ? <FieldError text={t('alerts:maintenance.error.scope')} /> : null}
        <label className="alerts-field">
          <span className="alerts-field__label">{t('alerts:maintenance.field.envs')}</span>
          <input
            className="alerts-input"
            value={form.envs}
            onChange={(e) => {
              set({ envs: e.target.value });
            }}
            placeholder={t('alerts:maintenance.field.listHint')}
            data-testid="maintenance-envs"
          />
        </label>
        <label className="alerts-field">
          <span className="alerts-field__label">{t('alerts:maintenance.field.instances')}</span>
          <input
            className="alerts-input"
            value={form.instanceIds}
            onChange={(e) => {
              set({ instanceIds: e.target.value });
            }}
            placeholder={t('alerts:maintenance.field.listHint')}
            data-testid="maintenance-instances"
          />
        </label>
        {shown('instances') ? <FieldError text={t('alerts:maintenance.error.instances')} /> : null}
        <ChipPicker<string>
          label={t('alerts:maintenance.field.rules')}
          values={form.ruleIds}
          options={rules}
          max={MAINTENANCE_LIST_MAX}
          onChange={(ruleIds) => {
            set({ ruleIds });
          }}
          data-testid="maintenance-rules"
        />
        {shown('list') ? <FieldError text={t('alerts:maintenance.error.list')} /> : null}
      </fieldset>
      <fieldset className="alerts-fieldset">
        <legend>{t('alerts:maintenance.field.schedule')}</legend>
        <label className="alerts-check">
          <input
            type="radio"
            name="maintenance-kind"
            checked={form.kind === 'once'}
            onChange={() => {
              set({ kind: 'once' });
            }}
            data-testid="maintenance-kind-once"
          />
          {t('alerts:maintenance.kind.once')}
        </label>
        <label className="alerts-check">
          <input
            type="radio"
            name="maintenance-kind"
            checked={form.kind === 'weekly'}
            onChange={() => {
              set({ kind: 'weekly' });
            }}
            data-testid="maintenance-kind-weekly"
          />
          {t('alerts:maintenance.kind.weekly')}
        </label>
        {form.kind === 'once' ? (
          <>
            <label className="alerts-field">
              <span className="alerts-field__label">{t('alerts:maintenance.field.start')}</span>
              <input
                type="datetime-local"
                className="alerts-input"
                value={form.startsAt}
                onChange={(e) => {
                  set({ startsAt: e.target.value });
                }}
                data-testid="maintenance-start"
              />
            </label>
            <label className="alerts-field">
              <span className="alerts-field__label">{t('alerts:maintenance.field.end')}</span>
              <input
                type="datetime-local"
                className="alerts-input"
                value={form.endsAt}
                onChange={(e) => {
                  set({ endsAt: e.target.value });
                }}
                data-testid="maintenance-end"
              />
            </label>
            {ONCE_ERRORS.map((e) =>
              shown(e) ? <FieldError key={e} text={t(`alerts:maintenance.error.${e}`)} /> : null,
            )}
          </>
        ) : (
          <>
            <div
              className="alerts-days"
              role="group"
              aria-label={t('alerts:maintenance.field.days')}
            >
              {WEEKDAYS.map((d) => (
                <label key={d} className="alerts-check">
                  <input
                    type="checkbox"
                    checked={form.days.includes(d)}
                    onChange={(e) => {
                      set({
                        days: e.target.checked
                          ? [...form.days, d]
                          : form.days.filter((x) => x !== d),
                      });
                    }}
                    data-testid={`maintenance-day-${d}`}
                  />
                  {t(`alerts:maintenance.day.${d}`)}
                </label>
              ))}
            </div>
            <label className="alerts-field">
              <span className="alerts-field__label">
                {t('alerts:maintenance.field.startTime', { zone: timeZone })}
              </span>
              <input
                type="time"
                className="alerts-input"
                value={form.startTime}
                onChange={(e) => {
                  set({ startTime: e.target.value });
                }}
                data-testid="maintenance-start-time"
              />
            </label>
            <label className="alerts-field">
              <span className="alerts-field__label">{t('alerts:maintenance.field.duration')}</span>
              <input
                type="number"
                min={5}
                max={1440}
                className="alerts-input"
                value={form.durationMinutes}
                onChange={(e) => {
                  set({ durationMinutes: Number(e.target.value) });
                }}
                data-testid="maintenance-duration"
              />
            </label>
            <label className="alerts-field">
              <span className="alerts-field__label">{t('alerts:maintenance.field.until')}</span>
              <input
                type="date"
                className="alerts-input"
                value={form.until}
                onChange={(e) => {
                  set({ until: e.target.value });
                }}
                data-testid="maintenance-until"
              />
            </label>
            {WEEKLY_ERRORS.map((e) =>
              shown(e) ? <FieldError key={e} text={t(`alerts:maintenance.error.${e}`)} /> : null,
            )}
          </>
        )}
      </fieldset>
      {mutation.isError ? (
        <ErrorState
          compact
          error={errorInfo(mutation.error)}
          data-testid="maintenance-save-error"
        />
      ) : null}
    </AlertDialog>
  );
}

function FieldError({ text }: { readonly text: string }) {
  return (
    <p className="alerts-field__error" role="alert">
      {text}
    </p>
  );
}
