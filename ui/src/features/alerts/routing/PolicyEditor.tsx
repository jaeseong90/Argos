// SPDX-License-Identifier: Apache-2.0
//
// Create or edit a notification policy (docs/15 §9.9 routing, ADR-0010 C-274 (2)): name, enabled,
// the conditions (AND, at most 8), the channels it adds (chosen by name, at most 10), whether the
// evaluation continues after it, its grouping labels and its own renotify interval, and the teams
// and users it notifies (ADR-0010 C-284 (5): a team by its notification settings, a user by
// e-mail; chosen from the recipient directory). The client
// checks mirror the server's; a 400 maps its details to the same fields, 400 limit_exceeded says
// the 100-policy limit is reached. Channel names are entered strings (SafeText).
import { useState } from 'react';
import { useTranslation } from 'react-i18next';

import { useRecipients } from '../../../api/alertAudience';
import {
  createPolicy,
  ROUTING_LIMITS,
  updatePolicy,
  type AlertPolicy,
} from '../../../api/alertRouting';
import type { AlertChannel } from '../../../api/alerts';
import { errorInfo } from '../../../api/errors';
import { ErrorState } from '../../../components/ErrorState';
import { SafeText } from '../../../components/SafeText';
import { Switch } from '../../../components/Switch';
import { AlertDialog } from '../common/AlertDialog';
import { ESCALATION_LIMITS } from '../common/escalation';
import { EscalationStepsField } from '../common/EscalationStepsField';
import { channelTypeLabel } from '../common/labels';

import { MatcherEditor } from './MatcherEditor';
import { PolicyTargetsField } from './PolicyTargetsField';
import { RoutingFieldError } from './RoutingFieldError';
import {
  emptyPolicyForm,
  isLimit,
  policyFormOf,
  policyRequest,
  serverErrors,
  validatePolicyForm,
  type PolicyForm,
  type RoutingErrors,
} from './routingModel';

export interface PolicyEditorProps {
  /** The policy to edit, or null for a new one. */
  readonly policy: AlertPolicy | null;
  readonly channels: readonly AlertChannel[];
  readonly onClose: () => void;
  readonly onSaved: (policy: AlertPolicy) => void;
}

export function PolicyEditor({ policy, channels, onClose, onSaved }: PolicyEditorProps) {
  const { t } = useTranslation(['common', 'alerts']);
  const [form, setForm] = useState<PolicyForm>(
    policy === null ? emptyPolicyForm() : policyFormOf(policy),
  );
  const [touched, setTouched] = useState(false);
  const [pending, setPending] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const recipients = useRecipients();
  const known = channels.map((channel) => channel.channel_id);
  const clientErrors = validatePolicyForm(form, channels.length === 0 ? null : known);
  const errors: RoutingErrors = touched ? { ...serverErrors(error), ...clientErrors } : {};
  const limit = isLimit(error);

  const patch = (next: Partial<PolicyForm>): void => {
    setForm((current) => ({ ...current, ...next }));
    setError(null);
  };

  const save = async (): Promise<void> => {
    setTouched(true);
    if (Object.keys(clientErrors).length > 0) {
      return;
    }
    setPending(true);
    setError(null);
    try {
      const body = policyRequest(form);
      onSaved(
        policy === null ? await createPolicy(body) : await updatePolicy(policy.policy_id, body),
      );
    } catch (caught) {
      setError(caught);
    } finally {
      setPending(false);
    }
  };

  const missing = form.channels.filter((id) => !known.includes(id));
  const serverOnly = error !== null && !limit && Object.keys(serverErrors(error)).length === 0;

  return (
    <AlertDialog
      open
      title={
        policy === null
          ? t('alerts:routing.editor.newPolicy')
          : t('alerts:routing.editor.editPolicy')
      }
      onClose={onClose}
      data-testid="routing-policy-editor"
      footer={
        <>
          <button type="button" className="control-button" onClick={onClose}>
            {t('alerts:common.cancel')}
          </button>
          <button
            type="button"
            className="control-button control-button--primary"
            disabled={pending}
            onClick={() => {
              void save();
            }}
            data-testid="routing-policy-save"
          >
            {t('alerts:routing.editor.save')}
          </button>
        </>
      }
    >
      <label className="alerts-field">
        <span className="alerts-field__label">{t('alerts:routing.editor.name')}</span>
        <input
          className="alerts-input"
          value={form.name}
          maxLength={ROUTING_LIMITS.nameChars}
          aria-invalid={errors.name !== undefined || undefined}
          data-testid="routing-policy-name"
          onChange={(event) => {
            patch({ name: event.target.value });
          }}
        />
      </label>
      <RoutingFieldError field="name" errors={errors} />
      <Switch
        checked={form.enabled}
        onChange={(enabled) => {
          patch({ enabled });
        }}
        label={t('alerts:routing.editor.enabled')}
        data-testid="routing-policy-enabled"
      />
      <MatcherEditor
        field="matchers"
        legend={t('alerts:routing.editor.matchers')}
        help={t('alerts:routing.editor.matchersHelp')}
        rows={form.matchers}
        errors={errors}
        onChange={(matchers) => {
          patch({ matchers });
        }}
      />
      <p className="alerts-field__help">{t('alerts:routing.editor.builtinLabels')}</p>
      <fieldset className="routing-channels" data-testid="routing-policy-channels">
        <legend className="alerts-field__label">{t('alerts:routing.editor.channels')}</legend>
        <p className="alerts-field__help">{t('alerts:routing.editor.channelsHelp')}</p>
        {channels.length === 0 ? (
          <p className="alerts-muted">{t('alerts:rules.channels.none')}</p>
        ) : (
          channels.map((channel) => (
            <label key={channel.channel_id} className="alerts-checkbox">
              <input
                type="checkbox"
                checked={form.channels.includes(channel.channel_id)}
                data-testid={`routing-policy-channel-${channel.channel_id}`}
                onChange={() => {
                  patch({
                    channels: form.channels.includes(channel.channel_id)
                      ? form.channels.filter((id) => id !== channel.channel_id)
                      : [...form.channels, channel.channel_id],
                  });
                }}
              />
              <SafeText value={channel.name} />
              <span className="alerts-muted">{channelTypeLabel(t, channel.type)}</span>
            </label>
          ))
        )}
        {missing.map((id) => (
          <label key={id} className="alerts-checkbox">
            <input
              type="checkbox"
              checked
              onChange={() => {
                patch({ channels: form.channels.filter((other) => other !== id) });
              }}
            />
            <span>{t('alerts:routing.policies.missingChannel')}</span>
          </label>
        ))}
      </fieldset>
      <RoutingFieldError field="channels" errors={errors} />
      <PolicyTargetsField
        teams={form.teams}
        users={form.users}
        directoryTeams={recipients.data?.teams ?? []}
        directoryUsers={recipients.data?.users ?? []}
        loading={recipients.isPending}
        errors={errors}
        onChange={(next) => {
          patch(next);
        }}
      />
      <Switch
        checked={form.continueMatching}
        onChange={(continueMatching) => {
          patch({ continueMatching });
        }}
        label={t('alerts:routing.editor.continue')}
        data-testid="routing-policy-continue"
      />
      <p className="alerts-field__help">{t('alerts:routing.editor.continueHelp')}</p>
      <div className="routing-editor__pair">
        <label className="alerts-field">
          <span className="alerts-field__label">{t('alerts:routing.editor.groupBy')}</span>
          <input
            className="alerts-input"
            value={form.groupBy}
            placeholder={t('alerts:routing.policies.groupByDefault')}
            spellCheck={false}
            aria-invalid={errors.group_by !== undefined || undefined}
            data-testid="routing-policy-group-by"
            onChange={(event) => {
              patch({ groupBy: event.target.value });
            }}
          />
          <span className="alerts-field__help">{t('alerts:routing.editor.groupByHelp')}</span>
          <RoutingFieldError field="group_by" errors={errors} />
        </label>
        <label className="alerts-field">
          <span className="alerts-field__label">{t('alerts:routing.editor.renotify')}</span>
          <input
            className="alerts-input"
            value={form.renotify}
            placeholder={t('alerts:routing.policies.renotifyRule')}
            spellCheck={false}
            aria-invalid={errors.renotify_interval !== undefined || undefined}
            data-testid="routing-policy-renotify"
            onChange={(event) => {
              patch({ renotify: event.target.value });
            }}
          />
          <span className="alerts-field__help">{t('alerts:routing.editor.renotifyHelp')}</span>
          <RoutingFieldError field="renotify_interval" errors={errors} />
        </label>
        <label className="alerts-field">
          <span className="alerts-field__label">{t('alerts:routing.editor.renotifyMax')}</span>
          <input
            className="alerts-input"
            type="number"
            min={0}
            max={100}
            value={form.renotifyMax}
            aria-invalid={errors.renotify_max !== undefined || undefined}
            data-testid="routing-policy-renotify-max"
            onChange={(event) => {
              patch({ renotifyMax: event.target.value });
            }}
          />
          <span className="alerts-field__help">{t('alerts:routing.editor.renotifyMaxHelp')}</span>
          <RoutingFieldError field="renotify_max" errors={errors} />
        </label>
      </div>
      <EscalationStepsField
        rows={form.escalation}
        maxSteps={ESCALATION_LIMITS.policySteps}
        channels={channels.map((channel) => ({ value: channel.channel_id, label: channel.name }))}
        teams={(recipients.data?.teams ?? []).map((team) => ({
          value: team.team_id,
          label: team.name,
        }))}
        users={(recipients.data?.users ?? []).map((user) => ({ value: user.id, label: user.name }))}
        errors={errors}
        onChange={(escalation) => {
          patch({ escalation });
        }}
      />
      {limit ? (
        <p className="alerts-field__error" role="alert" data-testid="routing-policy-limit">
          {t('alerts:routing.errors.limit')}
        </p>
      ) : serverOnly ? (
        <ErrorState compact error={errorInfo(error)} data-testid="routing-policy-save-error" />
      ) : null}
    </AlertDialog>
  );
}
