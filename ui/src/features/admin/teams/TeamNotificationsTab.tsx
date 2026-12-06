// SPDX-License-Identifier: Apache-2.0
//
// The Notifications tab of a team (docs/15 §9.10, ADR-0010 C-284 (5)): how the team is notified.
// The alerts of the team's services reach it automatically by these settings, and a notification
// policy may name the team too. Fields: the alert channels (at most 10, chosen by name), member
// e-mail (each member with an address gets an e-mail; off by default), the lowest severity and
// resolved notices. Hints say when member e-mail cannot reach anyone (no SMTP server, members
// without an address). Administrators only. Channel names are typed strings (SafeText); no
// e-mail address is ever shown here. Escalation steps (at most 2, ADR-0010 C-285 (3)) notify more
// targets when an alert of the team's services stays FIRING without an acknowledgement.
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { useId, useState } from 'react';
import { useTranslation } from 'react-i18next';

import {
  AUDIENCE_LIMITS,
  audienceKeys,
  putTeamNotifications,
  useRecipients,
  useTeamNotifications,
  type MinSeverity,
  type TeamNotifications,
} from '../../../api/alertAudience';
import { listChannels } from '../../../api/alerts';
import { errorInfo, isApiError } from '../../../api/errors';
import { queryKeys } from '../../../api/queryKeys';
import { ErrorState } from '../../../components/ErrorState';
import { LoadingState } from '../../../components/LoadingState';
import { SafeText } from '../../../components/SafeText';
import { Select } from '../../../components/Select';
import { Switch } from '../../../components/Switch';
import {
  checkRows,
  ESCALATION_LIMITS,
  rowsOf,
  stepsOf,
  type EscalationRow,
} from '../../alerts/common/escalation';
import { EscalationStepsField } from '../../alerts/common/EscalationStepsField';
import { channelTypeLabel } from '../../alerts/common/labels';

import './teamNotifications.css';

/** Props of {@link TeamNotificationsTab}. */
export interface TeamNotificationsTabProps {
  /** The team (`teams.id`). */
  readonly teamId: string;
}

interface Draft {
  readonly channels: readonly string[];
  readonly memberEmail: boolean;
  readonly minSeverity: MinSeverity;
  readonly includeResolved: boolean;
  readonly escalation: readonly EscalationRow[];
}

function draftOf(n: TeamNotifications): Draft {
  return {
    channels: [...n.channels],
    memberEmail: n.member_email,
    minSeverity: n.min_severity,
    includeResolved: n.include_resolved,
    escalation: rowsOf(n.escalation),
  };
}

function sameDraft(a: Draft, b: Draft): boolean {
  return (
    a.memberEmail === b.memberEmail &&
    a.minSeverity === b.minSeverity &&
    a.includeResolved === b.includeResolved &&
    a.channels.length === b.channels.length &&
    a.channels.every((id, i) => b.channels[i] === id) &&
    JSON.stringify(a.escalation) === JSON.stringify(b.escalation)
  );
}

/** The team's notification settings. */
export function TeamNotificationsTab({ teamId }: TeamNotificationsTabProps) {
  const { t } = useTranslation(['common', 'admin', 'alerts']);
  const id = useId();
  const queryClient = useQueryClient();
  const settings = useTeamNotifications(teamId);
  const channels = useQuery({
    queryKey: queryKeys.alerts.channels(),
    queryFn: ({ signal }) => listChannels(signal),
  });
  const recipients = useRecipients();
  const [draft, setDraft] = useState<Draft | null>(null);
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const [saved, setSaved] = useState(false);

  // The form starts from the stored settings and again whenever they change (adjusting state while
  // rendering, no effect).
  const stored = settings.data;
  const [seen, setSeen] = useState<TeamNotifications | undefined>(undefined);
  if (stored !== undefined && stored !== seen) {
    setSeen(stored);
    setDraft(draftOf(stored));
  }

  if (settings.isPending || (draft === null && settings.isSuccess)) {
    return <LoadingState variant="block" data-testid="team-notifications-loading" />;
  }
  if (settings.isError || stored === undefined || draft === null) {
    return (
      <ErrorState
        error={errorInfo(settings.error)}
        onRetry={() => void settings.refetch()}
        data-testid="team-notifications-error"
      />
    );
  }

  const list = channels.data?.data ?? [];
  const known = new Set(list.map((c) => c.channel_id));
  const missing = draft.channels.filter((c) => !known.has(c));
  const escalationErrors = checkRows(draft.escalation, ESCALATION_LIMITS.teamSteps);
  const tooMany =
    draft.channels.length > AUDIENCE_LIMITS.teamChannels ||
    Object.keys(escalationErrors).length > 0;
  const dirty = !sameDraft(draft, draftOf(stored));
  const fieldErrors = isApiError(error) && error.status === 400 ? error.details : [];
  const otherError = error !== null && fieldErrors.length === 0;

  const patch = (next: Partial<Draft>): void => {
    setDraft((current) => (current === null ? current : { ...current, ...next }));
    setSaved(false);
    setError(null);
  };

  const save = (): void => {
    if (saving || tooMany) {
      return;
    }
    setSaving(true);
    setError(null);
    setSaved(false);
    putTeamNotifications(teamId, {
      channels: [...draft.channels],
      member_email: draft.memberEmail,
      min_severity: draft.minSeverity,
      include_resolved: draft.includeResolved,
      escalation: stepsOf(draft.escalation),
    })
      .then((next) => {
        queryClient.setQueryData(audienceKeys.team(teamId), next);
        void queryClient.invalidateQueries({ queryKey: audienceKeys.recipients() });
        setDraft(draftOf(next));
        setSaved(true);
      })
      .catch((failure: unknown) => {
        setError(failure);
      })
      .finally(() => {
        setSaving(false);
      });
  };

  const reachesNobody = draft.channels.length === 0 && !draft.memberEmail;
  const membersWithout = stored.members - stored.members_with_email;

  return (
    <div className="admin-team-panel team-notifications" data-testid="admin-team-notifications-tab">
      <p className="admin-note">{t('admin:teams.notifications.intro')}</p>
      {!stored.smtp_configured && draft.memberEmail ? (
        <p className="admin-warn-text" role="status" data-testid="team-notifications-no-smtp">
          {t('admin:teams.notifications.noSmtp')}
        </p>
      ) : null}
      <fieldset className="team-notifications__group" data-testid="team-notifications-channels">
        <legend className="admin-field__label">{t('admin:teams.notifications.channels')}</legend>
        <p className="admin-field__help">
          {t('admin:teams.notifications.channelsHelp', { max: AUDIENCE_LIMITS.teamChannels })}
        </p>
        {channels.isPending ? (
          <LoadingState variant="block" />
        ) : list.length === 0 ? (
          <p className="admin-muted" data-testid="team-notifications-no-channels">
            {t('admin:teams.notifications.noChannels')}
          </p>
        ) : (
          <ul className="admin-checklist">
            {list.map((channel) => (
              <li key={channel.channel_id}>
                <label>
                  <input
                    type="checkbox"
                    checked={draft.channels.includes(channel.channel_id)}
                    onChange={() => {
                      patch({
                        channels: draft.channels.includes(channel.channel_id)
                          ? draft.channels.filter((c) => c !== channel.channel_id)
                          : [...draft.channels, channel.channel_id],
                      });
                    }}
                    data-testid={`team-notifications-channel-${channel.channel_id}`}
                  />
                  <SafeText value={channel.name} />
                  <span className="admin-muted">{channelTypeLabel(t, channel.type)}</span>
                </label>
              </li>
            ))}
            {missing.map((channelId) => (
              <li key={channelId}>
                <label>
                  <input
                    type="checkbox"
                    checked
                    onChange={() => {
                      patch({ channels: draft.channels.filter((c) => c !== channelId) });
                    }}
                  />
                  <span>{t('admin:teams.notifications.missingChannel')}</span>
                </label>
              </li>
            ))}
          </ul>
        )}
        {tooMany ? (
          <p className="admin-error" role="alert">
            {t('admin:teams.notifications.tooManyChannels', { max: AUDIENCE_LIMITS.teamChannels })}
          </p>
        ) : null}
      </fieldset>
      <div className="team-notifications__group">
        <Switch
          checked={draft.memberEmail}
          onChange={(memberEmail) => {
            patch({ memberEmail });
          }}
          label={t('admin:teams.notifications.memberEmail')}
          data-testid="team-notifications-member-email"
        />
        <p className="admin-field__help" data-testid="team-notifications-member-hint">
          {t('admin:teams.notifications.memberEmailHelp', {
            withEmail: stored.members_with_email,
            members: stored.members,
          })}
          {draft.memberEmail && membersWithout > 0
            ? ` ${t('admin:teams.notifications.membersWithoutEmail', { count: membersWithout })}`
            : ''}
        </p>
      </div>
      <div className="admin-field team-notifications__severity">
        <span className="admin-field__label" id={`${id}-severity`}>
          {t('admin:teams.notifications.minSeverity')}
        </span>
        <Select<MinSeverity>
          ariaLabel={t('admin:teams.notifications.minSeverity')}
          value={draft.minSeverity}
          width="lg"
          onChange={(minSeverity) => {
            patch({ minSeverity });
          }}
          options={[
            { value: 'warn', label: t('admin:teams.notifications.severityWarn') },
            { value: 'critical', label: t('admin:teams.notifications.severityCritical') },
          ]}
          data-testid="team-notifications-min-severity"
        />
        <span className="admin-field__help">{t('admin:teams.notifications.minSeverityHelp')}</span>
      </div>
      <Switch
        checked={draft.includeResolved}
        onChange={(includeResolved) => {
          patch({ includeResolved });
        }}
        label={t('admin:teams.notifications.includeResolved')}
        data-testid="team-notifications-include-resolved"
      />
      <EscalationStepsField
        rows={draft.escalation}
        maxSteps={ESCALATION_LIMITS.teamSteps}
        channels={list.map((c) => ({ value: c.channel_id, label: c.name }))}
        teams={(recipients.data?.teams ?? []).map((team) => ({
          value: team.team_id,
          label: team.name,
        }))}
        users={(recipients.data?.users ?? []).map((user) => ({ value: user.id, label: user.name }))}
        errors={escalationErrors}
        onChange={(escalation) => {
          patch({ escalation });
        }}
      />
      {reachesNobody ? (
        <p className="admin-note" data-testid="team-notifications-nobody">
          {t('admin:teams.notifications.reachesNobody')}
        </p>
      ) : null}
      {fieldErrors.length > 0 ? (
        <p className="admin-error" role="alert" data-testid="team-notifications-field-error">
          {fieldErrors.some((d) => d.reason === 'channel_not_found')
            ? t('admin:teams.notifications.channelGone')
            : t('admin:teams.notifications.invalid')}
        </p>
      ) : null}
      {otherError ? (
        <ErrorState compact error={errorInfo(error)} data-testid="team-notifications-save-error" />
      ) : null}
      <div className="admin-toolbar">
        <button
          type="button"
          className="control-button control-button--primary"
          disabled={!dirty || saving || tooMany}
          onClick={save}
          data-testid="team-notifications-save"
        >
          {saving ? t('admin:teams.notifications.saving') : t('admin:teams.notifications.save')}
        </button>
        {saved && !dirty ? (
          <span className="admin-muted" role="status" data-testid="team-notifications-saved">
            {t('admin:teams.notifications.saved')}
          </span>
        ) : null}
      </div>
    </div>
  );
}
