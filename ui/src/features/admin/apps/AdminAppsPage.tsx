// SPDX-License-Identifier: Apache-2.0
//
// Application administration `/admin/apps` (docs/15 §9.10, 05 §2.11-1 and §2.11-7, WO-39): the
// application table with its eight columns (name, environment, group, instances, tokens,
// registration policy, recommended rules, last received), create and edit (Apdex T, group,
// registration policy with the environment default shown, recommended rules), delete with the name
// typed again, and the agent install guide drawer (`app=` keeps it open in the URL). Operators see
// the list and the install guide; changes are for administrators (`apps.manage`; the server
// enforces it). Names are entered strings: SafeText only (SEC-60).
//
// Look (docs/15 §13.1, ADR-0010 C-271): the shared page header with a one-line description, the
// table in a card with the name search in its toolbar, a status dot and "3/5 up" with a small bar
// per application, the last data as a relative time (exact time in the tooltip), rows that open the
// application's dashboard, and one visible row action (install guide) with the others in a menu.
import { useQueryClient } from '@tanstack/react-query';
import type { TFunction } from 'i18next';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate } from 'react-router';

import {
  adminAppKeys,
  deleteApp,
  tokensActive,
  useAdminApps,
  type App,
  type AppDeleted,
} from '../../../api/admin/apps';
import { errorInfo } from '../../../api/errors';
import { queryKeys } from '../../../api/queryKeys';
import { untrusted } from '../../../api/untrusted';
import { Card } from '../../../components/Card';
import { COLUMN_WIDTH, DataTable, type DataTableColumn } from '../../../components/DataTable';
import { EmptyState } from '../../../components/EmptyState';
import { ErrorState } from '../../../components/ErrorState';
import { Hint } from '../../../components/Hint';
import { LoadingState } from '../../../components/LoadingState';
import { Notice } from '../../../components/Notice';
import { PageHeader } from '../../../components/PageHeader';
import { RowActions } from '../../../components/RowActions';
import { SafeText } from '../../../components/SafeText';
import { useFormat, type Formatter } from '../../../i18n/format';
import { useCan } from '../../../state/permissions';
import { AdminAppsQ } from '../../../state/urlState';
import { useClock } from '../../../state/useTimeRange';
import { useUrlState } from '../../../state/useUrlState';
import { MISSING_DASH } from '../../../utils/missing';
import { RelativeTimeCell, ROW_ACTIONS_WIDTH } from '../common/cells';
import { ConfirmDialog } from '../common/ConfirmDialog';
import { SummaryStrip, type SummaryItem } from '../common/SummaryStrip';
import { InstallGuide } from '../install/InstallGuide';

import { AppEditor } from './AppEditor';

import '../../../components/controls.css';
import '../common/admin.css';

type ScreenState = 'loading' | 'empty' | 'error' | 'ready';
type EditorState = { readonly mode: 'new' } | { readonly mode: 'edit'; readonly app: App };

/** Health of an application from its instance counts: all up, some up, none up, no instance. */
export type AppHealth = 'up' | 'partial' | 'down' | 'none';

export function appHealth(up: number, total: number): AppHealth {
  if (total <= 0) {
    return 'none';
  }
  if (up >= total) {
    return 'up';
  }
  return up <= 0 ? 'down' : 'partial';
}

/** The dashboard of an application: where a row of the list opens. */
export function appDashboardPath(appId: number): string {
  return `/apps/${String(appId)}/dashboard`;
}

/** Case-insensitive name filter of the list (`q=`). */
export function filterApps(apps: readonly App[], q: string | undefined): App[] {
  const needle = (q ?? '').trim().toLowerCase();
  if (needle === '') {
    return [...apps];
  }
  return apps.filter((app) => String(app.name).toLowerCase().includes(needle));
}

/**
 * The summary strip of the applications list: how many applications, how many agents are up of
 * all, when data last arrived, and the applications that need attention (no agent, recommended
 * rules not applied).
 */
export function appsSummary(
  apps: readonly App[],
  now: number,
  t: TFunction<['common', 'admin']>,
  format: Formatter,
): SummaryItem[] {
  let up = 0;
  let total = 0;
  let last: number | null = null;
  let noAgents = 0;
  let noRules = 0;
  for (const app of apps) {
    up += Math.max(0, app.instances_up);
    total += Math.max(0, app.instances_total);
    if (app.instances_total <= 0) {
      noAgents += 1;
    }
    if (!app.recommended_rules_applied) {
      noRules += 1;
    }
    const seen = app.last_seen_at === null ? Number.NaN : Date.parse(app.last_seen_at);
    if (Number.isFinite(seen) && (last === null || seen > last)) {
      last = seen;
    }
  }
  return [
    { key: 'apps', label: t('admin:apps.summary.apps'), value: apps.length },
    {
      key: 'agents',
      label: t('admin:apps.summary.agentsUp'),
      text: `${format.number(up)}/${format.number(total)}`,
      tone: total === 0 ? 'default' : up === total ? 'up' : up === 0 ? 'down' : 'warn',
      note: total === 0 ? t('admin:apps.summary.noAgentsYet') : undefined,
    },
    {
      key: 'last',
      label: t('admin:apps.summary.lastData'),
      text: last === null ? '—' : format.relative(last, now),
      note: last === null ? undefined : format.dateTime(last),
    },
    {
      key: 'no-agents',
      label: t('admin:apps.summary.withoutAgents'),
      value: noAgents,
      tone: noAgents > 0 ? 'warn' : 'default',
    },
    {
      key: 'no-rules',
      label: t('admin:apps.summary.withoutRules'),
      value: noRules,
      tone: noRules > 0 ? 'warn' : 'default',
    },
  ];
}

export function AdminAppsPage() {
  const { t } = useTranslation(['common', 'admin']);
  const queryClient = useQueryClient();
  const navigate = useNavigate();
  const now = useClock();
  const format = useFormat();
  const canManage = useCan('apps.manage');
  const canTokens = useCan('tokens.manage');
  const { state, set } = useUrlState(AdminAppsQ);
  const query = useAdminApps();
  const [editor, setEditor] = useState<EditorState | null>(null);
  const [deleting, setDeleting] = useState<App | null>(null);
  const [deleteName, setDeleteName] = useState('');
  const [deleteError, setDeleteError] = useState<unknown>(null);
  const [deletePending, setDeletePending] = useState(false);
  const [deleted, setDeleted] = useState<AppDeleted | null>(null);
  const [notice, setNotice] = useState<'rulesFailed' | null>(null);

  const apps = query.data?.data ?? [];
  // The URL's name filter, typed into the field by this user (plain text for the input).
  const searchText: string = state.q ?? '';
  const shown = filterApps(apps, state.q);
  const guideApp =
    state.app === undefined ? null : (apps.find((a) => a.app_id === state.app) ?? null);

  const refresh = (): void => {
    void queryClient.invalidateQueries({ queryKey: adminAppKeys.all() });
    // The shell's application selector lists the same applications.
    void queryClient.invalidateQueries({ queryKey: queryKeys.apps.all() });
  };

  const runDelete = async (): Promise<void> => {
    if (deleting === null) {
      return;
    }
    setDeletePending(true);
    setDeleteError(null);
    try {
      const result = await deleteApp(deleting.app_id, String(deleting.name));
      setDeleting(null);
      setDeleteName('');
      setDeleted(result);
      refresh();
    } catch (failure) {
      setDeleteError(failure);
    } finally {
      setDeletePending(false);
    }
  };

  const healthText = (health: AppHealth, up: number, total: number): string =>
    health === 'none'
      ? t('admin:apps.health.none')
      : health === 'up'
        ? t('admin:apps.health.up', { count: total })
        : health === 'down'
          ? t('admin:apps.health.down', { count: total })
          : t('admin:apps.health.partial', { up, total });

  const columns: DataTableColumn<App>[] = [
    {
      id: 'name',
      header: t('admin:apps.column.name'),
      value: (row) => row.name,
      width: 180,
      grow: 2,
      render: (row) => (
        <span className="admin-app-name">
          <Link to={appDashboardPath(row.app_id)} data-testid="admin-app-open">
            <SafeText value={row.name} data-testid="admin-app-name" />
          </Link>
        </span>
      ),
    },
    {
      id: 'env',
      header: t('admin:apps.column.env'),
      value: (row) => row.env,
      width: 96,
      render: (row) => <SafeText value={row.env} />,
    },
    {
      id: 'group',
      header: t('admin:apps.column.group'),
      value: (row) => row.group,
      width: 96,
      grow: 1,
      render: (row) => <SafeText value={row.group} />,
    },
    {
      id: 'instances',
      header: t('admin:apps.column.instances'),
      value: (row) => row.instances_total,
      kind: 'count',
      align: 'start',
      width: 168,
      // A status pill with its words ("● 2/3 up", "● Down", "No agents") and a bar whose down
      // part is red, so "0/5 up" is a full red bar, not an empty track (round 3 review P2).
      render: (row) => {
        const health = appHealth(row.instances_up, row.instances_total);
        const total = Math.max(0, row.instances_total);
        const up = Math.min(total, Math.max(0, row.instances_up));
        const upShare = total === 0 ? 0 : (up / total) * 100;
        return (
          <span
            className="admin-health"
            data-up={String(row.instances_up)}
            data-total={String(row.instances_total)}
          >
            <Hint title={healthText(health, row.instances_up, row.instances_total)}>
              <span
                className="admin-health__pill"
                data-health={health}
                data-testid="admin-app-health"
              >
                <span className="admin-health__dot" aria-hidden="true" />
                <span className="admin-health__text">
                  {health === 'none'
                    ? t('admin:apps.noAgents')
                    : t('admin:apps.instancesUp', {
                        up: row.instances_up,
                        total: row.instances_total,
                      })}
                </span>
              </span>
            </Hint>
            {total === 0 ? null : (
              <span className="admin-health__bar" aria-hidden="true">
                <span
                  className="admin-health__fill"
                  data-health={health}
                  style={{ width: `${String(upShare)}%` }}
                />
                <span
                  className="admin-health__fill admin-health__fill--down"
                  style={{ width: `${String(100 - upShare)}%` }}
                />
              </span>
            )}
          </span>
        );
      },
    },
    {
      id: 'tokens',
      header: t('admin:apps.column.tokens'),
      value: (row) => tokensActive(row),
      kind: 'count',
      width: COLUMN_WIDTH.number,
    },
    {
      id: 'registration_policy',
      header: t('admin:apps.column.registration_policy'),
      value: (row) => row.registration_policy,
      width: 136,
      // One line: the policy, and a small "default" badge when it is the environment's default
      // (the tooltip says so in full).
      render: (row) => (
        <span className="admin-cell-line" data-policy={row.registration_policy}>
          {row.registration_policy === 'approval'
            ? t('admin:apps.policy.approval')
            : row.registration_policy === 'auto'
              ? t('admin:apps.policy.auto')
              : MISSING_DASH}
          {row.registration_policy_inherited === true ? (
            <Hint title={t('admin:apps.policy.inheritedTooltip')}>
              <span
                className="admin-badge admin-badge--default"
                data-testid="admin-app-policy-default"
              >
                <span className="visually-hidden"> (</span>
                {t('admin:apps.policy.inheritedBadge')}
                <span className="visually-hidden">)</span>
              </span>
            </Hint>
          ) : null}
        </span>
      ),
    },
    {
      id: 'recommended_rules',
      header: t('admin:apps.column.recommended_rules'),
      value: (row) => (row.recommended_rules_applied ? 1 : 0),
      width: 112,
      render: (row) =>
        row.recommended_rules_applied ? (
          <span data-applied="true">{t('admin:apps.rulesApplied')}</span>
        ) : (
          <span className="admin-badge admin-badge--warn" data-applied="false">
            {t('admin:apps.rulesNotApplied')}
          </span>
        ),
    },
    {
      id: 'last_seen',
      header: t('admin:apps.column.last_seen'),
      value: (row) => row.last_seen_at,
      width: 120,
      render: (row) => <RelativeTimeCell iso={row.last_seen_at} now={now} />,
    },
    {
      id: 'actions',
      pin: 'end',
      header: t('admin:common.actions'),
      value: () => null,
      // Only the "⋯" button (round 4 review: an invisible "Install guide" reserved 148 px and cut
      // "Last received" at 1366); the install guide is the menu's first item.
      width: ROW_ACTIONS_WIDTH,
      hideable: false,
      sortable: false,
      render: (row) => (
        <RowActions
          label={t('admin:apps.action.more')}
          items={[
            {
              label: t('admin:apps.action.install'),
              onClick: () => {
                set({ app: row.app_id });
              },
              'data-testid': 'admin-app-install',
            },
            ...(canManage
              ? [
                  {
                    label: t('admin:apps.action.edit'),
                    onClick: () => {
                      setEditor({ mode: 'edit', app: row });
                    },
                    'data-testid': 'admin-app-edit',
                  },
                  {
                    label: t('admin:apps.action.delete'),
                    danger: true,
                    onClick: () => {
                      setDeleteError(null);
                      setDeleteName('');
                      setDeleting(row);
                    },
                    'data-testid': 'admin-app-delete',
                  },
                ]
              : []),
          ]}
        />
      ),
    },
  ];

  let screenState: ScreenState;
  if (query.isPending) {
    screenState = 'loading';
  } else if (query.isError) {
    screenState = 'error';
  } else if (apps.length === 0) {
    screenState = 'empty';
  } else {
    screenState = 'ready';
  }

  return (
    <section
      className="admin-page"
      aria-labelledby="admin-apps-title"
      aria-busy={screenState === 'loading' || undefined}
      data-testid="admin-apps"
      data-state={screenState}
      data-editable={canManage ? 'true' : 'false'}
    >
      <PageHeader
        titleId="admin-apps-title"
        title={t('admin:apps.title')}
        description={t('admin:apps.description')}
        actions={
          canManage ? (
            <button
              type="button"
              className="control-button control-button--primary"
              onClick={() => {
                setEditor({ mode: 'new' });
              }}
              data-testid="admin-app-new"
            >
              {t('admin:apps.action.new')}
            </button>
          ) : (
            <span className="admin-muted" data-testid="admin-apps-read-only">
              {t('admin:apps.readOnly')}
            </span>
          )
        }
      />
      {screenState !== 'ready' ? null : (
        <SummaryStrip
          label={t('admin:apps.summary.label')}
          items={appsSummary(apps, now, t, format)}
          data-testid="admin-apps-summary"
        />
      )}
      {deleted === null ? null : (
        <Notice
          tone="success"
          live="polite"
          onDismiss={() => {
            setDeleted(null);
          }}
          data-testid="admin-app-deleted"
        >
          {t('admin:apps.deleted', {
            tokens: deleted.tokens_revoked,
            sessions: deleted.sessions_closed,
            rules: deleted.rules_deleted,
          })}
        </Notice>
      )}
      {notice === null ? null : (
        <Notice tone="warn" live="assertive" data-testid="admin-app-rules-failed">
          {t('admin:apps.rulesFailed')}
        </Notice>
      )}
      <Card className="admin-table-card" flush aria-label={t('admin:apps.title')}>
        {screenState === 'loading' ? (
          <div className="admin-table-card__state">
            <LoadingState variant="table" data-testid="admin-apps-loading" />
          </div>
        ) : screenState === 'error' ? (
          <div className="admin-table-card__state">
            <ErrorState
              error={errorInfo(query.error)}
              onRetry={() => {
                void query.refetch();
              }}
              data-testid="admin-apps-error"
            />
          </div>
        ) : screenState === 'empty' ? (
          <div className="admin-table-card__state">
            <EmptyState
              title={t('admin:apps.empty.title')}
              description={
                canManage
                  ? t('admin:apps.empty.descriptionAdmin')
                  : t('admin:apps.empty.description')
              }
              actions={
                canManage
                  ? [
                      {
                        label: t('admin:apps.action.new'),
                        primary: true,
                        onClick: () => {
                          setEditor({ mode: 'new' });
                        },
                        'data-testid': 'admin-app-new-empty',
                      },
                    ]
                  : []
              }
              data-testid="admin-apps-empty"
            />
          </div>
        ) : (
          <DataTable
            tableId="admin-apps"
            caption={t('admin:apps.title')}
            columns={columns}
            rows={shown}
            rowKey={(row) => String(row.app_id)}
            dataComplete
            showRowCount
            toolbar={
              <input
                className="admin-input admin-search"
                type="search"
                maxLength={128}
                defaultValue={searchText}
                placeholder={t('admin:apps.searchPlaceholder')}
                aria-label={t('admin:apps.search')}
                onChange={(event) => {
                  const value = event.target.value.trim();
                  set({ q: value === '' ? undefined : untrusted(value) }, { replace: true });
                }}
                data-testid="admin-apps-search"
              />
            }
            empty={{
              title: t('admin:apps.noMatch.title'),
              description: t('admin:apps.noMatch.description'),
              onClearFilters: () => {
                set({ q: undefined });
              },
            }}
            onRowOpen={(row) => {
              void navigate(appDashboardPath(row.app_id));
            }}
            rowAttributes={(row) => ({ 'data-app-id': String(row.app_id) })}
          />
        )}
      </Card>
      {editor === null ? null : (
        <AppEditor
          app={editor.mode === 'edit' ? editor.app : null}
          onClose={() => {
            setEditor(null);
          }}
          onSaved={(saved, rulesFailed) => {
            setEditor(null);
            setNotice(rulesFailed ? 'rulesFailed' : null);
            refresh();
            if (editor.mode === 'new') {
              // Next step after registering: how to attach the agent (05 §2.11-7).
              set({ app: saved.app_id });
            }
          }}
        />
      )}
      <ConfirmDialog
        open={deleting !== null}
        title={t('admin:apps.delete.title')}
        impact={t('admin:apps.delete.impact')}
        okLabel={t('admin:apps.delete.ok')}
        okDisabled={deleting === null || deleteName !== String(deleting.name)}
        pending={deletePending}
        error={deleteError}
        onCancel={() => {
          setDeleting(null);
          setDeleteName('');
        }}
        onOk={() => {
          void runDelete();
        }}
      >
        {deleting === null ? null : (
          <label className="admin-field">
            <span className="admin-field__label">
              {t('admin:apps.delete.typeName')} <SafeText value={deleting.name} mono />
            </span>
            <input
              className="admin-input"
              type="text"
              autoComplete="off"
              spellCheck={false}
              value={deleteName}
              onChange={(event) => {
                setDeleteName(event.target.value);
              }}
              data-testid="admin-app-delete-confirm"
            />
          </label>
        )}
      </ConfirmDialog>
      {guideApp === null ? null : (
        <InstallGuide
          app={guideApp}
          canIssueTokens={canTokens}
          enrollment={canTokens ? 'allowed' : 'not-allowed'}
          onClose={() => {
            set({ app: undefined });
          }}
        />
      )}
    </section>
  );
}
