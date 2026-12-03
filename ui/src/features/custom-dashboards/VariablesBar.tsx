// SPDX-License-Identifier: Apache-2.0
//
// The variables bar of a dashboard (docs/15 §9.14 "변수: 앱(복수)·환경·인스턴스"): widgets that name
// $apps or $instance follow these choices. The environment narrows the application choices and is
// the alert widget's filter; the instance list is the first chosen application's. Names are
// collected strings: the checklist renders them through SafeText, a native <option> holds them as
// a text node (never markup). In edit mode the choices are saved as the dashboard's defaults; in
// view mode they apply to this visit only.
import { useId, useMemo } from 'react';
import { useTranslation } from 'react-i18next';

import type { App } from '../../api/apps';
import { useInstances } from '../../api/instances';

import { AppsSelect } from './AppsSelect';
import type { Variables } from './definition';

/**
 * The text of a native <option> for a collected name: an <option> holds text only, which React sets
 * as a text node (never parsed as markup, SEC-60).
 */
function instanceOptionText(instance: { readonly name: string }): string {
  return instance.name.slice();
}

export interface VariablesBarProps {
  readonly apps: readonly App[];
  readonly value: Variables;
  readonly onChange: (value: Variables) => void;
  readonly hint: string;
}

export function VariablesBar({ apps, value, onChange, hint }: VariablesBarProps) {
  const { t } = useTranslation(['common', 'dashboards']);
  const ids = useId();
  const envs = useMemo(
    () => [...new Set(apps.map((app) => app.env.slice()))].sort((a, b) => a.localeCompare(b)),
    [apps],
  );
  const choices = value.env === null ? apps : apps.filter((app) => app.env === value.env);
  const instances = useInstances(value.apps[0] ?? null);
  return (
    <div
      className="cdash-variables"
      role="group"
      aria-label={t('dashboards:variables.label')}
      data-testid="cdash-variables"
    >
      <span className="cdash-variables__label">{t('dashboards:variables.label')}</span>
      <span className="cdash-variable">
        <span className="cdash-variable__name">{t('dashboards:variables.apps')}</span>
        <AppsSelect
          apps={choices}
          value={value.apps}
          label={t('dashboards:variables.apps')}
          placeholder={t('dashboards:variables.appsPlaceholder')}
          onChange={(next) => {
            onChange({
              ...value,
              apps: next,
              instance: next[0] === value.apps[0] ? value.instance : null,
            });
          }}
          data-testid="cdash-variable-apps"
        />
      </span>
      <span className="cdash-variable">
        <label className="cdash-variable__name" htmlFor={`${ids}-env`}>
          {t('dashboards:variables.env')}
        </label>
        <select
          id={`${ids}-env`}
          className="cdash-input cdash-variable__select"
          value={value.env ?? ''}
          data-testid="cdash-variable-env"
          onChange={(event) => {
            const env = event.target.value === '' ? null : event.target.value;
            const keep =
              env === null
                ? value.apps
                : value.apps.filter((id) =>
                    apps.some((app) => app.app_id === id && app.env === env),
                  );
            onChange({
              apps: keep,
              env,
              instance: keep[0] === value.apps[0] ? value.instance : null,
            });
          }}
        >
          <option value="">{t('dashboards:variables.allEnvs')}</option>
          {envs.map((env) => (
            <option key={env} value={env}>
              {env}
            </option>
          ))}
        </select>
      </span>
      <span className="cdash-variable">
        <label className="cdash-variable__name" htmlFor={`${ids}-instance`}>
          {t('dashboards:variables.instance')}
        </label>
        <select
          id={`${ids}-instance`}
          className="cdash-input cdash-variable__select"
          value={value.instance === null ? '' : String(value.instance)}
          disabled={value.apps.length === 0}
          data-testid="cdash-variable-instance"
          onChange={(event) => {
            const next = Number(event.target.value);
            onChange({
              ...value,
              instance: event.target.value === '' || !Number.isInteger(next) ? null : next,
            });
          }}
        >
          <option value="">{t('dashboards:variables.allInstances')}</option>
          {(instances.data?.data ?? []).map((instance) => (
            <option key={instance.instance_id} value={String(instance.instance_id)}>
              {instanceOptionText(instance)}
            </option>
          ))}
        </select>
      </span>
      <span className="cdash-variables__hint">{hint}</span>
    </div>
  );
}
