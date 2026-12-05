// SPDX-License-Identifier: Apache-2.0
//
// T-UI-095e: a value and its change in a table cell keep the values of a column right-aligned
// (readability audit X-04): the change sits in a slot of fixed width, also when a row has none.
import { render, screen } from '@testing-library/react';
import { describe, expect, it } from 'vitest';

import { DELTA_SLOT_PX, DeltaValue, ValueWithDelta } from './DeltaValue';
import { withI18n } from './testing/withI18n';
import { ValueText } from './ValueText';

/** Requirement of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'F-U16' };

describe('ValueWithDelta (X-04)', () => {
  it('T-UI-095e puts the change in the fixed slot after the value, empty slot without a change', () => {
    render(
      <>
        <ValueWithDelta value={<ValueText value={72230} unit="count" />} data-testid="with">
          <DeltaValue value={-0.04} goodWhen="neutral" />
        </ValueWithDelta>
        <ValueWithDelta value={<ValueText value={512} unit="count" />} data-testid="without" />
      </>,
      { wrapper: withI18n('en') },
    );
    const withChange = screen.getByTestId('with');
    expect(withChange).toHaveClass('value-with-delta');
    expect(withChange.querySelector('.value-with-delta__value')).toHaveTextContent('72,230');
    const slot = withChange.querySelector('.delta-slot');
    expect(slot).not.toBeNull();
    expect(slot).toHaveTextContent('−4%');
    // The value comes first, the slot last, so the value column ends at the same x on every row.
    expect(withChange.lastElementChild).toBe(slot);
    const empty = screen.getByTestId('without').querySelector('.delta-slot');
    expect(empty).not.toBeNull();
    expect(empty?.textContent).toBe('');
    expect(DELTA_SLOT_PX).toBe(64);
  });
});
