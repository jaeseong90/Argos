// SPDX-License-Identifier: Apache-2.0
//
// The install guide of the host agent beyond local mode (docs/27 §3.3.11, §3.3.13, ADR-0011
// C-342 (5), C-345 (1)): with remote settings (`--api-url`) the host takes its collection options
// from its profile, so the command holds only the installation options, the Argos address and the
// local policy (`--allow-log-root`, `--allow-log-pattern`, `--deny-remote`); the configuration
// shown is the chosen profile's. Both modes take `--telemetry-port` (the port of the agent's own
// metrics on 127.0.0.1, when 8888 is taken: sent as `telemetry_port`, so the server's command
// carries it and its configuration uses it), the firewall note (hosts reach the collector port and,
// with remote settings, the Argos API port), the upgrade one-liner and the supported systems with
// what Amazon Linux 2 cannot do. The token is never in a command: the host reads its own file.
import { useMemo, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';

import {
  HOST_DENY_FEATURES,
  HOST_POLICY_VALUES_MAX,
  isApiUrl,
  isLogPattern,
  isLogRoot,
  telemetryPortOf,
  useHostAgentRemoteConfig,
  type HostAgentRemoteChoices,
  type HostDenyFeature,
} from '../../../api/admin/hostAgents';
import { errorInfo, isApiError } from '../../../api/errors';
import { CodeBlock } from '../../../components/CodeBlock';
import { ErrorState } from '../../../components/ErrorState';
import { LoadingState } from '../../../components/LoadingState';
import { Notice } from '../../../components/Notice';
import { Select } from '../../../components/Select';

import { useProfileChoices } from './HostAgentProfiles';
import { useSettled } from './useSettled';

/** Example values shown in empty fields (syntax, not translated). */
const SERVER_EXAMPLE = 'argos.example.internal:9100';
const API_URL_EXAMPLE = 'https://argos.example.internal';
const CA_FILE_EXAMPLE = '/etc/argos/ca.pem';
const LOG_ROOT_EXAMPLE = '/var/app/logs';
const LOG_PATTERN_EXAMPLE = '*.json';
const TELEMETRY_EXAMPLE = '8888';
/** The package placeholder of the generated commands. */
const PACKAGE_PLACEHOLDER = '<otelcol-contrib rpm>';

/** The non-empty trimmed lines of a text field. */
function lines(text: string): string[] {
  return text
    .split('\n')
    .map((v) => v.trim())
    .filter((v) => v !== '');
}

/** Whether the `--telemetry-port` field holds a port the server takes (empty: the default). */
export function telemetryPortValid(text: string): boolean {
  const port = telemetryPortOf(text);
  return port === null || !Number.isNaN(port);
}

/**
 * The `--telemetry-port` field of both install modes; `refused`: the server named the field in a
 * 400 (a rule the browser does not check).
 */
export function TelemetryPortField({
  value,
  onChange,
  refused = false,
}: {
  readonly value: string;
  readonly onChange: (value: string) => void;
  readonly refused?: boolean;
}) {
  const { t } = useTranslation(['infra']);
  return (
    <label className="admin-field">
      <span className="admin-field__label">{t('infra:hostAdmin.install.telemetryPort')}</span>
      <input
        className="admin-input admin-input--mono"
        inputMode="numeric"
        value={value}
        placeholder={TELEMETRY_EXAMPLE}
        onChange={(e) => {
          onChange(e.target.value.replace(/[^0-9]/g, '').slice(0, 5));
        }}
        data-testid="infra-host-install-telemetry"
      />
      {!telemetryPortValid(value) || refused ? (
        <span className="admin-error" role="alert" data-testid="infra-host-install-telemetry-error">
          {t('infra:hostAdmin.install.telemetryPortError')}
        </span>
      ) : (
        <span className="admin-field__help">{t('infra:hostAdmin.install.telemetryPortHelp')}</span>
      )}
    </label>
  );
}

/** Firewall, upgrade and supported systems: the same in both modes. */
export function InstallExtras({ remote }: { readonly remote: boolean }) {
  const { t } = useTranslation(['infra']);
  return (
    <div className="infra-list-rows" data-testid="infra-host-install-extras">
      <Notice
        tone="info"
        title={t('infra:hostAdmin.install.firewallTitle')}
        data-testid="infra-host-install-firewall"
      >
        <ul className="integrations-steps">
          <li>{t('infra:hostAdmin.install.firewallCollector')}</li>
          {remote ? (
            <li data-testid="infra-host-install-firewall-api">
              {t('infra:hostAdmin.install.firewallApi')}
            </li>
          ) : null}
          <li>{t('infra:hostAdmin.install.firewallLocal')}</li>
        </ul>
      </Notice>
      <h3 className="admin-panel__title">{t('infra:hostAdmin.install.upgradeTitle')}</h3>
      <p className="admin-muted">{t('infra:hostAdmin.install.upgradeHelp')}</p>
      <CodeBlock
        value={`sudo sh install.sh --upgrade --package ${PACKAGE_PLACEHOLDER}`}
        language="text"
        foldLines={0}
        label={t('infra:hostAdmin.install.upgradeTitle')}
        data-testid="infra-host-install-upgrade"
      />
      <h3 className="admin-panel__title">{t('infra:hostAdmin.install.osTitle')}</h3>
      <table className="integrations-os" data-testid="infra-host-install-os">
        <thead>
          <tr>
            <th scope="col">{t('infra:hostAdmin.install.osSystem')}</th>
            <th scope="col">{t('infra:hostAdmin.install.osPackage')}</th>
            <th scope="col">{t('infra:hostAdmin.install.osNotes')}</th>
          </tr>
        </thead>
        <tbody>
          <tr>
            <td>{t('infra:hostAdmin.install.os.rhel')}</td>
            <td>{t('infra:hostAdmin.install.os.rpmOrTar')}</td>
            <td />
          </tr>
          <tr>
            <td>{t('infra:hostAdmin.install.os.al2023')}</td>
            <td>{t('infra:hostAdmin.install.os.rpm')}</td>
            <td />
          </tr>
          <tr>
            <td>{t('infra:hostAdmin.install.os.debian')}</td>
            <td>{t('infra:hostAdmin.install.os.tar')}</td>
            <td>{t('infra:hostAdmin.install.os.debianNote')}</td>
          </tr>
          <tr data-testid="infra-host-install-os-al2">
            <td>{t('infra:hostAdmin.install.os.al2')}</td>
            <td>{t('infra:hostAdmin.install.os.rpm')}</td>
            <td>{t('infra:hostAdmin.install.os.al2Note')}</td>
          </tr>
        </tbody>
      </table>
      <p className="admin-muted">{t('infra:hostAdmin.install.osArch')}</p>
    </div>
  );
}

/** Problems of the remote choices the browser can see (field → i18n key). */
export function remoteProblems(
  choices: Pick<
    HostAgentRemoteChoices,
    'apiUrl' | 'plaintext' | 'allowLogRoots' | 'allowLogPatterns' | 'telemetryPort'
  >,
): {
  readonly apiUrl: string | null;
  readonly logRoot: string | null;
  readonly logPattern: string | null;
  readonly telemetryPort: string | null;
} {
  const url = choices.apiUrl.trim();
  const roots = choices.allowLogRoots.map((v) => v.trim()).filter((v) => v !== '');
  const patterns = choices.allowLogPatterns.map((v) => v.trim()).filter((v) => v !== '');
  return {
    apiUrl:
      url === ''
        ? 'infra:hostAdmin.install.apiUrlRequired'
        : isApiUrl(url, choices.plaintext)
          ? null
          : 'infra:hostAdmin.install.apiUrlError',
    logRoot:
      roots.length > HOST_POLICY_VALUES_MAX || roots.some((v) => !isLogRoot(v))
        ? 'infra:hostAdmin.install.logRootError'
        : null,
    logPattern:
      patterns.length > HOST_POLICY_VALUES_MAX || patterns.some((v) => !isLogPattern(v))
        ? 'infra:hostAdmin.install.logPatternError'
        : null,
    telemetryPort: telemetryPortValid(choices.telemetryPort)
      ? null
      : 'infra:hostAdmin.install.telemetryPortError',
  };
}

/** Server fields of a refused remote request → the form field that shows it. */
const REMOTE_FIELDS: Readonly<
  Record<string, 'apiUrl' | 'logRoot' | 'logPattern' | 'deny' | 'profile' | 'server' | 'telemetry'>
> = {
  api_url: 'apiUrl',
  allow_log_root: 'logRoot',
  allow_log_pattern: 'logPattern',
  deny_remote: 'deny',
  profile_id: 'profile',
  server: 'server',
  telemetry_port: 'telemetry',
};

/** The remote settings installation: installation options, Argos address and local policy. */
export function RemoteInstall({
  telemetry,
  onTelemetry,
}: {
  readonly telemetry: string;
  readonly onTelemetry: (value: string) => void;
}) {
  const { t } = useTranslation(['infra']);
  const profiles = useProfileChoices();
  const [server, setServer] = useState('');
  const [apiUrl, setApiUrl] = useState('');
  const [profileId, setProfileId] = useState('');
  const [caFile, setCaFile] = useState('');
  const [serverName, setServerName] = useState('');
  const [ec2, setEc2] = useState(false);
  const [plaintext, setPlaintext] = useState(false);
  const [roots, setRoots] = useState('');
  const [patterns, setPatterns] = useState('');
  const [deny, setDeny] = useState<readonly HostDenyFeature[]>([]);
  const choices = useMemo(
    (): HostAgentRemoteChoices => ({
      server,
      caFile,
      serverName,
      plaintext,
      ec2,
      apiUrl,
      profileId: profileId === '' ? null : profileId,
      allowLogRoots: lines(roots),
      allowLogPatterns: lines(patterns),
      deny,
      telemetryPort: telemetry,
    }),
    [
      server,
      caFile,
      serverName,
      plaintext,
      ec2,
      apiUrl,
      profileId,
      roots,
      patterns,
      deny,
      telemetry,
    ],
  );
  const problems = remoteProblems(choices);
  const settled = useSettled(choices, 400);
  const settledProblems = remoteProblems(settled);
  const valid = Object.values(problems).every((p) => p === null);
  const settledValid = Object.values(settledProblems).every((p) => p === null);
  const config = useHostAgentRemoteConfig(settled, valid && settledValid);
  const serverField =
    config.isError && isApiError(config.error)
      ? (config.error.details
          .map((d) => (d.field === null ? undefined : REMOTE_FIELDS[d.field]))
          .find((field) => field !== undefined) ?? null)
      : null;
  const fieldError = (
    field: 'apiUrl' | 'logRoot' | 'logPattern' | 'deny' | 'profile' | 'server',
    local: string | null,
    help: ReactNode,
  ): ReactNode => {
    if (local !== null) {
      return (
        <span
          className="admin-error"
          role="alert"
          data-testid={`infra-host-install-remote-${field}-error`}
        >
          {t(local as never, { max: HOST_POLICY_VALUES_MAX })}
        </span>
      );
    }
    if (serverField === field) {
      return (
        <span
          className="admin-error"
          role="alert"
          data-testid={`infra-host-install-remote-${field}-error`}
        >
          {field === 'server'
            ? t('infra:hostAdmin.install.serverRequired')
            : t('infra:hostAdmin.install.remoteServerError')}
        </span>
      );
    }
    return help === null ? null : <span className="admin-field__help">{help}</span>;
  };
  return (
    <div className="infra-list-rows" data-testid="infra-host-install-remote">
      <ol className="integrations-steps">
        <li>{t('infra:hostAdmin.install.remoteStep1')}</li>
        <li>{t('infra:hostAdmin.install.step2')}</li>
        <li>{t('infra:hostAdmin.install.remoteStep3')}</li>
        <li>{t('infra:hostAdmin.install.remoteStep4')}</li>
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
            data-testid="infra-host-install-remote-server"
          />
          {fieldError('server', null, t('infra:hostAdmin.install.serverHelp'))}
        </label>
        <label className="admin-field">
          <span className="admin-field__label">{t('infra:hostAdmin.install.apiUrl')}</span>
          <input
            className="admin-input admin-input--mono"
            value={apiUrl}
            placeholder={API_URL_EXAMPLE}
            onChange={(e) => {
              setApiUrl(e.target.value);
            }}
            data-testid="infra-host-install-api-url"
          />
          {fieldError(
            'apiUrl',
            apiUrl.trim() === '' ? null : problems.apiUrl,
            t('infra:hostAdmin.install.apiUrlHelp'),
          )}
        </label>
        <div className="admin-field">
          <span className="admin-field__label">{t('infra:hostAdmin.install.profile')}</span>
          <Select<string>
            ariaLabel={t('infra:hostAdmin.install.profile')}
            value={profileId}
            options={profiles.options}
            onChange={setProfileId}
            searchable
            width="block"
            data-testid="infra-host-install-profile"
          />
          {fieldError('profile', null, t('infra:hostAdmin.install.profileHelp'))}
        </div>
        <label className="admin-field--inline">
          <input
            type="checkbox"
            checked={ec2}
            onChange={(e) => {
              setEc2(e.target.checked);
            }}
            data-testid="infra-host-install-remote-ec2"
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
            data-testid="infra-host-install-remote-plaintext"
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
                data-testid="infra-host-install-remote-ca"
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
                data-testid="infra-host-install-remote-server-name"
              />
            </label>
          </>
        )}
      </div>
      <h3 className="admin-panel__title">{t('infra:hostAdmin.install.policyTitle')}</h3>
      <p className="admin-muted">{t('infra:hostAdmin.install.policyHelp')}</p>
      <div className="admin-form-grid">
        <label className="admin-field">
          <span className="admin-field__label">{t('infra:hostAdmin.install.logRoots')}</span>
          <textarea
            className="admin-input admin-input--mono"
            rows={2}
            value={roots}
            placeholder={LOG_ROOT_EXAMPLE}
            onChange={(e) => {
              setRoots(e.target.value);
            }}
            data-testid="infra-host-install-log-roots"
          />
          {fieldError('logRoot', problems.logRoot, t('infra:hostAdmin.install.logRootsHelp'))}
        </label>
        <label className="admin-field">
          <span className="admin-field__label">{t('infra:hostAdmin.install.logPatterns')}</span>
          <textarea
            className="admin-input admin-input--mono"
            rows={2}
            value={patterns}
            placeholder={LOG_PATTERN_EXAMPLE}
            onChange={(e) => {
              setPatterns(e.target.value);
            }}
            data-testid="infra-host-install-log-patterns"
          />
          {fieldError(
            'logPattern',
            problems.logPattern,
            t('infra:hostAdmin.install.logPatternsHelp'),
          )}
        </label>
        <div
          className="admin-field"
          role="group"
          aria-label={t('infra:hostAdmin.install.deny')}
          data-testid="infra-host-install-deny"
        >
          <span className="admin-field__label">{t('infra:hostAdmin.install.deny')}</span>
          {HOST_DENY_FEATURES.map((feature) => (
            <label key={feature} className="admin-field--inline">
              <input
                type="checkbox"
                checked={deny.includes(feature)}
                onChange={(e) => {
                  const on = e.target.checked;
                  setDeny((prev) =>
                    on
                      ? HOST_DENY_FEATURES.filter((f) => f === feature || prev.includes(f))
                      : prev.filter((f) => f !== feature),
                  );
                }}
                data-testid={`infra-host-install-deny-${feature}`}
              />
              {t(`infra:hostAdmin.install.denyFeature.${feature}`)}
            </label>
          ))}
          {fieldError('deny', null, t('infra:hostAdmin.install.denyHelp'))}
        </div>
        <TelemetryPortField
          value={telemetry}
          onChange={onTelemetry}
          refused={serverField === 'telemetry'}
        />
      </div>
      {plaintext ? (
        <Notice tone="warn" data-testid="infra-host-install-remote-plaintext-warning">
          {t('infra:hostAdmin.install.plaintextWarning')}
        </Notice>
      ) : null}
      {!valid ? (
        apiUrl.trim() === '' ? (
          <p className="admin-muted" data-testid="infra-host-install-api-url-required">
            {t('infra:hostAdmin.install.apiUrlRequired')}
          </p>
        ) : null
      ) : config.isPending ? (
        <LoadingState variant="block" />
      ) : config.isError ? (
        serverField !== null ? null : (
          <ErrorState
            error={errorInfo(config.error)}
            data-testid="infra-host-install-remote-error"
          />
        )
      ) : (
        <div className="infra-list-rows" data-testid="infra-host-install-remote-output">
          <h3 className="admin-panel__title">{t('infra:hostAdmin.install.command')}</h3>
          <CodeBlock
            value={config.data.install_command}
            language="text"
            foldLines={0}
            label={t('infra:hostAdmin.install.command')}
            data-testid="infra-host-install-remote-command"
          />
          <h3 className="admin-panel__title">
            {t('infra:hostAdmin.install.remoteConfig', { file: config.data.file_name })}
          </h3>
          <CodeBlock
            value={config.data.config}
            language="config"
            label={t('infra:hostAdmin.install.remoteConfig', { file: config.data.file_name })}
            data-testid="infra-host-install-remote-config"
          />
          <p className="admin-muted">
            {t('infra:hostAdmin.install.version', { version: config.data.collector_version })}
          </p>
        </div>
      )}
    </div>
  );
}
