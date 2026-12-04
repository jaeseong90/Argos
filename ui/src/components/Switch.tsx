// SPDX-License-Identifier: Apache-2.0
//
// A single on/off choice (docs/15 §13.1, ADR-0010 C-271): a switch with its label, instead of a
// lone segment button or a toggle styled like a tab ("Compare with 7 days ago", "Highlight the
// critical path"). role="switch" with aria-checked; the label is the button's name, so a click on
// the text toggles too. Choices between named options use Segmented.
//
//   <Switch checked={baselineOn} onChange={setBaselineOn} label={label} />
import type { ReactNode } from 'react';

import './controls.css';

export interface SwitchProps {
  readonly checked: boolean;
  readonly onChange: (checked: boolean) => void;
  /** Visible label after the switch (also its accessible name). */
  readonly label: ReactNode;
  readonly disabled?: boolean;
  /** Smaller track for dense toolbars. */
  readonly dense?: boolean;
  readonly className?: string;
  readonly 'data-testid'?: string;
}

/** On/off switch with a label. */
export function Switch({
  checked,
  onChange,
  label,
  disabled = false,
  dense = false,
  className,
  'data-testid': testId,
}: SwitchProps) {
  const classes = ['switch'];
  if (dense) {
    classes.push('switch--dense');
  }
  if (className !== undefined) {
    classes.push(className);
  }
  return (
    <button
      type="button"
      role="switch"
      aria-checked={checked}
      disabled={disabled}
      className={classes.join(' ')}
      onClick={() => {
        onChange(!checked);
      }}
      data-testid={testId}
    >
      <span className="switch__track" aria-hidden="true">
        <span className="switch__thumb" />
      </span>
      <span className="switch__label">{label}</span>
    </button>
  );
}
