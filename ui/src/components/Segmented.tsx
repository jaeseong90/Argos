// SPDX-License-Identifier: Apache-2.0
//
// The one choose-one-of-N control (docs/15 §13.1 "같은 성격의 선택은 세그먼트 컨트롤"): a radio
// group drawn as a grey track with the chosen option as a raised white pill, 32px high (24px when
// dense, in a card header or table toolbar). Arrow keys move the choice (WAI-ARIA radio group); a
// disabled option stays in place with its reason in a tooltip. Replaces the tab-styled toggles,
// separate toggle buttons and lone segment buttons; a single on/off choice is a Switch instead.
//
//   <Segmented ariaLabel={viewLabel} value={view} onChange={setView}
//     options={[{ value: 'tiles', label: tilesLabel }, { value: 'table', label: tableLabel }]} />
import { useRef, type KeyboardEvent, type ReactNode } from 'react';

import { Hint } from './Hint';

import './controls.css';

export interface SegmentedOption<T extends string> {
  readonly value: T;
  readonly label: ReactNode;
  readonly disabled?: boolean;
  /** Tooltip of a disabled option (why it is unavailable). */
  readonly disabledReason?: ReactNode;
  readonly 'data-testid'?: string;
}

export interface SegmentedProps<T extends string> {
  readonly ariaLabel: string;
  readonly value: T;
  readonly options: readonly SegmentedOption<T>[];
  readonly onChange: (value: T) => void;
  /** 24px high (card headers, toolbars). */
  readonly dense?: boolean;
  /**
   * The whole control is disabled (a screen that does not use it): the one disabled face, no
   * raised pill for the chosen option (UI review round 4).
   */
  readonly disabled?: boolean;
  readonly className?: string;
  readonly 'data-testid'?: string;
}

/** Radio group drawn as segments. */
export function Segmented<T extends string>({
  ariaLabel,
  value,
  options,
  onChange,
  dense = false,
  disabled: allDisabled = false,
  className,
  'data-testid': testId,
}: SegmentedProps<T>) {
  const refs = useRef<(HTMLButtonElement | null)[]>([]);
  const enabled = allDisabled ? [] : options.filter((option) => option.disabled !== true);
  const selectedIndex = options.findIndex((option) => option.value === value);
  const focusIndex = allDisabled
    ? -1
    : selectedIndex >= 0 && options[selectedIndex]?.disabled !== true
      ? selectedIndex
      : options.findIndex((option) => option.disabled !== true);

  const onKeyDown = (event: KeyboardEvent<HTMLButtonElement>, current: T): void => {
    const delta =
      event.key === 'ArrowRight' || event.key === 'ArrowDown'
        ? 1
        : event.key === 'ArrowLeft' || event.key === 'ArrowUp'
          ? -1
          : 0;
    if (delta === 0 || enabled.length === 0) {
      return;
    }
    event.preventDefault();
    const position = enabled.findIndex((option) => option.value === current);
    const next = enabled[(position + delta + enabled.length) % enabled.length];
    if (next !== undefined) {
      onChange(next.value);
      refs.current[options.indexOf(next)]?.focus();
    }
  };

  const classes = ['segmented'];
  if (dense) {
    classes.push('segmented--dense');
  }
  if (allDisabled) {
    classes.push('segmented--disabled');
  }
  if (className !== undefined) {
    classes.push(className);
  }
  return (
    <div
      className={classes.join(' ')}
      role="radiogroup"
      aria-label={ariaLabel}
      aria-disabled={allDisabled || undefined}
      data-testid={testId}
    >
      {options.map((option, index) => {
        const checked = option.value === value;
        const disabled = allDisabled || option.disabled === true;
        const button = (
          <button
            key={option.value}
            ref={(element) => {
              refs.current[index] = element;
            }}
            type="button"
            role="radio"
            aria-checked={checked}
            aria-disabled={disabled || undefined}
            tabIndex={index === focusIndex ? 0 : -1}
            className={`segmented__option${checked ? ' segmented__option--checked' : ''}`}
            onClick={() => {
              if (!disabled && !checked) {
                onChange(option.value);
              }
            }}
            onKeyDown={(event) => {
              onKeyDown(event, option.value);
            }}
            data-testid={option['data-testid']}
          >
            {option.label}
          </button>
        );
        return disabled && !allDisabled && option.disabledReason !== undefined ? (
          <Hint key={option.value} title={option.disabledReason}>
            {button}
          </Hint>
        ) : (
          button
        );
      })}
    </div>
  );
}
