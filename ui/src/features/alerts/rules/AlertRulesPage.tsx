// SPDX-License-Identifier: Apache-2.0
//
// Alert rules list /alerts/rules (docs/15 §9.9, 05 §2.4, WO-38, ADR-0010 C-271): every rule
// (`GET /alerts/rules`, application and enabled filters as server parameters) in one collapsible
// card per application and environment, the groups with a firing rule first and open (the active
// alerts of `GET /overview/alerts` say which rules fire now). Each rule shows its metric, warning
// and critical thresholds in the metric's unit, evaluation unit, channels (by name; a rule without
// a channel carries a warning badge: its alerts reach nobody), enabled state and last change; its
// actions are in one "⋯" menu: edit, clone to another application and environment, disable /
// enable (distinct from delete: a disabled rule stays and keeps its history) and delete with
// confirmation. Rule, application and channel names are entered strings (SafeText). URL state:
// AlertRulesQ (`app`, `enabled`); which groups are open is screen state.
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate } from 'react-router';

import {
  alertRuleKeys,
  deleteAlertRule,
  listAlertChannelChoices,
  listAlertRules,
  setAlertRuleEnabled,
  type AlertRule,
} from '../../../api/alertRules';
import type { AlertEventItem } from '../../../api/alerts';
import { listApps } from '../../../api/apps';
import { errorInfo } from '../../../api/errors';
import { queryKeys } from '../../../api/queryKeys';
import { AlertStateLabel } from '../../../components/AlertStateLabel';
import { useAlertValueFormat } from '../../../components/AlertValue';
import { Card } from '../../../components/Card';
import { DataTable, type DataTableColumn } from '../../../components/DataTable';
import { EmptyState } from '../../../components/EmptyState';
import { ErrorState } from '../../../components/ErrorState';
import { LoadingState } from '../../../components/LoadingState';
import { Notice } from '../../../components/Notice';
import { PageHeader } from '../../../components/PageHeader';
import { RowActions } from '../../../components/RowActions';
import { SafeText } from '../../../components/SafeText';
import { Segmented } from '../../../components/Segmented';
import { useFormat } from '../../../i18n/format';
import { AppSelect } from '../../../routes/Shell';
import { AlertRulesQ, type AlertRulesState } from '../../../state/urlState';
import { useUrlState } from '../../../state/useUrlState';
import { MISSING_DASH } from '../../../utils/missing';
import { AlertDialog } from '../common/AlertDialog';
import { ruleDisplayName } from '../common/labels';
import { usePinnedQuery } from '../history/data';

import { CloneRuleDialog } from './CloneRuleDialog';
import { useMetricLabel, useRuleLabels } from './labels';
import { metricInfo } from './metricCatalog';
import { MetricQueryCell } from './MetricQueryCell';
import { groupRules, hasNoChannel, openByDefault, type RuleGroup } from './ruleGroups';

import './rules.css';

/** The comparison operator as its mathematical sign ("≥" for ">="). */
export function operatorSymbol(operator: string): string {
  switch (operator) {
    case '>=':
      return '≥';
    case '<=':
      return '≤';
    case '!=':
      return '≠';
    case '==':
      return '=';
    default:
      return operator;
  }
}

const ENABLED_FILTERS = ['all', 'enabled', 'disabled'] as const;

/** DOM id of a group's body (for aria-controls of its toggle). */
function groupBodyId(key: string): string {
  return 'alert-rule-group-'.concat(key.replace(/[^a-zA-Z0-9-]/g, '-'));
}

export function AlertRulesPage() {
  const { t } = useTranslation(['common', 'alerts']);
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const format = useFormat();
  const formatValue = useAlertValueFormat();
  const metricLabel = useMetricLabel();
  const labels = useRuleLabels();
  const { state, set } = useUrlState(AlertRulesQ);
  const [cloning, setCloning] = useState<AlertRule | null>(null);
  const [deleting, setDeleting] = useState<AlertRule | null>(null);
  // Groups the viewer opened or closed (key → open); the others follow openByDefault.
  const [opened, setOpened] = useState<Readonly<Record<string, boolean>>>({});

  const filter = {
    app: state.app,
    env: state.env,
    enabled: state.enabled === 'all' ? undefined : state.enabled === 'enabled',
  };
  const rules = useQuery({
    queryKey: alertRuleKeys.list(filter),
    queryFn: ({ signal }) => listAlertRules(filter, signal),
  });
  const apps = useQuery({
    queryKey: queryKeys.apps.list(),
    queryFn: () => listApps(),
    staleTime: 60_000,
  });
  const channels = useQuery({
    queryKey: alertRuleKeys.channels(),
    queryFn: ({ signal }) => listAlertChannelChoices(signal),
    staleTime: 60_000,
  });
  // Which rules fire now (every environment): the open groups and the badge of a rule.
  const active = usePinnedQuery(null, false);
  const appList = useMemo(() => apps.data?.data ?? [], [apps.data]);
  const appsById = useMemo(() => new Map(appList.map((app) => [app.app_id, app])), [appList]);
  const channelsById = useMemo(
    () => new Map((channels.data ?? []).map((channel) => [channel.id, channel])),
    [channels.data],
  );
  const activeByRule = useMemo(() => {
    const map = new Map<string, AlertEventItem>();
    for (const item of active.data?.data ?? []) {
      const known = map.get(item.rule.id);
      // A critical alert of the rule wins over a warning one.
      if (known === undefined || (known.severity === 'warn' && item.severity === 'critical')) {
        map.set(item.rule.id, item);
      }
    }
    return map;
  }, [active.data]);
  const groups = useMemo(
    () =>
      groupRules(
        rules.data ?? [],
        new Set(activeByRule.keys()),
        (appId) => appsById.get(appId)?.name,
      ),
    [rules.data, activeByRule, appsById],
  );

  const invalidate = (): void => {
    void queryClient.invalidateQueries({ queryKey: alertRuleKeys.all() });
  };
  const toggle = useMutation({
    mutationFn: (rule: AlertRule) => setAlertRuleEnabled(rule.rule_id, !rule.enabled),
    onSuccess: invalidate,
  });
  const remove = useMutation({
    mutationFn: (rule: AlertRule) => deleteAlertRule(rule.rule_id),
    onSuccess: () => {
      setDeleting(null);
      invalidate();
    },
  });

  const editHref = (rule: AlertRule): string => `/alerts/rules/${encodeURIComponent(rule.rule_id)}`;
  const newHref =
    state.app === undefined ? '/alerts/rules/new' : `/alerts/rules/new?app=${String(state.app)}`;
  const openTemplates = (): void => {
    void navigate(newHref, { state: { templates: true } });
  };

  const columns: DataTableColumn<AlertRule>[] = [
    {
      id: 'name',
      header: t('alerts:rules.columns.name'),
      value: (rule) => rule.name,
      sortable: true,
      hideable: false,
      width: 200,
      grow: 2,
      render: (rule) => {
        const firing = activeByRule.get(rule.rule_id);
        return (
          <span className="alert-rule-name-cell">
            <Link to={editHref(rule)} className="alert-rule-link" data-testid="alert-rule-name">
              <SafeText value={ruleDisplayName(t, rule.name)} />
            </Link>
            {firing === undefined ? null : (
              <AlertStateLabel
                state={firing.state}
                severity={firing.severity}
                data-testid="alert-rule-firing"
              />
            )}
          </span>
        );
      },
    },
    {
      id: 'metric',
      header: t('alerts:rules.columns.metric'),
      value: (rule) => (rule.query === null ? metricLabel(rule.metric) : rule.query.name),
      sortable: true,
      hideable: false,
      width: 160,
      grow: 1,
      // ADR-0011 C-295 (3): a metric query rule shows the queried metric and its evaluation state.
      render: (rule) =>
        rule.query === null ? (
          metricLabel(rule.metric)
        ) : (
          <MetricQueryCell query={rule.query} evaluation={rule.evaluation} />
        ),
    },
    {
      id: 'thresholds',
      header: t('alerts:rules.columns.thresholds'),
      value: (rule) => rule.condition.warn ?? rule.condition.critical,
      hideable: false,
      width: 176,
      // "Warn ≥85% · Crit ≥95%"; a missing threshold is the dash (T-UI-007).
      render: (rule) => {
        const unit = metricInfo(rule.metric)?.unit ?? null;
        const operator = operatorSymbol(rule.condition.operator);
        const threshold = (value: number | null | undefined): string =>
          value === null || value === undefined
            ? formatValue(value, unit)
            : `${operator}${formatValue(value, unit)}`;
        const has = (value: number | null | undefined): boolean =>
          value !== null && value !== undefined;
        if (unit === 'state') {
          // An instance state rule has no number to compare: say when it fires ("Critical when
          // down"), not "Warn — · Crit ≥Down" (round 3).
          return (
            <span
              className="alert-rule-thresholds"
              data-testid="alert-rule-thresholds"
              data-warn={threshold(rule.condition.warn)}
              data-critical={threshold(rule.condition.critical)}
            >
              {has(rule.condition.critical) ? (
                <span className="alert-rule-threshold alert-rule-threshold--critical">
                  {t('alerts:rules.thresholds.criticalWhenDown')}
                </span>
              ) : null}
              {has(rule.condition.critical) && has(rule.condition.warn) ? (
                <span className="alert-rule-threshold__sep" aria-hidden="true">
                  ·
                </span>
              ) : null}
              {has(rule.condition.warn) ? (
                <span className="alert-rule-threshold alert-rule-threshold--warn">
                  {t('alerts:rules.thresholds.warnWhenDown')}
                </span>
              ) : null}
            </span>
          );
        }
        return (
          <span
            className="alert-rule-thresholds"
            data-testid="alert-rule-thresholds"
            data-warn={threshold(rule.condition.warn)}
            data-critical={threshold(rule.condition.critical)}
          >
            <span className="alert-rule-threshold alert-rule-threshold--warn">
              <span className="alert-rule-threshold__label">
                {t('alerts:rules.thresholds.warn')}
              </span>
              {threshold(rule.condition.warn)}
            </span>
            <span className="alert-rule-threshold__sep" aria-hidden="true">
              ·
            </span>
            <span className="alert-rule-threshold alert-rule-threshold--critical">
              <span className="alert-rule-threshold__label">
                {t('alerts:rules.thresholds.critical')}
              </span>
              {threshold(rule.condition.critical)}
            </span>
          </span>
        );
      },
    },
    {
      id: 'evaluation_unit',
      header: t('alerts:rules.columns.evaluationUnit'),
      value: (rule) => labels.evaluationUnit(rule.evaluation_unit),
      hideable: false,
      width: 112,
      // The short form in the list ("Application", "Per instance"); the editor keeps the long one.
      render: (rule) =>
        rule.evaluation_unit === 'app'
          ? t('alerts:rules.evaluationUnitShort.app')
          : t('alerts:rules.evaluationUnitShort.instance'),
    },
    {
      id: 'channels',
      header: t('alerts:rules.columns.channels'),
      value: (rule) => rule.channels.warn.length + rule.channels.critical.length,
      hideable: false,
      width: 136,
      grow: 1,
      render: (rule) => {
        if (hasNoChannel(rule)) {
          // A muted dash (round 3): the notice above the list and the group badge already say it,
          // a warning pill on every row was noise. The words stay for assistive technology.
          return (
            <span
              className="alert-rule-no-channel"
              title={t('alerts:rules.channels.noneHint')}
              data-testid="alert-rule-no-channel"
            >
              <span aria-hidden="true">{MISSING_DASH}</span>
              <span className="visually-hidden">{t('alerts:rules.columns.noChannels')}</span>
            </span>
          );
        }
        const ids = [...new Set([...rule.channels.warn, ...rule.channels.critical])];
        return (
          <span className="alert-rule-channel-names">
            {ids.map((id) => {
              const channel = channelsById.get(id);
              return channel === undefined ? (
                <span key={id} className="alert-rule-preview__muted">
                  {t('alerts:rules.channels.missing')}
                </span>
              ) : (
                <SafeText key={id} value={channel.name} />
              );
            })}
          </span>
        );
      },
    },
    {
      id: 'enabled',
      header: t('alerts:rules.columns.enabled'),
      value: (rule) => (rule.enabled ? 1 : 0),
      sortable: true,
      hideable: false,
      width: 96,
      render: (rule) => (
        <span
          className={`alert-rule-enabled alert-rule-enabled--${rule.enabled ? 'on' : 'off'}`}
          data-testid="alert-rule-enabled"
          data-enabled={String(rule.enabled)}
        >
          {rule.enabled ? t('alerts:rules.enabled.on') : t('alerts:rules.enabled.off')}
        </span>
      ),
    },
    {
      id: 'updated_at',
      header: t('alerts:rules.columns.updatedAt'),
      value: (rule) => Date.parse(rule.updated_at),
      sortable: true,
      hideable: false,
      width: 112,
      // Relative ("15 hours ago", the exact time is the tooltip): no time zone in the header.
      timeZone: false,
      render: (rule) => {
        const at = Date.parse(rule.updated_at);
        return Number.isFinite(at) ? (
          <time dateTime={rule.updated_at} title={format.dateTime(at)}>
            {format.relative(at)}
          </time>
        ) : (
          '—'
        );
      },
    },
    {
      id: 'actions',
      header: t('alerts:rules.columns.actions'),
      value: () => null,
      width: 64,
      sortable: false,
      hideable: false,
      align: 'center',
      render: (rule) => (
        <RowActions
          label={t('alerts:rules.actions.menu')}
          items={[
            {
              label: t('alerts:rules.actions.edit'),
              onClick: () => {
                void navigate(editHref(rule));
              },
              'data-testid': 'alert-rule-edit',
            },
            ...(rule.target.type === 'server' || rule.target.type === 'metric'
              ? []
              : [
                  {
                    label: t('alerts:rules.actions.clone'),
                    onClick: () => {
                      setCloning(rule);
                    },
                    'data-testid': 'alert-rule-clone',
                  },
                ]),
            {
              label: rule.enabled
                ? t('alerts:rules.actions.disable')
                : t('alerts:rules.actions.enable'),
              disabled: toggle.isPending,
              onClick: () => {
                toggle.mutate(rule);
              },
              'data-testid': 'alert-rule-toggle',
            },
            {
              label: t('alerts:rules.actions.delete'),
              danger: true,
              onClick: () => {
                setDeleting(rule);
              },
              'data-testid': 'alert-rule-delete',
            },
          ]}
        />
      ),
    },
  ];

  const total = rules.data?.length ?? 0;
  const pageState = rules.isPending
    ? 'loading'
    : rules.isError
      ? 'error'
      : total === 0
        ? 'empty'
        : 'ready';
  const filtered = state.app !== undefined || state.enabled !== 'all';
  const isOpen = (group: RuleGroup): boolean =>
    opened[group.key] ?? openByDefault(group, groups.length, total);
  const withoutChannel = groups.reduce((sum, group) => sum + group.withoutChannel, 0);
  const firingRules = groups.reduce((sum, group) => sum + group.firing, 0);
  const setAllOpen = (open: boolean): void => {
    setOpened(Object.fromEntries(groups.map((group) => [group.key, open])));
  };
  const allOpen = groups.every(isOpen);

  const groupTitle = (group: RuleGroup) => {
    if (group.kind === 'server' || group.kind === 'metric') {
      return <span>{labels.targetType(group.kind)}</span>;
    }
    const app = group.appId === null ? undefined : appsById.get(group.appId);
    return app === undefined ? (
      <span>{t('alerts:rules.columns.appId', { id: group.appId ?? '—' })}</span>
    ) : (
      <SafeText value={app.name} />
    );
  };

  return (
    <section
      className="alert-rules"
      aria-labelledby="alert-rules-title"
      data-testid="alert-rules"
      data-state={pageState}
    >
      <PageHeader
        titleId="alert-rules-title"
        title={t('alerts:rules.list.title')}
        description={t('alerts:rules.list.description')}
        actions={
          <>
            <button
              type="button"
              className="control-button"
              data-testid="alert-rule-from-template"
              onClick={openTemplates}
            >
              {t('alerts:rules.actions.fromTemplate')}
            </button>
            <button
              type="button"
              className="control-button control-button--primary"
              data-testid="alert-rule-new"
              onClick={() => {
                void navigate(newHref);
              }}
            >
              {t('alerts:rules.actions.new')}
            </button>
          </>
        }
      />
      <div
        className="alert-rules__filters"
        role="group"
        aria-label={t('alerts:rules.list.filters')}
      >
        <span className="alert-rule-select" data-testid="alert-rules-filter-app">
          <AppSelect
            apps={appList}
            value={state.app ?? null}
            loading={apps.isPending}
            allLabel={t('alerts:rules.list.allApps')}
            onAll={() => {
              set({ app: undefined });
            }}
            showEnvInValue
            onChange={(app) => {
              set({ app });
            }}
          />
        </span>
        <Segmented<AlertRulesState['enabled']>
          ariaLabel={t('alerts:rules.list.enabled')}
          value={state.enabled}
          onChange={(enabled) => {
            set({ enabled });
          }}
          options={ENABLED_FILTERS.map((value) => ({
            value,
            label:
              value === 'all'
                ? t('alerts:rules.list.enabledAll')
                : value === 'enabled'
                  ? t('alerts:rules.list.enabledOnly')
                  : t('alerts:rules.list.disabledOnly'),
            'data-testid': `alert-rules-filter-enabled-${value}`,
          }))}
          data-testid="alert-rules-filter-enabled"
        />
        {pageState === 'ready' ? (
          <span className="alert-rules__summary" data-testid="alert-rules-summary">
            <span>{t('alerts:rules.list.count', { count: total })}</span>
            <span className="alert-rules__summary-sep" aria-hidden="true">
              ·
            </span>
            <span>{t('alerts:rules.group.groups', { count: groups.length })}</span>
            {firingRules > 0 ? (
              <>
                <span className="alert-rules__summary-sep" aria-hidden="true">
                  ·
                </span>
                <span className="alert-rules__summary-firing">
                  {t('alerts:rules.group.firing', { count: firingRules })}
                </span>
              </>
            ) : null}
          </span>
        ) : null}
        {pageState === 'ready' && groups.length > 1 ? (
          <button
            type="button"
            className="control-button alert-rules__expand"
            onClick={() => {
              setAllOpen(!allOpen);
            }}
            data-testid="alert-rules-expand-all"
          >
            {allOpen ? t('alerts:rules.group.collapseAll') : t('alerts:rules.group.expandAll')}
          </button>
        ) : null}
      </div>
      {pageState === 'ready' && withoutChannel > 0 ? (
        <Notice
          tone="warn"
          data-testid="alert-rules-no-channel-notice"
          actions={
            <Link to="/alerts/channels" className="control-button">
              {t('alerts:rules.list.openChannels')}
            </Link>
          }
        >
          {t('alerts:rules.list.noChannelNotice', { count: withoutChannel })}
        </Notice>
      ) : null}
      {toggle.isError ? (
        <ErrorState
          compact
          error={errorInfo(toggle.error)}
          data-testid="alert-rules-action-error"
        />
      ) : null}
      {pageState === 'loading' ? (
        <Card aria-label={t('alerts:rules.list.caption')}>
          <LoadingState variant="table" data-testid="alert-rules-loading" />
        </Card>
      ) : pageState === 'error' ? (
        <Card aria-label={t('alerts:rules.list.caption')}>
          <ErrorState
            error={errorInfo(rules.error)}
            onRetry={() => {
              void rules.refetch();
            }}
            data-testid="alert-rules-error"
          />
        </Card>
      ) : pageState === 'empty' ? (
        <Card aria-label={t('alerts:rules.list.caption')}>
          <EmptyState
            title={
              filtered
                ? t('alerts:rules.list.emptyFilteredTitle')
                : t('alerts:rules.list.emptyTitle')
            }
            description={t('alerts:rules.list.emptyDescription')}
            actions={[
              {
                label: t('alerts:rules.actions.fromTemplate'),
                onClick: openTemplates,
                primary: true,
                'data-testid': 'alert-rules-empty-template',
              },
            ]}
            {...(filtered
              ? {
                  onClearFilters: () => {
                    set({ app: undefined, enabled: 'all' });
                  },
                }
              : {})}
            data-testid="alert-rules-empty"
          />
        </Card>
      ) : (
        <div className="alert-rules__groups" data-testid="alert-rule-groups">
          {groups.map((group) => {
            const open = isOpen(group);
            const bodyId = groupBodyId(group.key);
            return (
              <Card
                key={group.key}
                className={`alert-rule-group${open ? '' : ' alert-rule-group--closed'}`}
                flush
                data-testid="alert-rule-group"
                title={
                  <button
                    type="button"
                    className="alert-rule-group__toggle"
                    aria-expanded={open}
                    aria-controls={open ? bodyId : undefined}
                    onClick={() => {
                      setOpened((current) => ({ ...current, [group.key]: !open }));
                    }}
                    data-testid="alert-rule-group-toggle"
                    data-group={group.key}
                  >
                    <span className="alert-rule-group__chevron" aria-hidden="true" />
                    <span className="alert-rule-group__name">{groupTitle(group)}</span>
                    {group.kind !== 'app' ? null : (
                      <span className="alert-rule-group__env">
                        {group.env === null ? (
                          t('alerts:rules.columns.allEnvs')
                        ) : (
                          <SafeText value={group.env} />
                        )}
                      </span>
                    )}
                  </button>
                }
                actions={
                  <span className="alert-rule-group__facts">
                    {group.firing > 0 ? (
                      <span
                        className="alert-rule-group__pill alert-rule-group__pill--firing"
                        data-testid="alert-rule-group-firing"
                      >
                        {t('alerts:rules.group.firing', { count: group.firing })}
                      </span>
                    ) : null}
                    {/* Neutral: the notice above the groups already warns about rules without a
                        channel (round 4: twelve orange pills repeated it). */}
                    {group.withoutChannel > 0 ? (
                      <span
                        className="alert-rule-group__pill"
                        title={t('alerts:rules.channels.noneHint')}
                        data-testid="alert-rule-group-no-channel"
                      >
                        {t('alerts:rules.group.noChannel', { count: group.withoutChannel })}
                      </span>
                    ) : null}
                    {group.disabled > 0 ? (
                      <span className="alert-rule-group__pill">
                        {t('alerts:rules.group.disabled', { count: group.disabled })}
                      </span>
                    ) : null}
                    <span className="alert-rule-group__count">
                      {t('alerts:rules.list.count', { count: group.rules.length })}
                    </span>
                  </span>
                }
              >
                {open ? (
                  <div id={bodyId}>
                    <DataTable
                      tableId="alert-rules"
                      caption={t('alerts:rules.list.caption')}
                      columns={columns}
                      rows={group.rules}
                      rowKey={(rule) => rule.rule_id}
                      dataComplete
                      showRowCount={false}
                      onRowOpen={(rule) => {
                        void navigate(editHref(rule));
                      }}
                      rowAttributes={(rule) => ({
                        'data-enabled': String(rule.enabled),
                        'data-firing': activeByRule.has(rule.rule_id) ? 'true' : undefined,
                      })}
                    />
                  </div>
                ) : null}
              </Card>
            );
          })}
        </div>
      )}
      <CloneRuleDialog
        rule={cloning}
        apps={appList}
        onClose={() => {
          setCloning(null);
        }}
        onCloned={() => {
          setCloning(null);
        }}
      />
      <AlertDialog
        open={deleting !== null}
        size="narrow"
        title={t('alerts:rules.delete.title')}
        onClose={() => {
          setDeleting(null);
          remove.reset();
        }}
        data-testid="alert-rule-delete-confirm"
        footer={
          <>
            <button
              type="button"
              className="control-button"
              onClick={() => {
                setDeleting(null);
                remove.reset();
              }}
            >
              {t('alerts:rules.actions.cancel')}
            </button>
            <button
              type="button"
              className="control-button control-button--danger"
              data-testid="alert-rule-delete-confirm-ok"
              disabled={remove.isPending}
              onClick={() => {
                if (deleting !== null) {
                  remove.mutate(deleting);
                }
              }}
            >
              {t('alerts:rules.actions.delete')}
            </button>
          </>
        }
      >
        {deleting === null ? null : (
          <>
            <p>
              <SafeText value={deleting.name} className="alert-rule-dialog__name" />
            </p>
            <p>{t('alerts:rules.delete.description')}</p>
            {remove.isError ? <ErrorState compact error={errorInfo(remove.error)} /> : null}
          </>
        )}
      </AlertDialog>
    </section>
  );
}
