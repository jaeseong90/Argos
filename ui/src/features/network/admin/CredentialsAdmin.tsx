// SPDX-License-Identifier: Apache-2.0
//
// Administration › Network devices › Credentials (docs/24 §3.1–§3.3, §12.7): SNMP v2c communities
// and v3 users with their scope (the address ranges the credential may be sent to: never outside
// them), use (polling, traps), priority and the devices that pin them. The form takes the 12 v3
// protocols (6 authentication, 6 privacy, or none = authNoPriv) and warns about MD5, SHA-1, DES,
// authNoPriv and v2c's clear-text community before saving.
//
// Secrets are write-only (SEC-121): no answer carries them; what is typed lives in the drawer's
// component state only (password inputs, no autofill) and is gone with it: closing or saving the
// drawer leaves no secret in the DOM, browser storage or the URL. On a change, an empty secret
// keeps the stored one (the server asks for it again when the scope gets wider).
import { useMutation, useQueryClient } from '@tanstack/react-query';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';

import { errorInfo } from '../../../api/errors';
import {
  createNetworkCredential,
  deleteNetworkCredential,
  listNetworkCredentials,
  networkKeys,
  updateNetworkCredential,
  useNetworkAdminRead,
  type NetworkCredential,
  type NetworkCredentialRequest,
} from '../../../api/network';
import { Card } from '../../../components/Card';
import { DataTable, type DataTableColumn } from '../../../components/DataTable';
import { ErrorState } from '../../../components/ErrorState';
import { LoadingState } from '../../../components/LoadingState';
import { Notice } from '../../../components/Notice';
import { Segmented } from '../../../components/Segmented';
import { Select } from '../../../components/Select';
import { MISSING_DASH } from '../../../utils/missing';
import { ConfirmDialog } from '../../admin/common/ConfirmDialog';
import {
  AUTH_PROTOCOLS,
  cidrSize,
  credentialWarnings,
  PRIV_PROTOCOLS,
  splitList,
  type AuthProtocol,
  type PrivProtocol,
} from '../model';

import { Drawer, FormField } from './parts';

/** The version and security level in SNMP terms (protocol names are not translated). */
export function securityText(row: Pick<NetworkCredential, 'version' | 'security_level'>): string {
  if (row.version === 'v2c') return 'v2c';
  return row.security_level === 'auth_priv' ? 'v3 · authPriv' : 'v3 · authNoPriv';
}

/** The shortest v3 passphrase (RFC 3414 §11.2). */
export const MIN_PASSPHRASE = 8;

const WARNING_KEYS = {
  v2c_plaintext: 'network:credentials.warning.v2c_plaintext',
  weak_auth: 'network:credentials.warning.weak_auth',
  weak_privacy: 'network:credentials.warning.weak_privacy',
  v3_no_privacy: 'network:credentials.warning.v3_no_privacy',
} as const;

function warningKey(code: string): (typeof WARNING_KEYS)[keyof typeof WARNING_KEYS] | null {
  return code in WARNING_KEYS ? WARNING_KEYS[code as keyof typeof WARNING_KEYS] : null;
}

export function CredentialsAdmin() {
  const { t } = useTranslation(['common', 'admin', 'network']);
  const client = useQueryClient();
  const credentials = useNetworkAdminRead<NetworkCredential[]>('credentials', '', (signal) =>
    listNetworkCredentials(signal),
  );
  const [editing, setEditing] = useState<NetworkCredential | 'new' | null>(null);
  const [deleting, setDeleting] = useState<NetworkCredential | null>(null);
  const remove = useMutation({
    mutationFn: (id: string) => deleteNetworkCredential(id),
    onSuccess: () => {
      setDeleting(null);
      void client.invalidateQueries({ queryKey: networkKeys.all() });
    },
  });
  const columns: DataTableColumn<NetworkCredential>[] = [
    {
      id: 'name',
      header: t('network:credentials.col.name'),
      value: (row) => row.name,
      sortable: true,
      grow: 1,
      minWidth: 140,
    },
    {
      id: 'version',
      header: t('network:credentials.col.version'),
      value: (row) => row.version,
      width: 160,
      render: (row) => <span>{securityText(row)}</span>,
    },
    {
      id: 'protocols',
      header: t('network:credentials.col.protocols'),
      value: (row) => `${row.auth_protocol ?? ''} ${row.priv_protocol ?? ''}`,
      width: 180,
      render: (row) =>
        row.version === 'v2c' ? (
          <span className="ndm-muted">{MISSING_DASH}</span>
        ) : (
          <span className="ndm-mono">
            {row.auth_protocol ?? MISSING_DASH} /{' '}
            {row.priv_protocol ?? t('network:credentials.noPrivacy')}
          </span>
        ),
    },
    {
      id: 'user',
      header: t('network:credentials.col.user'),
      value: (row) => row.user,
      width: 120,
      defaultHidden: true,
    },
    {
      id: 'scope',
      header: t('network:credentials.col.scope'),
      value: (row) => row.scope.join(' '),
      grow: 1,
      minWidth: 160,
      render: (row) => (
        <span className="ndm-cell-stack ndm-mono">
          {row.scope.slice(0, 3).map((range) => (
            <span key={range}>{range}</span>
          ))}
          {row.scope.length > 3 && (
            <span className="ndm-muted">
              {t('network:profiles.more', { count: row.scope.length - 3 })}
            </span>
          )}
        </span>
      ),
    },
    {
      id: 'usage',
      header: t('network:credentials.col.usage'),
      value: (row) => row.usage.join(', '),
      width: 120,
      render: (row) => (
        <span>
          {row.usage
            .map((u) =>
              u === 'trap'
                ? t('network:credentials.usage.trap')
                : t('network:credentials.usage.poll'),
            )
            .join(', ')}
        </span>
      ),
    },
    {
      id: 'priority',
      header: t('network:credentials.col.priority'),
      value: (row) => row.priority,
      sortable: true,
      width: 80,
      align: 'end',
    },
    {
      id: 'devices',
      header: t('network:credentials.col.devices'),
      value: (row) => row.devices,
      kind: 'count',
      width: 80,
      align: 'end',
    },
    {
      id: 'warnings',
      header: t('network:credentials.col.warnings'),
      value: (row) => row.warnings.join(' '),
      width: 200,
      render: (row) => (
        <span className="ndm-teams">
          {row.warnings.map((code) => {
            const key = warningKey(code);
            return (
              <span
                key={code}
                className="pill pill--warn"
                data-warning={code}
                data-testid="ndm-credential-warning"
              >
                {key === null ? code : t(`${key}.short`)}
              </span>
            );
          })}
        </span>
      ),
    },
    {
      id: 'actions',
      header: t('network:admin.devices.col.actions'),
      value: () => null,
      width: 152,
      hideable: false,
      render: (row) => (
        <span className="admin-actions">
          <button
            type="button"
            className="control-button control-button--dense"
            onClick={() => {
              setEditing(row);
            }}
            data-testid="ndm-credential-edit"
          >
            {t('network:common.edit')}
          </button>
          <button
            type="button"
            className="control-button control-button--dense control-button--danger"
            onClick={() => {
              remove.reset();
              setDeleting(row);
            }}
            data-testid="ndm-credential-delete"
          >
            {t('network:common.delete')}
          </button>
        </span>
      ),
    },
  ];
  return (
    <>
      <Card
        title={t('network:credentials.title')}
        description={t('network:credentials.hint')}
        flush={credentials.data !== undefined}
        actions={
          <button
            type="button"
            className="control-button control-button--primary"
            onClick={() => {
              setEditing('new');
            }}
            data-testid="ndm-credential-add"
          >
            {t('network:credentials.add')}
          </button>
        }
        data-testid="ndm-admin-credentials"
      >
        {credentials.data === undefined ? (
          credentials.isPending ? (
            <LoadingState variant="table" slowHint="wait" />
          ) : (
            <ErrorState
              error={errorInfo(credentials.error)}
              onRetry={() => {
                void credentials.refetch();
              }}
            />
          )
        ) : (
          <DataTable
            tableId="network-admin-credentials"
            caption={t('network:credentials.title')}
            columns={columns}
            rows={credentials.data.data}
            rowKey={(row) => row.id}
            rowAttributes={(row) => ({ 'data-credential-id': row.id })}
            empty={{
              title: t('network:credentials.none'),
              description: t('network:credentials.noneHint'),
            }}
          />
        )}
      </Card>
      {editing !== null && (
        <CredentialDrawer
          credential={editing === 'new' ? null : editing}
          onClose={() => {
            setEditing(null);
          }}
        />
      )}
      <ConfirmDialog
        open={deleting !== null}
        title={t('network:credentials.deleteTitle')}
        impact={
          deleting === null ? null : (
            <>
              <strong>{deleting.name}</strong>
              <span className="ndm-confirm-line">
                {deleting.devices > 0
                  ? t('network:credentials.deleteInUse', { count: deleting.devices })
                  : t('network:credentials.deleteImpact')}
              </span>
            </>
          )
        }
        okLabel={t('network:common.delete')}
        pending={remove.isPending}
        error={remove.error}
        onOk={() => {
          if (deleting !== null) {
            remove.mutate(deleting.id);
          }
        }}
        onCancel={() => {
          setDeleting(null);
        }}
      />
    </>
  );
}

interface Secrets {
  readonly community: string;
  readonly authPassphrase: string;
  readonly privPassphrase: string;
}

const NO_SECRETS: Secrets = { community: '', authPassphrase: '', privPassphrase: '' };

/** Problems of the credential form (codes), before sending. */
export function credentialFormErrors(input: {
  readonly creating: boolean;
  readonly name: string;
  readonly version: 'v2c' | 'v3';
  readonly user: string;
  readonly priv: PrivProtocol | 'none';
  readonly scope: string;
  readonly usagePoll: boolean;
  readonly usageTrap: boolean;
  readonly priority: string;
  readonly secrets: Secrets;
  readonly hadAuth: boolean;
  readonly hadPriv: boolean;
  readonly hadCommunity: boolean;
}): Partial<
  Record<
    'name' | 'user' | 'community' | 'auth' | 'priv' | 'scope' | 'usage' | 'priority',
    'required' | 'short' | 'cidr'
  >
> {
  const errors: Partial<
    Record<
      'name' | 'user' | 'community' | 'auth' | 'priv' | 'scope' | 'usage' | 'priority',
      'required' | 'short' | 'cidr'
    >
  > = {};
  if (input.name.trim() === '') errors.name = 'required';
  const ranges = splitList(input.scope);
  if (ranges.length === 0) errors.scope = 'required';
  else if (ranges.some((r) => cidrSize(r) === null && !r.includes(':'))) errors.scope = 'cidr';
  if (!input.usagePoll && !input.usageTrap) errors.usage = 'required';
  if (!/^\d{1,4}$/.test(input.priority.trim())) errors.priority = 'required';
  if (input.version === 'v2c') {
    if (input.secrets.community === '' && (input.creating || !input.hadCommunity))
      errors.community = 'required';
    return errors;
  }
  if (input.user.trim() === '') errors.user = 'required';
  const auth = input.secrets.authPassphrase;
  if (auth === '' && (input.creating || !input.hadAuth)) errors.auth = 'required';
  else if (auth !== '' && auth.length < MIN_PASSPHRASE) errors.auth = 'short';
  if (input.priv !== 'none') {
    const priv = input.secrets.privPassphrase;
    if (priv === '' && (input.creating || !input.hadPriv)) errors.priv = 'required';
    else if (priv !== '' && priv.length < MIN_PASSPHRASE) errors.priv = 'short';
  }
  return errors;
}

const CREDENTIAL_ERROR_KEYS = {
  required: 'network:admin.form.error.required',
  short: 'network:credentials.error.short',
  cidr: 'network:credentials.error.cidr',
} as const;

function CredentialDrawer({
  credential,
  onClose,
}: {
  readonly credential: NetworkCredential | null;
  readonly onClose: () => void;
}) {
  const { t } = useTranslation(['common', 'admin', 'network']);
  const client = useQueryClient();
  const creating = credential === null;
  const [name, setName] = useState(credential?.name ?? '');
  const [version, setVersion] = useState<'v2c' | 'v3'>(credential?.version ?? 'v3');
  const [user, setUser] = useState(credential?.user ?? '');
  const [auth, setAuth] = useState<AuthProtocol>(
    (AUTH_PROTOCOLS as readonly string[]).includes(credential?.auth_protocol ?? '')
      ? (credential?.auth_protocol as AuthProtocol)
      : 'sha256',
  );
  const [priv, setPriv] = useState<PrivProtocol>(
    credential === null
      ? 'aes128'
      : credential.priv_protocol === null
        ? 'none'
        : (PRIV_PROTOCOLS as readonly string[]).includes(credential.priv_protocol)
          ? (credential.priv_protocol as PrivProtocol)
          : 'aes128',
  );
  const [context, setContext] = useState(credential?.context_name ?? '');
  const [scope, setScope] = useState((credential?.scope ?? []).join('\n'));
  const [usagePoll, setUsagePoll] = useState(credential?.usage.includes('poll') ?? true);
  const [usageTrap, setUsageTrap] = useState(credential?.usage.includes('trap') ?? false);
  const [priority, setPriority] = useState(String(credential?.priority ?? 100));
  // Secrets: component state only, never echoed by the server, dropped on close.
  const [secrets, setSecrets] = useState<Secrets>(NO_SECRETS);
  const [touched, setTouched] = useState(false);
  const close = (): void => {
    setSecrets(NO_SECRETS);
    onClose();
  };
  const warnings = credentialWarnings({ version, auth, priv });
  const errors = credentialFormErrors({
    creating,
    name,
    version,
    user,
    priv,
    scope,
    usagePoll,
    usageTrap,
    priority,
    secrets,
    hadAuth: credential?.auth_passphrase_set ?? false,
    hadPriv: credential?.priv_passphrase_set ?? false,
    hadCommunity: credential?.community_set ?? false,
  });
  const valid = Object.keys(errors).length === 0;
  const show = (field: keyof typeof errors): string | null => {
    const code = errors[field];
    return touched && code !== undefined ? t(CREDENTIAL_ERROR_KEYS[code]) : null;
  };
  const save = useMutation({
    mutationFn: () => {
      const usage = [...(usagePoll ? ['poll'] : []), ...(usageTrap ? ['trap'] : [])];
      const body: NetworkCredentialRequest = {
        name: name.trim(),
        version,
        scope: splitList(scope),
        usage,
        priority: Number(priority),
        ...(version === 'v2c'
          ? secrets.community === ''
            ? {}
            : { community: secrets.community }
          : {
              user: user.trim(),
              auth_protocol: auth,
              ...(secrets.authPassphrase === '' ? {} : { auth_passphrase: secrets.authPassphrase }),
              ...(priv === 'none'
                ? {}
                : {
                    priv_protocol: priv,
                    ...(secrets.privPassphrase === ''
                      ? {}
                      : { priv_passphrase: secrets.privPassphrase }),
                  }),
              ...(context.trim() === '' ? {} : { context_name: context.trim() }),
            }),
      };
      return credential === null
        ? createNetworkCredential(body)
        : updateNetworkCredential(credential.id, body);
    },
    onSuccess: () => {
      void client.invalidateQueries({ queryKey: networkKeys.all() });
      close();
    },
  });
  const secretInput = (
    field: keyof Secrets,
    label: string,
    stored: boolean,
    error: string | null,
    testId: string,
  ) => (
    <FormField
      label={label}
      help={!creating && stored ? t('network:credentials.keepSecret') : undefined}
      error={error}
    >
      <input
        className="admin-input"
        type="password"
        autoComplete="new-password"
        spellCheck={false}
        maxLength={256}
        value={secrets[field]}
        placeholder={!creating && stored ? t('network:credentials.stored') : ''}
        onChange={(event) => {
          const value = event.target.value;
          setSecrets((current) => ({ ...current, [field]: value }));
        }}
        data-testid={testId}
      />
    </FormField>
  );
  const communityInput = secretInput(
    'community',
    t('network:credentials.community'),
    credential?.community_set ?? false,
    show('community'),
    'ndm-credential-form-community',
  );
  const authInput = secretInput(
    'authPassphrase',
    t('network:credentials.authPassphrase'),
    credential?.auth_passphrase_set ?? false,
    show('auth'),
    'ndm-credential-form-auth-pass',
  );
  const privInput = secretInput(
    'privPassphrase',
    t('network:credentials.privPassphrase'),
    credential?.priv_passphrase_set ?? false,
    show('priv'),
    'ndm-credential-form-priv-pass',
  );
  return (
    <Drawer
      title={creating ? t('network:credentials.addTitle') : t('network:credentials.editTitle')}
      onClose={close}
      data-testid="ndm-credential-form"
      footer={
        <>
          <button
            type="button"
            className="control-button"
            onClick={close}
            data-testid="ndm-credential-form-cancel"
          >
            {t('network:common.cancel')}
          </button>
          <button
            type="button"
            className="control-button control-button--primary"
            disabled={save.isPending}
            onClick={() => {
              setTouched(true);
              if (valid) {
                save.mutate();
              }
            }}
            data-testid="ndm-credential-form-save"
          >
            {save.isPending ? t('network:common.saving') : t('network:common.save')}
          </button>
        </>
      }
    >
      <form
        className="ndm-form"
        autoComplete="off"
        onSubmit={(event) => {
          event.preventDefault();
        }}
      >
        <div className="admin-form-grid">
          <FormField label={t('network:credentials.name')} error={show('name')}>
            <input
              className="admin-input"
              value={name}
              maxLength={64}
              onChange={(event) => {
                setName(event.target.value);
              }}
              data-testid="ndm-credential-form-name"
            />
          </FormField>
          <FormField label={t('network:credentials.version')}>
            <Segmented<'v2c' | 'v3'>
              ariaLabel={t('network:credentials.version')}
              value={version}
              options={[
                { value: 'v3', label: 'SNMPv3' },
                { value: 'v2c', label: 'SNMPv2c' },
              ]}
              onChange={setVersion}
              data-testid="ndm-credential-form-version"
            />
          </FormField>
        </div>
        {version === 'v2c' ? (
          communityInput
        ) : (
          <div className="admin-form-grid">
            <FormField label={t('network:credentials.user')} error={show('user')}>
              <input
                className="admin-input"
                value={user}
                maxLength={64}
                autoComplete="off"
                onChange={(event) => {
                  setUser(event.target.value);
                }}
                data-testid="ndm-credential-form-user"
              />
            </FormField>
            <FormField label={t('network:credentials.context')}>
              <input
                className="admin-input"
                value={context}
                maxLength={64}
                onChange={(event) => {
                  setContext(event.target.value);
                }}
              />
            </FormField>
            <FormField label={t('network:credentials.auth')}>
              <Select<AuthProtocol>
                ariaLabel={t('network:credentials.auth')}
                value={auth}
                options={AUTH_PROTOCOLS.map((value) => ({
                  value,
                  label:
                    value === 'md5' || value === 'sha1'
                      ? `${protocolLabel(value)} (${t('network:credentials.weak')})`
                      : protocolLabel(value),
                }))}
                width="block"
                onChange={setAuth}
                data-testid="ndm-credential-form-auth"
              />
            </FormField>
            {authInput}
            <FormField label={t('network:credentials.priv')}>
              <Select<PrivProtocol>
                ariaLabel={t('network:credentials.priv')}
                value={priv}
                options={PRIV_PROTOCOLS.map((value) => ({
                  value,
                  label:
                    value === 'none'
                      ? t('network:credentials.noPrivacy')
                      : value === 'des'
                        ? `${protocolLabel(value)} (${t('network:credentials.weak')})`
                        : protocolLabel(value),
                }))}
                width="block"
                onChange={setPriv}
                data-testid="ndm-credential-form-priv"
              />
            </FormField>
            {priv !== 'none' && privInput}
          </div>
        )}
        {warnings.length > 0 && (
          <Notice tone="warn" data-testid="ndm-credential-form-warnings">
            <ul className="ndm-steps">
              {warnings.map((code) => (
                <li key={code} data-warning={code}>
                  {t(`${WARNING_KEYS[code]}.long`)}
                </li>
              ))}
            </ul>
          </Notice>
        )}
        <FormField
          label={t('network:credentials.scope')}
          help={t('network:credentials.scopeHelp')}
          error={show('scope')}
        >
          <textarea
            className="admin-input ndm-csv"
            value={scope}
            maxLength={8192}
            spellCheck={false}
            onChange={(event) => {
              setScope(event.target.value);
            }}
            data-testid="ndm-credential-form-scope"
          />
        </FormField>
        <div className="admin-form-grid">
          <FormField label={t('network:credentials.col.usage')} error={show('usage')}>
            <span className="ndm-checks">
              <label className="admin-field--inline">
                <input
                  type="checkbox"
                  checked={usagePoll}
                  onChange={(event) => {
                    setUsagePoll(event.target.checked);
                  }}
                  data-testid="ndm-credential-form-usage-poll"
                />
                {t('network:credentials.usage.poll')}
              </label>
              <label className="admin-field--inline">
                <input
                  type="checkbox"
                  checked={usageTrap}
                  onChange={(event) => {
                    setUsageTrap(event.target.checked);
                  }}
                  data-testid="ndm-credential-form-usage-trap"
                />
                {t('network:credentials.usage.trap')}
              </label>
            </span>
          </FormField>
          <FormField
            label={t('network:credentials.col.priority')}
            help={t('network:credentials.priorityHelp')}
            error={show('priority')}
          >
            <input
              className="admin-input"
              inputMode="numeric"
              value={priority}
              maxLength={4}
              onChange={(event) => {
                setPriority(event.target.value);
              }}
            />
          </FormField>
        </div>
      </form>
      {save.isError && (
        <ErrorState error={errorInfo(save.error)} compact data-testid="ndm-credential-form-error" />
      )}
    </Drawer>
  );
}

/** A protocol's usual name ("SHA-256", "AES-256 (Cisco)"). */
export function protocolLabel(value: AuthProtocol | PrivProtocol): string {
  switch (value) {
    case 'md5':
      return 'MD5';
    case 'sha1':
      return 'SHA-1';
    case 'sha224':
      return 'SHA-224';
    case 'sha256':
      return 'SHA-256';
    case 'sha384':
      return 'SHA-384';
    case 'sha512':
      return 'SHA-512';
    case 'des':
      return 'DES';
    case 'aes128':
      return 'AES-128';
    case 'aes192-blumenthal':
      return 'AES-192 (Blumenthal)';
    case 'aes256-blumenthal':
      return 'AES-256 (Blumenthal)';
    case 'aes192-cisco':
      return 'AES-192 (Cisco)';
    case 'aes256-cisco':
      return 'AES-256 (Cisco)';
    case 'none':
      return 'none';
  }
}
