// SPDX-License-Identifier: Apache-2.0
//
// "Teams" of a network device (docs/24 §12.2 and §13 PD-5, ADR-0011 C-307): the teams the device
// is assigned to, chosen from every team (at most 16). Members of these teams see the device, its
// interfaces and its traps; administrators and users of every application see it anyway. Used by
// the device form of Administration › Network devices and the device page's settings tab
// (administrators only: the team list is an administration read). Team names are typed strings:
// SafeText only.
import { useId, useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';

import { useAdminTeams } from '../../api/teams';
import { SafeText } from '../../components/SafeText';

import '../admin/common/admin.css';

/** Teams of one device at most (the server refuses more: `teams: max_16`). */
export const DEVICE_TEAMS_MAX = 16;

export interface DeviceTeamsFieldProps {
  /** The chosen team ids. */
  readonly value: readonly string[];
  readonly onChange: (value: readonly string[]) => void;
  readonly disabled?: boolean;
}

export function DeviceTeamsField({ value, onChange, disabled = false }: DeviceTeamsFieldProps) {
  const { t } = useTranslation(['common', 'network']);
  const ids = useId();
  const [search, setSearch] = useState('');
  const teams = useAdminTeams();
  const rows = useMemo(
    () =>
      [...(teams.data?.data ?? [])].sort((a, b) => String(a.name).localeCompare(String(b.name))),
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
  const full = value.length >= DEVICE_TEAMS_MAX;

  return (
    <span className="admin-field" data-testid="ndm-device-teams">
      <span className="admin-field__label" id={`${ids}-label`}>
        {t('network:admin.form.teams')}
      </span>
      <span className="admin-field__help">{t('network:admin.form.teamsHelp')}</span>
      {rows.length === 0 ? (
        <span className="admin-muted" data-testid="ndm-device-teams-empty">
          {teams.isPending ? t('common:component.loading.label') : t('network:admin.form.noTeams')}
        </span>
      ) : (
        <span className="admin-access">
          {rows.length > 8 ? (
            <input
              className="admin-input"
              type="search"
              value={search}
              placeholder={t('network:admin.form.teamsSearch')}
              aria-label={t('network:admin.form.teamsSearch')}
              onChange={(event) => {
                setSearch(event.target.value);
              }}
              data-testid="ndm-device-teams-search"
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
                    disabled={disabled || (!checked && full)}
                    onChange={(event) => {
                      toggle(team.id, event.target.checked);
                    }}
                    data-testid={`ndm-device-team-${team.id}`}
                  />
                  <SafeText value={team.name} />
                </label>
              );
            })}
          </fieldset>
          {full ? (
            <span className="admin-field__help" data-testid="ndm-device-teams-full">
              {t('network:admin.form.teamsFull', { max: DEVICE_TEAMS_MAX })}
            </span>
          ) : null}
        </span>
      )}
    </span>
  );
}

/** Whether two team id sets are the same (order does not matter). */
export function sameTeamIds(a: readonly string[], b: readonly string[]): boolean {
  return [...a].sort().join(',') === [...b].sort().join(',');
}
