// SPDX-License-Identifier: Apache-2.0
//
// Custom dashboards list /dashboards (docs/15 §9.14, F-U15, ADR-0010 C-266): the user's own
// dashboards and those others share with everyone (title, description, owner, widgets, last
// change), "New dashboard" (empty or one of three templates: application monitoring, database
// connections, external calls), duplicate and delete with confirmation. Delete is offered only where
// the server says the user may (`can_edit`: owner or administrator). Titles, descriptions and owner
// names are entered strings: SafeText only.
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate } from 'react-router';

import { listApps } from '../../api/apps';
import {
  createCustomDashboard,
  customDashboardKeys,
  deleteCustomDashboard,
  duplicateCustomDashboard,
  isOwnerLimit,
  listCustomDashboards,
  type CustomDashboardSummary,
} from '../../api/customDashboards';
import { errorInfo } from '../../api/errors';
import { queryKeys } from '../../api/queryKeys';
import { DataTable, type DataTableColumn } from '../../components/DataTable';
import { EmptyState } from '../../components/EmptyState';
import { ErrorState } from '../../components/ErrorState';
import { LoadingState } from '../../components/LoadingState';
import { SafeText } from '../../components/SafeText';
import { useFormat } from '../../i18n/format';
import { useAuthStore } from '../../state/authStore';
import { carriedQuery } from '../../state/urlState';
import { useUrlState } from '../../state/useUrlState';

import { emptyDefinition, MAX_TITLE_CHARS, serializeDefinition } from './definition';
import { Dialog } from './Dialog';
import { SettingsDialog, type SettingsValue } from './SettingsDialog';
import { TEMPLATE_KINDS, templateDefinition, type TemplateKind } from './templates';

import './customDashboards.css';

const STARTS: readonly ('empty' | TemplateKind)[] = ['empty', ...TEMPLATE_KINDS];

const NEW_DASHBOARD: SettingsValue = {
  title: '',
  description: '',
  visibility: 'private',
  start: 'empty',
  apps: [],
};

export function CustomDashboardsPage() {
  const { t } = useTranslation(['common', 'dashboards']);
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const format = useFormat();
  const userId = useAuthStore((s) => s.user?.id ?? null);
  const { state } = useUrlState();
  const carried = carriedQuery(state);
  const dashboardHref = (id: string): string =>
    `/dashboards/${encodeURIComponent(id)}${carried === '' ? '' : `?${carried}`}`;

  const list = useQuery({
    queryKey: customDashboardKeys.list(),
    queryFn: ({ signal }) => listCustomDashboards(signal),
  });
  const apps = useQuery({
    queryKey: queryKeys.apps.list(),
    queryFn: () => listApps(),
    staleTime: 60_000,
  });
  const [creating, setCreating] = useState<SettingsValue | null>(null);
  const [deleting, setDeleting] = useState<CustomDashboardSummary | null>(null);
  const [actionError, setActionError] = useState<string | null>(null);

  const rows = useMemo(() => list.data?.data ?? [], [list.data]);
  const mine = rows.filter((row) => row.owner_id === userId);
  const shared = rows.filter((row) => row.owner_id !== userId);

  const invalidate = (): void => {
    void queryClient.invalidateQueries({ queryKey: customDashboardKeys.all() });
  };
  const limitOrGeneric = (error: unknown): string =>
    isOwnerLimit(error) ? t('dashboards:errors.ownerLimit') : t('dashboards:errors.actionFailed');

  const create = useMutation({
    mutationFn: (value: SettingsValue) =>
      createCustomDashboard({
        title: value.title,
        description: value.description === '' ? null : value.description,
        visibility: value.visibility,
        definition: serializeDefinition(
          value.start === 'empty'
            ? {
                ...emptyDefinition(),
                variables: { apps: [...value.apps], env: null, instance: null },
              }
            : templateDefinition(
                value.start,
                (key) => t(`dashboards:templates.widgets.${key}`),
                value.apps,
              ),
        ),
      }),
    onSuccess: (created) => {
      setCreating(null);
      invalidate();
      void navigate(dashboardHref(created.dashboard_id), { state: { edit: true } });
    },
  });
  const duplicate = useMutation({
    mutationFn: (row: CustomDashboardSummary) =>
      duplicateCustomDashboard(
        row.dashboard_id,
        t('dashboards:actions.copyTitle', { title: row.title }).slice(0, MAX_TITLE_CHARS),
      ),
    onSuccess: (copy) => {
      setActionError(null);
      invalidate();
      void navigate(dashboardHref(copy.dashboard_id));
    },
    onError: (error) => {
      setActionError(limitOrGeneric(error));
    },
  });
  const remove = useMutation({
    mutationFn: (row: CustomDashboardSummary) => deleteCustomDashboard(row.dashboard_id),
    onSuccess: () => {
      setDeleting(null);
      setActionError(null);
      invalidate();
    },
    onError: () => {
      setDeleting(null);
      setActionError(t('dashboards:errors.actionFailed'));
    },
  });

  const openCreate = (start: 'empty' | TemplateKind): void => {
    create.reset();
    setCreating({ ...NEW_DASHBOARD, start });
  };

  const columns = (withOwner: boolean): DataTableColumn<CustomDashboardSummary>[] => [
    {
      id: 'title',
      header: t('dashboards:list.columns.title'),
      value: (row) => row.title,
      sortable: true,
      width: 360,
      render: (row) => (
        <span className="cdash-list__name">
          <Link to={dashboardHref(row.dashboard_id)} data-testid="cdash-list-link">
            <SafeText value={row.title} />
          </Link>
          {row.description === null ? null : (
            <span className="cdash-muted cdash-list__description">
              <SafeText value={row.description} />
            </span>
          )}
        </span>
      ),
    },
    ...(withOwner
      ? [
          {
            id: 'owner',
            header: t('dashboards:list.columns.owner'),
            value: (row: CustomDashboardSummary) => row.owner_name,
            sortable: true,
            width: 160,
            render: (row: CustomDashboardSummary) => <SafeText value={row.owner_name} />,
          },
        ]
      : [
          {
            id: 'visibility',
            header: t('dashboards:list.columns.visibility'),
            value: (row: CustomDashboardSummary) => row.visibility,
            sortable: true,
            width: 120,
            render: (row: CustomDashboardSummary) => (
              <span
                className={`cdash-pill cdash-pill--${row.visibility}`}
                data-testid="cdash-list-visibility"
              >
                {t(`dashboards:visibility.${row.visibility}`)}
              </span>
            ),
          },
        ]),
    {
      id: 'widgets',
      header: t('dashboards:list.columns.widgets'),
      value: (row) => row.widget_count,
      kind: 'count',
      sortable: true,
      width: 100,
    },
    {
      id: 'updated_at',
      header: t('dashboards:list.columns.updated'),
      value: (row) => Date.parse(row.updated_at),
      sortable: true,
      width: 180,
      render: (row) => {
        const at = Date.parse(row.updated_at);
        return Number.isFinite(at) ? (
          <time dateTime={row.updated_at}>{format.dateTime(at)}</time>
        ) : (
          '—'
        );
      },
    },
    {
      id: 'actions',
      header: t('dashboards:list.columns.actions'),
      value: () => null,
      width: 190,
      hideable: false,
      render: (row) => (
        <span className="cdash-list__actions">
          <button
            type="button"
            className="control-button"
            disabled={duplicate.isPending}
            data-testid="cdash-list-duplicate"
            onClick={() => {
              duplicate.mutate(row);
            }}
          >
            {t('dashboards:actions.duplicate')}
          </button>
          {row.can_edit ? (
            <button
              type="button"
              className="control-button cdash-danger"
              data-testid="cdash-list-delete"
              onClick={() => {
                setDeleting(row);
              }}
            >
              {t('dashboards:actions.delete')}
            </button>
          ) : null}
        </span>
      ),
    },
  ];

  const pageState = list.isPending
    ? 'loading'
    : list.isError
      ? 'error'
      : rows.length === 0
        ? 'empty'
        : 'ready';

  return (
    <section
      className="cdash cdash-list"
      aria-labelledby="cdash-list-title"
      data-testid="cdash-list"
      data-state={pageState}
    >
      <header className="cdash-header">
        <div className="cdash-header__titles">
          <h1 id="cdash-list-title" className="cdash-title">
            {t('dashboards:list.title')}
          </h1>
          <p className="cdash-subtitle">{t('dashboards:list.subtitle')}</p>
        </div>
        <div className="cdash-header__actions">
          <button
            type="button"
            className="control-button control-button--primary"
            data-testid="cdash-new"
            onClick={() => {
              openCreate('empty');
            }}
          >
            {t('dashboards:actions.new')}
          </button>
        </div>
      </header>

      {actionError === null ? null : (
        <p className="cdash-banner cdash-banner--error" role="alert" data-testid="cdash-list-error">
          {actionError}
        </p>
      )}

      <section className="cdash-card" aria-labelledby="cdash-templates-title">
        <h2 id="cdash-templates-title" className="cdash-card__title">
          {t('dashboards:list.templates')}
        </h2>
        <div className="cdash-templates">
          {STARTS.map((start) => (
            <button
              key={start}
              type="button"
              className="cdash-template"
              data-testid={`cdash-template-${start}`}
              onClick={() => {
                openCreate(start);
              }}
            >
              <span className="cdash-template__name">
                {t(`dashboards:templates.${start}.name`)}
              </span>
              <span className="cdash-muted">{t(`dashboards:templates.${start}.description`)}</span>
            </button>
          ))}
        </div>
      </section>

      {list.isPending ? (
        <section className="cdash-card">
          <LoadingState variant="table" rows={4} slowHint="wait" />
        </section>
      ) : list.isError ? (
        <section className="cdash-card">
          <ErrorState
            error={errorInfo(list.error)}
            onRetry={() => {
              void list.refetch();
            }}
          />
        </section>
      ) : (
        <>
          <section
            className="cdash-card"
            aria-labelledby="cdash-mine-title"
            data-testid="cdash-mine"
          >
            <h2 id="cdash-mine-title" className="cdash-card__title">
              {t('dashboards:list.mine')}
            </h2>
            {mine.length === 0 ? (
              <EmptyState
                compact
                title={t('dashboards:list.emptyMine.title')}
                description={t('dashboards:list.emptyMine.description')}
                actions={[
                  {
                    label: t('dashboards:actions.new'),
                    onClick: () => {
                      openCreate('empty');
                    },
                    'data-testid': 'cdash-empty-new',
                  },
                ]}
                data-testid="cdash-mine-empty"
              />
            ) : (
              <DataTable
                tableId="custom-dashboards-mine"
                caption={t('dashboards:list.mine')}
                columns={columns(false)}
                rows={mine}
                rowKey={(row) => row.dashboard_id}
                dataComplete
                maxHeight={420}
              />
            )}
          </section>
          <section
            className="cdash-card"
            aria-labelledby="cdash-shared-title"
            data-testid="cdash-shared"
          >
            <h2 id="cdash-shared-title" className="cdash-card__title">
              {t('dashboards:list.shared')}
            </h2>
            {shared.length === 0 ? (
              <p className="cdash-muted" data-testid="cdash-shared-empty">
                {t('dashboards:list.emptyShared')}
              </p>
            ) : (
              <DataTable
                tableId="custom-dashboards-shared"
                caption={t('dashboards:list.shared')}
                columns={columns(true)}
                rows={shared}
                rowKey={(row) => row.dashboard_id}
                dataComplete
                maxHeight={420}
              />
            )}
          </section>
        </>
      )}

      <SettingsDialog
        open={creating !== null}
        mode="create"
        initial={creating ?? NEW_DASHBOARD}
        apps={apps.data?.data ?? []}
        busy={create.isPending}
        error={create.isError ? limitOrGeneric(create.error) : null}
        onSubmit={(value) => {
          create.mutate(value);
        }}
        onClose={() => {
          setCreating(null);
        }}
      />
      <Dialog
        open={deleting !== null}
        size="narrow"
        title={t('dashboards:delete.title')}
        onClose={() => {
          setDeleting(null);
        }}
        data-testid="cdash-delete-dialog"
        footer={
          <>
            <button
              type="button"
              className="control-button"
              onClick={() => {
                setDeleting(null);
              }}
            >
              {t('dashboards:actions.cancel')}
            </button>
            <button
              type="button"
              className="control-button cdash-danger-solid"
              disabled={remove.isPending}
              data-testid="cdash-delete-confirm"
              onClick={() => {
                if (deleting !== null) {
                  remove.mutate(deleting);
                }
              }}
            >
              {t('dashboards:actions.delete')}
            </button>
          </>
        }
      >
        {deleting === null ? null : (
          <>
            <p className="cdash-dialog__subject">
              <SafeText value={deleting.title} />
            </p>
            <p>
              {deleting.visibility === 'shared'
                ? t('dashboards:delete.bodyShared')
                : t('dashboards:delete.body')}
            </p>
          </>
        )}
      </Dialog>
    </section>
  );
}
