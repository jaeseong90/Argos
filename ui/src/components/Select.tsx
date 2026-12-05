// SPDX-License-Identifier: Apache-2.0
//
// The one select of the UI (docs/15 §13.1 "컨트롤", ADR-0010 C-271): an Ant Design Select at the
// control height (32px, 22px inside a table), the control border and radius, used instead of a
// native <select> so every dropdown on every screen looks and behaves the same (39 native selects
// and three select styles before). Option labels are translated text, or a SafeText node for a
// collected name. Every option gets an empty `title`: Ant Design copies a string label into the
// `title` attribute of the option and of the chosen value, and no collected or entered value may
// end up there (readability audit X-08, ADR-0010 C-283 (3)).
//
//   <Select ariaLabel={stateLabel} value={state} onChange={setState}
//     options={[{ value: 'firing', label: firingLabel }, …]} width="md" />
import { Select as AntSelect } from 'antd';
import type { ReactNode } from 'react';

import './controls.css';

export interface SelectOption<T extends string | number> {
  readonly value: T;
  readonly label: ReactNode;
  readonly disabled?: boolean;
  /** Lower-case text the search matches (default: none, so the option is not searchable). */
  readonly search?: string;
  readonly 'data-testid'?: string;
}

export interface SelectProps<T extends string | number> {
  /** Accessible name (the visible label is usually a <label> or the card title next to it). */
  readonly ariaLabel: string;
  readonly value: T | null | undefined;
  readonly options: readonly SelectOption<T>[];
  readonly onChange: (value: T) => void;
  readonly placeholder?: string;
  readonly disabled?: boolean;
  /** Filter options by typing (matches `search`). */
  readonly searchable?: boolean;
  /** Width class: sm 120px, md 180px, lg 260px, auto (content), block (100%). Default auto. */
  readonly width?: 'sm' | 'md' | 'lg' | 'auto' | 'block';
  /** 22px for a select inside a table row. */
  readonly dense?: boolean;
  readonly id?: string;
  readonly className?: string;
  readonly 'data-testid'?: string;
}

/** Single-choice select with the shared look. */
export function Select<T extends string | number>({
  ariaLabel,
  value,
  options,
  onChange,
  placeholder,
  disabled = false,
  searchable = false,
  width = 'auto',
  dense = false,
  id,
  className,
  'data-testid': testId,
}: SelectProps<T>) {
  const classes = ['argos-select', `argos-select--${width}`];
  if (dense) {
    classes.push('argos-select--dense');
  }
  if (className !== undefined) {
    classes.push(className);
  }
  return (
    <AntSelect<T, SelectOption<T> & { readonly title: '' }>
      id={id}
      className={classes.join(' ')}
      aria-label={ariaLabel}
      value={value ?? undefined}
      options={options.map((option) => ({ ...option, title: '' }))}
      onChange={(next) => {
        onChange(next);
      }}
      placeholder={placeholder}
      disabled={disabled}
      size={dense ? 'small' : 'middle'}
      popupMatchSelectWidth={false}
      showSearch={
        searchable
          ? {
              filterOption: (input, option) =>
                (option?.search ?? '').includes(input.trim().toLowerCase()),
            }
          : false
      }
      data-testid={testId}
    />
  );
}
