// SPDX-License-Identifier: Apache-2.0
//
// The team and user targets of a notification policy (docs/15 §9.9 routing, ADR-0010 C-284 (5)): a
// team is notified by its own notification settings (its channels and, when on, an e-mail to each
// member), a user gets an e-mail. Each list is chosen from the recipient directory (searchable
// select) and shown as removable chips; a chosen team or user that no longer exists is shown as
// such. At most 10 teams and 20 users. Names are typed strings (SafeText); no address is shown,
// only whether a user has one.
import { useTranslation } from 'react-i18next';

import type {
  AlertRoutingRecipientTeam,
  AlertRoutingRecipientUser,
} from '../../../api/alertAudience';
import { ROUTING_LIMITS } from '../../../api/alertRouting';
import { SafeText } from '../../../components/SafeText';
import { Select } from '../../../components/Select';

import { RoutingFieldError } from './RoutingFieldError';
import type { RoutingErrors } from './routingModel';

export interface PolicyTargetsFieldProps {
  readonly teams: readonly string[];
  readonly users: readonly string[];
  readonly directoryTeams: readonly AlertRoutingRecipientTeam[];
  readonly directoryUsers: readonly AlertRoutingRecipientUser[];
  /** The directory is still loading (its select waits). */
  readonly loading: boolean;
  readonly errors: RoutingErrors;
  readonly onChange: (next: { teams?: readonly string[]; users?: readonly string[] }) => void;
}

export function PolicyTargetsField({
  teams,
  users,
  directoryTeams,
  directoryUsers,
  loading,
  errors,
  onChange,
}: PolicyTargetsFieldProps) {
  const { t } = useTranslation(['common', 'alerts']);
  const teamById = new Map(directoryTeams.map((team) => [team.team_id, team]));
  const userById = new Map(directoryUsers.map((user) => [user.id, user]));
  const teamsFull = teams.length >= ROUTING_LIMITS.teams;
  const usersFull = users.length >= ROUTING_LIMITS.users;

  return (
    <>
      <fieldset className="routing-targets" data-testid="routing-policy-teams">
        <legend className="alerts-field__label">{t('alerts:routing.editor.teams')}</legend>
        <p className="alerts-field__help">
          {t('alerts:routing.editor.teamsHelp', { max: ROUTING_LIMITS.teams })}
        </p>
        {teams.length === 0 ? null : (
          <ul className="routing-targets__chips">
            {teams.map((id) => {
              const team = teamById.get(id);
              return (
                <li
                  key={id}
                  className="routing-chip routing-targets__chip"
                  data-testid="routing-policy-team"
                  data-team-id={id}
                >
                  {team === undefined ? (
                    <span>{t('alerts:routing.editor.teamGone')}</span>
                  ) : (
                    <>
                      <SafeText value={team.name} />
                      {team.channels.length === 0 && !team.member_email ? (
                        <span className="routing-preview__source">
                          {t('alerts:routing.editor.teamReachesNobody')}
                        </span>
                      ) : null}
                    </>
                  )}
                  <button
                    type="button"
                    className="routing-targets__remove"
                    aria-label={t('alerts:routing.editor.removeTarget')}
                    onClick={() => {
                      onChange({ teams: teams.filter((other) => other !== id) });
                    }}
                  >
                    ×
                  </button>
                </li>
              );
            })}
          </ul>
        )}
        <Select<string>
          ariaLabel={t('alerts:routing.editor.addTeam')}
          value={null}
          width="lg"
          searchable
          disabled={loading || teamsFull}
          placeholder={t('alerts:routing.editor.addTeam')}
          options={directoryTeams
            .filter((team) => !teams.includes(team.team_id))
            .map((team) => ({
              value: team.team_id,
              label: <SafeText value={team.name} />,
              search: team.name.toLowerCase(),
            }))}
          onChange={(id) => {
            onChange({ teams: [...teams, id] });
          }}
          data-testid="routing-policy-add-team"
        />
        <RoutingFieldError field="teams" errors={errors} />
      </fieldset>
      <fieldset className="routing-targets" data-testid="routing-policy-users">
        <legend className="alerts-field__label">{t('alerts:routing.editor.users')}</legend>
        <p className="alerts-field__help">
          {t('alerts:routing.editor.usersHelp', { max: ROUTING_LIMITS.users })}
        </p>
        {users.length === 0 ? null : (
          <ul className="routing-targets__chips">
            {users.map((id) => {
              const user = userById.get(id);
              return (
                <li
                  key={id}
                  className="routing-chip routing-targets__chip"
                  data-testid="routing-policy-user"
                  data-user-id={id}
                >
                  {user === undefined ? (
                    <span>{t('alerts:routing.editor.userGone')}</span>
                  ) : (
                    <>
                      <SafeText value={user.name} />
                      {user.has_email ? null : (
                        <span className="routing-preview__source">
                          {t('alerts:routing.editor.noEmail')}
                        </span>
                      )}
                    </>
                  )}
                  <button
                    type="button"
                    className="routing-targets__remove"
                    aria-label={t('alerts:routing.editor.removeTarget')}
                    onClick={() => {
                      onChange({ users: users.filter((other) => other !== id) });
                    }}
                  >
                    ×
                  </button>
                </li>
              );
            })}
          </ul>
        )}
        <Select<string>
          ariaLabel={t('alerts:routing.editor.addUser')}
          value={null}
          width="lg"
          searchable
          disabled={loading || usersFull}
          placeholder={t('alerts:routing.editor.addUser')}
          options={directoryUsers
            .filter((user) => !users.includes(user.id))
            .map((user) => ({
              value: user.id,
              label: <SafeText value={user.name} />,
              search: user.name.toLowerCase(),
            }))}
          onChange={(id) => {
            onChange({ users: [...users, id] });
          }}
          data-testid="routing-policy-add-user"
        />
        <RoutingFieldError field="users" errors={errors} />
      </fieldset>
    </>
  );
}
