// SPDX-License-Identifier: Apache-2.0
//
// The rule's own labels (ADR-0010 C-274 (1), docs/15 §9.9): up to 10 key = value rows that the
// notification policies and inhibition rules match on, next to the built-in labels the engine adds
// (app, env, severity, ...). Keys are lower case letters, digits and underscores, not a built-in
// name; values 1 to 64 characters. Entered text stays in inputs.
import { useTranslation } from 'react-i18next';

import { RULE_LABEL_LIMITS, type LabelRow } from '../routing/routingModel';

import '../routing/routing.css';

export interface LabelsEditorProps {
  readonly rows: readonly LabelRow[];
  readonly onChange: (rows: LabelRow[]) => void;
  /** Id of the label element that names the group. */
  readonly labelId: string;
}

export function LabelsEditor({ rows, onChange, labelId }: LabelsEditorProps) {
  const { t } = useTranslation(['common', 'alerts']);
  const set = (index: number, patch: Partial<LabelRow>): void => {
    onChange(rows.map((row, i) => (i === index ? { ...row, ...patch } : row)));
  };
  return (
    <div
      className="routing-labels"
      role="group"
      aria-labelledby={labelId}
      data-testid="alert-rule-field-labels"
    >
      {rows.length === 0 ? (
        <span className="alert-rule-preview__muted">{t('alerts:rules.labels.none')}</span>
      ) : null}
      {rows.map((row, index) => (
        <div key={index} className="routing-labels__row" data-testid="alert-rule-label-row">
          <input
            className="alert-rule-input"
            aria-label={`${t('alerts:rules.labels.key')} ${String(index + 1)}`}
            value={row.key}
            maxLength={32}
            spellCheck={false}
            autoComplete="off"
            data-testid={`alert-rule-label-key-${String(index)}`}
            onChange={(event) => {
              set(index, { key: event.target.value });
            }}
          />
          <input
            className="alert-rule-input"
            aria-label={`${t('alerts:rules.labels.value')} ${String(index + 1)}`}
            value={row.value}
            maxLength={RULE_LABEL_LIMITS.valueChars}
            autoComplete="off"
            data-testid={`alert-rule-label-value-${String(index)}`}
            onChange={(event) => {
              set(index, { value: event.target.value });
            }}
          />
          <button
            type="button"
            className="control-button control-button--dense"
            aria-label={`${t('alerts:rules.labels.remove')} ${String(index + 1)}`}
            data-testid={`alert-rule-label-remove-${String(index)}`}
            onClick={() => {
              onChange(rows.filter((_, i) => i !== index));
            }}
          >
            ×
          </button>
        </div>
      ))}
      <button
        type="button"
        className="control-button control-button--dense"
        disabled={rows.length >= RULE_LABEL_LIMITS.labels}
        data-testid="alert-rule-label-add"
        onClick={() => {
          onChange([...rows, { key: '', value: '' }]);
        }}
      >
        {t('alerts:rules.labels.add')}
      </button>
    </div>
  );
}
