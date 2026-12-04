// SPDX-License-Identifier: Apache-2.0
//
// Filters of the alert history (05 §2.9-3): application (or every application, 05 §2.9-6),
// severity, state, rule and "failed deliveries only". The range and the environment are the
// global ones of the top bar. Every filter is a URL key (AlertsQ) and a server parameter of
// GET /alerts/events. The selects are the shared Select (ADR-0010 C-271); rule names are entered
// strings, so their option labels are SafeText nodes; "failed deliveries only" is a switch.
import { useTranslation } from 'react-i18next';

import type { App } from '../../../api/apps';
import type { Untrusted } from '../../../api/untrusted';
import { SafeText } from '../../../components/SafeText';
import { Select } from '../../../components/Select';
import { Switch } from '../../../components/Switch';
import { AppSelect } from '../../../routes/Shell';
import type { AlertsState } from '../../../state/urlState';
import { ruleDisplayName } from '../common/labels';

/** A rule of the filter. `name` is an entered string (rendered with SafeText). */
export interface RuleOption {
  readonly id: string;
  readonly name: Untrusted;
}

export interface HistoryFiltersProps {
  readonly state: AlertsState;
  readonly apps: readonly App[];
  readonly appsLoading: boolean;
  readonly rules: readonly RuleOption[];
  readonly set: (partial: Partial<AlertsState>) => void;
}

const STATE_OPTIONS = ['all', 'firing', 'acked', 'resolved', 'nodata', 'pending', 'ok'] as const;
const SEVERITY_OPTIONS = ['all', 'critical', 'warn'] as const;
/** Value of "All rules" (rule ids are UUIDs). */
const ALL_RULES = '';

export function HistoryFilters({ state, apps, appsLoading, rules, set }: HistoryFiltersProps) {
  const { t } = useTranslation(['common', 'alerts']);
  const stateLabel = (value: (typeof STATE_OPTIONS)[number]): string => {
    switch (value) {
      case 'all':
        return t('alerts:history.filter.stateAll');
      case 'firing':
        return t('component.alertState.firing');
      case 'acked':
        return t('component.alertState.acked');
      case 'resolved':
        return t('component.alertState.resolved');
      case 'nodata':
        return t('component.alertState.noData');
      case 'pending':
        return t('component.alertState.pending');
      case 'ok':
        return t('component.alertState.ok');
    }
  };
  const severityLabel = (value: (typeof SEVERITY_OPTIONS)[number]): string =>
    value === 'all'
      ? t('alerts:history.filter.severityAll')
      : value === 'critical'
        ? t('component.severity.critical')
        : t('component.severity.warn');
  const ruleKnown = state.rule === undefined || rules.some((rule) => rule.id === state.rule);
  const ruleOptions = [
    {
      value: ALL_RULES,
      label: t('alerts:history.filter.ruleAll'),
      search: t('alerts:history.filter.ruleAll').toLowerCase(),
      'data-testid': 'alerts-filter-rule-option-all',
    },
    ...(ruleKnown || state.rule === undefined
      ? []
      : [
          {
            value: state.rule,
            label: t('alerts:history.filter.ruleUnknown'),
            'data-testid': 'alerts-filter-rule-option-unknown',
          },
        ]),
    ...rules.map((rule) => ({
      value: rule.id,
      label: <SafeText value={ruleDisplayName(t, rule.name)} />,
      search: `${rule.name} ${ruleDisplayName(t, rule.name)}`.toLowerCase(),
      'data-testid': `alerts-filter-rule-option-${rule.id}`,
    })),
  ];
  return (
    <div className="alerts-filters" role="group" aria-label={t('alerts:history.filter.label')}>
      <span
        className="alerts-filters__app"
        data-testid={state.app === undefined ? 'alerts-scope-all' : 'alerts-scope-app'}
      >
        <AppSelect
          apps={apps}
          value={state.app ?? null}
          loading={appsLoading}
          allLabel={t('alerts:history.filter.allApps')}
          onAll={() => {
            set({ app: undefined, rule: undefined });
          }}
          showEnvInValue
          onChange={(appId) => {
            set({ app: appId, rule: undefined });
          }}
        />
      </span>
      <span className="alerts-control">
        <span className="alerts-control__label" aria-hidden="true">
          {t('alerts:history.filter.severity')}
        </span>
        <Select<(typeof SEVERITY_OPTIONS)[number]>
          ariaLabel={t('alerts:history.filter.severity')}
          value={state.severity}
          width="sm"
          onChange={(severity) => {
            set({ severity });
          }}
          options={SEVERITY_OPTIONS.map((value) => ({
            value,
            label: severityLabel(value),
            'data-testid': `alerts-filter-severity-option-${value}`,
          }))}
          data-testid="alerts-filter-severity"
        />
      </span>
      <span className="alerts-control">
        <span className="alerts-control__label" aria-hidden="true">
          {t('alerts:history.filter.state')}
        </span>
        <Select<(typeof STATE_OPTIONS)[number]>
          ariaLabel={t('alerts:history.filter.state')}
          value={state.state}
          width="sm"
          onChange={(value) => {
            set({ state: value });
          }}
          options={STATE_OPTIONS.map((value) => ({
            value,
            label: stateLabel(value),
            'data-testid': `alerts-filter-state-option-${value}`,
          }))}
          data-testid="alerts-filter-state"
        />
      </span>
      <span className="alerts-control">
        <span className="alerts-control__label" aria-hidden="true">
          {t('alerts:history.filter.rule')}
        </span>
        <Select<string>
          ariaLabel={t('alerts:history.filter.rule')}
          value={state.rule ?? ALL_RULES}
          width="lg"
          searchable
          onChange={(value) => {
            set({ rule: value === ALL_RULES ? undefined : value });
          }}
          options={ruleOptions}
          data-testid="alerts-filter-rule"
        />
      </span>
      <Switch
        checked={state.failedOnly}
        onChange={(failedOnly) => {
          set({ failedOnly });
        }}
        label={t('alerts:history.filter.failedOnly')}
        data-testid="alerts-filter-failed-only"
      />
    </div>
  );
}
