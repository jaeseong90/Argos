// SPDX-License-Identifier: Apache-2.0
//
// Create or edit a notification channel (docs/15 §9.9, §9.9a, 05 §2.4-5, docs/16 §8, SEC-51/52,
// SEC-125~127). The URL or the recipients are re-entered (never shown after saving: the list shows
// `target_masked` only); so are the secrets of the JENNIFER P0 types (bot token, community,
// passphrases, secret header values), whose fields are in NewChannelFields. The server validates
// the destination: a refused URL, API address or SNMP host answers 422
// webhook_destination_blocked with the reason, shown at once under the field; a refused setting
// answers 400 or 422 invalid_request with the field. The typed values live only in this dialog's
// state and are dropped with it (closing, saving).
import { useState } from 'react';
import { useTranslation } from 'react-i18next';

import {
  CHANNEL_TYPES,
  createChannel,
  destinationBlocked,
  invalidField,
  updateChannel,
  type AlertChannel,
  type ChannelType,
  type CreateChannelRequest,
  type CreatedChannel,
  type UpdateChannelRequest,
} from '../../../api/alerts';
import { errorInfo, isApiError } from '../../../api/errors';
import { ErrorState } from '../../../components/ErrorState';
import { SafeText } from '../../../components/SafeText';
import { AlertDialog } from '../common/AlertDialog';
import { channelTypeLabel, destinationReasonLabel } from '../common/labels';

import {
  NewChannelFields,
  TEMPLATE_SYNTAX,
  createFields,
  destinationMoved,
  draftComplete,
  draftFrom,
  isNewChannelType,
  updateFields,
  type ChannelDraft,
} from './NewChannelFields';

export interface ChannelEditorProps {
  /** The channel to edit, or null to create one. */
  readonly channel: AlertChannel | null;
  readonly onClose: () => void;
  /** After a create: the new channel and the one-time signing secret (webhook) if generated. */
  readonly onCreated: (created: CreatedChannel) => void;
  readonly onUpdated: (channel: AlertChannel) => void;
}

/** Characters of a channel name at most (server ChannelService name check). */
const NAME_MAX = 128;

/** Types whose destination is the URL field. */
function hasUrl(type: ChannelType): boolean {
  return type !== 'email' && type !== 'telegram' && type !== 'snmp_trap';
}

/** Types that may ask for plain http (webhook, Slack, templated webhook; Telegram's API address). */
function httpOption(type: ChannelType): boolean {
  return (hasUrl(type) && type !== 'teams') || type === 'telegram';
}

/** Fields whose refusal the type fields show next to the input. */
const TYPE_FIELDS = new Set([
  'secret',
  'chat_id',
  'api_base',
  'host',
  'port',
  'community',
  'user',
  'security_level',
  'auth_passphrase',
  'priv_passphrase',
  'context_name',
  'base_oid',
  'headers',
  'body_template',
  'success_match',
]);

export function ChannelEditor({ channel, onClose, onCreated, onUpdated }: ChannelEditorProps) {
  const { t } = useTranslation(['common', 'alerts']);
  const editing = channel !== null;
  const [type, setType] = useState<ChannelType>(channel?.type ?? 'webhook');
  const [name, setName] = useState<string>(channel?.name ?? '');
  const [target, setTarget] = useState('');
  const [secret, setSecret] = useState('');
  const [allowHttp, setAllowHttp] = useState<boolean>(channel?.allow_http ?? false);
  const [draft, setDraft] = useState<ChannelDraft>(() => draftFrom(channel));
  const [pending, setPending] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const isNew = isNewChannelType(type);
  const urlTarget = hasUrl(type) || type === 'email';
  const blocked = destinationBlocked(error);
  const invalid = invalidField(error);
  const secretUnavailable = isApiError(error) && error.code === 'secret_unavailable';
  const targetRequired = urlTarget && !editing;
  // ADR-0011 C-339 (4): another destination needs the stored secrets typed again.
  const moved = isNewChannelType(type) && destinationMoved(type, draft, channel, target);
  const canSave =
    name.trim() !== '' &&
    (!targetRequired || target.trim() !== '') &&
    (!isNew || draftComplete(type, draft, editing, moved)) &&
    !pending;

  const save = async (): Promise<void> => {
    setPending(true);
    setError(null);
    try {
      if (channel === null) {
        const request: CreateChannelRequest = { type, name: name.trim() };
        if (urlTarget) {
          request.target = target.trim();
        }
        if (httpOption(type) && allowHttp) {
          request.allow_http = true;
        }
        if (type === 'webhook' && secret !== '') {
          request.secret = secret;
        }
        if (isNewChannelType(type)) {
          Object.assign(request, createFields(type, draft));
        }
        const created = await createChannel(request);
        setTarget('');
        setSecret('');
        setDraft(draftFrom(null));
        onCreated(created);
      } else {
        const request: UpdateChannelRequest = {};
        if (name.trim() !== channel.name) {
          request.name = name.trim();
        }
        if (target.trim() !== '') {
          request.target = target.trim();
        }
        if (httpOption(type) && allowHttp !== channel.allow_http) {
          request.allow_http = allowHttp;
        }
        if (isNewChannelType(type)) {
          Object.assign(request, updateFields(type, draft, channel));
        }
        if (Object.keys(request).length === 0) {
          onClose();
          return;
        }
        const updated = await updateChannel(channel.channel_id, request);
        setTarget('');
        setDraft(draftFrom(updated));
        onUpdated(updated);
      }
    } catch (caught) {
      setError(caught);
    } finally {
      setPending(false);
    }
  };

  /** The text of a refused field (destination or setting), or null. */
  const fieldError = (field: string): string | null => {
    if (blocked !== null && blocked.field === field) {
      return destinationReasonLabel(t, blocked.reason);
    }
    if (invalid === null || invalid.field !== field) {
      return null;
    }
    return settingErrorText(field, invalid.reason);
  };

  const settingErrorText = (field: string, reason: string): string => {
    const [reasonCode, reasonArg] = reason.split(':', 2);
    if (reasonCode === 'secret_required') {
      return reasonArg === undefined
        ? t('alerts:channels.invalid.secretRequired')
        : t('alerts:channels.invalid.secretHeaderRequired', { name: reasonArg });
    }
    if (reason === 'required') {
      return t('alerts:channels.invalid.required');
    }
    if (reason === 'not_allowed') {
      return t('alerts:channels.invalid.notAllowed');
    }
    if (field === 'body_template' || field === 'headers' || field === 'target') {
      const [code, arg] = reason.split(':', 2);
      switch (code) {
        case 'invalid_json':
          return t('alerts:channels.invalid.invalidJson');
        case 'invalid_form':
          return t('alerts:channels.invalid.invalidForm');
        case 'invalid_syntax':
          return t('alerts:channels.invalid.invalidSyntax', TEMPLATE_SYNTAX);
        case 'variable_outside_string':
          return t('alerts:channels.invalid.variableOutsideString');
        case 'unknown_variable':
          return t('alerts:channels.invalid.unknownVariable', { name: arg ?? '' });
        case 'too_long':
          return t('alerts:channels.invalid.templateTooLong');
        case 'rendered_too_long':
          return t('alerts:channels.invalid.renderedTooLong');
        case 'too_many':
          return t('alerts:channels.invalid.tooManyHeaders');
        case 'forbidden_name':
          return t('alerts:channels.invalid.forbiddenHeader', { name: arg ?? '' });
        case 'variable_not_allowed':
          return t('alerts:channels.invalid.variableNotAllowed');
        case 'duplicate':
        case 'invalid_name':
        case 'invalid_value':
        case 'value_too_long':
        case 'value_required':
          return t('alerts:channels.invalid.header', { name: arg ?? '' });
        default:
          break;
      }
    }
    if (field === 'auth_passphrase' || field === 'priv_passphrase') {
      return reason === 'too_short'
        ? t('alerts:channels.invalid.passphraseShort')
        : t('alerts:channels.invalid.value');
    }
    return t('alerts:channels.invalid.value');
  };

  const invalidText = (): string | null => {
    if (invalid === null) {
      return null;
    }
    if (invalid.field === 'target') {
      switch (invalid.reason) {
        case 'required':
          return t('alerts:channels.invalid.targetRequired');
        case 'invalid_address':
          return t('alerts:channels.invalid.invalidAddress');
        case 'too_many':
          return t('alerts:channels.invalid.tooManyRecipients');
        case 'recipient_domain_not_allowed':
          return t('alerts:channels.invalid.domainNotAllowed');
        case 'variable_not_allowed':
          return t('alerts:channels.invalid.variableNotAllowed');
        default:
          return t('alerts:channels.invalid.target');
      }
    }
    if (invalid.field === 'name') {
      return t('alerts:channels.invalid.name');
    }
    if (invalid.field === 'secret' && type === 'webhook') {
      return t('alerts:channels.invalid.secret');
    }
    if (invalid.field === 'allow_http') {
      return t('alerts:channels.invalid.allowHttp');
    }
    if (invalid.field === 'type' || (isNew && !TYPE_FIELDS.has(invalid.field))) {
      return t('alerts:channels.invalid.value');
    }
    return null;
  };
  const fieldErrorText = invalidText();
  const targetBlocked = blocked !== null && blocked.field === 'target' ? blocked.reason : null;
  // A refusal of a field the type fields show is rendered there; anything else stays here.
  const shownElsewhere =
    (blocked !== null && blocked.field !== 'target') ||
    (invalid !== null && isNew && TYPE_FIELDS.has(invalid.field));

  return (
    <AlertDialog
      open
      title={editing ? t('alerts:channels.editor.editTitle') : t('alerts:channels.editor.newTitle')}
      onClose={onClose}
      data-testid="alert-channel-editor"
      footer={
        <>
          <button type="button" className="control-button" onClick={onClose}>
            {t('alerts:common.cancel')}
          </button>
          <button
            type="button"
            className="control-button control-button--primary"
            disabled={!canSave}
            onClick={() => {
              void save();
            }}
            data-testid="alert-channel-save"
          >
            {t('alerts:channels.editor.save')}
          </button>
        </>
      }
    >
      <label className="alerts-field">
        <span className="alerts-field__label">{t('alerts:channels.field.type')}</span>
        <select
          className="alerts-select"
          value={type}
          disabled={editing}
          onChange={(event) => {
            const next = CHANNEL_TYPES.find((value) => value === event.target.value);
            if (next !== undefined) {
              setType(next);
              setError(null);
            }
          }}
          data-testid="alert-channel-field-type"
        >
          {CHANNEL_TYPES.map((value) => (
            <option key={value} value={value}>
              {channelTypeLabel(t, value)}
            </option>
          ))}
        </select>
      </label>
      <label className="alerts-field">
        <span className="alerts-field__label">{t('alerts:channels.field.name')}</span>
        <input
          className="alerts-input"
          type="text"
          value={name}
          maxLength={NAME_MAX}
          onChange={(event) => {
            setName(event.target.value);
          }}
          data-testid="alert-channel-field-name"
        />
      </label>
      {editing && urlTarget ? (
        <p className="alerts-field__help" data-testid="alert-channel-current-target">
          {t('alerts:channels.editor.currentTarget')}{' '}
          <SafeText value={channel.target_masked} mono />
        </p>
      ) : null}
      {urlTarget ? (
        <>
          <label className="alerts-field">
            <span className="alerts-field__label">
              {type === 'email'
                ? t('alerts:channels.field.recipients')
                : t('alerts:channels.field.url')}
            </span>
            <input
              className="alerts-input"
              type={type === 'email' ? 'text' : 'url'}
              value={target}
              autoComplete="off"
              spellCheck={false}
              onChange={(event) => {
                setTarget(event.target.value);
                if (blocked !== null || invalid !== null) {
                  setError(null);
                }
              }}
              aria-invalid={targetBlocked !== null || fieldErrorText !== null || undefined}
              aria-describedby="alert-channel-target-help"
              data-testid="alert-channel-field-target"
            />
          </label>
          <p id="alert-channel-target-help" className="alerts-field__help">
            {editing
              ? t('alerts:channels.editor.reenterHelp')
              : type === 'email'
                ? t('alerts:channels.editor.recipientsHelp')
                : type === 'teams'
                  ? t('alerts:channels.form.teamsHelp')
                  : t('alerts:channels.editor.urlHelp')}
          </p>
        </>
      ) : null}
      {targetBlocked === null ? null : (
        <p
          className="alerts-field__error"
          role="alert"
          data-testid="alert-channel-destination-error"
          data-code={targetBlocked}
        >
          {destinationReasonLabel(t, targetBlocked)}
        </p>
      )}
      {fieldErrorText === null ? null : (
        <p className="alerts-field__error" role="alert" data-testid="alert-channel-field-error">
          {fieldErrorText}
        </p>
      )}
      {type === 'webhook' && !editing ? (
        <label className="alerts-field">
          <span className="alerts-field__label">{t('alerts:channels.field.secret')}</span>
          <input
            className="alerts-input"
            type="password"
            value={secret}
            autoComplete="new-password"
            onChange={(event) => {
              setSecret(event.target.value);
            }}
            data-testid="alert-channel-field-secret"
          />
          <span className="alerts-field__help">{t('alerts:channels.editor.secretHelp')}</span>
        </label>
      ) : null}
      {isNew ? (
        <NewChannelFields
          type={type}
          draft={draft}
          onChange={(next) => {
            setDraft(next);
            if (shownElsewhere) {
              setError(null);
            }
          }}
          channel={channel}
          fieldError={fieldError}
          moved={moved}
        />
      ) : null}
      {httpOption(type) ? (
        <label className="alerts-checkbox">
          <input
            type="checkbox"
            checked={allowHttp}
            onChange={(event) => {
              setAllowHttp(event.target.checked);
            }}
            data-testid="alert-channel-field-allow_http"
          />
          <span>{t('alerts:channels.field.allowHttp')}</span>
        </label>
      ) : null}
      {secretUnavailable ? (
        <p
          className="alerts-field__error"
          role="alert"
          data-testid="alert-channel-secret-unavailable"
        >
          {t('alerts:channels.editor.secretUnavailable')}
        </p>
      ) : error !== null && blocked === null && invalid === null ? (
        <ErrorState compact error={errorInfo(error)} data-testid="alert-channel-save-error" />
      ) : null}
    </AlertDialog>
  );
}
