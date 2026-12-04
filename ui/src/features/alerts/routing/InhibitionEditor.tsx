// SPDX-License-Identifier: Apache-2.0
//
// Create or edit an inhibition rule (docs/15 §9.9 routing, ADR-0010 C-274 (3)): name, enabled, the
// source conditions (the alert that holds), the target conditions (the alerts that are held) and
// the labels both must share. The client checks mirror the server's; a 400 maps its details to the
// same fields, 400 limit_exceeded says the 50-rule limit is reached.
import { useState } from 'react';
import { useTranslation } from 'react-i18next';

import {
  createInhibition,
  ROUTING_LIMITS,
  updateInhibition,
  type AlertInhibition,
} from '../../../api/alertRouting';
import { errorInfo } from '../../../api/errors';
import { ErrorState } from '../../../components/ErrorState';
import { Switch } from '../../../components/Switch';
import { AlertDialog } from '../common/AlertDialog';

import { MatcherEditor } from './MatcherEditor';
import { RoutingFieldError } from './RoutingFieldError';
import {
  emptyInhibitionForm,
  inhibitionFormOf,
  inhibitionRequest,
  isLimit,
  serverErrors,
  validateInhibitionForm,
  type InhibitionForm,
  type RoutingErrors,
} from './routingModel';

export interface InhibitionEditorProps {
  /** The rule to edit, or null for a new one. */
  readonly rule: AlertInhibition | null;
  readonly onClose: () => void;
  readonly onSaved: (rule: AlertInhibition) => void;
}

export function InhibitionEditor({ rule, onClose, onSaved }: InhibitionEditorProps) {
  const { t } = useTranslation(['common', 'alerts']);
  const [form, setForm] = useState<InhibitionForm>(
    rule === null ? emptyInhibitionForm() : inhibitionFormOf(rule),
  );
  const [touched, setTouched] = useState(false);
  const [pending, setPending] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const clientErrors = validateInhibitionForm(form);
  const errors: RoutingErrors = touched ? { ...serverErrors(error), ...clientErrors } : {};
  const limit = isLimit(error);
  const serverOnly = error !== null && !limit && Object.keys(serverErrors(error)).length === 0;

  const patch = (next: Partial<InhibitionForm>): void => {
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
      const body = inhibitionRequest(form);
      onSaved(
        rule === null
          ? await createInhibition(body)
          : await updateInhibition(rule.inhibition_id, body),
      );
    } catch (caught) {
      setError(caught);
    } finally {
      setPending(false);
    }
  };

  return (
    <AlertDialog
      open
      title={
        rule === null
          ? t('alerts:routing.editor.newInhibition')
          : t('alerts:routing.editor.editInhibition')
      }
      onClose={onClose}
      data-testid="routing-inhibition-editor"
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
            data-testid="routing-inhibition-save"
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
          data-testid="routing-inhibition-name"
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
        data-testid="routing-inhibition-enabled"
      />
      <MatcherEditor
        field="source"
        legend={t('alerts:routing.editor.source')}
        help={t('alerts:routing.editor.matchersHelp')}
        rows={form.source}
        errors={errors}
        onChange={(source) => {
          patch({ source });
        }}
      />
      <MatcherEditor
        field="target"
        legend={t('alerts:routing.editor.target')}
        rows={form.target}
        errors={errors}
        onChange={(target) => {
          patch({ target });
        }}
      />
      <label className="alerts-field">
        <span className="alerts-field__label">{t('alerts:routing.editor.equal')}</span>
        <input
          className="alerts-input"
          value={form.equal}
          spellCheck={false}
          aria-invalid={errors.equal !== undefined || undefined}
          data-testid="routing-inhibition-equal"
          onChange={(event) => {
            patch({ equal: event.target.value });
          }}
        />
        <span className="alerts-field__help">{t('alerts:routing.editor.equalHelp')}</span>
      </label>
      <RoutingFieldError field="equal" errors={errors} />
      <p className="alerts-field__help">{t('alerts:routing.editor.builtinLabels')}</p>
      {limit ? (
        <p className="alerts-field__error" role="alert" data-testid="routing-inhibition-limit">
          {t('alerts:routing.errors.limit')}
        </p>
      ) : serverOnly ? (
        <ErrorState compact error={errorInfo(error)} data-testid="routing-inhibition-save-error" />
      ) : null}
    </AlertDialog>
  );
}
