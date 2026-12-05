// SPDX-License-Identifier: Apache-2.0
//
// Users and roles `/admin/users` (docs/15 §9.10, docs/14 §4.14, docs/16 §7.10, ADR-0010 C-109 and
// C-136 (3), WO-39): the users with role, enabled, lockout and "must change password" state; create
// (one role; the generated initial password is shown once, the user changes it at first login),
// change the role (the user's sessions end), enable or disable, end every session, release a
// lockout, set a new password the user must change, grant `pii.view` to an administrator, and
// delete (not one's own account; the server also keeps the last administrator), and set the
// application access: all applications or selected applications and groups (ADR-0010 C-276; a
// change ends the user's sessions like a role change; administrators are always all), the e-mail
// address and the teams of a user (ADR-0010 C-284: a user with selected access also sees the
// services of its teams). Administrators only (`users.manage`). User names, team names and e-mail
// addresses are entered strings (SafeText).
//
// Look (docs/15 §13.1, ADR-0010 C-271): the shared page header, the table in a card with the name
// search in its toolbar, the role as a chip (changed through the row menu, the new role picked in
// the confirmation), and one visible row action (set password) with the others in a menu, delete
// last and red.
import { useQueryClient } from '@tanstack/react-query';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';

import {
  adminUserKeys,
  createUser,
  deleteUser,
  isLocked,
  patchUser,
  resetUserPassword,
  revokeUserSessions,
  roleOf,
  unlockUser,
  USER_ROLES,
  USERNAME_MAX,
  useUsers,
  type AdminUser,
  type UserRole,
} from '../../../api/admin/users';
import { errorInfo } from '../../../api/errors';
import { EMAIL_MAX, isNamedByPolicy, useAdminTeams, validEmail } from '../../../api/teams';
import { untrusted } from '../../../api/untrusted';
import { Card } from '../../../components/Card';
import { DataTable, type DataTableColumn } from '../../../components/DataTable';
import { EmptyState } from '../../../components/EmptyState';
import { ErrorState } from '../../../components/ErrorState';
import { LoadingState } from '../../../components/LoadingState';
import { PageHeader } from '../../../components/PageHeader';
import { RowActions, type RowAction } from '../../../components/RowActions';
import { SafeText } from '../../../components/SafeText';
import { Segmented } from '../../../components/Segmented';
import { Switch } from '../../../components/Switch';
import { useAuthStore } from '../../../state/authStore';
import { AdminUsersQ } from '../../../state/urlState';
import { useClock } from '../../../state/useTimeRange';
import { useUrlState } from '../../../state/useUrlState';
import { hasControl } from '../apps/AppEditor';
import { ROW_ACTIONS_WIDTH, TimeCell, YesNo } from '../common/cells';
import { ConfirmDialog } from '../common/ConfirmDialog';
import { OnceSecretDialog, type OnceSecret } from '../common/OnceSecretDialog';

import {
  accessRequest,
  AccessSummary,
  ALL_ACCESS,
  AppAccessField,
  draftOfAccess,
  sameAccess,
  type AccessDraft,
} from './AppAccessField';
import { sameTeams, TeamsCell, TeamsField } from './TeamsField';

import '../../../components/controls.css';
import '../common/admin.css';

type ScreenState = 'loading' | 'empty' | 'error' | 'ready';

type Action =
  | { readonly kind: 'create' }
  | { readonly kind: 'role'; readonly user: AdminUser; readonly role: UserRole }
  | { readonly kind: 'enabled'; readonly user: AdminUser; readonly enabled: boolean }
  | { readonly kind: 'pii'; readonly user: AdminUser; readonly grant: boolean }
  | { readonly kind: 'access'; readonly user: AdminUser; readonly draft: AccessDraft }
  | { readonly kind: 'email'; readonly user: AdminUser; readonly email: string }
  | { readonly kind: 'teams'; readonly user: AdminUser; readonly teamIds: readonly string[] }
  | { readonly kind: 'sessions'; readonly user: AdminUser }
  | { readonly kind: 'unlock'; readonly user: AdminUser }
  | { readonly kind: 'reset'; readonly user: AdminUser }
  | { readonly kind: 'delete'; readonly user: AdminUser };

/** Minimum length the password policy asks for (docs/16 §7.4, server PasswordPolicy). */
export const PASSWORD_MIN = 12;

/** A user name the server accepts: 1..64 characters, letters or digits first, no control. */
export function validUsername(raw: string): string | null {
  const value = raw.trim();
  if (
    value === '' ||
    Array.from(value).length > USERNAME_MAX ||
    hasControl(value) ||
    !/^[\p{L}\p{N}][\p{L}\p{N}._@+-]*$/u.test(value)
  ) {
    return null;
  }
  return value;
}

/** Case-insensitive user name filter (`q=`). */
export function filterUsers(users: readonly AdminUser[], q: string | undefined): AdminUser[] {
  const needle = (q ?? '').trim().toLowerCase();
  return needle === ''
    ? [...users]
    : users.filter((user) => String(user.username).toLowerCase().includes(needle));
}

export function AdminUsersPage() {
  const { t } = useTranslation(['common', 'admin']);
  const queryClient = useQueryClient();
  const me = useAuthStore((s) => s.user);
  const { state, set } = useUrlState(AdminUsersQ);
  const query = useUsers();
  const now = useClock();
  const [action, setAction] = useState<Action | null>(null);
  const [username, setUsername] = useState('');
  const [newRole, setNewRole] = useState<UserRole>('viewer');
  const [mustChange, setMustChange] = useState(true);
  const [createAccess, setCreateAccess] = useState<AccessDraft>(ALL_ACCESS);
  const [createEmail, setCreateEmail] = useState('');
  const [createTeams, setCreateTeams] = useState<readonly string[]>([]);
  const teamsQuery = useAdminTeams();
  const teamNames = new Map<string, string>(
    (teamsQuery.data?.data ?? []).map((team) => [team.id, String(team.name)]),
  );
  const [password, setPassword] = useState('');
  const [pending, setPending] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const [secret, setSecret] = useState<OnceSecret | null>(null);

  const users = query.data?.data ?? [];
  // The URL's name filter, typed into the field by this user (plain text for the input).
  const searchText: string = state.q ?? '';
  const shown = filterUsers(users, state.q);

  const refresh = (): void => {
    void queryClient.invalidateQueries({ queryKey: adminUserKeys.list() });
  };

  const open = (next: Action): void => {
    setError(null);
    setPassword('');
    if (next.kind === 'create') {
      setUsername('');
      setNewRole('viewer');
      setMustChange(true);
      setCreateAccess(ALL_ACCESS);
      setCreateEmail('');
      setCreateTeams([]);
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
          const name = validUsername(username);
          if (name === null) {
            return;
          }
          if (!validEmail(createEmail)) {
            return;
          }
          const created = await createUser({
            username: name,
            role: newRole,
            mustChangePassword: mustChange,
            email: createEmail.trim(),
            teamIds: createTeams,
            // Absent: all applications (the server's default).
            ...(createAccess.scope === 'listed' && newRole !== 'admin'
              ? { appAccess: accessRequest(createAccess, newRole) }
              : {}),
          });
          setAction(null);
          setUsername('');
          if (created.initial_password !== undefined && created.initial_password !== '') {
            setSecret({ kind: 'password', value: created.initial_password });
          }
          break;
        }
        case 'role':
          await patchUser(action.user.id, { roles: [action.role] });
          setAction(null);
          break;
        case 'enabled':
          await patchUser(action.user.id, { enabled: action.enabled });
          setAction(null);
          break;
        case 'pii':
          await patchUser(action.user.id, { permissions: action.grant ? ['pii.view'] : [] });
          setAction(null);
          break;
        case 'access':
          await patchUser(action.user.id, {
            app_access: accessRequest(action.draft, roleOf(action.user)),
          });
          setAction(null);
          break;
        case 'email':
          if (!validEmail(action.email)) {
            return;
          }
          await patchUser(action.user.id, { email: action.email.trim() });
          setAction(null);
          break;
        case 'teams':
          await patchUser(action.user.id, { team_ids: [...action.teamIds] });
          setAction(null);
          break;
        case 'sessions':
          await revokeUserSessions(action.user.id);
          setAction(null);
          break;
        case 'unlock':
          await unlockUser(action.user.id);
          setAction(null);
          break;
        case 'reset':
          if (Array.from(password).length < PASSWORD_MIN) {
            return;
          }
          await resetUserPassword(action.user.id, password);
          setPassword('');
          setAction(null);
          break;
        case 'delete':
          await deleteUser(action.user.id);
          setAction(null);
          break;
      }
      refresh();
    } catch (failure) {
      setError(failure);
    } finally {
      setPending(false);
    }
  };

  const columns: DataTableColumn<AdminUser>[] = [
    {
      id: 'username',
      header: t('admin:users.column.username'),
      value: (row) => row.username,
      width: 140,
      grow: 1,
      render: (row) => <SafeText value={row.username} data-testid="admin-user-name" />,
    },
    {
      id: 'roles',
      header: t('admin:users.column.roles'),
      value: (row) => roleOf(row),
      width: 120,
      render: (row) => (
        <span className="admin-chip" data-role={roleOf(row)} data-testid="admin-user-role-chip">
          {t(`admin:users.role.${roleOf(row)}`)}
        </span>
      ),
    },
    {
      id: 'access',
      header: t('admin:users.column.access'),
      value: (row) => (draftOfAccess(row.app_access, roleOf(row)).scope === 'all' ? 0 : 1),
      width: 150,
      render: (row) => <AccessSummary access={row.app_access} role={roleOf(row)} />,
    },
    {
      id: 'teams',
      header: t('admin:users.column.teams'),
      value: (row) => row.team_ids.length,
      width: 160,
      render: (row) => <TeamsCell teamIds={row.team_ids} names={teamNames} />,
    },
    {
      id: 'email',
      header: t('admin:users.column.email'),
      value: (row) => row.email ?? null,
      width: 200,
      // Personal data: shown on demand through the Columns menu.
      defaultHidden: true,
      render: (row) =>
        row.email === null ? (
          <span className="admin-muted" data-testid="admin-user-email-cell">
            {t('admin:users.email.none')}
          </span>
        ) : (
          <span data-testid="admin-user-email-cell">
            <SafeText value={row.email} />
          </span>
        ),
    },
    {
      id: 'enabled',
      header: t('admin:users.column.enabled'),
      value: (row) => (row.enabled ? 1 : 0),
      width: 80,
      render: (row) => <YesNo value={row.enabled} />,
    },
    {
      id: 'locked',
      header: t('admin:users.column.locked'),
      value: (row) => row.locked_until,
      width: 192,
      render: (row) =>
        isLocked(row, now) ? (
          <span className="admin-badge admin-badge--warn" data-locked="true">
            {t('admin:users.lockedUntil')} <TimeCell iso={row.locked_until} />
          </span>
        ) : (
          <span data-locked="false">{t('admin:common.no')}</span>
        ),
    },
    {
      id: 'must_change_password',
      header: t('admin:users.column.must_change_password'),
      value: (row) => (row.must_change_password ? 1 : 0),
      width: 130,
      render: (row) => <YesNo value={row.must_change_password} />,
    },
    {
      id: 'pii',
      header: t('admin:users.column.pii'),
      value: (row) => (row.permissions.includes('pii.view') ? 1 : 0),
      width: 150,
      render: (row) =>
        roleOf(row) === 'admin' ? (
          // A switch whose name is the permission and whose text is its state ("Allowed" / "Not
          // allowed"): a checkbox labelled with a state was ambiguous (round 4 review).
          <Switch
            dense
            checked={row.permissions.includes('pii.view')}
            onChange={(grant) => {
              open({ kind: 'pii', user: row, grant });
            }}
            label={
              <>
                <span className="visually-hidden">{t('admin:users.piiView')}: </span>
                <span className={row.permissions.includes('pii.view') ? undefined : 'admin-muted'}>
                  {row.permissions.includes('pii.view')
                    ? t('admin:users.piiAllowed')
                    : t('admin:users.piiNotAllowed')}
                </span>
              </>
            }
            data-testid="admin-user-pii"
          />
        ) : (
          <span className="admin-muted">{t('admin:users.piiAdminOnly')}</span>
        ),
    },
    {
      id: 'created_at',
      header: t('admin:users.column.created_at'),
      value: (row) => row.created_at,
      kind: 'datetime',
      // Fits at 1366 only when hidden by default (the Columns menu shows it).
      defaultHidden: true,
      render: (row) => <TimeCell iso={row.created_at} />,
    },
    {
      id: 'actions',
      pin: 'end',
      header: t('admin:common.actions'),
      value: () => null,
      // Only the "⋯" button, always visible; setting a new password is the menu's first item
      // (round 4 review: one RowActions pattern on the administration tables).
      width: ROW_ACTIONS_WIDTH,
      hideable: false,
      sortable: false,
      render: (row) => {
        const self = me?.id === row.id;
        const items: RowAction[] = [
          {
            label: t('admin:users.resetPassword'),
            onClick: () => {
              open({ kind: 'reset', user: row });
            },
            'data-testid': 'admin-user-reset-password',
          },
          {
            label: t('admin:users.changeRole'),
            disabled: self,
            onClick: () => {
              open({ kind: 'role', user: row, role: roleOf(row) });
            },
            'data-testid': 'admin-user-role',
          },
          {
            label: t('admin:users.access.action'),
            // Administrators always see every application (the server refuses anything else).
            disabled: roleOf(row) === 'admin',
            onClick: () => {
              open({
                kind: 'access',
                user: row,
                draft: draftOfAccess(row.app_access, roleOf(row)),
              });
            },
            'data-testid': 'admin-user-access-edit',
          },
          {
            label: t('admin:users.teams.action'),
            onClick: () => {
              open({ kind: 'teams', user: row, teamIds: row.team_ids });
            },
            'data-testid': 'admin-user-teams-edit',
          },
          {
            label: t('admin:users.email.action'),
            onClick: () => {
              open({ kind: 'email', user: row, email: row.email ?? '' });
            },
            'data-testid': 'admin-user-email-edit',
          },
          {
            label: row.enabled ? t('admin:users.disable') : t('admin:users.enable'),
            disabled: self,
            onClick: () => {
              open({ kind: 'enabled', user: row, enabled: !row.enabled });
            },
            'data-testid': 'admin-user-enabled',
          },
          {
            label: t('admin:users.revokeSessions'),
            onClick: () => {
              open({ kind: 'sessions', user: row });
            },
            'data-testid': 'admin-user-sessions-revoke',
          },
        ];
        if (isLocked(row, now)) {
          items.push({
            label: t('admin:users.unlock'),
            onClick: () => {
              open({ kind: 'unlock', user: row });
            },
            'data-testid': 'admin-user-unlock',
          });
        }
        items.push({
          label: self ? t('admin:users.deleteSelf') : t('admin:users.delete'),
          danger: true,
          disabled: self,
          onClick: () => {
            open({ kind: 'delete', user: row });
          },
          'data-testid': 'admin-user-delete',
        });
        return <RowActions label={t('admin:users.more')} items={items} />;
      },
    },
  ];

  let screenState: ScreenState;
  if (query.isPending) {
    screenState = 'loading';
  } else if (query.isError) {
    screenState = 'error';
  } else if (users.length === 0) {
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
      title = t('admin:users.createTitle');
      impact = t('admin:users.createImpact');
      okLabel = t('admin:users.create');
      okDisabled = validUsername(username) === null || !validEmail(createEmail);
      break;
    case 'email':
      title = t('admin:users.email.title');
      impact = t('admin:users.email.impact');
      okLabel = t('admin:users.roleOk');
      okDisabled = !validEmail(action.email) || action.email.trim() === (action.user.email ?? '');
      break;
    case 'teams':
      title = t('admin:users.teams.title');
      impact = t('admin:users.teams.impact');
      okLabel = t('admin:users.roleOk');
      okDisabled = sameTeams(action.teamIds, action.user.team_ids);
      break;
    case 'role':
      title = t('admin:users.roleTitle');
      impact = t('admin:users.roleImpact', { role: t(`admin:users.role.${action.role}`) });
      okLabel = t('admin:users.roleOk');
      okDisabled = action.role === roleOf(action.user);
      break;
    case 'access':
      title = t('admin:users.access.title');
      impact = t('admin:users.access.impact');
      okLabel = t('admin:users.roleOk');
      okDisabled = sameAccess(
        action.draft,
        draftOfAccess(action.user.app_access, roleOf(action.user)),
      );
      break;
    case 'enabled':
      title = action.enabled ? t('admin:users.enableTitle') : t('admin:users.disableTitle');
      impact = action.enabled ? t('admin:users.enableImpact') : t('admin:users.disableImpact');
      okLabel = action.enabled ? t('admin:users.enable') : t('admin:users.disable');
      break;
    case 'pii':
      title = t('admin:users.piiTitle');
      impact = action.grant ? t('admin:users.piiGrantImpact') : t('admin:users.piiRevokeImpact');
      okLabel = t('admin:users.roleOk');
      break;
    case 'sessions':
      title = t('admin:users.revokeSessions');
      impact = t('admin:users.sessionsImpact');
      okLabel = t('admin:users.revokeSessions');
      break;
    case 'unlock':
      title = t('admin:users.unlock');
      impact = t('admin:users.unlockImpact');
      okLabel = t('admin:users.unlock');
      break;
    case 'reset':
      title = t('admin:users.resetPassword');
      impact = t('admin:users.resetImpact');
      okLabel = t('admin:users.resetPassword');
      okDisabled = Array.from(password).length < PASSWORD_MIN;
      break;
    case 'delete':
      title = t('admin:users.deleteTitle');
      impact = t('admin:users.deleteImpact');
      okLabel = t('admin:users.delete');
      break;
    default:
      break;
  }

  return (
    <section
      className="admin-page"
      aria-labelledby="admin-users-title"
      aria-busy={screenState === 'loading' || undefined}
      data-testid="admin-users"
      data-state={screenState}
    >
      <PageHeader
        titleId="admin-users-title"
        title={t('admin:users.title')}
        description={t('admin:users.description')}
        actions={
          <button
            type="button"
            className="control-button control-button--primary"
            onClick={() => {
              open({ kind: 'create' });
            }}
            data-testid="admin-user-new"
          >
            {t('admin:users.create')}
          </button>
        }
      />
      <Card className="admin-table-card" flush aria-label={t('admin:users.title')}>
        {screenState === 'loading' ? (
          <div className="admin-table-card__state">
            <LoadingState variant="table" data-testid="admin-users-loading" />
          </div>
        ) : screenState === 'error' ? (
          <div className="admin-table-card__state">
            <ErrorState
              error={errorInfo(query.error)}
              onRetry={() => {
                void query.refetch();
              }}
              data-testid="admin-users-error"
            />
          </div>
        ) : screenState === 'empty' ? (
          <div className="admin-table-card__state">
            <EmptyState
              title={t('admin:users.empty.title')}
              description={t('admin:users.empty.description')}
              data-testid="admin-users-empty"
            />
          </div>
        ) : (
          <DataTable
            tableId="admin-users"
            caption={t('admin:users.title')}
            columns={columns}
            rows={shown}
            rowKey={(row) => row.id}
            dataComplete
            showRowCount
            toolbar={
              <input
                className="admin-input admin-search"
                type="search"
                maxLength={USERNAME_MAX}
                defaultValue={searchText}
                placeholder={t('admin:users.searchPlaceholder')}
                aria-label={t('admin:users.search')}
                onChange={(event) => {
                  const value = event.target.value.trim();
                  set({ q: value === '' ? undefined : untrusted(value) }, { replace: true });
                }}
                data-testid="admin-users-search"
              />
            }
            empty={{
              title: t('admin:users.noMatch.title'),
              description: t('admin:users.noMatch.description'),
              onClearFilters: () => {
                set({ q: undefined });
              },
            }}
            rowAttributes={(row) => ({
              'data-user-id': row.id,
              'data-role': roleOf(row),
              'data-self': me?.id === row.id ? 'true' : 'false',
            })}
          />
        )}
      </Card>
      <ConfirmDialog
        open={action !== null}
        title={title}
        impact={impact}
        okLabel={okLabel}
        okDisabled={okDisabled}
        pending={pending}
        error={isNamedByPolicy(error, 'user') ? null : error}
        onCancel={() => {
          setAction(null);
          setPassword('');
        }}
        onOk={() => {
          void run();
        }}
      >
        {action !== null && action.kind !== 'create' ? (
          <p className="admin-note" data-testid="admin-user-subject">
            <SafeText value={action.user.username} />
          </p>
        ) : null}
        {isNamedByPolicy(error, 'user') ? (
          <p className="admin-error" role="alert" data-testid="admin-user-in-use">
            {t('admin:users.inUse')}
          </p>
        ) : null}
        {action?.kind === 'role' ? (
          <span className="admin-field">
            <span className="admin-field__label" aria-hidden="true">
              {t('admin:users.newRole')}
            </span>
            <Segmented<UserRole>
              ariaLabel={t('admin:users.newRole')}
              value={action.role}
              onChange={(role) => {
                setAction({ ...action, role });
              }}
              options={USER_ROLES.map((role) => ({
                value: role,
                label: t(`admin:users.role.${role}`),
                'data-testid': `admin-user-role-${role}`,
              }))}
              data-testid="admin-user-role-field"
            />
          </span>
        ) : null}
        {action?.kind === 'create' ? (
          <>
            <label className="admin-field">
              <span className="admin-field__label">{t('admin:users.column.username')}</span>
              <input
                className="admin-input"
                type="text"
                autoComplete="off"
                spellCheck={false}
                maxLength={USERNAME_MAX}
                value={username}
                onChange={(event) => {
                  setUsername(event.target.value);
                }}
                data-testid="admin-user-field-username"
              />
            </label>
            <span className="admin-field">
              <span className="admin-field__label" aria-hidden="true">
                {t('admin:users.column.roles')}
              </span>
              <Segmented<UserRole>
                ariaLabel={t('admin:users.column.roles')}
                value={newRole}
                onChange={setNewRole}
                options={USER_ROLES.map((role) => ({
                  value: role,
                  label: t(`admin:users.role.${role}`),
                  'data-testid': `admin-user-field-role-${role}`,
                }))}
                data-testid="admin-user-field-role"
              />
            </span>
            <label className="admin-field admin-field--inline">
              <input
                type="checkbox"
                checked={mustChange}
                onChange={(event) => {
                  setMustChange(event.target.checked);
                }}
                data-testid="admin-user-field-must-change"
              />
              <span>{t('admin:users.mustChange')}</span>
            </label>
            <AppAccessField role={newRole} value={createAccess} onChange={setCreateAccess} />
            <EmailField value={createEmail} onChange={setCreateEmail} />
            <TeamsField value={createTeams} onChange={setCreateTeams} />
          </>
        ) : null}
        {action?.kind === 'email' ? (
          <EmailField
            value={action.email}
            onChange={(email) => {
              setAction({ ...action, email });
            }}
          />
        ) : null}
        {action?.kind === 'teams' ? (
          <TeamsField
            value={action.teamIds}
            onChange={(teamIds) => {
              setAction({ ...action, teamIds });
            }}
          />
        ) : null}
        {action?.kind === 'access' ? (
          <AppAccessField
            role={roleOf(action.user)}
            value={action.draft}
            onChange={(draft) => {
              setAction({ ...action, draft });
            }}
          />
        ) : null}
        {action?.kind === 'reset' ? (
          <label className="admin-field">
            <span className="admin-field__label">{t('admin:users.newPassword')}</span>
            <input
              className="admin-input"
              type="password"
              autoComplete="new-password"
              value={password}
              onChange={(event) => {
                setPassword(event.target.value);
              }}
              data-testid="admin-user-field-password"
            />
            <span className="admin-field__help">
              {t('admin:users.passwordHelp', { min: PASSWORD_MIN })}
            </span>
          </label>
        ) : null}
      </ConfirmDialog>
      <OnceSecretDialog
        secret={secret}
        onClose={() => {
          setSecret(null);
        }}
      />
    </section>
  );
}

/** The e-mail address of a user (ADR-0010 C-284 (4)): optional, checked for its form only. */
function EmailField({
  value,
  onChange,
}: {
  readonly value: string;
  readonly onChange: (value: string) => void;
}) {
  const { t } = useTranslation(['common', 'admin']);
  const invalid = !validEmail(value);
  return (
    <label className="admin-field">
      <span className="admin-field__label">{t('admin:users.email.label')}</span>
      <input
        className="admin-input"
        type="email"
        autoComplete="off"
        spellCheck={false}
        maxLength={EMAIL_MAX}
        value={value}
        aria-invalid={invalid || undefined}
        onChange={(event) => {
          onChange(event.target.value);
        }}
        data-testid="admin-user-field-email"
      />
      <span className={invalid ? 'admin-error' : 'admin-field__help'}>
        {invalid ? t('admin:users.email.invalid') : t('admin:users.email.help')}
      </span>
    </label>
  );
}
