// SPDX-License-Identifier: Apache-2.0
//
// "My notifications" of the account page (docs/15 §9.11, ADR-0010 C-284 (6)): the alerts the user
// receives by e-mail. Each entry names an application, an application group or "my teams' services"
// with the lowest severity and whether resolved notices come too; at most 50. Only applications the
// user can see are offered (the server checks again, also at every send). The card says when no
// mail can be sent: no SMTP server on the server, or no address of the user (the e-mail card above
// sets it). An entry whose application the user can no longer see stays listed with a note and
// sends nothing. Application and group names are typed strings (SafeText); no address is shown.
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { useId, useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';

import {
  AUDIENCE_LIMITS,
  audienceKeys,
  putMyNotifications,
  subscriptionKey,
  subscriptionRequest,
  useMyNotifications,
  type AlertSubscriptionRequest,
  type AlertSubscriptions,
  type MinSeverity,
  type SubscriptionKind,
} from '../../api/alertAudience';
import { listApps, type App } from '../../api/apps';
import { errorInfo, isApiError } from '../../api/errors';
import { queryKeys } from '../../api/queryKeys';
import { useTeams } from '../../api/teams';
import { type Untrusted } from '../../api/untrusted';
import { AppSelect } from '../../components/AppSelect';
import { Card } from '../../components/Card';
import { ErrorState } from '../../components/ErrorState';
import { LoadingState } from '../../components/LoadingState';
import { SafeText } from '../../components/SafeText';
import { Select, type SelectOption } from '../../components/Select';

import './myNotifications.css';

/** One entry of the editor; `accessible` is the server's answer for a stored entry. */
interface Row {
  readonly kind: SubscriptionKind;
  readonly appId: number | null;
  readonly appGroup: string | null;
  readonly minSeverity: MinSeverity;
  readonly includeResolved: boolean;
  readonly accessible: boolean;
}

function requestOf(row: Row): AlertSubscriptionRequest {
  return {
    kind: row.kind,
    ...(row.kind === 'app' && row.appId !== null ? { app_id: row.appId } : {}),
    ...(row.kind === 'group' && row.appGroup !== null ? { app_group: row.appGroup } : {}),
    min_severity: row.minSeverity,
    include_resolved: row.includeResolved,
  };
}

function keyOf(row: Row): string {
  return subscriptionKey({ kind: row.kind, app_id: row.appId, app_group: row.appGroup });
}

/** The distinct application groups of the visible applications, by name. */
export function groupsOf(apps: readonly App[]): Untrusted[] {
  const seen = new Set<string>();
  const out: Untrusted[] = [];
  for (const app of apps) {
    if (app.group !== null && !seen.has(app.group)) {
      seen.add(app.group);
      out.push(app.group);
    }
  }
  return out.sort((a, b) => a.localeCompare(b));
}

/** The group options: the visible groups, and a stored group that is no longer among them. */
function groupOptions(groups: readonly Untrusted[], current: string | null) {
  const options: SelectOption<string>[] = groups.map((group) => ({
    value: group,
    label: <SafeText value={group} />,
    search: group.toLowerCase(),
  }));
  if (current !== null && !groups.some((group) => group === current)) {
    options.unshift({
      value: current,
      label: <SafeText value={current} />,
      search: current.toLowerCase(),
    });
  }
  return options;
}

export function MyNotifications() {
  const { t } = useTranslation(['common', 'auth']);
  const id = useId();
  const queryClient = useQueryClient();
  const mine = useMyNotifications();
  const apps = useQuery({ queryKey: queryKeys.apps.list(), queryFn: () => listApps() });
  const teams = useTeams();
  const [rows, setRows] = useState<readonly Row[] | null>(null);
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const [saved, setSaved] = useState(false);

  // The editor starts from the stored list and again whenever it changes (adjusting state while
  // rendering, no effect).
  const stored = mine.data;
  const [seen, setSeen] = useState<AlertSubscriptions | undefined>(undefined);
  if (stored !== undefined && stored !== seen) {
    setSeen(stored);
    setRows(
      stored.subscriptions.map((s) => ({
        kind: s.kind,
        appId: s.app_id,
        appGroup: s.app_group,
        minSeverity: s.min_severity,
        includeResolved: s.include_resolved,
        accessible: s.accessible,
      })),
    );
  }

  const visibleApps = useMemo(() => apps.data?.data ?? [], [apps.data]);
  const groups = useMemo(() => groupsOf(visibleApps), [visibleApps]);
  const myTeams = (teams.data?.data ?? []).filter((team) => team.mine);

  const body = (() => {
    if (mine.isPending || (stored !== undefined && rows === null)) {
      return <LoadingState variant="block" data-testid="my-notifications-loading" />;
    }
    if (mine.isError || stored === undefined || rows === null) {
      return (
        <ErrorState
          error={errorInfo(mine.error)}
          onRetry={() => void mine.refetch()}
          data-testid="my-notifications-error"
        />
      );
    }
    const storedKeys = stored.subscriptions.map(subscriptionRequest).map(subscriptionKey);
    const draftRequests = rows.map(requestOf);
    const dirty =
      JSON.stringify(draftRequests) !==
      JSON.stringify(stored.subscriptions.map(subscriptionRequest));
    const keys = rows.map(keyOf);
    const duplicate = keys.some((k, i) => keys.indexOf(k) !== i);
    const incomplete = rows.some(
      (r) => (r.kind === 'app' && r.appId === null) || (r.kind === 'group' && r.appGroup === null),
    );
    const full = rows.length >= AUDIENCE_LIMITS.subscriptions;
    const fieldErrors = isApiError(error) && error.status === 400 ? error.details : [];

    const update = (index: number, next: Partial<Row>): void => {
      setRows((current) =>
        current === null ? current : current.map((r, i) => (i === index ? { ...r, ...next } : r)),
      );
      setSaved(false);
      setError(null);
    };
    const add = (): void => {
      const kind: SubscriptionKind =
        myTeams.length > 0 && !keys.includes('my_teams') ? 'my_teams' : 'app';
      setRows((current) => [
        ...(current ?? []),
        {
          kind,
          appId: null,
          appGroup: null,
          minSeverity: 'warn',
          includeResolved: true,
          accessible: true,
        },
      ]);
      setSaved(false);
      setError(null);
    };
    const remove = (index: number): void => {
      setRows((current) => (current === null ? current : current.filter((_, i) => i !== index)));
      setSaved(false);
      setError(null);
    };
    const save = (): void => {
      if (saving || duplicate || incomplete) {
        return;
      }
      setSaving(true);
      setError(null);
      setSaved(false);
      putMyNotifications(draftRequests)
        .then((next) => {
          queryClient.setQueryData(audienceKeys.mine(), next);
          setSaved(true);
        })
        .catch((failure: unknown) => {
          setError(failure);
        })
        .finally(() => {
          setSaving(false);
        });
    };

    return (
      <div className="my-notifications" data-testid="my-notifications">
        {!stored.smtp_configured ? (
          <p className="auth-form__info" role="status" data-testid="my-notifications-no-smtp">
            {t('auth:account.notifications.noSmtp')}
          </p>
        ) : null}
        {!stored.has_email ? (
          <p className="auth-form__info" role="status" data-testid="my-notifications-no-email">
            {t('auth:account.notifications.noEmail')}{' '}
            <a href="#account-email">{t('auth:account.notifications.setEmail')}</a>
          </p>
        ) : null}
        {rows.length === 0 ? (
          <p className="account-page__muted" data-testid="my-notifications-empty">
            {t('auth:account.notifications.empty')}
          </p>
        ) : (
          <ul className="my-notifications__list" aria-label={t('auth:account.notifications.title')}>
            {rows.map((row, index) => {
              const rowId = `${id}-${String(index)}`;
              const wasStored = storedKeys.includes(keyOf(row));
              const appName = visibleApps.find((a) => a.app_id === row.appId);
              return (
                <li
                  key={rowId}
                  className="my-notifications__row"
                  data-testid="my-notifications-row"
                  data-kind={row.kind}
                  data-accessible={row.accessible ? 'true' : 'false'}
                >
                  <div className="my-notifications__field my-notifications__target">
                    <span className="my-notifications__label">
                      {t('auth:account.notifications.target')}
                    </span>
                    <Select<SubscriptionKind>
                      ariaLabel={t('auth:account.notifications.target')}
                      value={row.kind}
                      width="block"
                      onChange={(kind) => {
                        update(index, { kind, appId: null, appGroup: null, accessible: true });
                      }}
                      options={[
                        { value: 'app', label: t('auth:account.notifications.kind.app') },
                        { value: 'group', label: t('auth:account.notifications.kind.group') },
                        { value: 'my_teams', label: t('auth:account.notifications.kind.my_teams') },
                      ]}
                      data-testid="my-notifications-kind"
                    />
                  </div>
                  {row.kind === 'app' ? (
                    <div
                      className="my-notifications__field my-notifications__value"
                      data-testid="my-notifications-app"
                    >
                      <span className="my-notifications__label">
                        {t('auth:account.notifications.app')}
                      </span>
                      {row.appId !== null && appName === undefined ? (
                        <span
                          className="account-page__muted"
                          data-testid="my-notifications-hidden-app"
                        >
                          {t('auth:account.notifications.hiddenApp', { id: row.appId })}
                        </span>
                      ) : (
                        <AppSelect
                          apps={visibleApps}
                          value={row.appId}
                          loading={apps.isPending}
                          showEnvInValue
                          onChange={(appId) => {
                            update(index, { appId, accessible: true });
                          }}
                        />
                      )}
                    </div>
                  ) : row.kind === 'group' ? (
                    <div className="my-notifications__field my-notifications__value">
                      <span className="my-notifications__label">
                        {t('auth:account.notifications.group')}
                      </span>
                      <Select<string>
                        ariaLabel={t('auth:account.notifications.group')}
                        value={row.appGroup}
                        width="block"
                        searchable
                        placeholder={t('auth:account.notifications.choose')}
                        onChange={(appGroup) => {
                          update(index, { appGroup, accessible: true });
                        }}
                        options={groupOptions(groups, row.appGroup)}
                        data-testid="my-notifications-group"
                      />
                    </div>
                  ) : (
                    <p className="my-notifications__value my-notifications__teams">
                      {myTeams.length === 0 ? (
                        <span className="account-page__muted">
                          {t('auth:account.notifications.noTeams')}
                        </span>
                      ) : (
                        myTeams.map((team, i) => (
                          <span key={team.id}>
                            {i > 0 ? ', ' : null}
                            <SafeText value={team.name} />
                          </span>
                        ))
                      )}
                    </p>
                  )}
                  <div className="my-notifications__field my-notifications__severity">
                    <span className="my-notifications__label">
                      {t('auth:account.notifications.minSeverity')}
                    </span>
                    <Select<MinSeverity>
                      ariaLabel={t('auth:account.notifications.minSeverity')}
                      value={row.minSeverity}
                      width="block"
                      onChange={(minSeverity) => {
                        update(index, { minSeverity });
                      }}
                      options={[
                        { value: 'warn', label: t('auth:account.notifications.severityWarn') },
                        {
                          value: 'critical',
                          label: t('auth:account.notifications.severityCritical'),
                        },
                      ]}
                      data-testid="my-notifications-severity"
                    />
                  </div>
                  <label className="my-notifications__check">
                    <input
                      type="checkbox"
                      checked={row.includeResolved}
                      onChange={(event) => {
                        update(index, { includeResolved: event.target.checked });
                      }}
                      data-testid="my-notifications-resolved"
                    />
                    <span>{t('auth:account.notifications.includeResolved')}</span>
                  </label>
                  <button
                    type="button"
                    className="auth-form__secondary my-notifications__remove"
                    onClick={() => {
                      remove(index);
                    }}
                    data-testid="my-notifications-remove"
                  >
                    {t('auth:account.notifications.remove')}
                  </button>
                  {!row.accessible && wasStored ? (
                    <p
                      className="auth-form__hint my-notifications__note"
                      data-testid="my-notifications-inaccessible"
                    >
                      {t('auth:account.notifications.inaccessible')}
                    </p>
                  ) : null}
                </li>
              );
            })}
          </ul>
        )}
        {duplicate ? (
          <p className="auth-form__error" role="alert" data-testid="my-notifications-duplicate">
            {t('auth:account.notifications.duplicate')}
          </p>
        ) : null}
        {fieldErrors.length > 0 ? (
          <p className="auth-form__error" role="alert" data-testid="my-notifications-field-error">
            {fieldErrors.some((d) => d.reason === 'not_found')
              ? t('auth:account.notifications.notVisible')
              : t('auth:account.notifications.invalid')}
          </p>
        ) : error !== null ? (
          <ErrorState compact error={errorInfo(error)} data-testid="my-notifications-save-error" />
        ) : null}
        <div className="auth-form__actions my-notifications__actions">
          <button
            type="button"
            className="auth-form__secondary"
            disabled={full}
            onClick={add}
            data-testid="my-notifications-add"
          >
            {t('auth:account.notifications.add')}
          </button>
          <button
            type="button"
            className="auth-form__submit"
            disabled={!dirty || saving || duplicate || incomplete}
            onClick={save}
            data-testid="my-notifications-save"
          >
            {saving ? t('auth:account.notifications.saving') : t('auth:account.notifications.save')}
          </button>
          {saved && !dirty ? (
            <span className="auth-form__success" role="status" data-testid="my-notifications-saved">
              {t('auth:account.notifications.saved')}
            </span>
          ) : null}
        </div>
        {full ? (
          <p className="auth-form__hint">
            {t('auth:account.notifications.limit', { max: AUDIENCE_LIMITS.subscriptions })}
          </p>
        ) : null}
      </div>
    );
  })();

  return (
    <Card
      id="account-notifications"
      className="account-card account-card--notifications"
      title={t('auth:account.notifications.title')}
      description={t('auth:account.notifications.description')}
    >
      {body}
    </Card>
  );
}
