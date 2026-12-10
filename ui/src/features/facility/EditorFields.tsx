// SPDX-License-Identifier: Apache-2.0
//
// Fields of the facility editors' properties panels (docs/26 4.4, ADR-0011 C-328): a text or
// number field that commits its value on Enter or when it loses focus (one undo step per change,
// not per key), Escape restoring the value, and a select that commits at once. A bulk edit of
// several objects with different values shows the field empty with a "mixed" placeholder. Values
// that are operator text are passed in and out as plain strings and rendered by the input itself
// (never as markup, SEC-131).
import { useId, useState } from 'react';
import { useTranslation } from 'react-i18next';

export interface CommitFieldProps {
  readonly label: string;
  /** The current value; null when several objects differ ("mixed"). */
  readonly value: string | null;
  readonly onCommit: (value: string) => void;
  readonly kind?: 'text' | 'number' | 'textarea';
  readonly min?: number;
  readonly max?: number;
  readonly maxChars?: number;
  readonly disabled?: boolean;
  /** Why the server or a check refused this field (trusted words). */
  readonly error?: string | null;
  readonly 'data-testid'?: string;
}

export function CommitField({
  label,
  value,
  onCommit,
  kind = 'text',
  min,
  max,
  maxChars,
  disabled = false,
  error = null,
  'data-testid': testId,
}: CommitFieldProps) {
  const { t } = useTranslation(['common', 'topology']);
  const id = useId();
  const [text, setText] = useState(value ?? '');
  // A new value from outside (undo, another selection) replaces what is typed: adjusted while
  // rendering, not in an effect.
  const [shown, setShown] = useState(value);
  if (shown !== value) {
    setShown(value);
    setText(value ?? '');
  }
  const commit = (): void => {
    if (value === null ? text === '' : text === value) return;
    if (kind === 'number') {
      const n = Number(text);
      if (text.trim() === '' || !Number.isInteger(n)) {
        setText(value ?? '');
        return;
      }
    }
    onCommit(text);
  };
  const common = {
    id,
    className: 'ndm-input',
    value: text,
    disabled,
    placeholder: value === null ? t('topology:facilityEditor.props.mixed') : undefined,
    'aria-invalid': error === null ? undefined : true,
    'aria-describedby': error === null ? undefined : `${id}-error`,
    onChange: (event: { target: { value: string } }) => {
      setText(event.target.value);
    },
    onBlur: commit,
    'data-testid': testId,
  };
  return (
    <div className="cdash-field facility-prop">
      <label className="cdash-field__label" htmlFor={id}>
        {label}
      </label>
      {kind === 'textarea' ? (
        <textarea
          {...common}
          rows={2}
          maxLength={maxChars}
          onKeyDown={(event) => {
            if (event.key === 'Escape') {
              setText(value ?? '');
              event.stopPropagation();
            }
          }}
        />
      ) : (
        <input
          {...common}
          type={kind === 'number' ? 'number' : 'text'}
          inputMode={kind === 'number' ? 'numeric' : undefined}
          min={min}
          max={max}
          maxLength={maxChars}
          onKeyDown={(event) => {
            if (event.key === 'Enter') {
              event.preventDefault();
              commit();
            } else if (event.key === 'Escape') {
              setText(value ?? '');
              event.stopPropagation();
            }
          }}
        />
      )}
      {error === null ? null : (
        <p id={`${id}-error`} className="cdash-field__error" role="alert">
          {error}
        </p>
      )}
    </div>
  );
}

export interface ChoiceFieldProps<V extends string> {
  readonly label: string;
  /** Null when several objects differ. */
  readonly value: V | null;
  readonly options: readonly { readonly value: V; readonly label: string }[];
  readonly onCommit: (value: V) => void;
  readonly disabled?: boolean;
  readonly 'data-testid'?: string;
}

export function ChoiceField<V extends string>({
  label,
  value,
  options,
  onCommit,
  disabled = false,
  'data-testid': testId,
}: ChoiceFieldProps<V>) {
  const { t } = useTranslation(['common', 'topology']);
  const id = useId();
  return (
    <div className="cdash-field facility-prop">
      <label className="cdash-field__label" htmlFor={id}>
        {label}
      </label>
      <select
        id={id}
        className="ndm-input"
        value={value ?? ''}
        disabled={disabled}
        onChange={(event) => {
          const next = options.find((o) => o.value === event.target.value);
          if (next !== undefined) onCommit(next.value);
        }}
        data-testid={testId}
      >
        {value === null ? (
          <option value="">{t('topology:facilityEditor.props.mixed')}</option>
        ) : null}
        {options.map((o) => (
          <option key={o.value} value={o.value}>
            {o.label}
          </option>
        ))}
      </select>
    </div>
  );
}

/** The value all objects share, or null when they differ. */
export function shared<T, V>(items: readonly T[], get: (item: T) => V): V | null {
  const first = items[0];
  if (first === undefined) return null;
  const value = get(first);
  return items.every((i) => get(i) === value) ? value : null;
}
