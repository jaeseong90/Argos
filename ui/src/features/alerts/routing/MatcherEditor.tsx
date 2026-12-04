// SPDX-License-Identifier: Apache-2.0
//
// The condition rows of a notification policy or an inhibition rule (ADR-0010 C-274 (2)): label
// key (suggesting the built-in labels), operator (=, !=, in, glob; no regular expressions) and the
// value (comma separated values for `in`). Errors come from routingModel's checks or the server's
// 400 details under the row's field (`matchers[1].value`). Entered values stay in inputs; nothing
// here renders collected text.
import { useId } from 'react';
import { useTranslation } from 'react-i18next';

import { MATCHER_OPS, ROUTING_LIMITS, type MatcherOp } from '../../../api/alertRouting';

import { BUILTIN_LABELS, emptyMatcher, type MatcherRow, type RoutingErrors } from './routingModel';
import { useRoutingLabels } from './useRoutingLabels';

export interface MatcherEditorProps {
  /** Field prefix of the rows' errors (`matchers`, `source`, `target`). */
  readonly field: string;
  readonly legend: string;
  readonly help?: string;
  readonly rows: readonly MatcherRow[];
  readonly errors: RoutingErrors;
  readonly onChange: (rows: MatcherRow[]) => void;
}

/** The error field prefix of a row: `matchers[1]`. */
function rowField(field: string, index: number): string {
  return `${field}[${String(index)}]`;
}

/** The errors of a row's label, operator and value. */
function rowErrors(errors: RoutingErrors, at: string) {
  return {
    labelError: errors[`${at}.label`],
    opError: errors[`${at}.op`],
    valueError: errors[`${at}.value`],
  };
}

export function MatcherEditor({ field, legend, help, rows, errors, onChange }: MatcherEditorProps) {
  const { t } = useTranslation(['common', 'alerts']);
  const labels = useRoutingLabels();
  const id = useId();
  const listId = `${id}-labels`;
  const helpId = `${id}-help`;
  const listError = errors[field];

  const set = (index: number, patch: Partial<MatcherRow>): void => {
    onChange(rows.map((row, i) => (i === index ? { ...row, ...patch } : row)));
  };

  return (
    <fieldset className="routing-matchers" data-testid={`routing-matchers-${field}`}>
      <legend className="alerts-field__label">{legend}</legend>
      {help === undefined ? null : (
        <p id={helpId} className="alerts-field__help">
          {help}
        </p>
      )}
      <datalist id={listId}>
        {BUILTIN_LABELS.map((label) => (
          <option key={label} value={label} />
        ))}
      </datalist>
      <ol className="routing-matchers__list">
        {rows.map((row, index) => {
          const at = rowField(field, index);
          const { labelError, opError, valueError } = rowErrors(errors, at);
          return (
            <li
              key={index}
              className="routing-matchers__row"
              data-testid={`routing-matcher-${field}-${String(index)}`}
            >
              <input
                className="alerts-input routing-matchers__label"
                aria-label={`${t('alerts:routing.editor.label')} ${String(index + 1)}`}
                list={listId}
                value={row.label}
                spellCheck={false}
                autoComplete="off"
                aria-invalid={labelError !== undefined || undefined}
                data-testid={`routing-matcher-${field}-${String(index)}-label`}
                onChange={(event) => {
                  set(index, { label: event.target.value });
                }}
              />
              <select
                className="alerts-select routing-matchers__op"
                aria-label={`${t('alerts:routing.editor.op')} ${String(index + 1)}`}
                value={row.op}
                aria-invalid={opError !== undefined || undefined}
                data-testid={`routing-matcher-${field}-${String(index)}-op`}
                onChange={(event) => {
                  const op = MATCHER_OPS.find((value) => value === event.target.value);
                  if (op !== undefined) {
                    set(index, { op: op satisfies MatcherOp });
                  }
                }}
              >
                {MATCHER_OPS.map((op) => (
                  <option key={op} value={op}>
                    {`${op} · ${labels.op(op)}`}
                  </option>
                ))}
              </select>
              <input
                className="alerts-input routing-matchers__value"
                aria-label={`${t('alerts:routing.editor.value')} ${String(index + 1)}`}
                placeholder={row.op === 'in' ? t('alerts:routing.editor.valuesHelp') : undefined}
                value={row.value}
                spellCheck={false}
                autoComplete="off"
                aria-invalid={valueError !== undefined || undefined}
                data-testid={`routing-matcher-${field}-${String(index)}-value`}
                onChange={(event) => {
                  set(index, { value: event.target.value });
                }}
              />
              <button
                type="button"
                className="control-button control-button--dense routing-matchers__remove"
                aria-label={`${t('alerts:routing.editor.removeMatcher')} ${String(index + 1)}`}
                data-testid={`routing-matcher-${field}-${String(index)}-remove`}
                onClick={() => {
                  onChange(rows.filter((_, i) => i !== index));
                }}
              >
                ×
              </button>
              {[labelError, opError, valueError].map((error, which) =>
                error === undefined ? null : (
                  <p
                    key={which}
                    className="alerts-field__error routing-matchers__error"
                    role="alert"
                    data-testid={`routing-error-${at}.${['label', 'op', 'value'][which] ?? ''}`}
                  >
                    {labels.error(error)}
                  </p>
                ),
              )}
            </li>
          );
        })}
      </ol>
      <button
        type="button"
        className="control-button control-button--dense"
        disabled={rows.length >= ROUTING_LIMITS.matchers}
        data-testid={`routing-matchers-${field}-add`}
        onClick={() => {
          onChange([...rows, emptyMatcher()]);
        }}
      >
        {t('alerts:routing.editor.addMatcher')}
      </button>
      {listError === undefined ? null : (
        <p className="alerts-field__error" role="alert" data-testid={`routing-error-${field}`}>
          {labels.error(listError)}
        </p>
      )}
    </fieldset>
  );
}
