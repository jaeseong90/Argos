// SPDX-License-Identifier: Apache-2.0
//
// Teams `/admin/teams` (docs/15 §9.10, docs/14 §4.14, ADR-0010 C-284): the teams with their member
// and service counts; create, rename, delete; the selected team's members (a user may be in several
// teams), its services (applications and application groups, as the grants of a user with selected
// access), its databases with the number of its network devices (read only: a device names its
// teams, ADR-0011 C-307 PD-5), its hosts (ADR-0011 C-341 (1)) and its notification settings (the
// notification lane's tab). A
// member with selected access sees its personal grants plus the services of its teams; a change of
// members or services ends the sessions of the members whose applications change (the server
// decides). Administrators only (`users.manage`). Team names, descriptions, user names and group
// names are typed strings: SafeText only, never a `title` attribute (ADR-0010 C-283 (3)).
//
// Look (docs/15 §13.1, ADR-0010 C-271, C-283): the shared page header, the team table in a card
// with the name search in its toolbar, the selected team in a second card with WAI-ARIA tabs.
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { useMemo, useRef, useState, type KeyboardEvent, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';

import { roleOf, useUsers, type UserRole } from '../../../api/admin/users';
import { listApps } from '../../../api/apps';
import { errorInfo } from '../../../api/errors';
import { queryKeys } from '../../../api/queryKeys';
import {
  createTeam,
  deleteTeam,
  isNamedByPolicy,
  patchTeam,
  replaceTeamMembers,
  replaceTeamServices,
  TEAM_DESCRIPTION_MAX,
  TEAM_NAME_MAX,
  teamKeys,
  useAdminTeam,
  useAdminTeams,
  type AdminTeam,
  type AdminTeamDetail,
  type TeamMember,
} from '../../../api/teams';
import { untrusted } from '../../../api/untrusted';
import { Card } from '../../../components/Card';
import { DataTable, type DataTableColumn } from '../../../components/DataTable';
import { EmptyState } from '../../../components/EmptyState';
import { ErrorState } from '../../../components/ErrorState';
import { LoadingState } from '../../../components/LoadingState';
import { PageHeader } from '../../../components/PageHeader';
import { RowActions } from '../../../components/RowActions';
import { SafeText } from '../../../components/SafeText';
import { ADMIN_TEAM_TABS, AdminTeamsQ } from '../../../state/urlState';
import { useUrlState } from '../../../state/useUrlState';
import { hasControl } from '../apps/AppEditor';
import { TimeCell } from '../common/cells';
import { ConfirmDialog } from '../common/ConfirmDialog';
import { AppAccessField, type AccessDraft } from '../users/AppAccessField';

import { TeamDatabasesTab } from './TeamDatabasesTab';
import { TeamHostsTab } from './TeamHostsTab';
import { TeamNetworkDevices } from './TeamNetworkDevices';
import { TeamNotificationsTab } from './TeamNotificationsTab';

import '../../../components/controls.css';
import '../common/admin.css';
import './teams.css';

type TeamTab = (typeof ADMIN_TEAM_TABS)[number];

type Action =
  | { readonly kind: 'create' }
  | { readonly kind: 'edit'; readonly team: AdminTeam }
  | { readonly kind: 'delete'; readonly team: AdminTeam }
  | { readonly kind: 'members'; readonly team: AdminTeamDetail; readonly userIds: string[] }
  | { readonly kind: 'services'; readonly team: AdminTeamDetail; readonly draft: AccessDraft };

/** The role the services picker is shown for (a team has no role; any non-administrator works). */
const SERVICES_ROLE: UserRole = 'viewer';

/** Most members of a team (server limit). */
export const TEAM_MEMBERS_MAX = 500;
/** Most services of a team (server limit). */
export const TEAM_SERVICES_MAX = 200;

/** A team name the server accepts: 1..64 characters after trimming, no control characters. */
export function validTeamName(raw: string): string | null {
  const value = raw.trim();
  if (value === '' || Array.from(value).length > TEAM_NAME_MAX || hasControl(value)) {
    return null;
  }
  return value;
}

/** A description the server accepts (empty allowed): at most 256 characters, no control. */
export function validTeamDescription(raw: string): boolean {
  const value = raw.trim();
  return Array.from(value).length <= TEAM_DESCRIPTION_MAX && !hasControl(value);
}

/** Case-insensitive team name filter (`q=`). */
export function filterTeams(teams: readonly AdminTeam[], q: string | undefined): AdminTeam[] {
  const needle = (q ?? '').trim().toLowerCase();
  return needle === ''
    ? [...teams]
    : teams.filter((team) => String(team.name).toLowerCase().includes(needle));
}

export function AdminTeamsPage() {
  const { t } = useTranslation(['common', 'admin']);
  const queryClient = useQueryClient();
  const { state, set } = useUrlState(AdminTeamsQ);
  const list = useAdminTeams();
  const selectedId = state.team === undefined ? undefined : String(state.team);
  const detail = useAdminTeam(selectedId);
  const [action, setAction] = useState<Action | null>(null);
  const [name, setName] = useState('');
  const [description, setDescription] = useState('');
  const [memberSearch, setMemberSearch] = useState('');
  const [pending, setPending] = useState(false);
  const [error, setError] = useState<unknown>(null);

  const teams = list.data?.data ?? [];
  const searchText: string = state.q ?? '';
  const shown = filterTeams(teams, state.q);

  const refresh = (): void => {
    void queryClient.invalidateQueries({ queryKey: teamKeys.all() });
    // The user list shows the teams of each user.
    void queryClient.invalidateQueries({ queryKey: ['admin', 'users'] });
  };

  const open = (next: Action): void => {
    setError(null);
    setMemberSearch('');
    if (next.kind === 'create') {
      setName('');
      setDescription('');
    } else if (next.kind === 'edit') {
      setName(String(next.team.name));
      setDescription(next.team.description === null ? '' : String(next.team.description));
    }
    setAction(next);
  };

  const run = async (): Promise<void> => {
    if (action === null) {
      return;
    }
    setPending(true);
    setError(null);
    try {
      switch (action.kind) {
        case 'create': {
          const valid = validTeamName(name);
          if (valid === null || !validTeamDescription(description)) {
            return;
          }
          const created = await createTeam({ name: valid, description: description.trim() });
          set({ team: untrusted(created.team.id), tab: 'members' });
          break;
        }
        case 'edit': {
          const valid = validTeamName(name);
          if (valid === null || !validTeamDescription(description)) {
            return;
          }
          await patchTeam(action.team.id, { name: valid, description: description.trim() });
          break;
        }
        case 'delete':
          await deleteTeam(action.team.id);
          if (selectedId === action.team.id) {
            set({ team: undefined });
          }
          break;
        case 'members':
          await replaceTeamMembers(action.team.team.id, action.userIds);
          break;
        case 'services':
          await replaceTeamServices(action.team.team.id, {
            apps: action.draft.apps,
            groups: action.draft.groups,
          });
          break;
      }
      setAction(null);
      refresh();
    } catch (failure) {
      setError(failure);
    } finally {
      setPending(false);
    }
  };

  const columns: DataTableColumn<AdminTeam>[] = [
    {
      id: 'name',
      header: t('admin:teams.column.name'),
      value: (row) => row.name,
      width: 160,
      grow: 1,
      render: (row) => <SafeText value={row.name} data-testid="admin-team-name" />,
    },
    {
      id: 'members',
      header: t('admin:teams.column.members'),
      value: (row) => row.member_count,
      kind: 'count',
      width: 96,
      render: (row) => <span data-testid="admin-team-members">{row.member_count}</span>,
    },
    {
      id: 'services',
      header: t('admin:teams.column.services'),
      value: (row) => row.service_count,
      kind: 'count',
      width: 96,
      render: (row) => <span data-testid="admin-team-services-count">{row.service_count}</span>,
    },
    {
      id: 'updated_at',
      header: t('admin:teams.column.updated'),
      value: (row) => row.updated_at,
      kind: 'datetime',
      defaultHidden: true,
      render: (row) => <TimeCell iso={row.updated_at} />,
    },
  ];

  let screenState: 'loading' | 'empty' | 'error' | 'ready';
  if (list.isPending) {
    screenState = 'loading';
  } else if (list.isError) {
    screenState = 'error';
  } else if (teams.length === 0) {
    screenState = 'empty';
  } else {
    screenState = 'ready';
  }

  let title = '';
  let impact = '';
  let okLabel = '';
  let okDisabled = false;
  switch (action?.kind) {
    case 'create':
      title = t('admin:teams.createTitle');
      impact = t('admin:teams.createImpact');
      okLabel = t('admin:teams.create');
      okDisabled = validTeamName(name) === null || !validTeamDescription(description);
      break;
    case 'edit':
      title = t('admin:teams.editTitle');
      impact = t('admin:teams.editImpact');
      okLabel = t('admin:teams.save');
      okDisabled = validTeamName(name) === null || !validTeamDescription(description);
      break;
    case 'delete':
      title = t('admin:teams.deleteTitle');
      impact = t('admin:teams.deleteImpact');
      okLabel = t('admin:teams.delete');
      break;
    case 'members':
      title = t('admin:teams.members.title');
      impact = t('admin:teams.members.impact');
      okLabel = t('admin:teams.save');
      okDisabled = action.userIds.length > TEAM_MEMBERS_MAX;
      break;
    case 'services':
      title = t('admin:teams.services.title');
      impact = t('admin:teams.services.impact');
      okLabel = t('admin:teams.save');
      okDisabled = action.draft.apps.length + action.draft.groups.length > TEAM_SERVICES_MAX;
      break;
    default:
      break;
  }

  return (
    <section
      className="admin-page"
      aria-labelledby="admin-teams-title"
      aria-busy={screenState === 'loading' || undefined}
      data-testid="admin-teams"
      data-state={screenState}
    >
      <PageHeader
        titleId="admin-teams-title"
        title={t('admin:teams.title')}
        description={t('admin:teams.description')}
        actions={
          <button
            type="button"
            className="control-button control-button--primary"
            onClick={() => {
              open({ kind: 'create' });
            }}
            data-testid="admin-team-new"
          >
            {t('admin:teams.create')}
          </button>
        }
      />
      <div className="admin-teams">
        <Card
          className="admin-table-card admin-teams__list"
          flush
          aria-label={t('admin:teams.title')}
        >
          {screenState === 'loading' ? (
            <div className="admin-table-card__state">
              <LoadingState variant="table" data-testid="admin-teams-loading" />
            </div>
          ) : screenState === 'error' ? (
            <div className="admin-table-card__state">
              <ErrorState
                error={errorInfo(list.error)}
                onRetry={() => {
                  void list.refetch();
                }}
                data-testid="admin-teams-error"
              />
            </div>
          ) : screenState === 'empty' ? (
            <div className="admin-table-card__state">
              <EmptyState
                title={t('admin:teams.empty.title')}
                description={t('admin:teams.empty.description')}
                data-testid="admin-teams-empty"
              />
            </div>
          ) : (
            <DataTable
              tableId="admin-teams"
              caption={t('admin:teams.title')}
              columns={columns}
              rows={shown}
              rowKey={(row) => row.id}
              dataComplete
              showRowCount
              openOnClick
              onRowOpen={(row) => {
                set({ team: untrusted(row.id), tab: state.tab });
              }}
              toolbar={
                <input
                  className="admin-input admin-search"
                  type="search"
                  maxLength={TEAM_NAME_MAX}
                  defaultValue={searchText}
                  placeholder={t('admin:teams.searchPlaceholder')}
                  aria-label={t('admin:teams.search')}
                  onChange={(event) => {
                    const value = event.target.value.trim();
                    set({ q: value === '' ? undefined : untrusted(value) }, { replace: true });
                  }}
                  data-testid="admin-teams-search"
                />
              }
              empty={{
                title: t('admin:teams.noMatch.title'),
                description: t('admin:teams.noMatch.description'),
                onClearFilters: () => {
                  set({ q: undefined });
                },
              }}
              rowAttributes={(row) => ({
                'data-team-id': row.id,
                'data-selected': row.id === selectedId ? 'true' : 'false',
              })}
            />
          )}
        </Card>
        <TeamDetailCard
          selectedId={selectedId}
          detail={detail.data}
          loading={detail.isPending && selectedId !== undefined}
          failure={detail.isError ? detail.error : null}
          onRetry={() => {
            void detail.refetch();
          }}
          tab={state.tab}
          onTab={(tab) => {
            set({ tab }, { replace: true });
          }}
          onEdit={(team) => {
            open({ kind: 'edit', team });
          }}
          onDelete={(team) => {
            open({ kind: 'delete', team });
          }}
          onEditMembers={(team) => {
            open({ kind: 'members', team, userIds: team.members.map((m) => m.id) });
          }}
          onEditServices={(team) => {
            open({
              kind: 'services',
              team,
              draft: {
                scope: 'listed',
                apps: [...team.services.apps],
                groups: team.services.groups.map(String),
              },
            });
          }}
        />
      </div>
      <ConfirmDialog
        open={action !== null}
        title={title}
        impact={impact}
        okLabel={okLabel}
        okDisabled={okDisabled}
        pending={pending}
        error={isNamedByPolicy(error, 'team') ? null : error}
        onCancel={() => {
          setAction(null);
        }}
        onOk={() => {
          void run();
        }}
      >
        {action?.kind === 'delete' || action?.kind === 'edit' ? (
          <p className="admin-note" data-testid="admin-team-subject">
            <SafeText value={action.team.name} />
          </p>
        ) : null}
        {isNamedByPolicy(error, 'team') ? (
          <p className="admin-error" role="alert" data-testid="admin-team-in-use">
            {t('admin:teams.inUse')}
          </p>
        ) : null}
        {action?.kind === 'members' || action?.kind === 'services' ? (
          <p className="admin-note" data-testid="admin-team-subject">
            <SafeText value={action.team.team.name} />
          </p>
        ) : null}
        {action?.kind === 'create' || action?.kind === 'edit' ? (
          <>
            <label className="admin-field">
              <span className="admin-field__label">{t('admin:teams.name')}</span>
              <input
                className="admin-input"
                type="text"
                autoComplete="off"
                maxLength={TEAM_NAME_MAX}
                value={name}
                onChange={(event) => {
                  setName(event.target.value);
                }}
                data-testid="admin-team-field-name"
              />
              <span className="admin-field__help">
                {t('admin:teams.nameHelp', { max: TEAM_NAME_MAX })}
              </span>
            </label>
            <label className="admin-field">
              <span className="admin-field__label">{t('admin:teams.descriptionLabel')}</span>
              <input
                className="admin-input"
                type="text"
                autoComplete="off"
                maxLength={TEAM_DESCRIPTION_MAX}
                value={description}
                onChange={(event) => {
                  setDescription(event.target.value);
                }}
                data-testid="admin-team-field-description"
              />
              <span className="admin-field__help">
                {t('admin:teams.descriptionHelp', { max: TEAM_DESCRIPTION_MAX })}
              </span>
            </label>
          </>
        ) : null}
        {action?.kind === 'members' ? (
          <MembersPicker
            value={action.userIds}
            search={memberSearch}
            onSearch={setMemberSearch}
            onChange={(userIds) => {
              setAction({ ...action, userIds });
            }}
          />
        ) : null}
        {action?.kind === 'services' ? (
          <AppAccessField
            role={SERVICES_ROLE}
            mode="team"
            value={action.draft}
            onChange={(draft) => {
              setAction({ ...action, draft: { ...draft, scope: 'listed' } });
            }}
          />
        ) : null}
      </ConfirmDialog>
    </section>
  );
}

interface TeamDetailCardProps {
  readonly selectedId: string | undefined;
  readonly detail: AdminTeamDetail | undefined;
  readonly loading: boolean;
  readonly failure: unknown;
  readonly onRetry: () => void;
  readonly tab: TeamTab;
  readonly onTab: (tab: TeamTab) => void;
  readonly onEdit: (team: AdminTeam) => void;
  readonly onDelete: (team: AdminTeam) => void;
  readonly onEditMembers: (team: AdminTeamDetail) => void;
  readonly onEditServices: (team: AdminTeamDetail) => void;
}

function TeamDetailCard({
  selectedId,
  detail,
  loading,
  failure,
  onRetry,
  tab,
  onTab,
  onEdit,
  onDelete,
  onEditMembers,
  onEditServices,
}: TeamDetailCardProps) {
  const { t } = useTranslation(['common', 'admin']);
  if (selectedId === undefined) {
    return (
      <Card className="admin-teams__detail" aria-label={t('admin:teams.select.title')}>
        <EmptyState
          title={t('admin:teams.select.title')}
          description={t('admin:teams.select.description')}
          data-testid="admin-team-none"
        />
      </Card>
    );
  }
  if (loading) {
    return (
      <Card className="admin-teams__detail" aria-label={t('admin:teams.tabs.label')}>
        <LoadingState variant="table" data-testid="admin-team-loading" />
      </Card>
    );
  }
  if (failure !== null || detail === undefined) {
    return (
      <Card className="admin-teams__detail" aria-label={t('admin:teams.tabs.label')}>
        <ErrorState error={errorInfo(failure)} onRetry={onRetry} data-testid="admin-team-error" />
      </Card>
    );
  }
  const team = detail.team;
  return (
    <Card
      className="admin-teams__detail"
      title={<SafeText value={team.name} data-testid="admin-team-title" />}
      description={
        team.description === null ? undefined : (
          <SafeText value={team.description} maxLines={2} data-testid="admin-team-description" />
        )
      }
      actions={
        <RowActions
          label={t('admin:teams.more')}
          items={[
            {
              label: t('admin:teams.edit'),
              onClick: () => {
                onEdit(team);
              },
              'data-testid': 'admin-team-edit',
            },
            {
              label: t('admin:teams.delete'),
              danger: true,
              onClick: () => {
                onDelete(team);
              },
              'data-testid': 'admin-team-delete',
            },
          ]}
        />
      }
    >
      <div data-testid="admin-team-detail" data-team-id={team.id}>
        <TeamTabs active={tab} onChange={onTab}>
          {tab === 'members' ? (
            <MembersTab detail={detail} onEdit={onEditMembers} />
          ) : tab === 'services' ? (
            <ServicesTab detail={detail} onEdit={onEditServices} />
          ) : tab === 'databases' ? (
            <>
              <TeamDatabasesTab teamId={team.id} />
              <TeamNetworkDevices team={team} />
            </>
          ) : tab === 'hosts' ? (
            <TeamHostsTab team={team} />
          ) : (
            <TeamNotificationsTab teamId={team.id} />
          )}
        </TeamTabs>
      </div>
    </Card>
  );
}

function tabLabelKey(tab: TeamTab): `admin:teams.tabs.${TeamTab}` {
  return `admin:teams.tabs.${tab}`;
}

/** WAI-ARIA tabs with automatic activation (as the instance detail, docs/15 §13). */
function TeamTabs({
  active,
  onChange,
  children,
}: {
  readonly active: TeamTab;
  readonly onChange: (tab: TeamTab) => void;
  readonly children: ReactNode;
}) {
  const { t } = useTranslation(['common', 'admin']);
  const refs = useRef(new Map<TeamTab, HTMLButtonElement | null>());
  const move = (event: KeyboardEvent<HTMLButtonElement>): void => {
    const index = ADMIN_TEAM_TABS.indexOf(active);
    let next: number | null = null;
    if (event.key === 'ArrowRight') {
      next = (index + 1) % ADMIN_TEAM_TABS.length;
    } else if (event.key === 'ArrowLeft') {
      next = (index - 1 + ADMIN_TEAM_TABS.length) % ADMIN_TEAM_TABS.length;
    } else if (event.key === 'Home') {
      next = 0;
    } else if (event.key === 'End') {
      next = ADMIN_TEAM_TABS.length - 1;
    }
    if (next === null) {
      return;
    }
    event.preventDefault();
    const tab = ADMIN_TEAM_TABS[next];
    if (tab !== undefined) {
      onChange(tab);
      refs.current.get(tab)?.focus();
    }
  };
  return (
    <div className="admin-team-tabs">
      <div
        role="tablist"
        aria-label={t('admin:teams.tabs.label')}
        className="admin-team-tabs__list"
        data-testid="admin-team-tabs"
      >
        {ADMIN_TEAM_TABS.map((tab) => {
          const selected = tab === active;
          return (
            <button
              key={tab}
              ref={(element) => {
                refs.current.set(tab, element);
              }}
              type="button"
              role="tab"
              id={`admin-team-tab-${tab}`}
              aria-selected={selected}
              aria-controls={selected ? `admin-team-tabpanel-${tab}` : undefined}
              tabIndex={selected ? 0 : -1}
              className={`admin-team-tabs__tab${selected ? ' admin-team-tabs__tab--active' : ''}`}
              onClick={() => {
                onChange(tab);
              }}
              onKeyDown={move}
              data-testid={`admin-team-tab-${tab}`}
            >
              {t(tabLabelKey(tab))}
            </button>
          );
        })}
      </div>
      <div
        role="tabpanel"
        id={`admin-team-tabpanel-${active}`}
        aria-labelledby={`admin-team-tab-${active}`}
        className="admin-team-tabs__panel"
        data-testid={`admin-team-panel-${active}`}
      >
        {children}
      </div>
    </div>
  );
}

function MembersTab({
  detail,
  onEdit,
}: {
  readonly detail: AdminTeamDetail;
  readonly onEdit: (team: AdminTeamDetail) => void;
}) {
  const { t } = useTranslation(['common', 'admin']);
  const columns: DataTableColumn<TeamMember>[] = [
    {
      id: 'username',
      header: t('admin:users.column.username'),
      value: (row) => row.username,
      width: 160,
      grow: 1,
      render: (row) => <SafeText value={row.username} data-testid="admin-team-member-name" />,
    },
    {
      id: 'roles',
      header: t('admin:users.column.roles'),
      value: (row) => row.roles[0] ?? 'viewer',
      width: 120,
      render: (row) => (
        <span className="admin-chip" data-role={row.roles[0] ?? 'viewer'}>
          {t(`admin:users.role.${row.roles[0] ?? 'viewer'}`)}
        </span>
      ),
    },
    {
      id: 'access',
      header: t('admin:users.column.access'),
      value: (row) => row.app_scope,
      width: 160,
      render: (row) => (
        <span data-testid="admin-team-member-scope" data-scope={row.app_scope}>
          {row.app_scope === 'all'
            ? t('admin:teams.members.scopeAll')
            : t('admin:teams.members.scopeListed')}
          {row.enabled ? null : (
            <span className="admin-muted"> · {t('admin:teams.members.disabled')}</span>
          )}
        </span>
      ),
    },
  ];
  return (
    <div className="admin-team-panel" data-testid="admin-team-members-tab">
      <div className="admin-toolbar">
        <span className="admin-muted" data-testid="admin-team-member-count">
          {t('admin:teams.memberCount', { count: detail.members.length })}
        </span>
        <button
          type="button"
          className="control-button"
          onClick={() => {
            onEdit(detail);
          }}
          data-testid="admin-team-members-edit"
        >
          {t('admin:teams.members.edit')}
        </button>
      </div>
      <p className="admin-note">{t('admin:teams.members.note')}</p>
      {detail.members.length === 0 ? (
        <EmptyState title={t('admin:teams.members.none')} data-testid="admin-team-members-empty" />
      ) : (
        <DataTable
          tableId="admin-team-members"
          caption={t('admin:teams.tabs.members')}
          columns={columns}
          rows={detail.members}
          rowKey={(row) => row.id}
          dataComplete
          rowAttributes={(row) => ({ 'data-user-id': row.id })}
        />
      )}
    </div>
  );
}

function ServicesTab({
  detail,
  onEdit,
}: {
  readonly detail: AdminTeamDetail;
  readonly onEdit: (team: AdminTeamDetail) => void;
}) {
  const { t } = useTranslation(['common', 'admin']);
  const apps = useQueryApps();
  const services = detail.services;
  const empty = services.apps.length === 0 && services.groups.length === 0;
  return (
    <div className="admin-team-panel" data-testid="admin-team-services-tab">
      <div className="admin-toolbar">
        <span className="admin-muted" data-testid="admin-team-service-count">
          {t('admin:teams.serviceCount', { count: services.apps.length + services.groups.length })}
        </span>
        <button
          type="button"
          className="control-button"
          onClick={() => {
            onEdit(detail);
          }}
          data-testid="admin-team-services-edit"
        >
          {t('admin:teams.services.edit')}
        </button>
      </div>
      {empty ? (
        <EmptyState
          title={t('admin:teams.services.none')}
          data-testid="admin-team-services-empty"
        />
      ) : (
        <div className="admin-team-services">
          <section aria-labelledby="admin-team-services-apps">
            <h3 id="admin-team-services-apps" className="admin-team-services__title">
              {t('admin:teams.services.apps')}
            </h3>
            {services.apps.length === 0 ? (
              <p className="admin-muted">{t('admin:teams.services.none')}</p>
            ) : (
              <ul className="admin-team-services__list">
                {services.apps.map((id) => {
                  const app = apps.get(id);
                  return (
                    <li key={id} data-testid="admin-team-service-app" data-app-id={id}>
                      {app === undefined ? (
                        t('admin:teams.services.unknownApp', { id })
                      ) : (
                        <>
                          <SafeText value={app.name} />{' '}
                          <span className="admin-muted">
                            <SafeText value={app.env} />
                          </span>
                        </>
                      )}
                    </li>
                  );
                })}
              </ul>
            )}
          </section>
          <section aria-labelledby="admin-team-services-groups">
            <h3 id="admin-team-services-groups" className="admin-team-services__title">
              {t('admin:teams.services.groups')}
            </h3>
            {services.groups.length === 0 ? (
              <p className="admin-muted">{t('admin:teams.services.none')}</p>
            ) : (
              <ul className="admin-team-services__list">
                {services.groups.map((group) => (
                  <li key={String(group)} data-testid="admin-team-service-group">
                    <SafeText value={group} />
                  </li>
                ))}
              </ul>
            )}
          </section>
        </div>
      )}
    </div>
  );
}

/** The applications by id (the same key and freshness as the top bar's list: one request). */
function useQueryApps(): ReadonlyMap<number, { readonly name: string; readonly env: string }> {
  const query = useQuery({
    queryKey: queryKeys.apps.list(),
    queryFn: () => listApps(),
    staleTime: 60_000,
  });
  return useMemo(() => {
    const map = new Map<number, { readonly name: string; readonly env: string }>();
    for (const app of query.data?.data ?? []) {
      map.set(app.app_id, { name: app.name, env: app.env });
    }
    return map;
  }, [query.data]);
}

/** The member editor: every user with a checkbox, filtered by name. */
function MembersPicker({
  value,
  search,
  onSearch,
  onChange,
}: {
  readonly value: readonly string[];
  readonly search: string;
  readonly onSearch: (text: string) => void;
  readonly onChange: (userIds: string[]) => void;
}) {
  const { t } = useTranslation(['common', 'admin']);
  const users = useUsers();
  const rows = useMemo(
    () =>
      [...(users.data?.data ?? [])].sort((a, b) =>
        String(a.username).localeCompare(String(b.username)),
      ),
    [users.data],
  );
  const needle = search.trim().toLowerCase();
  const shown = rows.filter(
    (user) => needle === '' || String(user.username).toLowerCase().includes(needle),
  );
  const toggle = (id: string, on: boolean): void => {
    const next = on ? [...value, id] : value.filter((v) => v !== id);
    onChange([...new Set(next)]);
  };
  return (
    <span className="admin-field" data-testid="admin-team-members-picker">
      <input
        className="admin-input"
        type="search"
        value={search}
        placeholder={t('admin:teams.members.search')}
        aria-label={t('admin:teams.members.search')}
        onChange={(event) => {
          onSearch(event.target.value);
        }}
        data-testid="admin-team-members-search"
      />
      <fieldset className="admin-access__list" aria-label={t('admin:teams.tabs.members')}>
        {shown.length === 0 ? (
          <span className="admin-muted">{t('admin:teams.members.noUsers')}</span>
        ) : (
          shown.map((user) => (
            <label key={user.id} className="admin-field admin-field--inline">
              <input
                type="checkbox"
                checked={value.includes(user.id)}
                onChange={(event) => {
                  toggle(user.id, event.target.checked);
                }}
                data-testid={`admin-team-member-${user.id}`}
              />
              <span>
                <SafeText value={user.username} />{' '}
                <span className="admin-muted">{t(`admin:users.role.${roleOf(user)}`)}</span>
              </span>
            </label>
          ))
        )}
      </fieldset>
      {value.length > TEAM_MEMBERS_MAX ? (
        <span className="admin-error" role="alert">
          {t('admin:teams.members.tooMany', { max: TEAM_MEMBERS_MAX })}
        </span>
      ) : null}
    </span>
  );
}
