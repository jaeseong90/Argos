// SPDX-License-Identifier: Apache-2.0
//
// "Application access" of a user (docs/15 §9.10, ADR-0010 C-276): All applications, or Selected
// applications and application groups (a group also covers the applications put into it later).
// Administrators are always "All applications" (the server refuses anything else), so the field
// shows that as a fixed note for them. Application, environment and group names are collected or
// typed strings: SafeText only.
import { useQuery } from '@tanstack/react-query';
import { useId, useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';

import type { UserAppAccess, UserAppAccessRequest, UserRole } from '../../../api/admin/users';
import { listApps, type App } from '../../../api/apps';
import { queryKeys } from '../../../api/queryKeys';
import { SafeText } from '../../../components/SafeText';
import { Segmented } from '../../../components/Segmented';

/** The editor's value: the scope and the chosen applications and groups. */
export interface AccessDraft {
  readonly scope: 'all' | 'listed';
  readonly apps: readonly number[];
  readonly groups: readonly string[];
}

/** Every application. */
export const ALL_ACCESS: AccessDraft = { scope: 'all', apps: [], groups: [] };

/** The editor's value of a stored scope (an administrator's is always all). */
export function draftOfAccess(access: UserAppAccess | undefined, role: UserRole): AccessDraft {
  if (role === 'admin' || access === undefined || access.scope !== 'listed') {
    return ALL_ACCESS;
  }
  return { scope: 'listed', apps: [...access.apps], groups: access.groups.map(String) };
}

/** The request of a draft; an administrator is always all. */
export function accessRequest(draft: AccessDraft, role: UserRole): UserAppAccessRequest {
  if (role === 'admin' || draft.scope === 'all') {
    return { scope: 'all' };
  }
  return { scope: 'listed', apps: [...draft.apps], groups: [...draft.groups] };
}

/** Whether two drafts grant the same (order does not matter). */
export function sameAccess(a: AccessDraft, b: AccessDraft): boolean {
  if (a.scope !== b.scope) {
    return false;
  }
  const apps = (d: AccessDraft) => [...d.apps].sort((x, y) => x - y).join(',');
  const groups = (d: AccessDraft) => [...d.groups].sort().join('\u0000');
  return apps(a) === apps(b) && groups(a) === groups(b);
}

/** The groups of the applications, sorted, without duplicates. */
export function groupsOf(apps: readonly App[]): string[] {
  const out = new Set<string>();
  for (const app of apps) {
    if (app.group !== null && String(app.group) !== '') {
      out.add(String(app.group));
    }
  }
  return [...out].sort((a, b) => a.localeCompare(b));
}

export interface AppAccessFieldProps {
  readonly role: UserRole;
  readonly value: AccessDraft;
  readonly onChange: (value: AccessDraft) => void;
  /**
   * `team`: the services of a team (ADR-0010 C-284 (1)), always a list of applications and groups
   * with the team's texts and no all / selected choice. Default `user`.
   */
  readonly mode?: 'user' | 'team';
}

export function AppAccessField({ role, value, onChange, mode = 'user' }: AppAccessFieldProps) {
  const team = mode === 'team';
  const { t } = useTranslation(['common', 'admin']);
  const ids = useId();
  const [search, setSearch] = useState('');
  const apps = useQuery({
    queryKey: queryKeys.apps.list(),
    queryFn: () => listApps(),
    staleTime: 60_000,
    enabled: role !== 'admin' || mode === 'team',
  });
  const rows = useMemo(
    () =>
      [...(apps.data?.data ?? [])].sort(
        (a, b) => a.name.localeCompare(b.name) || a.env.localeCompare(b.env),
      ),
    [apps.data],
  );
  const groups = useMemo(() => {
    // A granted group without an application yet stays listed (it covers later ones).
    const all = new Set([...groupsOf(rows), ...value.groups]);
    return [...all].sort((a, b) => a.localeCompare(b));
  }, [rows, value.groups]);
  const needle = search.trim().toLowerCase();
  const shownApps = rows.filter(
    (app) => needle === '' || `${app.name} ${app.env}`.toLowerCase().includes(needle),
  );
  const shownGroups = groups.filter((g) => needle === '' || g.toLowerCase().includes(needle));

  if (role === 'admin' && !team) {
    return (
      <span className="admin-field" data-testid="admin-user-access">
        <span className="admin-field__label">{t('admin:users.access.label')}</span>
        <span className="admin-muted" data-testid="admin-user-access-admin">
          {t('admin:users.access.adminAll')}
        </span>
      </span>
    );
  }

  const toggleApp = (id: number, on: boolean): void => {
    const next = on ? [...value.apps, id] : value.apps.filter((a) => a !== id);
    onChange({ ...value, apps: [...new Set(next)] });
  };
  const toggleGroup = (group: string, on: boolean): void => {
    const next = on ? [...value.groups, group] : value.groups.filter((g) => g !== group);
    onChange({ ...value, groups: [...new Set(next)] });
  };

  return (
    <span className="admin-field" data-testid={team ? 'admin-team-services' : 'admin-user-access'}>
      <span className="admin-field__label" aria-hidden={team ? undefined : true}>
        {team ? t('admin:teams.services.label') : t('admin:users.access.label')}
      </span>
      {team ? null : (
        <Segmented<'all' | 'listed'>
          ariaLabel={t('admin:users.access.label')}
          value={value.scope}
          onChange={(scope) => {
            onChange({ ...value, scope });
          }}
          options={[
            {
              value: 'all',
              label: t('admin:users.access.all'),
              'data-testid': 'admin-user-access-all',
            },
            {
              value: 'listed',
              label: t('admin:users.access.listed'),
              'data-testid': 'admin-user-access-listed',
            },
          ]}
          data-testid="admin-user-access-scope"
        />
      )}
      {team || value.scope === 'listed' ? (
        <span className="admin-access" data-testid="admin-user-access-lists">
          <span className="admin-field__help">
            {team ? t('admin:teams.services.help') : t('admin:users.access.help')}
          </span>
          <input
            className="admin-input"
            type="search"
            value={search}
            placeholder={t('admin:users.access.search')}
            aria-label={t('admin:users.access.search')}
            onChange={(event) => {
              setSearch(event.target.value);
            }}
            data-testid="admin-user-access-search"
          />
          <fieldset className="admin-access__list" aria-describedby={`${ids}-apps`}>
            <legend id={`${ids}-apps`}>{t('admin:users.access.apps')}</legend>
            {shownApps.length === 0 ? (
              <span className="admin-muted">{t('admin:users.access.noApps')}</span>
            ) : (
              shownApps.map((app) => (
                <label key={app.app_id} className="admin-field admin-field--inline">
                  <input
                    type="checkbox"
                    checked={value.apps.includes(app.app_id)}
                    onChange={(event) => {
                      toggleApp(app.app_id, event.target.checked);
                    }}
                    data-testid={`admin-user-access-app-${String(app.app_id)}`}
                  />
                  <span>
                    <SafeText value={app.name} />{' '}
                    <span className="admin-muted">
                      <SafeText value={app.env} />
                    </span>
                  </span>
                </label>
              ))
            )}
          </fieldset>
          <fieldset className="admin-access__list" aria-describedby={`${ids}-groups`}>
            <legend id={`${ids}-groups`}>{t('admin:users.access.groups')}</legend>
            {shownGroups.length === 0 ? (
              <span className="admin-muted">{t('admin:users.access.noGroups')}</span>
            ) : (
              shownGroups.map((group) => (
                <label key={group} className="admin-field admin-field--inline">
                  <input
                    type="checkbox"
                    checked={value.groups.includes(group)}
                    onChange={(event) => {
                      toggleGroup(group, event.target.checked);
                    }}
                    data-testid="admin-user-access-group"
                  />
                  <SafeText value={group} />
                </label>
              ))
            )}
          </fieldset>
          {value.apps.length === 0 && value.groups.length === 0 ? (
            <span className="admin-field__help" data-testid="admin-user-access-none">
              {team ? t('admin:teams.services.noneSelected') : t('admin:users.access.none')}
            </span>
          ) : null}
        </span>
      ) : null}
    </span>
  );
}

/** The "Access" cell of the user list: All applications, or the number of grants. */
export function AccessSummary({
  access,
  role,
}: {
  readonly access: UserAppAccess | undefined;
  readonly role: UserRole;
}) {
  const { t } = useTranslation(['common', 'admin']);
  const draft = draftOfAccess(access, role);
  if (draft.scope === 'all') {
    return <span data-testid="admin-user-access-cell">{t('admin:users.access.all')}</span>;
  }
  return (
    <span data-testid="admin-user-access-cell" data-scope="listed">
      {t('admin:users.access.appCount', { count: draft.apps.length })},{' '}
      {t('admin:users.access.groupCount', { count: draft.groups.length })}
    </span>
  );
}
