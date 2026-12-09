// SPDX-License-Identifier: Apache-2.0
//
// A custom dashboard /dashboards/:dashboardId (docs/15 §9.14, F-U15, ADR-0010 C-266): the variables
// bar (applications, environment, instance), the 12-column grid of widget cards over the global
// time range and live mode of the shell, and, for the owner and administrators, the editor: drag
// and corner-resize (keyboard: arrows, Shift + arrows, Delete), the "add widget" panel, rename and
// share, Save (with the revision it read: another editor's save in between is a conflict, nothing
// is overwritten), Cancel, Duplicate and an unsaved-changes guard on leaving. Every entered or
// collected string renders through SafeText (docs/16 §9).
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useEffect, useMemo, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useBlocker, useLocation, useNavigate, useParams } from 'react-router';

import { listApps } from '../../api/apps';
import {
  createCustomDashboard,
  customDashboardKeys,
  duplicateCustomDashboard,
  getCustomDashboard,
  isOwnerLimit,
  isRevisionConflict,
  updateCustomDashboard,
  type CustomDashboard,
  type Visibility,
} from '../../api/customDashboards';
import { errorInfo, isApiError } from '../../api/errors';
import { queryKeys } from '../../api/queryKeys';
import { Card } from '../../components/Card';
import { EmptyState } from '../../components/EmptyState';
import { ErrorState } from '../../components/ErrorState';
import { LoadingState } from '../../components/LoadingState';
import { Notice } from '../../components/Notice';
import { PageHeader } from '../../components/PageHeader';
import { SafeText } from '../../components/SafeText';
import { useFormat } from '../../i18n/format';
import { carriedQuery } from '../../state/urlState';
import { useTimeRange } from '../../state/useTimeRange';
import { useUrlState } from '../../state/useUrlState';

import { DashboardGrid } from './DashboardGrid';
import {
  DEFAULT_SIZE,
  DEFINITION_VERSION,
  definitionVariables,
  MAX_TITLE_CHARS,
  MAX_WIDGETS,
  newWidgetId,
  parseDefinition,
  serializeDefinition,
  sizeLimits,
  type Definition,
  type Variables,
  type Widget,
} from './definition';
import { Dialog } from './Dialog';
import { firstFreeSlot } from './layout';
import { SettingsDialog, type SettingsValue } from './SettingsDialog';
import { isTvSearch, tvDashboardHref } from './tv';
import { TvDashboard } from './TvBoard';
import { VariablesBar } from './VariablesBar';
import { WidgetPanel, type WidgetContent } from './WidgetPanel';
import type { WidgetEnv } from './widgets/data';
import { WidgetBody } from './widgets/WidgetBody';
import { useWidgetTitle } from './widgetTitle';

import './customDashboards.css';

export function CustomDashboardPage() {
  const { dashboardId = '' } = useParams();
  const location = useLocation();
  // The wall display (TV) mode of this dashboard (docs/25 §4.2): the shell is hidden (TvLayout).
  if (isTvSearch(location.search)) {
    return <TvDashboard dashboardId={dashboardId} />;
  }
  return <DashboardView dashboardId={dashboardId} />;
}

function DashboardView({ dashboardId }: { readonly dashboardId: string }) {
  const { t } = useTranslation(['common', 'dashboards']);
  const { state } = useUrlState();
  const carried = carriedQuery(state);
  const listHref = `/dashboards${carried === '' ? '' : `?${carried}`}`;
  const navigate = useNavigate();
  const query = useQuery({
    queryKey: customDashboardKeys.detail(dashboardId),
    queryFn: ({ signal }) => getCustomDashboard(dashboardId, signal),
    retry: (count, error) => !(isApiError(error) && error.status < 500) && count < 2,
  });
  if (query.isPending) {
    return (
      <section className="cdash" data-testid="cdash-view" data-state="loading">
        <div className="cdash-header">
          <span className="cdash-skeleton-title" aria-hidden="true" />
        </div>
        <Card aria-label={t('dashboards:view.fallbackTitle')}>
          <LoadingState variant="chart" slowHint="wait" />
        </Card>
      </section>
    );
  }
  if (query.isError) {
    const notFound =
      isApiError(query.error) && (query.error.status === 404 || query.error.status === 400);
    return (
      <section
        className="cdash"
        data-testid="cdash-view"
        data-state={notFound ? 'not-found' : 'error'}
      >
        <PageHeader title={t('dashboards:view.fallbackTitle')} />
        <Card aria-label={t('dashboards:view.fallbackTitle')}>
          {notFound ? (
            <EmptyState
              title={t('dashboards:view.notFound.title')}
              description={t('dashboards:view.notFound.description')}
              actions={[
                {
                  label: t('dashboards:view.back'),
                  onClick: () => {
                    void navigate(listHref);
                  },
                },
              ]}
              data-testid="cdash-not-found"
            />
          ) : (
            <ErrorState
              error={errorInfo(query.error)}
              onRetry={() => {
                void query.refetch();
              }}
            />
          )}
        </Card>
      </section>
    );
  }
  const definition = parseDefinition(query.data.definition);
  if (definition === null) {
    return (
      <section className="cdash" data-testid="cdash-view" data-state="unreadable">
        <PageHeader title={<SafeText value={query.data.title} />} />
        <Card aria-label={t('dashboards:view.fallbackTitle')}>
          <EmptyState
            title={t('dashboards:view.unreadable.title')}
            description={t('dashboards:view.unreadable.description')}
            actions={[
              {
                label: t('dashboards:view.back'),
                onClick: () => {
                  void navigate(listHref);
                },
              },
            ]}
          />
        </Card>
      </section>
    );
  }
  return (
    <DashboardEditor
      key={query.data.dashboard_id}
      dashboard={query.data}
      definition={definition}
      carried={carried}
      listHref={listHref}
    />
  );
}

interface Draft {
  readonly title: string;
  readonly description: string;
  readonly visibility: Visibility;
  readonly teamIds: readonly string[];
  readonly widgets: readonly Widget[];
}

function draftOf(dashboard: CustomDashboard, definition: Definition): Draft {
  return {
    title: dashboard.title,
    description: dashboard.description ?? '',
    visibility: dashboard.visibility,
    teamIds: dashboard.team_ids,
    widgets: definition.widgets,
  };
}

function definitionOf(variables: Variables, widgets: readonly Widget[]): Definition {
  return { version: DEFINITION_VERSION, variables, widgets };
}

interface EditorProps {
  readonly dashboard: CustomDashboard;
  readonly definition: Definition;
  readonly carried: string;
  readonly listHref: string;
}

function DashboardEditor({ dashboard, definition, carried, listHref }: EditorProps) {
  const { t } = useTranslation(['common', 'dashboards']);
  const location = useLocation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const format = useFormat();
  const { queryRange, live } = useTimeRange();
  const { state } = useUrlState();
  const apps = useQuery({
    queryKey: queryKeys.apps.list(),
    queryFn: () => listApps(),
    staleTime: 60_000,
  });
  const appList = useMemo(() => apps.data?.data ?? [], [apps.data]);
  const appsById = useMemo(() => new Map(appList.map((app) => [app.app_id, app])), [appList]);

  const wantsEdit = (location.state as { edit?: unknown } | null)?.edit === true;
  const [draft, setDraft] = useState<Draft | null>(() =>
    dashboard.can_edit && wantsEdit ? draftOf(dashboard, definition) : null,
  );
  const [variables, setVariables] = useState<Variables>(() => definitionVariables(definition));
  const [selectedId, setSelectedId] = useState<string | null>(null);
  const [settingsOpen, setSettingsOpen] = useState(false);
  const [announcement, setAnnouncement] = useState('');
  const [conflict, setConflict] = useState(false);
  const [problem, setProblem] = useState<string | null>(null);
  const skipGuard = useRef(false);

  const editing = draft !== null;
  const widgets = draft?.widgets ?? definition.widgets;
  const title = draft?.title ?? String(dashboard.title);
  const visibility = draft?.visibility ?? dashboard.visibility;
  const savedJson = useMemo(() => JSON.stringify(serializeDefinition(definition)), [definition]);
  const dirty =
    draft !== null &&
    (draft.title !== String(dashboard.title) ||
      draft.description !== String(dashboard.description ?? '') ||
      draft.visibility !== dashboard.visibility ||
      [...draft.teamIds].sort().join(',') !== [...dashboard.team_ids].sort().join(',') ||
      JSON.stringify(serializeDefinition(definitionOf(variables, draft.widgets))) !== savedJson);

  const blocker = useBlocker(
    ({ currentLocation, nextLocation }) =>
      dirty && !skipGuard.current && currentLocation.pathname !== nextLocation.pathname,
  );
  useEffect(() => {
    if (!dirty) {
      return undefined;
    }
    const onBeforeUnload = (event: BeforeUnloadEvent): void => {
      event.preventDefault();
    };
    window.addEventListener('beforeunload', onBeforeUnload);
    return () => {
      window.removeEventListener('beforeunload', onBeforeUnload);
    };
  }, [dirty]);

  const announce = (message: string): void => {
    setAnnouncement(message);
  };
  const titleOf = useWidgetTitle();
  const env: WidgetEnv = {
    range: queryRange,
    kind: state.kind,
    variables,
    appsById,
    live,
    carried,
  };
  const dashboardHref = (id: string): string =>
    `/dashboards/${encodeURIComponent(id)}${carried === '' ? '' : `?${carried}`}`;
  const copyTitle = (of: string): string =>
    t('dashboards:actions.copyTitle', { title: of }).slice(0, MAX_TITLE_CHARS);

  const save = useMutation({
    mutationFn: (current: Draft) =>
      updateCustomDashboard(dashboard.dashboard_id, dashboard.revision, {
        title: current.title,
        description: current.description === '' ? null : current.description,
        visibility: current.visibility,
        teamIds: current.teamIds,
        definition: serializeDefinition(definitionOf(variables, current.widgets)),
      }),
    onSuccess: (updated) => {
      queryClient.setQueryData(customDashboardKeys.detail(dashboard.dashboard_id), updated);
      void queryClient.invalidateQueries({ queryKey: customDashboardKeys.list() });
      setDraft(null);
      setSelectedId(null);
      setProblem(null);
      announce(t('dashboards:view.saved'));
    },
    onError: (error) => {
      if (isRevisionConflict(error)) {
        setConflict(true);
      } else {
        setProblem(t('dashboards:view.saveFailed'));
      }
    },
  });
  const duplicate = useMutation({
    mutationFn: () =>
      draft !== null && dirty
        ? createCustomDashboard({
            title: copyTitle(draft.title),
            description: draft.description === '' ? null : draft.description,
            visibility: 'private',
            definition: serializeDefinition(definitionOf(variables, draft.widgets)),
          })
        : duplicateCustomDashboard(dashboard.dashboard_id, copyTitle(String(dashboard.title))),
    onSuccess: (copy) => {
      skipGuard.current = true;
      void queryClient.invalidateQueries({ queryKey: customDashboardKeys.list() });
      void navigate(dashboardHref(copy.dashboard_id), { state: { edit: editing } });
    },
    onError: (error) => {
      setProblem(
        isOwnerLimit(error)
          ? t('dashboards:errors.ownerLimit')
          : t('dashboards:errors.actionFailed'),
      );
    },
  });

  const setWidgets = (next: readonly Widget[]): void => {
    if (draft !== null) {
      setDraft({ ...draft, widgets: next });
    }
  };
  const removeWidget = (id: string): void => {
    const widget = widgets.find((one) => one.id === id);
    setWidgets(widgets.filter((one) => one.id !== id));
    if (selectedId === id) {
      setSelectedId(null);
    }
    if (widget !== undefined) {
      announce(t('dashboards:grid.removed', { title: titleOf(widget) }));
    }
  };
  const addWidget = (content: WidgetContent): void => {
    if (widgets.length >= MAX_WIDGETS) {
      return;
    }
    const size = DEFAULT_SIZE[content.type];
    const rect = firstFreeSlot(widgets, size.w, size.h, sizeLimits(content.type));
    const widget = { ...content, id: newWidgetId(widgets), ...rect } as Widget;
    setWidgets([...widgets, widget]);
    announce(t('dashboards:grid.added', { title: titleOf(widget), x: rect.x + 1, y: rect.y + 1 }));
  };
  const applyWidget = (id: string, content: WidgetContent): void => {
    setWidgets(
      widgets.map((one) =>
        one.id === id
          ? ({
              ...one,
              type: content.type,
              options: content.options,
              title: content.title,
            } as Widget)
          : one,
      ),
    );
    setSelectedId(null);
  };
  const startEditing = (): void => {
    setConflict(false);
    setProblem(null);
    setDraft(draftOf(dashboard, definition));
  };
  const cancel = (): void => {
    setDraft(null);
    setSelectedId(null);
    setVariables(definitionVariables(definition));
    setProblem(null);
  };
  const reload = (): void => {
    skipGuard.current = false;
    setConflict(false);
    cancel();
    void queryClient.invalidateQueries({
      queryKey: customDashboardKeys.detail(dashboard.dashboard_id),
    });
  };

  const selected =
    selectedId === null ? null : (widgets.find((one) => one.id === selectedId) ?? null);
  const updatedAt = Date.parse(dashboard.updated_at);
  const settingsInitial: SettingsValue = {
    title,
    description: draft?.description ?? String(dashboard.description ?? ''),
    visibility,
    teamIds: draft?.teamIds ?? dashboard.team_ids,
    start: 'empty',
    apps: [],
  };

  return (
    <section
      className="cdash cdash-view"
      aria-labelledby="cdash-view-title"
      data-testid="cdash-view"
      data-state="ready"
      data-editing={editing ? 'true' : 'false'}
    >
      <PageHeader
        className="cdash-page-header"
        titleId="cdash-view-title"
        title={
          <span data-testid="cdash-view-title">
            <SafeText value={title} />
          </span>
        }
        meta={
          <>
            {editing ? (
              <>
                <button
                  type="button"
                  className="cdash-icon-button"
                  aria-label={t('dashboards:view.settings')}
                  data-testid="cdash-rename"
                  onClick={() => {
                    setSettingsOpen(true);
                  }}
                >
                  <svg width="14" height="14" viewBox="0 0 24 24" aria-hidden="true">
                    <path d="M4 20h4L19 9l-4-4L4 16zM14 6l4 4" />
                  </svg>
                </button>
                <span className="cdash-pill cdash-pill--editing">
                  {t('dashboards:view.editing')}
                </span>
              </>
            ) : null}
            <span className={`cdash-pill cdash-pill--${visibility}`}>
              {t(`dashboards:visibility.${visibility}`)}
            </span>
          </>
        }
        description={
          <span className="cdash-subtitle" data-testid="cdash-view-meta">
            <span>
              {t('dashboards:view.owner')} <SafeText value={dashboard.owner_name} />
            </span>
            {Number.isFinite(updatedAt) ? (
              <span title={format.dateTimeWithOffset(updatedAt)}>
                {t('dashboards:view.savedAt', { when: format.relative(updatedAt) })}
              </span>
            ) : null}
            {dashboard.can_edit ? null : <span>{t('dashboards:view.readOnly')}</span>}
          </span>
        }
        actions={
          <>
            {editing ? null : (
              <Link to={listHref} className="cdash-link" data-testid="cdash-back">
                {t('dashboards:view.back')}
              </Link>
            )}
            {editing ? null : (
              <Link
                to={`${tvDashboardHref(dashboard.dashboard_id)}${carried === '' ? '' : `&${carried}`}`}
                className="control-button"
                data-testid="cdash-tv"
              >
                {t('dashboards:tv.open')}
              </Link>
            )}
            <button
              type="button"
              className="control-button"
              disabled={duplicate.isPending}
              data-testid="cdash-duplicate"
              onClick={() => {
                duplicate.mutate();
              }}
            >
              {t('dashboards:actions.duplicate')}
            </button>
            {editing ? (
              <>
                <button
                  type="button"
                  className="control-button"
                  onClick={cancel}
                  data-testid="cdash-cancel"
                >
                  {t('dashboards:actions.cancel')}
                </button>
                <button
                  type="button"
                  className="control-button control-button--primary"
                  disabled={!dirty || save.isPending}
                  data-testid="cdash-save"
                  onClick={() => {
                    setProblem(null);
                    save.mutate(draft);
                  }}
                >
                  {t('dashboards:actions.save')}
                </button>
              </>
            ) : dashboard.can_edit ? (
              <button
                type="button"
                className="control-button control-button--primary"
                data-testid="cdash-edit"
                onClick={startEditing}
              >
                {t('dashboards:actions.edit')}
              </button>
            ) : null}
          </>
        }
      />

      {conflict ? (
        <Notice
          tone="error"
          live="assertive"
          actions={
            <button type="button" className="control-button" onClick={reload}>
              {t('dashboards:view.reload')}
            </button>
          }
          data-testid="cdash-conflict"
        >
          {t('dashboards:view.conflict')}
        </Notice>
      ) : null}
      {problem === null ? null : (
        <Notice tone="error" live="assertive" data-testid="cdash-problem">
          {problem}
        </Notice>
      )}

      <VariablesBar
        apps={appList}
        value={variables}
        onChange={setVariables}
        hint={editing ? t('dashboards:variables.editHint') : t('dashboards:variables.hint')}
      />
      {editing ? (
        <p id="cdash-grid-keys" className="visually-hidden">
          {t('dashboards:grid.keys')}
        </p>
      ) : null}

      <div className={`cdash-board${editing ? ' cdash-board--editing' : ''}`}>
        <div className="cdash-board__main">
          {widgets.length === 0 ? (
            editing ? (
              <div className="cdash-placeholder" data-testid="cdash-placeholder">
                <svg width="22" height="22" viewBox="0 0 24 24" aria-hidden="true">
                  <path d="M12 5v14M5 12h14" />
                </svg>
                <span>{t('dashboards:view.emptyEdit')}</span>
              </div>
            ) : (
              <Card aria-label={t('dashboards:grid.label')}>
                <EmptyState
                  title={t('dashboards:view.empty.title')}
                  description={
                    dashboard.can_edit
                      ? t('dashboards:view.empty.description')
                      : t('dashboards:view.empty.readOnly')
                  }
                  actions={
                    dashboard.can_edit
                      ? [
                          {
                            label: t('dashboards:actions.edit'),
                            onClick: startEditing,
                            'data-testid': 'cdash-empty-edit',
                          },
                        ]
                      : []
                  }
                  data-testid="cdash-view-empty"
                />
              </Card>
            )
          ) : (
            <DashboardGrid
              widgets={widgets}
              editing={editing}
              selectedId={selectedId}
              onLayoutChange={setWidgets}
              onSelect={setSelectedId}
              onRemove={removeWidget}
              announce={announce}
              titleOf={titleOf}
              typeLabel={(widget) => t(`dashboards:types.${widget.type}`)}
              renderBody={(widget, height) => (
                <WidgetBody widget={widget} title={titleOf(widget)} env={env} height={height} />
              )}
            />
          )}
        </div>
        {editing ? (
          <WidgetPanel
            widget={selected}
            apps={appList}
            variables={variables}
            canAdd={widgets.length < MAX_WIDGETS}
            onAdd={addWidget}
            onApply={applyWidget}
            onRemove={removeWidget}
            onClose={() => {
              setSelectedId(null);
            }}
          />
        ) : null}
      </div>

      <div
        className="visually-hidden"
        role="status"
        aria-live="polite"
        data-testid="cdash-announcer"
      >
        {announcement}
      </div>

      <SettingsDialog
        open={settingsOpen}
        mode="edit"
        initial={settingsInitial}
        onSubmit={(value) => {
          if (draft !== null) {
            setDraft({
              ...draft,
              title: value.title,
              description: value.description,
              visibility: value.visibility,
              teamIds: value.teamIds,
            });
          }
          setSettingsOpen(false);
        }}
        onClose={() => {
          setSettingsOpen(false);
        }}
      />
      <Dialog
        open={blocker.state === 'blocked'}
        size="narrow"
        title={t('dashboards:unsaved.title')}
        onClose={() => {
          blocker.reset?.();
        }}
        data-testid="cdash-unsaved-dialog"
        footer={
          <>
            <button
              type="button"
              className="control-button"
              onClick={() => {
                blocker.reset?.();
              }}
            >
              {t('dashboards:unsaved.stay')}
            </button>
            <button
              type="button"
              className="control-button cdash-danger-solid"
              data-testid="cdash-unsaved-leave"
              onClick={() => {
                blocker.proceed?.();
              }}
            >
              {t('dashboards:unsaved.leave')}
            </button>
          </>
        }
      >
        <p>{t('dashboards:unsaved.body')}</p>
      </Dialog>
    </section>
  );
}
