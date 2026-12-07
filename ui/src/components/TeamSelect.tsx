// SPDX-License-Identifier: Apache-2.0
//
// The team filter of the top bar (docs/15 §3.2, ADR-0010 C-284 (3)): "All teams", "My teams" (for
// a member of a team) or one team. It narrows the application selector, the overview, the alert
// history of every application and the report list; the choice is the viewer's
// (state/teamFilter.ts). Hidden while no team exists. Team names are typed strings: SafeText,
// never a `title` attribute (ADR-0010 C-283 (3)).
import { useTranslation } from 'react-i18next';

import { useTeamFilter, type TeamFilterValue } from '../state/teamFilter';

import { SafeText } from './SafeText';
import { Select, type SelectOption } from './Select';

export interface TeamSelectProps {
  readonly disabled?: boolean;
  readonly 'data-testid'?: string;
}

/** The viewer's team filter as a select; nothing while there are no teams. */
export function TeamSelect({ disabled = false, 'data-testid': testId }: TeamSelectProps) {
  const { t } = useTranslation('common');
  const filter = useTeamFilter();
  if (filter.teams.length === 0) {
    return null;
  }
  const member = filter.teams.some((team) => team.mine);
  const options: SelectOption<TeamFilterValue>[] = [
    { value: 'all', label: t('component.teamSelect.all'), 'data-testid': 'team-select-all' },
  ];
  if (member) {
    options.push({
      value: 'mine',
      label: t('component.teamSelect.mine'),
      'data-testid': 'team-select-mine',
    });
  }
  for (const team of [...filter.teams].sort((a, b) => String(a.name).localeCompare(b.name))) {
    options.push({
      value: team.id,
      label: <SafeText value={team.name} />,
      search: String(team.name).toLowerCase(),
      'data-testid': 'team-select-team',
    });
  }
  return (
    <Select<TeamFilterValue>
      ariaLabel={`${t('component.teamSelect.label')}: ${t('component.teamSelect.hint')}`}
      value={filter.value}
      options={options}
      onChange={filter.set}
      searchable
      width="md"
      disabled={disabled}
      className={filter.value === 'all' ? 'team-select' : 'team-select team-select--narrowed'}
      data-testid={testId ?? 'team-select'}
    />
  );
}
