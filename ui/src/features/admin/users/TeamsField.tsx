// SPDX-License-Identifier: Apache-2.0
//
// "Teams" of a user (docs/15 §9.10, ADR-0010 C-284 (1)): the teams the user belongs to, chosen from
// every team (at most 20 per user). A user with selected application access also sees the services
// of these teams. Team names are typed strings: SafeText only.
import { useId, useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';

import { TEAMS_PER_USER_MAX, useAdminTeams } from '../../../api/teams';
import { SafeText } from '../../../components/SafeText';

export interface TeamsFieldProps {
  /** The chosen team ids. */
  readonly value: readonly string[];
  readonly onChange: (value: readonly string[]) => void;
}

/** Whether two team id sets are the same (order does not matter). */
export function sameTeams(a: readonly string[], b: readonly string[]): boolean {
  return [...a].sort().join(',') === [...b].sort().join(',');
}

export function TeamsField({ value, onChange }: TeamsFieldProps) {
  const { t } = useTranslation(['common', 'admin']);
  const ids = useId();
  const [search, setSearch] = useState('');
  const teams = useAdminTeams();
  const rows = useMemo(
    () => [...(teams.data?.data ?? [])].sort((a, b) => String(a.name).localeCompare(b.name)),
    [teams.data],
  );
  const needle = search.trim().toLowerCase();
  const shown = rows.filter(
    (team) => needle === '' || String(team.name).toLowerCase().includes(needle),
  );
  const toggle = (id: string, on: boolean): void => {
    const next = on ? [...value, id] : value.filter((v) => v !== id);
    onChange([...new Set(next)]);
  };
  const full = value.length >= TEAMS_PER_USER_MAX;

  return (
    <span className="admin-field" data-testid="admin-user-teams">
      <span className="admin-field__label" id={`${ids}-label`}>
        {t('admin:users.teams.label')}
      </span>
      <span className="admin-field__help">{t('admin:users.teams.help')}</span>
      {rows.length === 0 ? (
        <span className="admin-muted" data-testid="admin-user-teams-empty">
          {teams.isPending ? t('common:component.loading.label') : t('admin:users.teams.noTeams')}
        </span>
      ) : (
        <span className="admin-access">
          {rows.length > 8 ? (
            <input
              className="admin-input"
              type="search"
              value={search}
              placeholder={t('admin:users.teams.search')}
              aria-label={t('admin:users.teams.search')}
              onChange={(event) => {
                setSearch(event.target.value);
              }}
              data-testid="admin-user-teams-search"
            />
          ) : null}
          <fieldset className="admin-access__list" aria-labelledby={`${ids}-label`}>
            {shown.map((team) => {
              const checked = value.includes(team.id);
              return (
                <label key={team.id} className="admin-field admin-field--inline">
                  <input
                    type="checkbox"
                    checked={checked}
                    disabled={!checked && full}
                    onChange={(event) => {
                      toggle(team.id, event.target.checked);
                    }}
                    data-testid={`admin-user-team-${team.id}`}
                  />
                  <SafeText value={team.name} />
                </label>
              );
            })}
          </fieldset>
          {full ? (
            <span className="admin-field__help" data-testid="admin-user-teams-full">
              {t('admin:users.teams.tooMany', { max: TEAMS_PER_USER_MAX })}
            </span>
          ) : null}
        </span>
      )}
    </span>
  );
}

/** The "Teams" cell of the user list: the team names, or "No team". */
export function TeamsCell({
  teamIds,
  names,
}: {
  readonly teamIds: readonly string[];
  readonly names: ReadonlyMap<string, string>;
}) {
  const { t } = useTranslation(['common', 'admin']);
  if (teamIds.length === 0) {
    return (
      <span className="admin-muted" data-testid="admin-user-teams-cell" data-count={0}>
        {t('admin:users.teams.none')}
      </span>
    );
  }
  const text = teamIds
    .map((id) => names.get(id) ?? id)
    .sort((a, b) => a.localeCompare(b))
    .join(', ');
  return (
    <span data-testid="admin-user-teams-cell" data-count={teamIds.length}>
      <SafeText value={text} />
    </span>
  );
}
