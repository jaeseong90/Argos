// SPDX-License-Identifier: Apache-2.0
//
// The variables bar of a dashboard (docs/15 §9.14 "변수: 앱(복수)·환경·인스턴스"): widgets that name
// $apps or $instance follow these choices. The environment narrows the application choices and is
// the alert widget's filter; the instance list is the first chosen application's. Names are
// collected strings: the checklist and the shared selects render them through SafeText (never in a
// title attribute, never markup). In edit mode the choices are saved as the dashboard's defaults; in
// view mode they apply to this visit only.
import { useMemo } from 'react';
import { useTranslation } from 'react-i18next';

import type { App } from '../../api/apps';
import { useInstances } from '../../api/instances';
import { SafeText } from '../../components/SafeText';
import { Select } from '../../components/Select';

import { AppsSelect } from './AppsSelect';
import type { Variables } from './definition';

/** The "all" choice of the environment and instance selects. */
const ALL = '';

export interface VariablesBarProps {
  readonly apps: readonly App[];
  readonly value: Variables;
  readonly onChange: (value: Variables) => void;
  readonly hint: string;
}

export function VariablesBar({ apps, value, onChange, hint }: VariablesBarProps) {
  const { t } = useTranslation(['common', 'dashboards']);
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
        <span className="cdash-variable__name" aria-hidden="true">
          {t('dashboards:variables.env')}
        </span>
        <Select<string>
          ariaLabel={t('dashboards:variables.env')}
          value={value.env ?? ALL}
          width="md"
          data-testid="cdash-variable-env"
          options={[
            { value: ALL, label: t('dashboards:variables.allEnvs') },
            ...envs.map((env) => ({
              value: env,
              label: <SafeText value={env} />,
              search: env.toLowerCase(),
            })),
          ]}
          searchable={envs.length > 8}
          onChange={(next) => {
            const env = next === ALL ? null : next;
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
        />
      </span>
      <span className="cdash-variable">
        <span className="cdash-variable__name" aria-hidden="true">
          {t('dashboards:variables.instance')}
        </span>
        <Select<string>
          ariaLabel={t('dashboards:variables.instance')}
          value={value.instance === null ? ALL : String(value.instance)}
          width="lg"
          disabled={value.apps.length === 0}
          data-testid="cdash-variable-instance"
          options={[
            { value: ALL, label: t('dashboards:variables.allInstances') },
            ...(instances.data?.data ?? []).map((instance) => ({
              value: String(instance.instance_id),
              label: <SafeText value={instance.name} />,
              search: instance.name.toLowerCase(),
            })),
          ]}
          searchable
          onChange={(next) => {
            const id = Number(next);
            onChange({
              ...value,
              instance: next === ALL || !Number.isInteger(id) ? null : id,
            });
          }}
        />
      </span>
      <span className="cdash-variables__hint">{hint}</span>
    </div>
  );
}
