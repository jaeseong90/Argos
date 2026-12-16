// SPDX-License-Identifier: Apache-2.0
//
// Administration > Integrations > Host agents (docs/27 §3.2, §4, ADR-0011 C-336): the host tokens
// (issue one: the token is shown once in a dialog with a copy button and lives only in that
// dialog's state, never in the query cache, storage or the URL; revoke one), the hosts reporting
// through a host agent (version, OS, up, last report; retire a host that is gone so its down
// alert ends, or make it active again) and the installation: the choices of install.sh (collector
// address, environment, EC2, watched processes, nginx status URLs, TLS) turn into the generated
// config.yaml and the install.sh command line for Rocky Linux 8 and 9 and Amazon Linux 2023,
// both with copy buttons. Administrators only.
// ADR-0011 C-346: "Add hosts" (HostEnrollment) comes first, the recommended way: an enrollment code
// and its one-line command; the codes of both kinds are listed under it. The install guide below
// is the manual install with a token issued here.
// ADR-0011 C-339, C-341 (SEC-HOST): a token is issued with an expiry (365 days unless changed) or
// explicitly none, and with the teams its hosts join (up to 20); the list shows each token's
// teams, hosts and expiry. Each host shows the token it is bound to, and "Rebind" (after a
// confirmation that says what happens) unbinds it so the next accepted report binds it, or binds
// it to a chosen active token. C-340: the install choices gain the log files (`--log`), nginx
// access and error logs and the system journal, with what they need on the host
// (CAP_DAC_READ_SEARCH, the journal group) and where the read positions and the disk queue live.
import { useQueryClient } from '@tanstack/react-query';
import { useCallback, useMemo, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import {
  HOST_JOURNALD_UNIT_PATTERN,
  HOST_JOURNALD_UNITS_MAX,
  HOST_LOGS_MAX,
  HOST_NGINX_LOGS_MAX,
  HOST_NGINX_MAX,
  HOST_PROCESS_NAME_PATTERN,
  HOST_PROCESSES_MAX,
  HOST_TOKEN_DAYS_DEFAULT,
  HOST_TOKEN_DAYS_MAX,
  HOST_TOKEN_TEAMS_MAX,
  hostAgentKeys,
  isLogLine,
  isLogPath,
  isNginxStatusUrl,
  issueHostToken,
  rebindHostAgent,
  revokeHostToken,
  setHostAgentState,
  useHostAgentConfig,
  useHostAgents,
  useHostTokens,
  type HostAgent,
  type HostAgentConfigChoices,
  type HostToken,
  type IssuedHostToken,
} from '../../../api/admin/hostAgents';
import { errorInfo, isApiError } from '../../../api/errors';
import { useTeams } from '../../../api/teams';
import { Card } from '../../../components/Card';
import { CodeBlock } from '../../../components/CodeBlock';
import { CopyValueButton } from '../../../components/CopyValueButton';
import { DataTable, type DataTableColumn } from '../../../components/DataTable';
import { EmptyState } from '../../../components/EmptyState';
import { ErrorState } from '../../../components/ErrorState';
import { LoadingState } from '../../../components/LoadingState';
import { Notice } from '../../../components/Notice';
import { PageHeader } from '../../../components/PageHeader';
import { RowActions } from '../../../components/RowActions';
import { SafeText } from '../../../components/SafeText';
import { Segmented } from '../../../components/Segmented';
import { Select, type SelectOption } from '../../../components/Select';
import { useClock } from '../../../state/useTimeRange';
import { AgentVersion, SettingsState } from '../../infra/hostSettings';
import { hostPath } from '../../infra/paths';
import { RelativeTimeCell } from '../common/cells';
import { ConfirmDialog } from '../common/ConfirmDialog';

import {
  AssignProfileDrawer,
  ProfilesCard,
  TokenDefaultDialog,
  TokenDefaultName,
  useProfileChoices,
} from './HostAgentProfiles';
import {
  InstallExtras,
  RemoteInstall,
  TelemetryPortField,
  telemetryPortValid,
} from './HostAgentRemoteInstall';
import { EnrollmentCard, HOST_TOKENS_CARD_ID } from './HostEnrollment';
import { Drawer, StatusPill } from './parts';
import { useSettled } from './useSettled';

/** Example values shown in empty fields (syntax, not translated). */
const SERVER_EXAMPLE = 'argos.example.internal:9100';
const NGINX_EXAMPLE = 'http://127.0.0.1:8080/nginx_status';
const CA_FILE_EXAMPLE = '/etc/argos/ca.pem';
const LOG_EXAMPLE = '/var/log/myapp/*.log=myapp';
const NGINX_ACCESS_EXAMPLE = '/var/log/nginx/access.log';
const NGINX_ERROR_EXAMPLE = '/var/log/nginx/error.log';
const JOURNALD_UNITS_EXAMPLE = 'sshd.service, crond.service';

export function HostAgentsTab({ tabs }: { readonly tabs: ReactNode }) {
  const { t } = useTranslation(['integrations', 'admin', 'infra']);
  return (
    <section
      className="admin-page"
      aria-labelledby="infra-host-admin-title"
      data-testid="infra-host-admin-tab"
    >
      <PageHeader
        titleId="infra-host-admin-title"
        title={t('infra:hostAdmin.title')}
        description={t('infra:hostAdmin.description')}
      />
      {tabs}
      <EnrollmentCard />
      <TokensCard />
      <ProfilesCard />
      <AgentsCard />
      <InstallCard />
    </section>
  );
}

// ---------------------------------------------------------------------------------------------
// Tokens
// ---------------------------------------------------------------------------------------------

function TokensCard() {
  const { t } = useTranslation(['admin', 'infra']);
  const queryClient = useQueryClient();
  const tokens = useHostTokens();
  const profiles = useProfileChoices();
  const now = useClock();
  const [issuing, setIssuing] = useState(false);
  const [defaulting, setDefaulting] = useState<HostToken | null>(null);
  const [issued, setIssued] = useState<IssuedHostToken | null>(null);
  const [revoking, setRevoking] = useState<HostToken | null>(null);
  const [revokePending, setRevokePending] = useState(false);
  const [revokeError, setRevokeError] = useState<unknown>(null);
  const refresh = (): void => {
    void queryClient.invalidateQueries({ queryKey: hostAgentKeys.tokens() });
  };
  const rows = tokens.data?.data ?? [];
  const columns = useMemo(
    (): DataTableColumn<HostToken>[] => [
      {
        id: 'name',
        header: t('infra:hostAdmin.token.name'),
        value: (row) => row.name,
        grow: 1,
        render: (row) => <SafeText value={row.name} />,
      },
      {
        id: 'prefix',
        header: t('infra:hostAdmin.token.prefix'),
        value: (row) => row.prefix,
        width: 160,
        mono: true,
      },
      {
        id: 'state',
        header: t('infra:hostAdmin.token.state'),
        value: (row) => row.state,
        width: 110,
        render: (row) => (
          <StatusPill
            status={row.state === 'active' ? 'ok' : 'unknown'}
            label={t(`infra:hostAdmin.token.stateValue.${row.state}`)}
            data-testid="infra-host-token-state"
          />
        ),
      },
      {
        id: 'teams',
        header: t('infra:hostAdmin.token.teams'),
        value: (row) => row.teams.map((team) => String(team.name)).join(', '),
        width: 180,
        render: (row) =>
          row.teams.length === 0 ? (
            <span className="admin-muted">{t('infra:hostAdmin.token.noTeams')}</span>
          ) : (
            <SafeText
              value={row.teams.map((team) => String(team.name)).join(', ')}
              data-testid="infra-host-token-teams"
            />
          ),
      },
      {
        id: 'hosts',
        header: t('infra:hostAdmin.token.hosts'),
        value: (row) => row.hosts,
        kind: 'count',
        width: 80,
      },
      {
        id: 'defaultProfile',
        header: t('infra:hostAdmin.token.defaultProfile'),
        value: (row) => row.default_profile_id,
        width: 160,
        render: (row) => (
          <TokenDefaultName profileId={row.default_profile_id} byId={profiles.byId} />
        ),
      },
      {
        id: 'expires',
        header: t('infra:hostAdmin.token.expires'),
        value: (row) => row.expires_at,
        width: 130,
        timeZone: false,
        // The relative time, its date and time in the hint; "Never" for a token without expiry.
        render: (row) =>
          row.expires_at === null ? (
            <span className="admin-muted" data-testid="infra-host-token-expires">
              {t('infra:hostAdmin.token.never')}
            </span>
          ) : (
            <span data-testid="infra-host-token-expires">
              <RelativeTimeCell iso={row.expires_at} now={now} />
            </span>
          ),
      },
      {
        id: 'used',
        header: t('infra:hostAdmin.token.lastUsed'),
        value: (row) => row.last_used_at,
        width: 130,
        timeZone: false,
        render: (row) => <RelativeTimeCell iso={row.last_used_at} now={now} />,
      },
      {
        id: 'actions',
        header: t('admin:common.actions'),
        value: () => null,
        width: 64,
        pin: 'end',
        render: (row) =>
          row.state === 'active' ? (
            <RowActions
              label={t('infra:common.more')}
              items={[
                {
                  label: t('infra:hostAdmin.token.defaultProfileAction'),
                  onClick: () => {
                    setDefaulting(row);
                  },
                  'data-testid': 'infra-host-token-default-action',
                },
                {
                  label: t('infra:hostAdmin.token.revoke'),
                  danger: true,
                  onClick: () => {
                    setRevokeError(null);
                    setRevoking(row);
                  },
                  'data-testid': 'infra-host-token-revoke',
                },
              ]}
            />
          ) : null,
      },
    ],
    [t, now, profiles.byId],
  );
  return (
    <Card
      compact
      flush
      id={HOST_TOKENS_CARD_ID}
      title={t('infra:hostAdmin.token.title')}
      description={t('infra:hostAdmin.token.description')}
      data-testid="infra-host-tokens"
      actions={
        // "Add hosts" above is the recommended way (C-346); a token issued here is for the
        // manual install.
        <button
          type="button"
          className="control-button"
          onClick={() => {
            setIssuing(true);
          }}
          data-testid="infra-host-token-issue"
        >
          {t('infra:hostAdmin.token.issue')}
        </button>
      }
    >
      {tokens.isPending ? (
        <LoadingState variant="table" />
      ) : tokens.isError ? (
        <ErrorState
          error={errorInfo(tokens.error)}
          onRetry={() => {
            void tokens.refetch();
          }}
        />
      ) : rows.length === 0 ? (
        <p className="admin-muted infra-card-note" data-testid="infra-host-tokens-empty">
          {t('infra:hostAdmin.token.none')}
        </p>
      ) : (
        <DataTable
          tableId="infra-host-tokens"
          caption={t('infra:hostAdmin.token.title')}
          columns={columns}
          rows={rows}
          rowKey={(row) => row.token_id}
          dataComplete
          rowAttributes={(row) => ({ 'data-token-id': row.token_id, 'data-state': row.state })}
        />
      )}
      {issuing ? (
        <IssueTokenDrawer
          onClose={() => {
            setIssuing(false);
          }}
          onIssued={(token) => {
            setIssuing(false);
            setIssued(token);
            refresh();
          }}
        />
      ) : null}
      {issued === null ? null : (
        <IssuedTokenDrawer
          issued={issued}
          onClose={() => {
            setIssued(null);
          }}
        />
      )}
      {defaulting === null ? null : (
        <TokenDefaultDialog
          token={defaulting}
          onCancel={() => {
            setDefaulting(null);
          }}
          onDone={() => {
            setDefaulting(null);
            refresh();
            void queryClient.invalidateQueries({ queryKey: hostAgentKeys.agents() });
          }}
        />
      )}
      <ConfirmDialog
        open={revoking !== null}
        title={t('infra:hostAdmin.token.revokeTitle')}
        impact={t('infra:hostAdmin.token.revokeImpact')}
        okLabel={t('infra:hostAdmin.token.revoke')}
        pending={revokePending}
        error={revokeError}
        onCancel={() => {
          setRevoking(null);
        }}
        onOk={() => {
          if (revoking === null) return;
          setRevokePending(true);
          setRevokeError(null);
          void revokeHostToken(revoking.token_id)
            .then(() => {
              setRevoking(null);
              refresh();
            })
            .catch((failure: unknown) => {
              setRevokeError(failure);
            })
            .finally(() => {
              setRevokePending(false);
            });
        }}
      >
        {revoking === null ? null : (
          <p className="admin-note">
            <SafeText value={revoking.name} /> ·{' '}
            <span className="admin-code-word">{revoking.prefix}</span>
          </p>
        )}
      </ConfirmDialog>
    </Card>
  );
}

function IssueTokenDrawer({
  onClose,
  onIssued,
}: {
  readonly onClose: () => void;
  readonly onIssued: (token: IssuedHostToken) => void;
}) {
  const { t } = useTranslation(['infra']);
  const teams = useTeams();
  const profiles = useProfileChoices();
  const [defaultProfile, setDefaultProfile] = useState('');
  const [name, setName] = useState('');
  const [days, setDays] = useState(String(HOST_TOKEN_DAYS_DEFAULT));
  // No expiry is a choice of its own (C-339 (3)), never what an empty field means.
  const [noExpiry, setNoExpiry] = useState(false);
  const [teamIds, setTeamIds] = useState<readonly string[]>([]);
  const [shown, setShown] = useState(false);
  const [pending, setPending] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const nameProblem = name.trim() === '' || name.trim().length > 64;
  const daysNumber = Number(days);
  const daysProblem =
    !noExpiry &&
    (days === '' ||
      !Number.isInteger(daysNumber) ||
      daysNumber < 1 ||
      daysNumber > HOST_TOKEN_DAYS_MAX);
  const teamsProblem = teamIds.length > HOST_TOKEN_TEAMS_MAX;
  const submit = async (): Promise<void> => {
    setShown(true);
    setError(null);
    if (nameProblem || daysProblem || teamsProblem) return;
    setPending(true);
    try {
      onIssued(
        await issueHostToken(
          name.trim(),
          noExpiry ? null : daysNumber,
          teamIds,
          defaultProfile === '' ? null : defaultProfile,
        ),
      );
    } catch (failure) {
      setError(failure);
    } finally {
      setPending(false);
    }
  };
  return (
    <Drawer
      title={t('infra:hostAdmin.token.issueTitle')}
      onClose={onClose}
      data-testid="infra-host-token-form"
      footer={
        <>
          <button
            type="button"
            className="control-button control-button--primary"
            disabled={pending}
            onClick={() => {
              void submit();
            }}
            data-testid="infra-host-token-submit"
          >
            {t('infra:hostAdmin.token.issue')}
          </button>
          <button type="button" className="control-button" onClick={onClose}>
            {t('infra:common.cancel')}
          </button>
        </>
      }
    >
      <div className="admin-form-grid">
        <label className="admin-field">
          <span className="admin-field__label">{t('infra:hostAdmin.token.name')}</span>
          <input
            className="admin-input"
            maxLength={64}
            value={name}
            onChange={(e) => {
              setName(e.target.value);
            }}
            data-testid="infra-host-token-name"
          />
          {shown && nameProblem ? (
            <span className="admin-error" role="alert">
              {t('infra:hostAdmin.token.nameError')}
            </span>
          ) : (
            <span className="admin-field__help">{t('infra:hostAdmin.token.nameHelp')}</span>
          )}
        </label>
        <label className="admin-field">
          <span className="admin-field__label">{t('infra:hostAdmin.token.days')}</span>
          <input
            className="admin-input"
            inputMode="numeric"
            value={noExpiry ? '' : days}
            disabled={noExpiry}
            onChange={(e) => {
              setDays(e.target.value.replace(/[^0-9]/g, '').slice(0, 4));
            }}
            data-testid="infra-host-token-days"
          />
          {shown && daysProblem ? (
            <span className="admin-error" role="alert" data-testid="infra-host-token-days-error">
              {t('infra:hostAdmin.token.daysError', { max: HOST_TOKEN_DAYS_MAX })}
            </span>
          ) : (
            <span className="admin-field__help">
              {t('infra:hostAdmin.token.daysHelp', { days: HOST_TOKEN_DAYS_DEFAULT })}
            </span>
          )}
        </label>
        <label className="admin-field--inline">
          <input
            type="checkbox"
            checked={noExpiry}
            onChange={(e) => {
              setNoExpiry(e.target.checked);
            }}
            data-testid="infra-host-token-no-expiry"
          />
          {t('infra:hostAdmin.token.noExpiry')}
        </label>
      </div>
      {noExpiry ? (
        <Notice tone="warn" data-testid="infra-host-token-no-expiry-warning">
          {t('infra:hostAdmin.token.noExpiryWarning')}
        </Notice>
      ) : null}
      <div
        className="admin-field"
        role="group"
        aria-label={t('infra:hostAdmin.token.teams')}
        data-testid="infra-host-token-team-picker"
      >
        <span className="admin-field__label">{t('infra:hostAdmin.token.teams')}</span>
        <span className="admin-field__help">
          {t('infra:hostAdmin.token.teamsHelp', { max: HOST_TOKEN_TEAMS_MAX })}
        </span>
        {(teams.data?.data ?? []).length === 0 ? (
          <span className="admin-field__help">{t('infra:hostAdmin.token.noTeamsYet')}</span>
        ) : (
          (teams.data?.data ?? []).map((team) => (
            <label key={team.id} className="admin-field--inline">
              <input
                type="checkbox"
                checked={teamIds.includes(team.id)}
                disabled={!teamIds.includes(team.id) && teamIds.length >= HOST_TOKEN_TEAMS_MAX}
                onChange={(e) => {
                  const on = e.target.checked;
                  setTeamIds((prev) =>
                    on ? [...prev, team.id] : prev.filter((id) => id !== team.id),
                  );
                }}
                data-testid="infra-host-token-team"
              />
              <SafeText value={team.name} />
            </label>
          ))
        )}
        {shown && teamsProblem ? (
          <span className="admin-error" role="alert">
            {t('infra:hostAdmin.token.teamsError', { max: HOST_TOKEN_TEAMS_MAX })}
          </span>
        ) : null}
      </div>
      <div className="admin-field">
        <span className="admin-field__label">{t('infra:hostAdmin.token.defaultProfile')}</span>
        <Select<string>
          ariaLabel={t('infra:hostAdmin.token.defaultProfile')}
          value={defaultProfile}
          options={profiles.options}
          onChange={setDefaultProfile}
          searchable
          width="block"
          data-testid="infra-host-token-default-profile"
        />
        <span className="admin-field__help">{t('infra:hostAdmin.token.defaultProfileHelp')}</span>
      </div>
      {error === null ? null : <ErrorState error={errorInfo(error)} />}
    </Drawer>
  );
}

/** The issued token, once: closing the drawer drops it for good. */
function IssuedTokenDrawer({
  issued,
  onClose,
}: {
  readonly issued: IssuedHostToken;
  readonly onClose: () => void;
}) {
  const { t } = useTranslation(['infra']);
  return (
    <Drawer
      title={t('infra:hostAdmin.token.issuedTitle')}
      onClose={onClose}
      data-testid="infra-host-token-issued"
      footer={
        <button
          type="button"
          className="control-button control-button--primary"
          onClick={onClose}
          data-testid="infra-host-token-done"
        >
          {t('infra:hostAdmin.token.done')}
        </button>
      }
    >
      <Notice tone="warn" data-testid="infra-host-token-once">
        {t('infra:hostAdmin.token.once')}
      </Notice>
      <p className="infra-token">
        <code data-testid="infra-host-token-value">{issued.token}</code>{' '}
        <CopyValueButton
          value={issued.token}
          label={t('infra:hostAdmin.token.copyLabel')}
          data-testid="infra-host-token-copy"
        />
      </p>
      <ol className="integrations-steps">
        <li>{t('infra:hostAdmin.token.save', { path: '/root/argos-host-token' })}</li>
        <li>
          {t('infra:hostAdmin.token.next')}
          {issued.collector_address === null ? null : (
            <>
              {' '}
              <span className="admin-code-word">{issued.collector_address}</span>
            </>
          )}
        </li>
      </ol>
    </Drawer>
  );
}

// ---------------------------------------------------------------------------------------------
// Reporting hosts
// ---------------------------------------------------------------------------------------------

function AgentsCard() {
  const { t } = useTranslation(['admin', 'infra']);
  const queryClient = useQueryClient();
  const agents = useHostAgents();
  const tokens = useHostTokens();
  const now = useClock();
  const [pendingId, setPendingId] = useState<string | null>(null);
  const [retiring, setRetiring] = useState<HostAgent | null>(null);
  const [rebinding, setRebinding] = useState<HostAgent | null>(null);
  const [assigning, setAssigning] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const tokenById = useMemo(
    () => new Map((tokens.data?.data ?? []).map((token) => [token.token_id, token])),
    [tokens.data],
  );
  const rows = useMemo(
    () =>
      [...(agents.data?.data ?? [])].sort(
        (a, b) =>
          Number(a.state === 'retired') - Number(b.state === 'retired') ||
          Number(a.up) - Number(b.up) ||
          String(a.host).localeCompare(String(b.host)),
      ),
    [agents.data],
  );
  const change = useCallback(
    (agent: HostAgent, state: 'active' | 'retired'): void => {
      setPendingId(agent.entity_id);
      setError(null);
      void setHostAgentState(agent.entity_id, state)
        .then(() => {
          setRetiring(null);
          void queryClient.invalidateQueries({ queryKey: hostAgentKeys.agents() });
        })
        .catch((failure: unknown) => {
          setError(failure);
        })
        .finally(() => {
          setPendingId(null);
        });
    },
    [queryClient],
  );

  const columns = useMemo(
    (): DataTableColumn<HostAgent>[] => [
      {
        id: 'host',
        header: t('infra:hostAdmin.agent.host'),
        value: (row) => row.host,
        grow: 1,
        render: (row) => (
          <Link to={hostPath(row.entity_id)} data-testid="infra-host-agent-link">
            <SafeText value={row.host} />
          </Link>
        ),
      },
      {
        id: 'up',
        header: t('infra:hostAdmin.agent.status'),
        value: (row) => (row.state === 'retired' ? 'retired' : row.up ? 'up' : 'down'),
        width: 120,
        render: (row) => (
          <StatusPill
            status={row.state === 'retired' ? 'unknown' : row.up ? 'ok' : 'critical'}
            label={t(
              `infra:host.health.${row.state === 'retired' ? 'retired' : row.up ? 'up' : 'down'}`,
            )}
            data-testid="infra-host-agent-status"
          />
        ),
      },
      {
        id: 'version',
        header: t('infra:hostAdmin.agent.version'),
        value: (row) => row.agent_version,
        width: 170,
        render: (row) => (
          <AgentVersion outdated={row.agent_outdated}>
            <SafeText value={row.agent_version} mono />
          </AgentVersion>
        ),
      },
      {
        // The collection profile and its sync state (C-342): applied vN, pending, rejected (the
        // host's reason in a hint), never synced or local settings.
        id: 'settings',
        header: t('infra:hostAdmin.agent.settings'),
        value: (row) => row.settings?.profile_name ?? null,
        width: 260,
        render: (row) => (
          <span data-testid="infra-host-agent-settings">
            <SettingsState settings={row.settings} withProfile />
          </span>
        ),
      },
      {
        id: 'os',
        header: t('infra:hostAdmin.agent.os'),
        value: (row) => row.os,
        width: 180,
        render: (row) => <SafeText value={row.os} maxLines={1} />,
      },
      {
        id: 'nginx',
        header: t('infra:hostAdmin.agent.nginx'),
        value: (row) => row.nginx.length,
        kind: 'count',
        width: 80,
      },
      {
        id: 'token',
        header: t('infra:hostAdmin.agent.token'),
        value: (row) => (row.token_id === null ? '' : (tokenById.get(row.token_id)?.prefix ?? '')),
        width: 170,
        render: (row) => {
          if (row.token_id === null) {
            return (
              <span className="admin-muted" data-testid="infra-host-agent-token">
                {t('infra:hostAdmin.agent.unbound')}
              </span>
            );
          }
          const token = tokenById.get(row.token_id);
          return (
            <span data-testid="infra-host-agent-token">
              {token === undefined ? (
                <span className="admin-code-word">{row.token_id.slice(0, 8)}</span>
              ) : (
                <>
                  <SafeText value={token.name} />{' '}
                  <span className="admin-code-word">{token.prefix}</span>
                </>
              )}
            </span>
          );
        },
      },
      {
        id: 'last',
        header: t('infra:hostAdmin.agent.lastReport'),
        value: (row) => row.last_report,
        width: 130,
        timeZone: false,
        render: (row) => <RelativeTimeCell iso={row.last_report} now={now} />,
      },
      {
        id: 'actions',
        header: t('admin:common.actions'),
        value: () => null,
        width: 64,
        pin: 'end',
        render: (row) => (
          <RowActions
            label={t('infra:common.more')}
            items={[
              {
                label: t('infra:hostAdmin.agent.rebind'),
                disabled: pendingId !== null,
                onClick: () => {
                  setError(null);
                  setRebinding(row);
                },
                'data-testid': 'infra-host-agent-rebind',
              },
              row.state === 'retired'
                ? {
                    label: t('infra:hostAdmin.agent.reactivate'),
                    disabled: pendingId !== null,
                    onClick: () => {
                      change(row, 'active');
                    },
                    'data-testid': 'infra-host-agent-reactivate',
                  }
                : {
                    label: t('infra:hostAdmin.agent.retire'),
                    danger: true,
                    disabled: pendingId !== null,
                    onClick: () => {
                      setError(null);
                      setRetiring(row);
                    },
                    'data-testid': 'infra-host-agent-retire',
                  },
            ]}
          />
        ),
      },
    ],
    [t, now, pendingId, change, tokenById],
  );
  return (
    <Card
      compact
      flush
      title={t('infra:hostAdmin.agent.title')}
      description={t('infra:hostAdmin.agent.description')}
      data-testid="infra-host-agents"
      actions={
        <button
          type="button"
          className="control-button"
          disabled={rows.length === 0}
          onClick={() => {
            setAssigning(true);
          }}
          data-testid="infra-host-agents-assign"
        >
          {t('infra:hostAdmin.assign.button')}
        </button>
      }
    >
      {agents.isPending ? (
        <LoadingState variant="table" />
      ) : agents.isError ? (
        <ErrorState
          error={errorInfo(agents.error)}
          onRetry={() => {
            void agents.refetch();
          }}
        />
      ) : rows.length === 0 ? (
        <EmptyState
          title={t('infra:hostAdmin.agent.none')}
          description={t('infra:hostAdmin.agent.noneDescription')}
          data-testid="infra-host-agents-empty"
        />
      ) : (
        <DataTable
          tableId="infra-host-agents"
          caption={t('infra:hostAdmin.agent.title')}
          columns={columns}
          rows={rows}
          rowKey={(row) => row.entity_id}
          dataComplete
          rowAttributes={(row) => ({
            'data-entity-id': row.entity_id,
            'data-state': row.state,
            'data-up': String(row.up),
          })}
        />
      )}
      {error === null || retiring !== null || rebinding !== null ? null : (
        <ErrorState error={errorInfo(error)} />
      )}
      <ConfirmDialog
        open={retiring !== null}
        title={t('infra:hostAdmin.agent.retireTitle')}
        impact={t('infra:hostAdmin.agent.retireImpact')}
        okLabel={t('infra:hostAdmin.agent.retire')}
        pending={pendingId !== null}
        error={error}
        onCancel={() => {
          setRetiring(null);
        }}
        onOk={() => {
          if (retiring !== null) change(retiring, 'retired');
        }}
      >
        {retiring === null ? null : (
          <p className="admin-note">
            <SafeText value={retiring.host} />
          </p>
        )}
      </ConfirmDialog>
      {assigning ? (
        <AssignProfileDrawer
          initialProfileId={null}
          onClose={() => {
            setAssigning(false);
          }}
        />
      ) : null}
      {rebinding === null ? null : (
        <RebindDialog
          agent={rebinding}
          tokens={tokens.data?.data ?? []}
          onCancel={() => {
            setRebinding(null);
          }}
          onDone={() => {
            setRebinding(null);
            void queryClient.invalidateQueries({ queryKey: hostAgentKeys.agents() });
            void queryClient.invalidateQueries({ queryKey: hostAgentKeys.tokens() });
          }}
        />
      )}
    </Card>
  );
}

/** "Unbind" in the rebind dialog's token choice: the next accepted report binds the host. */
const UNBIND = '';

/**
 * Rebind a host (C-339 (2)), after a confirmation that says what happens: unbind it (the next
 * report the server accepts binds it to that report's token, as after a token rotation) or bind
 * it at once to a chosen active token (whose teams it then joins).
 */
function RebindDialog({
  agent,
  tokens,
  onCancel,
  onDone,
}: {
  readonly agent: HostAgent;
  readonly tokens: readonly HostToken[];
  readonly onCancel: () => void;
  readonly onDone: () => void;
}) {
  const { t } = useTranslation(['admin', 'infra']);
  const [choice, setChoice] = useState<string>(UNBIND);
  const [pending, setPending] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const options = useMemo((): SelectOption<string>[] => {
    const out: SelectOption<string>[] = [
      {
        value: UNBIND,
        label: t('infra:hostAdmin.agent.rebindUnbind'),
        'data-testid': 'infra-host-rebind-unbind',
      },
    ];
    for (const token of tokens) {
      if (token.state !== 'active' || token.token_id === agent.token_id) continue;
      out.push({
        value: token.token_id,
        label: (
          <span>
            <SafeText value={token.name} /> <span className="admin-code-word">{token.prefix}</span>
          </span>
        ),
        'data-testid': `infra-host-rebind-token-${token.token_id}`,
      });
    }
    return out;
  }, [tokens, agent.token_id, t]);
  const run = (): void => {
    setPending(true);
    setError(null);
    void rebindHostAgent(agent.entity_id, choice === UNBIND ? null : choice)
      .then(onDone)
      .catch((failure: unknown) => {
        setError(failure);
      })
      .finally(() => {
        setPending(false);
      });
  };
  return (
    <ConfirmDialog
      open
      title={t('infra:hostAdmin.agent.rebindTitle')}
      impact={
        choice === UNBIND
          ? t('infra:hostAdmin.agent.rebindUnbindImpact')
          : t('infra:hostAdmin.agent.rebindBindImpact')
      }
      okLabel={t('infra:hostAdmin.agent.rebind')}
      pending={pending}
      error={error}
      onCancel={onCancel}
      onOk={run}
    >
      <p className="admin-note" data-testid="infra-host-rebind-host">
        <SafeText value={agent.host} />
      </p>
      <div className="admin-field">
        <span className="admin-field__label">{t('infra:hostAdmin.agent.rebindTo')}</span>
        <Select<string>
          ariaLabel={t('infra:hostAdmin.agent.rebindTo')}
          value={choice}
          options={options}
          onChange={setChoice}
          width="block"
          data-testid="infra-host-rebind-choice"
        />
      </div>
    </ConfirmDialog>
  );
}

// ---------------------------------------------------------------------------------------------
// Installation
// ---------------------------------------------------------------------------------------------

/** Problems of the install choices the browser can see (field → i18n key). */
export function installProblems(
  processes: readonly string[],
  nginx: readonly string[],
): { readonly process: string | null; readonly nginx: string | null } {
  const p = processes.map((v) => v.trim()).filter((v) => v !== '');
  const n = nginx.map((v) => v.trim()).filter((v) => v !== '');
  return {
    process:
      p.length > HOST_PROCESSES_MAX || p.some((v) => !HOST_PROCESS_NAME_PATTERN.test(v))
        ? 'infra:hostAdmin.install.processError'
        : null,
    nginx:
      n.length > HOST_NGINX_MAX || n.some((v) => !isNginxStatusUrl(v))
        ? 'infra:hostAdmin.install.nginxError'
        : null,
  };
}

/** The log choices of the install form (C-340). */
export interface LogChoices {
  readonly logs: readonly string[];
  readonly nginxAccessLogs: readonly string[];
  readonly nginxErrorLogs: readonly string[];
  readonly journald: boolean;
  readonly journaldUnits: readonly string[];
}

/**
 * Problems of the log choices the browser can see (field → i18n key), the server's rules
 * (HostAgentConfigRenderer.validate): at most 20 `--log` lines of a valid path and source, at most
 * 8 nginx access and 8 error log paths, no path twice across them, at most 50 journal units
 * without repeats.
 */
export function logProblems(choices: LogChoices): {
  readonly log: string | null;
  readonly nginxAccess: string | null;
  readonly nginxError: string | null;
  readonly journald: string | null;
} {
  const logs = choices.logs.map((v) => v.trim()).filter((v) => v !== '');
  const access = choices.nginxAccessLogs.map((v) => v.trim()).filter((v) => v !== '');
  const errors = choices.nginxErrorLogs.map((v) => v.trim()).filter((v) => v !== '');
  const units = choices.journaldUnits.map((v) => v.trim()).filter((v) => v !== '');
  const logPathOf = (line: string): string => {
    const at = line.lastIndexOf('=');
    return at < 0 ? line : line.slice(0, at);
  };
  // A path given twice, in one list or across them, is refused at the later field.
  const seen = new Set<string>();
  const repeated = new Set<'log' | 'nginxAccess' | 'nginxError'>();
  const paths: [field: 'log' | 'nginxAccess' | 'nginxError', path: string][] = [
    ...logs.map((line): ['log', string] => ['log', logPathOf(line)]),
    ...access.map((path): ['nginxAccess', string] => ['nginxAccess', path]),
    ...errors.map((path): ['nginxError', string] => ['nginxError', path]),
  ];
  for (const [field, path] of paths) {
    if (seen.has(path)) repeated.add(field);
    seen.add(path);
  }
  return {
    log:
      logs.length > HOST_LOGS_MAX || logs.some((v) => !isLogLine(v)) || repeated.has('log')
        ? 'infra:hostAdmin.install.logsError'
        : null,
    nginxAccess:
      access.length > HOST_NGINX_LOGS_MAX ||
      access.some((v) => !isLogPath(v)) ||
      repeated.has('nginxAccess')
        ? 'infra:hostAdmin.install.nginxLogsError'
        : null,
    nginxError:
      errors.length > HOST_NGINX_LOGS_MAX ||
      errors.some((v) => !isLogPath(v)) ||
      repeated.has('nginxError')
        ? 'infra:hostAdmin.install.nginxLogsError'
        : null,
    journald:
      units.length > HOST_JOURNALD_UNITS_MAX ||
      units.some((v) => !HOST_JOURNALD_UNIT_PATTERN.test(v)) ||
      new Set(units).size !== units.length
        ? 'infra:hostAdmin.install.journaldError'
        : null,
  };
}

/** The non-empty trimmed lines of a text field. */
function lines(text: string): string[] {
  return text
    .split('\n')
    .map((v) => v.trim())
    .filter((v) => v !== '');
}

/** The journal units of a field: separated by commas, spaces or new lines. */
function units(text: string): string[] {
  return text
    .split(/[\s,]+/)
    .map((v) => v.trim())
    .filter((v) => v !== '');
}

/** Server fields of the configuration request that name a log option (400 detail field). */
const LOG_FIELDS: Readonly<Record<string, 'log' | 'nginxAccess' | 'nginxError' | 'journald'>> = {
  log: 'log',
  nginx_log: 'nginxAccess',
  nginx_access_log: 'nginxAccess',
  nginx_error_log: 'nginxError',
  journald: 'journald',
};

/**
 * The install guide (C-345 (1)): local mode (the collection options in the command) or remote
 * settings (`--api-url`: the host's profile decides what it collects), then what both share.
 */
function InstallCard() {
  const { t } = useTranslation(['infra']);
  const [mode, setMode] = useState<'local' | 'remote'>('local');
  const [telemetry, setTelemetry] = useState('');
  return (
    <Card
      compact
      title={t('infra:hostAdmin.install.title')}
      description={t('infra:hostAdmin.install.description')}
      data-testid="infra-host-install"
    >
      <Segmented<'local' | 'remote'>
        ariaLabel={t('infra:hostAdmin.install.mode')}
        value={mode}
        onChange={setMode}
        className="integrations-install-mode"
        options={[
          {
            value: 'local',
            label: t('infra:hostAdmin.install.modeLocal'),
            'data-testid': 'infra-host-install-mode-local',
          },
          {
            value: 'remote',
            label: t('infra:hostAdmin.install.modeRemote'),
            'data-testid': 'infra-host-install-mode-remote',
          },
        ]}
        data-testid="infra-host-install-mode"
      />
      <p className="admin-muted" data-testid="infra-host-install-mode-help">
        {mode === 'local'
          ? t('infra:hostAdmin.install.modeLocalHelp')
          : t('infra:hostAdmin.install.modeRemoteHelp')}
      </p>
      {mode === 'local' ? (
        <LocalInstall telemetry={telemetry} onTelemetry={setTelemetry} />
      ) : (
        <RemoteInstall telemetry={telemetry} onTelemetry={setTelemetry} />
      )}
      <InstallExtras remote={mode === 'remote'} />
    </Card>
  );
}

/** Local mode: the collection options are install.sh options of the command (C-336, C-340). */
function LocalInstall({
  telemetry,
  onTelemetry,
}: {
  readonly telemetry: string;
  readonly onTelemetry: (value: string) => void;
}) {
  const { t } = useTranslation(['infra']);
  const [server, setServer] = useState('');
  const [env, setEnv] = useState('');
  const [processes, setProcesses] = useState('java');
  const [nginx, setNginx] = useState('');
  const [caFile, setCaFile] = useState('');
  const [serverName, setServerName] = useState('');
  const [ec2, setEc2] = useState(false);
  const [plaintext, setPlaintext] = useState(false);
  const [logs, setLogs] = useState('');
  const [nginxAccess, setNginxAccess] = useState('');
  const [nginxError, setNginxError] = useState('');
  const [journald, setJournald] = useState(false);
  const [journaldUnits, setJournaldUnits] = useState('');
  const problems = installProblems(processes.split('\n'), nginx.split('\n'));
  const choices = useMemo(
    (): HostAgentConfigChoices => ({
      server,
      env,
      processes: lines(processes),
      nginxStatusUrls: lines(nginx),
      caFile,
      serverName,
      ec2,
      plaintext,
      logs: lines(logs),
      nginxAccessLogs: lines(nginxAccess),
      nginxErrorLogs: lines(nginxError),
      journald,
      journaldUnits: journald ? units(journaldUnits) : [],
      telemetryPort: telemetry,
    }),
    [
      server,
      env,
      processes,
      nginx,
      caFile,
      serverName,
      ec2,
      plaintext,
      logs,
      nginxAccess,
      nginxError,
      journald,
      journaldUnits,
      telemetry,
    ],
  );
  const logProblem = logProblems(choices);
  const debounced = useSettled(choices, 400);
  const valid =
    problems.process === null &&
    problems.nginx === null &&
    logProblem.log === null &&
    logProblem.nginxAccess === null &&
    logProblem.nginxError === null &&
    logProblem.journald === null &&
    telemetryPortValid(choices.telemetryPort);
  // The request carries the settled choices: they must pass the log rules too, or a change from
  // a refused value to an accepted one would send the refused value once.
  const settledLogProblem = logProblems(debounced);
  const settledValid =
    Object.values(settledLogProblem).every((key) => key === null) &&
    telemetryPortValid(debounced.telemetryPort);
  const config = useHostAgentConfig(debounced, valid && settledValid);
  const serverRequired =
    config.isError &&
    isApiError(config.error) &&
    config.error.details.some((d) => d.field === 'server');
  // A telemetry port the server refused (a rule the browser does not check): named at its field.
  const serverTelemetry =
    config.isError &&
    isApiError(config.error) &&
    config.error.details.some((d) => d.field === 'telemetry_port');
  // A log option the server refused (a rule the browser does not check): named at its field.
  const serverLogField =
    config.isError && isApiError(config.error)
      ? (config.error.details
          .map((d) => (d.field === null ? undefined : LOG_FIELDS[d.field]))
          .find((field) => field !== undefined) ?? null)
      : null;
  const readsFiles =
    choices.logs.length > 0 ||
    choices.nginxAccessLogs.length > 0 ||
    choices.nginxErrorLogs.length > 0;
  const logError = (
    field: 'log' | 'nginxAccess' | 'nginxError' | 'journald',
    max: number,
  ): ReactNode => {
    const key = logProblem[field];
    if (key !== null) {
      return (
        <span
          className="admin-error"
          role="alert"
          data-testid={`infra-host-install-${field}-error`}
        >
          {t(key as never, { max })}
        </span>
      );
    }
    if (serverLogField === field) {
      return (
        <span
          className="admin-error"
          role="alert"
          data-testid={`infra-host-install-${field}-error`}
        >
          {t('infra:hostAdmin.install.logServerError')}
        </span>
      );
    }
    return null;
  };
  return (
    <div className="infra-list-rows" data-testid="infra-host-install-local">
      <ol className="integrations-steps">
        <li>{t('infra:hostAdmin.install.step1')}</li>
        <li>{t('infra:hostAdmin.install.step2')}</li>
        <li>{t('infra:hostAdmin.install.step3')}</li>
        <li>{t('infra:hostAdmin.install.step4')}</li>
      </ol>
      <div className="admin-form-grid">
        <label className="admin-field">
          <span className="admin-field__label">{t('infra:hostAdmin.install.server')}</span>
          <input
            className="admin-input admin-input--mono"
            value={server}
            placeholder={SERVER_EXAMPLE}
            onChange={(e) => {
              setServer(e.target.value);
            }}
            data-testid="infra-host-install-server"
          />
          {serverRequired ? (
            <span
              className="admin-error"
              role="alert"
              data-testid="infra-host-install-server-required"
            >
              {t('infra:hostAdmin.install.serverRequired')}
            </span>
          ) : (
            <span className="admin-field__help">{t('infra:hostAdmin.install.serverHelp')}</span>
          )}
        </label>
        <label className="admin-field">
          <span className="admin-field__label">{t('infra:hostAdmin.install.env')}</span>
          <input
            className="admin-input"
            maxLength={64}
            value={env}
            onChange={(e) => {
              setEnv(e.target.value);
            }}
            data-testid="infra-host-install-env"
          />
        </label>
        <label className="admin-field">
          <span className="admin-field__label">{t('infra:hostAdmin.install.processes')}</span>
          <textarea
            className="admin-input admin-input--mono"
            rows={3}
            value={processes}
            onChange={(e) => {
              setProcesses(e.target.value);
            }}
            data-testid="infra-host-install-processes"
          />
          {problems.process === null ? (
            <span className="admin-field__help">{t('infra:hostAdmin.install.processesHelp')}</span>
          ) : (
            <span className="admin-error" role="alert">
              {t(problems.process as never, { max: HOST_PROCESSES_MAX })}
            </span>
          )}
        </label>
        <label className="admin-field">
          <span className="admin-field__label">{t('infra:hostAdmin.install.nginx')}</span>
          <textarea
            className="admin-input admin-input--mono"
            rows={2}
            value={nginx}
            placeholder={NGINX_EXAMPLE}
            onChange={(e) => {
              setNginx(e.target.value);
            }}
            data-testid="infra-host-install-nginx"
          />
          {problems.nginx === null ? (
            <span className="admin-field__help">{t('infra:hostAdmin.install.nginxHelp')}</span>
          ) : (
            <span className="admin-error" role="alert">
              {t(problems.nginx as never, { max: HOST_NGINX_MAX })}
            </span>
          )}
        </label>
        <label className="admin-field--inline">
          <input
            type="checkbox"
            checked={ec2}
            onChange={(e) => {
              setEc2(e.target.checked);
            }}
            data-testid="infra-host-install-ec2"
          />
          {t('infra:hostAdmin.install.ec2')}
        </label>
        <label className="admin-field--inline">
          <input
            type="checkbox"
            checked={plaintext}
            onChange={(e) => {
              setPlaintext(e.target.checked);
            }}
            data-testid="infra-host-install-plaintext"
          />
          {t('infra:hostAdmin.install.plaintext')}
        </label>
        <label className="admin-field">
          <span className="admin-field__label">{t('infra:hostAdmin.install.logs')}</span>
          <textarea
            className="admin-input admin-input--mono"
            rows={3}
            value={logs}
            placeholder={LOG_EXAMPLE}
            onChange={(e) => {
              setLogs(e.target.value);
            }}
            data-testid="infra-host-install-logs"
          />
          {logError('log', HOST_LOGS_MAX) ?? (
            <span className="admin-field__help">
              {t('infra:hostAdmin.install.logsHelp', { max: HOST_LOGS_MAX })}
            </span>
          )}
        </label>
        <label className="admin-field">
          <span className="admin-field__label">{t('infra:hostAdmin.install.nginxAccessLogs')}</span>
          <textarea
            className="admin-input admin-input--mono"
            rows={2}
            value={nginxAccess}
            placeholder={NGINX_ACCESS_EXAMPLE}
            onChange={(e) => {
              setNginxAccess(e.target.value);
            }}
            data-testid="infra-host-install-nginx-access"
          />
          {logError('nginxAccess', HOST_NGINX_LOGS_MAX) ?? (
            <span className="admin-field__help">
              {t('infra:hostAdmin.install.nginxAccessLogsHelp', { max: HOST_NGINX_LOGS_MAX })}
            </span>
          )}
        </label>
        <label className="admin-field">
          <span className="admin-field__label">{t('infra:hostAdmin.install.nginxErrorLogs')}</span>
          <textarea
            className="admin-input admin-input--mono"
            rows={2}
            value={nginxError}
            placeholder={NGINX_ERROR_EXAMPLE}
            onChange={(e) => {
              setNginxError(e.target.value);
            }}
            data-testid="infra-host-install-nginx-error"
          />
          {logError('nginxError', HOST_NGINX_LOGS_MAX) ?? (
            <span className="admin-field__help">
              {t('infra:hostAdmin.install.nginxErrorLogsHelp', { max: HOST_NGINX_LOGS_MAX })}
            </span>
          )}
        </label>
        <div className="admin-field">
          <label className="admin-field--inline">
            <input
              type="checkbox"
              checked={journald}
              onChange={(e) => {
                setJournald(e.target.checked);
              }}
              data-testid="infra-host-install-journald"
            />
            {t('infra:hostAdmin.install.journald')}
          </label>
          {journald ? (
            <>
              <input
                className="admin-input admin-input--mono"
                aria-label={t('infra:hostAdmin.install.journaldUnits')}
                value={journaldUnits}
                placeholder={JOURNALD_UNITS_EXAMPLE}
                onChange={(e) => {
                  setJournaldUnits(e.target.value);
                }}
                data-testid="infra-host-install-journald-units"
              />
              {logError('journald', HOST_JOURNALD_UNITS_MAX) ?? (
                <span className="admin-field__help">
                  {t('infra:hostAdmin.install.journaldUnitsHelp', {
                    max: HOST_JOURNALD_UNITS_MAX,
                  })}
                </span>
              )}
            </>
          ) : (
            <span className="admin-field__help">{t('infra:hostAdmin.install.journaldHelp')}</span>
          )}
        </div>
        {plaintext ? null : (
          <>
            <label className="admin-field">
              <span className="admin-field__label">{t('infra:hostAdmin.install.caFile')}</span>
              <input
                className="admin-input admin-input--mono"
                value={caFile}
                placeholder={CA_FILE_EXAMPLE}
                onChange={(e) => {
                  setCaFile(e.target.value);
                }}
                data-testid="infra-host-install-ca"
              />
            </label>
            <label className="admin-field">
              <span className="admin-field__label">{t('infra:hostAdmin.install.serverName')}</span>
              <input
                className="admin-input admin-input--mono"
                value={serverName}
                onChange={(e) => {
                  setServerName(e.target.value);
                }}
                data-testid="infra-host-install-server-name"
              />
            </label>
          </>
        )}
        <TelemetryPortField value={telemetry} onChange={onTelemetry} refused={serverTelemetry} />
      </div>
      {plaintext ? (
        <Notice tone="warn" data-testid="infra-host-install-plaintext-warning">
          {t('infra:hostAdmin.install.plaintextWarning')}
        </Notice>
      ) : null}
      {readsFiles || journald ? (
        // What reading logs needs on the host and what happens when the server is away (docs/27
        // §3.3.10): the read permission it gets, the positions and the queue on disk.
        <Notice
          tone="info"
          title={t('infra:hostAdmin.install.logsNoteTitle')}
          data-testid="infra-host-install-logs-note"
        >
          <ul className="integrations-steps">
            {readsFiles ? (
              <li data-testid="infra-host-install-logs-capability">
                {t('infra:hostAdmin.install.logsCapability')}
              </li>
            ) : null}
            {journald ? <li>{t('infra:hostAdmin.install.journaldGroup')}</li> : null}
            <li data-testid="infra-host-install-logs-queue">
              {t('infra:hostAdmin.install.logsQueue')}
            </li>
          </ul>
        </Notice>
      ) : null}
      {!valid ? null : config.isPending ? (
        <LoadingState variant="block" />
      ) : config.isError ? (
        serverRequired || serverTelemetry || serverLogField !== null ? null : (
          <ErrorState error={errorInfo(config.error)} data-testid="infra-host-install-error" />
        )
      ) : (
        <div className="infra-list-rows" data-testid="infra-host-install-output">
          <h3 className="admin-panel__title">{t('infra:hostAdmin.install.command')}</h3>
          <CodeBlock
            value={config.data.install_command}
            language="text"
            foldLines={0}
            label={t('infra:hostAdmin.install.command')}
            data-testid="infra-host-install-command"
          />
          <h3 className="admin-panel__title">
            {t('infra:hostAdmin.install.config', { file: config.data.file_name })}
          </h3>
          <CodeBlock
            value={config.data.config}
            language="config"
            foldLines={0}
            label={t('infra:hostAdmin.install.config', { file: config.data.file_name })}
            data-testid="infra-host-install-config"
          />
          <p className="admin-muted">
            {t('infra:hostAdmin.install.version', { version: config.data.collector_version })}
          </p>
        </div>
      )}
    </div>
  );
}
