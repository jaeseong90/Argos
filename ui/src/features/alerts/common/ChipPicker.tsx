// SPDX-License-Identifier: Apache-2.0
//
// A chosen list of ids shown as removable chips with a searchable select to add one (the pattern of
// the policy targets, docs/15 §9.9), for the maintenance scope and the escalation step targets
// (ADR-0010 C-285 (2), (3)). Labels are entered or collected names (SafeText, SEC-60); a chosen id
// without a label (deleted, or not visible) is shown as such. `max` disables adding beyond it.
import { useTranslation } from 'react-i18next';

import type { Untrusted } from '../../../api/untrusted';
import { SafeText } from '../../../components/SafeText';
import { Select } from '../../../components/Select';

import '../routing/routing.css';

export interface ChipOption<T extends string | number> {
  readonly value: T;
  readonly label: Untrusted;
}

export interface ChipPickerProps<T extends string | number> {
  readonly label: string;
  readonly values: readonly T[];
  readonly options: readonly ChipOption<T>[];
  readonly max: number;
  readonly onChange: (values: T[]) => void;
  readonly disabled?: boolean;
  readonly 'data-testid': string;
}

export function ChipPicker<T extends string | number>({
  label,
  values,
  options,
  max,
  onChange,
  disabled = false,
  'data-testid': testId,
}: ChipPickerProps<T>) {
  const { t } = useTranslation(['common', 'alerts']);
  const byValue = new Map(options.map((o) => [o.value, o.label]));
  return (
    <fieldset className="routing-targets" data-testid={testId}>
      <legend className="alerts-field__label">{label}</legend>
      {values.length === 0 ? null : (
        <ul className="routing-targets__chips">
          {values.map((v) => {
            const name = byValue.get(v);
            return (
              <li
                key={String(v)}
                className="routing-chip routing-targets__chip"
                data-testid={`${testId}-chip`}
                data-value={String(v)}
              >
                {name === undefined ? (
                  <span>{t('alerts:chips.unknown', { id: String(v) })}</span>
                ) : (
                  <SafeText value={name} />
                )}
                <button
                  type="button"
                  className="routing-targets__remove"
                  aria-label={t('alerts:chips.remove')}
                  disabled={disabled}
                  onClick={() => {
                    onChange(values.filter((other) => other !== v));
                  }}
                >
                  ×
                </button>
              </li>
            );
          })}
        </ul>
      )}
      <Select<T>
        ariaLabel={label}
        value={null}
        width="lg"
        searchable
        disabled={disabled || values.length >= max}
        placeholder={t('alerts:chips.add')}
        options={options
          .filter((o) => !values.includes(o.value))
          .map((o) => ({
            value: o.value,
            label: <SafeText value={o.label} />,
            search: String(o.label).toLowerCase(),
          }))}
        onChange={(v) => {
          onChange([...values, v]);
        }}
        data-testid={`${testId}-add`}
      />
    </fieldset>
  );
}
