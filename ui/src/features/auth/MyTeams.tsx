// SPDX-License-Identifier: Apache-2.0
//
// "Teams" of the account page (docs/15 §9.11, ADR-0010 C-284 (3)): the teams the user belongs to
// (from GET /teams, `mine`). Team names are typed strings: SafeText only.
import { useTranslation } from 'react-i18next';

import { useTeams } from '../../api/teams';
import { SafeText } from '../../components/SafeText';

export function MyTeams() {
  const { t } = useTranslation(['common', 'auth']);
  const query = useTeams();
  const mine = (query.data?.data ?? [])
    .filter((team) => team.mine)
    .sort((a, b) => String(a.name).localeCompare(String(b.name)));
  if (query.isPending) {
    return <span className="account-page__muted">{t('common:component.loading.label')}</span>;
  }
  if (mine.length === 0) {
    return (
      <span className="account-page__muted" data-testid="account-teams-none">
        {t('auth:account.noTeams')}
      </span>
    );
  }
  return (
    <ul className="account-page__teams" data-testid="account-teams">
      {mine.map((team) => (
        <li key={team.id} data-testid="account-team">
          <SafeText value={team.name} />
        </li>
      ))}
    </ul>
  );
}
