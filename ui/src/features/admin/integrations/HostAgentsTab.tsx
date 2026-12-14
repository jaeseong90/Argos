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
import { useQueryClient } from '@tanstack/react-query';
import { useCallback, useEffect, useMemo, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import {
  HOST_NGINX_MAX,
  HOST_PROCESS_NAME_PATTERN,
  HOST_PROCESSES_MAX,
  HOST_TOKEN_DAYS_MAX,
  hostAgentKeys,
  isNginxStatusUrl,
  issueHostToken,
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
import { useClock } from '../../../state/useTimeRange';
import { hostPath } from '../../infra/paths';
import { RelativeTimeCell } from '../common/cells';
import { ConfirmDialog } from '../common/ConfirmDialog';

import { Drawer, StatusPill } from './parts';

/** Example values shown in empty fields (syntax, not translated). */
const SERVER_EXAMPLE = 'argos.example.internal:9100';
const NGINX_EXAMPLE = 'http://127.0.0.1:8080/nginx_status';
const CA_FILE_EXAMPLE = '/etc/argos/ca.pem';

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
      <TokensCard />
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
  const now = useClock();
  const [issuing, setIssuing] = useState(false);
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
        id: 'expires',
        header: t('infra:hostAdmin.token.expires'),
        value: (row) => row.expires_at,
        width: 130,
        timeZone: false,
        render: (row) =>
          row.expires_at === null ? (
            <span className="admin-muted">{t('infra:hostAdmin.token.never')}</span>
          ) : (
            <RelativeTimeCell iso={row.expires_at} now={now} />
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
    [t, now],
  );
  return (
    <Card
      compact
      flush
      title={t('infra:hostAdmin.token.title')}
      description={t('infra:hostAdmin.token.description')}
      data-testid="infra-host-tokens"
      actions={
        <button
          type="button"
          className="control-button control-button--primary"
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
  const [name, setName] = useState('');
  const [days, setDays] = useState('365');
  const [shown, setShown] = useState(false);
  const [pending, setPending] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const nameProblem = name.trim() === '' || name.trim().length > 64;
  const daysNumber = days === '' ? null : Number(days);
  const daysProblem =
    daysNumber !== null &&
    (!Number.isInteger(daysNumber) || daysNumber < 1 || daysNumber > HOST_TOKEN_DAYS_MAX);
  const submit = async (): Promise<void> => {
    setShown(true);
    setError(null);
    if (nameProblem || daysProblem) return;
    setPending(true);
    try {
      onIssued(await issueHostToken(name.trim(), daysNumber));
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
            value={days}
            onChange={(e) => {
              setDays(e.target.value.replace(/[^0-9]/g, '').slice(0, 4));
            }}
            data-testid="infra-host-token-days"
          />
          {shown && daysProblem ? (
            <span className="admin-error" role="alert">
              {t('infra:hostAdmin.token.daysError', { max: HOST_TOKEN_DAYS_MAX })}
            </span>
          ) : (
            <span className="admin-field__help">{t('infra:hostAdmin.token.daysHelp')}</span>
          )}
        </label>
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
  const now = useClock();
  const [pendingId, setPendingId] = useState<string | null>(null);
  const [retiring, setRetiring] = useState<HostAgent | null>(null);
  const [error, setError] = useState<unknown>(null);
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
        width: 120,
        render: (row) => <SafeText value={row.agent_version} mono />,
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
    [t, now, pendingId, change],
  );
  return (
    <Card
      compact
      flush
      title={t('infra:hostAdmin.agent.title')}
      description={t('infra:hostAdmin.agent.description')}
      data-testid="infra-host-agents"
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
      {error === null || retiring !== null ? null : <ErrorState error={errorInfo(error)} />}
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
    </Card>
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

/** The non-empty trimmed lines of a text field. */
function lines(text: string): string[] {
  return text
    .split('\n')
    .map((v) => v.trim())
    .filter((v) => v !== '');
}

/** `value`, once it has stayed the same for `ms`. */
function useSettled<T>(value: T, ms: number): T {
  const [settled, setSettled] = useState(value);
  useEffect(() => {
    const timer = setTimeout(() => {
      setSettled(value);
    }, ms);
    return () => {
      clearTimeout(timer);
    };
  }, [value, ms]);
  return settled;
}

function InstallCard() {
  const { t } = useTranslation(['infra']);
  const [server, setServer] = useState('');
  const [env, setEnv] = useState('');
  const [processes, setProcesses] = useState('java');
  const [nginx, setNginx] = useState('');
  const [caFile, setCaFile] = useState('');
  const [serverName, setServerName] = useState('');
  const [ec2, setEc2] = useState(false);
  const [plaintext, setPlaintext] = useState(false);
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
    }),
    [server, env, processes, nginx, caFile, serverName, ec2, plaintext],
  );
  const debounced = useSettled(choices, 400);
  const valid = problems.process === null && problems.nginx === null;
  const config = useHostAgentConfig(debounced, valid);
  const serverRequired =
    config.isError &&
    isApiError(config.error) &&
    config.error.details.some((d) => d.field === 'server');
  return (
    <Card
      compact
      title={t('infra:hostAdmin.install.title')}
      description={t('infra:hostAdmin.install.description')}
      data-testid="infra-host-install"
    >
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
      </div>
      {plaintext ? (
        <Notice tone="warn" data-testid="infra-host-install-plaintext-warning">
          {t('infra:hostAdmin.install.plaintextWarning')}
        </Notice>
      ) : null}
      {!valid ? null : config.isPending ? (
        <LoadingState variant="block" />
      ) : config.isError ? (
        serverRequired ? null : (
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
    </Card>
  );
}
