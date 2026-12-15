// SPDX-License-Identifier: Apache-2.0
//
// The fields of the channel types of JENNIFER P0 (docs/15 §9.9a, ADR-0011 C-315~C-318):
// Telegram (bot token re-entered and never shown, chat id, API address), SNMP trap (receiver,
// version, PDU, v2c community or v3 user and passphrases re-entered, base OID, this server's
// engine ID with a copy button, the MIB download, a v2c warning; MD5 and DES are not offered),
// and the templated webhook (method, format, up to 10 headers with a secret mark, the body template
// with variable insertion, a preview rendered by the server and shown as text only, a success
// literal, signing). Teams needs only the URL of the editor. Secrets live in this state only while
// the dialog is open; after a save the server returns masked values only (SEC-125).
import { useRef, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';

// The MIB is the repository's own file, bundled as text and offered as a download (no request).
import alertMib from '../../../../../docs/snmp/ARGOS-ALERT-MIB.txt?raw';
import {
  SNMP_AUTH_PROTOCOLS,
  SNMP_DEFAULT_BASE_OID,
  SNMP_PRIV_PROTOCOLS,
  TEMPLATE_HEADERS_MAX,
  TEMPLATE_VARIABLES,
  previewTemplate,
  type AlertChannel,
  type ChannelType,
  type CreateChannelRequest,
  type SnmpAuthProtocol,
  type SnmpPrivProtocol,
  type TemplatePreview,
  type UpdateChannelRequest,
} from '../../../api/alerts';
import { errorInfo } from '../../../api/errors';
import { saveFile } from '../../../api/exportCsv';
import { CopyValueButton } from '../../../components/CopyValueButton';
import { ErrorState } from '../../../components/ErrorState';
import { SafeText } from '../../../components/SafeText';

/**
 * The Bot API host of a Telegram channel without `api_base`, shown as the field's placeholder (a
 * host like the stored `api_base_host`, so the bundle holds no external URL: check-no-external).
 */
const TELEGRAM_API_DEFAULT = 'api.telegram.org';

/** The channel types this file renders fields for. */
export type NewChannelType = 'teams' | 'telegram' | 'snmp_trap' | 'webhook_template';

export function isNewChannelType(type: ChannelType): type is NewChannelType {
  return (
    type === 'teams' || type === 'telegram' || type === 'snmp_trap' || type === 'webhook_template'
  );
}

/** One header row of the templated webhook form. */
export interface HeaderDraft {
  readonly key: number;
  readonly name: string;
  /** The typed value; empty for a stored secret header means "keep". */
  readonly value: string;
  readonly secret: boolean;
  /** Whether the header is stored (secret headers may then be left empty). */
  readonly stored: boolean;
}

/** The form state of the types of C-315 (secrets empty until typed). */
export interface ChannelDraft {
  readonly botToken: string;
  readonly chatId: string;
  readonly apiBase: string;
  readonly silentWarn: boolean;
  readonly host: string;
  readonly port: string;
  readonly version: 'v2c' | 'v3';
  readonly pdu: 'trap' | 'inform';
  readonly community: string;
  readonly user: string;
  readonly securityLevel: 'authPriv' | 'authNoPriv';
  readonly authProtocol: SnmpAuthProtocol;
  readonly authPassphrase: string;
  readonly privProtocol: SnmpPrivProtocol;
  readonly privPassphrase: string;
  readonly contextName: string;
  readonly baseOid: string;
  readonly method: 'POST' | 'PUT';
  readonly contentType: 'json' | 'form' | 'text';
  readonly headers: readonly HeaderDraft[];
  readonly bodyTemplate: string;
  readonly perItem: boolean;
  readonly successMatch: string;
  readonly sign: boolean;
}

/** Example bodies for SMS and messenger relays (generic: no vendor, docs/15 §9.9a). */
export const TEMPLATE_EXAMPLES = {
  json: '{"to": "01000000000", "text": "[{{severity}}] {{app}} {{rule}}: {{value}} (threshold {{threshold}}) {{link}}"}',
  form: 'to=01000000000&text=[{{severity}}]%20{{app}}%20{{rule|40}}%20{{value}}',
} as const;

/** The two forms of a template tag, for help texts (passed as values, never interpolated). */
export const TEMPLATE_SYNTAX = { plain: '{{name}}', cut: '{{name|N}}' } as const;

let headerKeys = 0;

/** The draft of a new channel, or of a stored one from its settings (secrets empty). */
export function draftFrom(channel: AlertChannel | null): ChannelDraft {
  const s = channel?.settings ?? null;
  const headerNames = s?.header_names ?? [];
  const secretNames = new Set(s?.secret_header_names ?? []);
  return {
    botToken: '',
    chatId: s?.chat_id ?? '',
    apiBase: '',
    silentWarn: s?.silent_warn ?? true,
    host: s?.host ?? '',
    port: s?.port === undefined ? '162' : String(s.port),
    version: s?.version === 'v2c' ? 'v2c' : 'v3',
    pdu: s?.pdu === 'inform' ? 'inform' : 'trap',
    community: '',
    user: s?.user ?? '',
    securityLevel: s?.security_level === 'authNoPriv' ? 'authNoPriv' : 'authPriv',
    authProtocol: s?.auth_protocol ?? 'sha256',
    authPassphrase: '',
    privProtocol: s?.priv_protocol ?? 'aes128',
    privPassphrase: '',
    contextName: s?.context_name ?? '',
    baseOid: s?.base_oid ?? SNMP_DEFAULT_BASE_OID,
    method: s?.method === 'PUT' ? 'PUT' : 'POST',
    contentType: s?.content_type === 'form' || s?.content_type === 'text' ? s.content_type : 'json',
    headers: headerNames.map((name) => ({
      key: ++headerKeys,
      name,
      value: '',
      secret: secretNames.has(name),
      stored: true,
    })),
    bodyTemplate: s?.body_template ?? '',
    perItem: s?.per_item ?? false,
    successMatch: s?.success_match ?? '',
    sign: s?.sign ?? false,
  };
}

function headersOf(draft: ChannelDraft) {
  return draft.headers
    .filter((h) => h.name.trim() !== '')
    .map((h) =>
      h.secret && h.stored && h.value === ''
        ? { name: h.name.trim(), secret: true }
        : { name: h.name.trim(), value: h.value, secret: h.secret },
    );
}

/** The type fields of a create request. */
export function createFields(
  type: NewChannelType,
  draft: ChannelDraft,
): Partial<CreateChannelRequest> {
  switch (type) {
    case 'teams':
      return {};
    case 'telegram':
      return {
        secret: draft.botToken.trim(),
        chat_id: draft.chatId.trim(),
        ...(draft.apiBase.trim() === '' ? {} : { api_base: draft.apiBase.trim() }),
        silent_warn: draft.silentWarn,
      };
    case 'snmp_trap':
      return {
        host: draft.host.trim(),
        port: Number(draft.port),
        version: draft.version,
        pdu: draft.pdu,
        base_oid: draft.baseOid.trim(),
        ...(draft.version === 'v2c'
          ? { community: draft.community }
          : {
              user: draft.user.trim(),
              security_level: draft.securityLevel,
              auth_protocol: draft.authProtocol,
              auth_passphrase: draft.authPassphrase,
              ...(draft.securityLevel === 'authPriv'
                ? { priv_protocol: draft.privProtocol, priv_passphrase: draft.privPassphrase }
                : {}),
              ...(draft.contextName.trim() === ''
                ? {}
                : { context_name: draft.contextName.trim() }),
            }),
      };
    case 'webhook_template':
      return {
        method: draft.method,
        content_type: draft.contentType,
        headers: headersOf(draft),
        body_template: draft.bodyTemplate,
        per_item: draft.perItem,
        ...(draft.successMatch === '' ? {} : { success_match: draft.successMatch }),
        sign: draft.sign,
      };
  }
}

/**
 * The type fields of a change: what differs from the stored settings and every secret typed again
 * (an empty secret keeps the stored one).
 */
export function updateFields(
  type: NewChannelType,
  draft: ChannelDraft,
  channel: AlertChannel,
): Partial<UpdateChannelRequest> {
  const before = draftFrom(channel);
  const out: Record<string, unknown> = {};
  const changed = (key: keyof ChannelDraft): boolean => draft[key] !== before[key];
  switch (type) {
    case 'teams':
      break;
    case 'telegram':
      if (draft.botToken.trim() !== '') {
        out.secret = draft.botToken.trim();
      }
      if (changed('chatId')) {
        out.chat_id = draft.chatId.trim();
      }
      if (draft.apiBase.trim() !== '') {
        out.api_base = draft.apiBase.trim();
      }
      if (changed('silentWarn')) {
        out.silent_warn = draft.silentWarn;
      }
      break;
    case 'snmp_trap': {
      const versionChanged = changed('version');
      if (changed('host')) {
        out.host = draft.host.trim();
      }
      if (changed('port')) {
        out.port = Number(draft.port);
      }
      if (versionChanged) {
        out.version = draft.version;
      }
      if (changed('pdu')) {
        out.pdu = draft.pdu;
      }
      if (changed('baseOid')) {
        out.base_oid = draft.baseOid.trim();
      }
      if (draft.version === 'v2c') {
        if (draft.community !== '') {
          out.community = draft.community;
        }
      } else {
        if (changed('user') || versionChanged) {
          out.user = draft.user.trim();
        }
        if (changed('securityLevel') || versionChanged) {
          out.security_level = draft.securityLevel;
        }
        if (changed('authProtocol') || versionChanged) {
          out.auth_protocol = draft.authProtocol;
        }
        if (draft.authPassphrase !== '') {
          out.auth_passphrase = draft.authPassphrase;
        }
        if (draft.securityLevel === 'authPriv' && (changed('privProtocol') || versionChanged)) {
          out.priv_protocol = draft.privProtocol;
        }
        if (draft.privPassphrase !== '') {
          out.priv_passphrase = draft.privPassphrase;
        }
        if (changed('contextName')) {
          out.context_name = draft.contextName.trim();
        }
      }
      break;
    }
    case 'webhook_template':
      if (changed('method')) {
        out.method = draft.method;
      }
      if (changed('contentType')) {
        out.content_type = draft.contentType;
      }
      if (
        draft.headers.length !== before.headers.length ||
        draft.headers.some(
          (h, i) =>
            h.value !== '' ||
            h.name !== before.headers[i]?.name ||
            h.secret !== before.headers[i].secret,
        )
      ) {
        out.headers = headersOf(draft);
      }
      if (changed('bodyTemplate')) {
        out.body_template = draft.bodyTemplate;
      }
      if (changed('perItem')) {
        out.per_item = draft.perItem;
      }
      if (changed('successMatch')) {
        out.success_match = draft.successMatch;
      }
      if (changed('sign')) {
        out.sign = draft.sign;
      }
      break;
  }
  return out;
}

/**
 * Whether a change moves a stored channel to another destination (ADR-0011 C-339 (4)): a typed
 * Telegram API address, another SNMP receiver host or port (same version), a typed templated
 * webhook URL (`target`). The server then drops the stored secrets and refuses the change with
 * 422 `secret_required` unless they are typed again.
 */
export function destinationMoved(
  type: NewChannelType,
  draft: ChannelDraft,
  channel: AlertChannel | null,
  target: string,
): boolean {
  if (channel === null) {
    return false;
  }
  const before = draftFrom(channel);
  switch (type) {
    case 'teams':
      return false;
    case 'telegram':
      return draft.apiBase.trim() !== '';
    case 'snmp_trap':
      return (
        draft.version === before.version &&
        (draft.host.trim().toLowerCase() !== before.host.trim().toLowerCase() ||
          Number(draft.port) !== Number(before.port))
      );
    case 'webhook_template':
      return target.trim() !== '';
  }
}

/** Whether the secrets a moved channel needs again are typed (C-339 (4)). */
function movedSecretsTyped(type: NewChannelType, draft: ChannelDraft): boolean {
  switch (type) {
    case 'teams':
      return true;
    case 'telegram':
      return draft.botToken.trim() !== '';
    case 'snmp_trap':
      return draft.version === 'v2c'
        ? draft.community !== ''
        : draft.authPassphrase !== '' &&
            (draft.securityLevel === 'authNoPriv' || draft.privPassphrase !== '');
    case 'webhook_template':
      return draft.headers.every((h) => h.name.trim() === '' || !h.secret || h.value !== '');
  }
}

/**
 * Whether the required fields of a new channel are filled; when a change moves the channel to
 * another destination (`moved`), also the secrets the server needs again.
 */
export function draftComplete(
  type: NewChannelType,
  draft: ChannelDraft,
  editing: boolean,
  moved = false,
): boolean {
  if (editing && moved && !movedSecretsTyped(type, draft)) {
    return false;
  }
  switch (type) {
    case 'teams':
      return true;
    case 'telegram':
      return draft.chatId.trim() !== '' && (editing || draft.botToken.trim() !== '');
    case 'snmp_trap':
      if (draft.host.trim() === '' || !/^[0-9]{1,5}$/.test(draft.port)) {
        return false;
      }
      if (editing) {
        return true;
      }
      return draft.version === 'v2c'
        ? draft.community !== ''
        : draft.user.trim() !== '' &&
            draft.authPassphrase !== '' &&
            (draft.securityLevel === 'authNoPriv' || draft.privPassphrase !== '');
    case 'webhook_template':
      return draft.bodyTemplate.trim() !== '';
  }
}

/** The note that a destination change needs the secrets typed again (C-339 (4)). */
function SecretReenterNote({ moved }: { readonly moved: boolean }) {
  const { t } = useTranslation(['alerts']);
  return moved ? (
    <p className="alerts-field__warning" role="note" data-testid="alert-channel-secret-reenter">
      {t('alerts:channels.form.secretReenter')}
    </p>
  ) : null;
}

export interface NewChannelFieldsProps {
  readonly type: NewChannelType;
  readonly draft: ChannelDraft;
  readonly onChange: (next: ChannelDraft) => void;
  /** The stored channel when editing (masked values and this server's engine ID), else null. */
  readonly channel: AlertChannel | null;
  /** A field error text by API field name, or null. */
  readonly fieldError: (field: string) => string | null;
  /** Whether the change moves the channel to another destination ({@link destinationMoved}). */
  readonly moved?: boolean;
}

/** The fields of one type of C-315 (Teams has none beyond the URL). */
export function NewChannelFields({
  type,
  draft,
  onChange,
  channel,
  fieldError,
  moved = false,
}: NewChannelFieldsProps) {
  switch (type) {
    case 'teams':
      return null;
    case 'telegram':
      return (
        <TelegramFields
          draft={draft}
          onChange={onChange}
          channel={channel}
          fieldError={fieldError}
          moved={moved}
        />
      );
    case 'snmp_trap':
      return (
        <SnmpFields
          draft={draft}
          onChange={onChange}
          channel={channel}
          fieldError={fieldError}
          moved={moved}
        />
      );
    case 'webhook_template':
      return (
        <TemplateFields
          draft={draft}
          onChange={onChange}
          channel={channel}
          fieldError={fieldError}
          moved={moved}
        />
      );
  }
}

type FieldsProps = Omit<NewChannelFieldsProps, 'type'>;

function FieldError({ text, testId }: { readonly text: string | null; readonly testId: string }) {
  return text === null ? null : (
    <p className="alerts-field__error" role="alert" data-testid={testId}>
      {text}
    </p>
  );
}

function TextField(props: {
  readonly label: string;
  readonly value: string;
  readonly onChange: (value: string) => void;
  readonly testId: string;
  readonly secret?: boolean;
  readonly placeholder?: string;
  readonly help?: ReactNode;
  readonly error?: string | null;
  readonly mono?: boolean;
}) {
  return (
    <label className="alerts-field">
      <span className="alerts-field__label">{props.label}</span>
      <input
        className={props.mono === true ? 'alerts-input alerts-input--mono' : 'alerts-input'}
        type={props.secret === true ? 'password' : 'text'}
        value={props.value}
        placeholder={props.placeholder}
        autoComplete={props.secret === true ? 'new-password' : 'off'}
        spellCheck={false}
        aria-invalid={props.error !== undefined && props.error !== null ? true : undefined}
        onChange={(event) => {
          props.onChange(event.target.value);
        }}
        data-testid={props.testId}
      />
      {props.help === undefined ? null : <span className="alerts-field__help">{props.help}</span>}
      <FieldError text={props.error ?? null} testId={`${props.testId}-error`} />
    </label>
  );
}

function TelegramFields({ draft, onChange, channel, fieldError, moved = false }: FieldsProps) {
  const { t } = useTranslation(['alerts']);
  const editing = channel !== null;
  return (
    <div className="alerts-fieldset" data-testid="alert-channel-telegram">
      <SecretReenterNote moved={moved} />
      <TextField
        label={t('alerts:channels.form.botToken')}
        value={draft.botToken}
        secret
        onChange={(botToken) => {
          onChange({ ...draft, botToken });
        }}
        testId="alert-channel-field-bot-token"
        help={
          editing && !moved
            ? t('alerts:channels.form.secretKeepHelp')
            : t('alerts:channels.form.botTokenHelp')
        }
        error={fieldError('secret')}
      />
      <TextField
        label={t('alerts:channels.form.chatId')}
        value={draft.chatId}
        onChange={(chatId) => {
          onChange({ ...draft, chatId });
        }}
        testId="alert-channel-field-chat-id"
        help={t('alerts:channels.form.chatIdHelp')}
        error={fieldError('chat_id')}
      />
      <TextField
        label={t('alerts:channels.form.apiBase')}
        value={draft.apiBase}
        placeholder={channel?.settings?.api_base_host ?? TELEGRAM_API_DEFAULT}
        onChange={(apiBase) => {
          onChange({ ...draft, apiBase });
        }}
        testId="alert-channel-field-api-base"
        help={t('alerts:channels.form.apiBaseHelp')}
        error={fieldError('api_base')}
        mono
      />
      <label className="alerts-checkbox">
        <input
          type="checkbox"
          checked={draft.silentWarn}
          onChange={(event) => {
            onChange({ ...draft, silentWarn: event.target.checked });
          }}
          data-testid="alert-channel-field-silent-warn"
        />
        <span>{t('alerts:channels.form.silentWarn')}</span>
      </label>
    </div>
  );
}

function downloadMib(): void {
  saveFile(new Blob([alertMib], { type: 'text/plain' }), 'ARGOS-ALERT-MIB.txt');
}

function SnmpFields({ draft, onChange, channel, fieldError, moved = false }: FieldsProps) {
  const { t } = useTranslation(['alerts']);
  const editing = channel !== null;
  const engineId = channel?.settings?.local_engine_id ?? null;
  const keepHelp = editing && !moved ? t('alerts:channels.form.secretKeepHelp') : undefined;
  return (
    <div className="alerts-fieldset" data-testid="alert-channel-snmp">
      <SecretReenterNote moved={moved} />
      <div className="alerts-field-row">
        <TextField
          label={t('alerts:channels.form.host')}
          value={draft.host}
          onChange={(host) => {
            onChange({ ...draft, host });
          }}
          testId="alert-channel-field-host"
          error={fieldError('host')}
          mono
        />
        <TextField
          label={t('alerts:channels.form.port')}
          value={draft.port}
          onChange={(port) => {
            onChange({ ...draft, port: port.replace(/[^0-9]/g, '').slice(0, 5) });
          }}
          testId="alert-channel-field-port"
          error={fieldError('port')}
        />
      </div>
      <div className="alerts-field-row">
        <label className="alerts-field">
          <span className="alerts-field__label">{t('alerts:channels.form.version')}</span>
          <select
            className="alerts-select"
            value={draft.version}
            onChange={(event) => {
              onChange({ ...draft, version: event.target.value === 'v2c' ? 'v2c' : 'v3' });
            }}
            data-testid="alert-channel-field-version"
          >
            <option value="v3">{versionName('v3')}</option>
            <option value="v2c">{versionName('v2c')}</option>
          </select>
        </label>
        <label className="alerts-field">
          <span className="alerts-field__label">{t('alerts:channels.form.pdu')}</span>
          <select
            className="alerts-select"
            value={draft.pdu}
            onChange={(event) => {
              onChange({ ...draft, pdu: event.target.value === 'inform' ? 'inform' : 'trap' });
            }}
            data-testid="alert-channel-field-pdu"
          >
            <option value="trap">{t('alerts:channels.form.pduTrap')}</option>
            <option value="inform">{t('alerts:channels.form.pduInform')}</option>
          </select>
        </label>
      </div>
      {draft.version === 'v2c' ? (
        <>
          <p className="alerts-field__warning" role="note" data-testid="alert-channel-v2c-warning">
            {t('alerts:channels.warning.snmpV2c')}
          </p>
          <TextField
            label={t('alerts:channels.form.community')}
            value={draft.community}
            secret
            onChange={(community) => {
              onChange({ ...draft, community });
            }}
            testId="alert-channel-field-community"
            help={keepHelp}
            error={fieldError('community')}
          />
        </>
      ) : (
        <>
          <TextField
            label={t('alerts:channels.form.user')}
            value={draft.user}
            onChange={(user) => {
              onChange({ ...draft, user });
            }}
            testId="alert-channel-field-user"
            error={fieldError('user')}
          />
          <label className="alerts-field">
            <span className="alerts-field__label">{t('alerts:channels.form.securityLevel')}</span>
            <select
              className="alerts-select"
              value={draft.securityLevel}
              onChange={(event) => {
                onChange({
                  ...draft,
                  securityLevel: event.target.value === 'authNoPriv' ? 'authNoPriv' : 'authPriv',
                });
              }}
              data-testid="alert-channel-field-security-level"
            >
              <option value="authPriv">{t('alerts:channels.form.authPriv')}</option>
              <option value="authNoPriv">{t('alerts:channels.form.authNoPriv')}</option>
            </select>
            <FieldError
              text={fieldError('security_level')}
              testId="alert-channel-field-security-level-error"
            />
          </label>
          <div className="alerts-field-row">
            <label className="alerts-field">
              <span className="alerts-field__label">{t('alerts:channels.form.authProtocol')}</span>
              <select
                className="alerts-select"
                value={draft.authProtocol}
                onChange={(event) => {
                  const authProtocol = SNMP_AUTH_PROTOCOLS.find((p) => p === event.target.value);
                  if (authProtocol !== undefined) {
                    onChange({ ...draft, authProtocol });
                  }
                }}
                data-testid="alert-channel-field-auth-protocol"
              >
                {SNMP_AUTH_PROTOCOLS.map((p) => (
                  <option key={p} value={p}>
                    {p === 'sha1' ? t('alerts:channels.form.weak', { name: 'SHA-1' }) : authName(p)}
                  </option>
                ))}
              </select>
            </label>
            <TextField
              label={t('alerts:channels.form.authPassphrase')}
              value={draft.authPassphrase}
              secret
              onChange={(authPassphrase) => {
                onChange({ ...draft, authPassphrase });
              }}
              testId="alert-channel-field-auth-passphrase"
              help={keepHelp ?? t('alerts:channels.form.passphraseHelp')}
              error={fieldError('auth_passphrase')}
            />
          </div>
          {draft.securityLevel === 'authPriv' ? (
            <div className="alerts-field-row">
              <label className="alerts-field">
                <span className="alerts-field__label">
                  {t('alerts:channels.form.privProtocol')}
                </span>
                <select
                  className="alerts-select"
                  value={draft.privProtocol}
                  onChange={(event) => {
                    const privProtocol = SNMP_PRIV_PROTOCOLS.find((p) => p === event.target.value);
                    if (privProtocol !== undefined) {
                      onChange({ ...draft, privProtocol });
                    }
                  }}
                  data-testid="alert-channel-field-priv-protocol"
                >
                  {SNMP_PRIV_PROTOCOLS.map((p) => (
                    <option key={p} value={p}>
                      {privName(p)}
                    </option>
                  ))}
                </select>
              </label>
              <TextField
                label={t('alerts:channels.form.privPassphrase')}
                value={draft.privPassphrase}
                secret
                onChange={(privPassphrase) => {
                  onChange({ ...draft, privPassphrase });
                }}
                testId="alert-channel-field-priv-passphrase"
                help={keepHelp ?? t('alerts:channels.form.passphraseHelp')}
                error={fieldError('priv_passphrase')}
              />
            </div>
          ) : (
            <p className="alerts-field__warning" role="note">
              {t('alerts:channels.warning.snmpAuthNoPriv')}
            </p>
          )}
          {draft.authProtocol === 'sha1' ? (
            <p className="alerts-field__warning" role="note">
              {t('alerts:channels.warning.snmpSha1')}
            </p>
          ) : null}
          <TextField
            label={t('alerts:channels.form.contextName')}
            value={draft.contextName}
            onChange={(contextName) => {
              onChange({ ...draft, contextName });
            }}
            testId="alert-channel-field-context-name"
            error={fieldError('context_name')}
          />
        </>
      )}
      <TextField
        label={t('alerts:channels.form.baseOid')}
        value={draft.baseOid}
        onChange={(baseOid) => {
          onChange({ ...draft, baseOid });
        }}
        testId="alert-channel-field-base-oid"
        help={t('alerts:channels.form.baseOidHelp')}
        error={fieldError('base_oid')}
        mono
      />
      <div className="alerts-field" data-testid="alert-channel-engine-id">
        <span className="alerts-field__label">{t('alerts:channels.form.engineId')}</span>
        {engineId === null ? (
          <span className="alerts-field__help">{t('alerts:channels.form.engineIdAfterSave')}</span>
        ) : (
          <span>
            <SafeText value={engineId} mono data-testid="alert-channel-engine-id-value" />{' '}
            <CopyValueButton
              value={engineId}
              label={t('alerts:channels.form.engineIdCopy')}
              data-testid="alert-channel-engine-id-copy"
            />
          </span>
        )}
        <span className="alerts-field__help">{t('alerts:channels.form.engineIdHelp')}</span>
      </div>
      <button
        type="button"
        className="control-button control-button--dense"
        onClick={downloadMib}
        data-testid="alert-channel-mib-download"
      >
        {t('alerts:channels.form.mibDownload')}
      </button>
    </div>
  );
}

function versionName(v: 'v2c' | 'v3'): string {
  return `SNMP${v}`;
}

function authName(p: string): string {
  return p.toUpperCase().replace(/^SHA/, 'SHA-');
}

function privName(p: string): string {
  const [cipher, variant] = p.split('-');
  const name = (cipher ?? p).toUpperCase().replace(/^AES/, 'AES-');
  return variant === undefined ? name : `${name} (${variant})`;
}

function TemplateFields({ draft, onChange, fieldError, moved = false }: FieldsProps) {
  const { t } = useTranslation(['alerts']);
  const body = useRef<HTMLTextAreaElement | null>(null);
  const [preview, setPreview] = useState<TemplatePreview | null>(null);
  const [previewError, setPreviewError] = useState<unknown>(null);
  const [previewPending, setPreviewPending] = useState(false);

  const insert = (name: string): void => {
    const token = `{{${name}}}`;
    const el = body.current;
    const start = el?.selectionStart ?? draft.bodyTemplate.length;
    const end = el?.selectionEnd ?? draft.bodyTemplate.length;
    const next = draft.bodyTemplate.slice(0, start) + token + draft.bodyTemplate.slice(end);
    onChange({ ...draft, bodyTemplate: next });
    requestAnimationFrame(() => {
      if (el !== null) {
        el.focus();
        el.setSelectionRange(start + token.length, start + token.length);
      }
    });
  };

  const runPreview = async (): Promise<void> => {
    setPreviewPending(true);
    setPreviewError(null);
    try {
      setPreview(
        await previewTemplate({
          content_type: draft.contentType,
          body_template: draft.bodyTemplate,
          per_item: draft.perItem,
        }),
      );
    } catch (error) {
      setPreview(null);
      setPreviewError(error);
    } finally {
      setPreviewPending(false);
    }
  };

  const setHeader = (key: number, patch: Partial<HeaderDraft>): void => {
    onChange({
      ...draft,
      headers: draft.headers.map((h) => (h.key === key ? { ...h, ...patch } : h)),
    });
  };

  return (
    <div className="alerts-fieldset" data-testid="alert-channel-template">
      <div className="alerts-field-row">
        <label className="alerts-field">
          <span className="alerts-field__label">{t('alerts:channels.form.method')}</span>
          <select
            className="alerts-select"
            value={draft.method}
            onChange={(event) => {
              onChange({ ...draft, method: event.target.value === 'PUT' ? 'PUT' : 'POST' });
            }}
            data-testid="alert-channel-field-method"
          >
            <option value="POST">POST</option>
            <option value="PUT">PUT</option>
          </select>
        </label>
        <label className="alerts-field">
          <span className="alerts-field__label">{t('alerts:channels.form.contentType')}</span>
          <select
            className="alerts-select"
            value={draft.contentType}
            onChange={(event) => {
              const v = event.target.value;
              onChange({ ...draft, contentType: v === 'form' || v === 'text' ? v : 'json' });
              setPreview(null);
            }}
            data-testid="alert-channel-field-content-type"
          >
            <option value="json">JSON</option>
            <option value="form">{t('alerts:channels.form.contentTypeForm')}</option>
            <option value="text">{t('alerts:channels.form.contentTypeText')}</option>
          </select>
        </label>
      </div>
      <fieldset className="alerts-fieldset" data-testid="alert-channel-headers">
        <legend className="alerts-field__label">{t('alerts:channels.form.headers')}</legend>
        {draft.headers.some((h) => h.secret && h.stored) ? (
          <SecretReenterNote moved={moved} />
        ) : null}
        {draft.headers.map((h) => (
          <div className="alerts-field-row" key={h.key} data-testid="alert-channel-header-row">
            <input
              className="alerts-input alerts-input--mono"
              aria-label={t('alerts:channels.form.headerName')}
              value={h.name}
              spellCheck={false}
              onChange={(event) => {
                setHeader(h.key, { name: event.target.value });
              }}
              data-testid="alert-channel-header-name"
            />
            <input
              className="alerts-input alerts-input--mono"
              aria-label={t('alerts:channels.form.headerValue')}
              type={h.secret ? 'password' : 'text'}
              autoComplete={h.secret ? 'new-password' : 'off'}
              placeholder={
                h.secret && h.stored && !moved ? t('alerts:channels.form.secretKept') : ''
              }
              value={h.value}
              spellCheck={false}
              onChange={(event) => {
                setHeader(h.key, { value: event.target.value });
              }}
              data-testid="alert-channel-header-value"
            />
            <label className="alerts-checkbox">
              <input
                type="checkbox"
                checked={h.secret}
                onChange={(event) => {
                  setHeader(h.key, { secret: event.target.checked });
                }}
                data-testid="alert-channel-header-secret"
              />
              <span>{t('alerts:channels.form.headerSecret')}</span>
            </label>
            <button
              type="button"
              className="control-button control-button--dense"
              onClick={() => {
                onChange({ ...draft, headers: draft.headers.filter((x) => x.key !== h.key) });
              }}
              data-testid="alert-channel-header-remove"
            >
              {t('alerts:channels.form.headerRemove')}
            </button>
          </div>
        ))}
        <button
          type="button"
          className="control-button control-button--dense"
          disabled={draft.headers.length >= TEMPLATE_HEADERS_MAX}
          onClick={() => {
            onChange({
              ...draft,
              headers: [
                ...draft.headers,
                { key: ++headerKeys, name: '', value: '', secret: false, stored: false },
              ],
            });
          }}
          data-testid="alert-channel-header-add"
        >
          {t('alerts:channels.form.headerAdd')}
        </button>
        <span className="alerts-field__help">{t('alerts:channels.form.headersHelp')}</span>
        <FieldError text={fieldError('headers')} testId="alert-channel-headers-error" />
      </fieldset>
      <label className="alerts-field">
        <span className="alerts-field__label">{t('alerts:channels.form.bodyTemplate')}</span>
        <textarea
          ref={body}
          className="alerts-input alerts-input--mono alerts-textarea"
          rows={7}
          spellCheck={false}
          value={draft.bodyTemplate}
          onChange={(event) => {
            onChange({ ...draft, bodyTemplate: event.target.value });
          }}
          aria-invalid={fieldError('body_template') !== null || undefined}
          data-testid="alert-channel-field-body-template"
        />
        <span className="alerts-field__help">
          {t('alerts:channels.form.bodyTemplateHelp', TEMPLATE_SYNTAX)}
        </span>
        <FieldError text={fieldError('body_template')} testId="alert-channel-body-template-error" />
      </label>
      <div className="alerts-variable-list" data-testid="alert-channel-variables">
        <span className="alerts-field__label">{t('alerts:channels.form.insertVariable')}</span>
        {TEMPLATE_VARIABLES.map((name) => (
          <button
            key={name}
            type="button"
            className="control-button control-button--dense alerts-input--mono"
            onClick={() => {
              insert(name);
            }}
            data-testid={`alert-channel-variable-${name}`}
          >
            {name}
          </button>
        ))}
      </div>
      <details className="alerts-field__help" data-testid="alert-channel-relay-help">
        <summary>{t('alerts:channels.form.relayHelpTitle')}</summary>
        <p>{t('alerts:channels.form.relayHelp')}</p>
        <p>{t('alerts:channels.form.exampleJson')}</p>
        <pre className="alerts-pre">{TEMPLATE_EXAMPLES.json}</pre>
        <p>{t('alerts:channels.form.exampleForm')}</p>
        <pre className="alerts-pre">{TEMPLATE_EXAMPLES.form}</pre>
      </details>
      <div className="alerts-field">
        <button
          type="button"
          className="control-button control-button--dense"
          disabled={previewPending || draft.bodyTemplate.trim() === ''}
          onClick={() => {
            void runPreview();
          }}
          data-testid="alert-channel-preview"
        >
          {t('alerts:channels.form.preview')}
        </button>
        {preview === null ? null : (
          <>
            <span className="alerts-field__help">
              {t('alerts:channels.form.previewHelp', { bytes: preview.bytes })}
            </span>
            {/* Text only: the rendered body is never parsed as markup (SEC-127). */}
            <pre className="alerts-pre" data-testid="alert-channel-preview-text">
              <SafeText value={preview.rendered} maxLines={0} peek={false} />
            </pre>
          </>
        )}
        {previewError === null ? null : (
          <ErrorState
            compact
            error={errorInfo(previewError)}
            data-testid="alert-channel-preview-error"
          />
        )}
      </div>
      <label className="alerts-checkbox">
        <input
          type="checkbox"
          checked={draft.perItem}
          onChange={(event) => {
            onChange({ ...draft, perItem: event.target.checked });
          }}
          data-testid="alert-channel-field-per-item"
        />
        <span>{t('alerts:channels.form.perItem')}</span>
      </label>
      <TextField
        label={t('alerts:channels.form.successMatch')}
        value={draft.successMatch}
        onChange={(successMatch) => {
          onChange({ ...draft, successMatch: successMatch.slice(0, 128) });
        }}
        testId="alert-channel-field-success-match"
        help={t('alerts:channels.form.successMatchHelp')}
        error={fieldError('success_match')}
        mono
      />
      <label className="alerts-checkbox">
        <input
          type="checkbox"
          checked={draft.sign}
          onChange={(event) => {
            onChange({ ...draft, sign: event.target.checked });
          }}
          data-testid="alert-channel-field-sign"
        />
        <span>{t('alerts:channels.form.sign')}</span>
      </label>
    </div>
  );
}
