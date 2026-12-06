// SPDX-License-Identifier: Apache-2.0
//
// Escalation steps of policies and team notification settings (ADR-0010 C-285 (3)): the form
// checks mirror the server's (5 to 1,440 minutes, rising from step to step, at most 3 or 2 steps,
// 10 channels, 10 teams, 20 users), a new step comes 15 minutes after the last, and stored steps
// round-trip through the form.
import { describe, expect, it } from 'vitest';

import { checkRows, nextRow, rowsOf, stepsOf, type EscalationRow } from './escalation';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'F-S26' };

function row(afterMinutes: string, overrides: Partial<EscalationRow> = {}): EscalationRow {
  return {
    afterMinutes,
    includeWarn: false,
    channels: ['c-1'],
    teams: [],
    users: [],
    ...overrides,
  };
}

describe('escalation steps (ADR-0010 C-285 (3))', () => {
  it('T-UI-105a accepts rising steps within 5 to 1,440 minutes', () => {
    expect(checkRows([row('5'), row('30'), row('1440')], 3)).toEqual({});
    expect(checkRows([], 3)).toEqual({});
  });

  it('T-UI-105a names the field of each problem the server would reject', () => {
    expect(checkRows([row('4')], 3)).toEqual({ 'escalation[0].after_minutes': 'outOfRange' });
    expect(checkRows([row('1441')], 3)).toEqual({ 'escalation[0].after_minutes': 'outOfRange' });
    expect(checkRows([row('ten')], 3)).toEqual({ 'escalation[0].after_minutes': 'outOfRange' });
    expect(checkRows([row('30'), row('30')], 3)).toEqual({
      'escalation[1].after_minutes': 'notAscending',
    });
    expect(checkRows([row('30'), row('15')], 3)).toEqual({
      'escalation[1].after_minutes': 'notAscending',
    });
    // A team has at most two steps, a policy three.
    expect(checkRows([row('5'), row('10'), row('15')], 2)).toEqual({ escalation: 'tooMany' });
    const many = (n: number, prefix: string) =>
      Array.from({ length: n }, (_, i) => `${prefix}-${String(i)}`);
    expect(
      checkRows(
        [row('5', { channels: many(11, 'c'), teams: many(11, 't'), users: many(21, 'u') })],
        3,
      ),
    ).toEqual({
      'escalation[0].channels': 'tooMany',
      'escalation[0].teams': 'tooMany',
      'escalation[0].users': 'tooMany',
    });
  });

  it('T-UI-105a a new step comes 15 minutes after the last, at most 1,440, critical only', () => {
    expect(nextRow([])).toEqual(row('15', { channels: [] }));
    expect(nextRow([row('30')]).afterMinutes).toBe('45');
    expect(nextRow([row('1430')]).afterMinutes).toBe('1440');
    expect(nextRow([row('30')]).includeWarn).toBe(false);
  });

  it('T-UI-105a stored steps round-trip through the form rows', () => {
    const stored = [
      { after_minutes: 15, include_warn: null, channels: ['c-1'], teams: null, users: ['u-1'] },
      { after_minutes: 60, include_warn: true, channels: [], teams: ['t-1'], users: [] },
    ];
    const rows = rowsOf(stored);
    expect(rows[0]).toEqual({
      afterMinutes: '15',
      includeWarn: false,
      channels: ['c-1'],
      teams: [],
      users: ['u-1'],
    });
    expect(stepsOf(rows)).toEqual([
      { after_minutes: 15, include_warn: false, channels: ['c-1'], teams: [], users: ['u-1'] },
      { after_minutes: 60, include_warn: true, channels: [], teams: ['t-1'], users: [] },
    ]);
    expect(rowsOf(null)).toEqual([]);
  });
});
