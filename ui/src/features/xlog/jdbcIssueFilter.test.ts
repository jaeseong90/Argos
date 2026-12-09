// SPDX-License-Identifier: Apache-2.0
//
// T-UI-383 (docs/14 §4.5, §4.6, docs/15 §9.7, ADR-0011 C-310): the XLog filter `f.jdbc_issue`
// (true or a kind name) goes to the points request, the summary and the transaction search as
// `jdbc_issue`; another value is not applied; its chip names the kind; the live view keeps only the
// pushed points whose `jdbc_issues` bits have the kind.
import { describe, expect, it } from 'vitest';

import {
  jdbcIssueMask,
  toTransactionSearchRequest,
  toXlogPointFilters,
  type XLogSearchQuery,
} from '../../api/transactionSearch';
import { untrusted } from '../../api/untrusted';
import enCommon from '../../locales/en/common.json';
import type { Filter } from '../../state/urlState';

import { xlogFilterValueLabel } from './chipLabels';
import { livePointAccepts } from './live/XLogLiveController';
import type { SummaryDictionary } from './summary/summaryModel';

/** Requirement of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'C-310' };

const HOUR = Math.floor(Date.now() / 3_600_000) * 3_600_000;

function f(value: string): Filter {
  return { field: 'jdbc_issue', op: 'eq', value: untrusted(value) };
}

function query(filters: Filter[]): XLogSearchQuery {
  return {
    time: { kind: 'absolute', from: HOUR - 3_600_000, to: HOUR },
    kind: 'HTTP',
    filters,
    sort: undefined,
    sel: undefined,
  };
}

const DICTIONARY: SummaryDictionary = {
  services: [],
  instances: [],
  errorClasses: null,
  serviceIds: [],
  instanceIds: [],
};

describe('XLog jdbc_issue filter (ADR-0011 C-310)', () => {
  it('T-UI-383 a kind or true goes to the points, summary and search requests', () => {
    expect(toXlogPointFilters([f('fetch_excess')])).toMatchObject({
      jdbcIssue: 'fetch_excess',
      unapplied: [],
      empty: false,
    });
    expect(toXlogPointFilters([f('true')]).jdbcIssue).toBe('true');
    const search = toTransactionSearchRequest(1, query([f('commit_missing')]));
    expect(search.body.filters).toMatchObject({ jdbc_issue: 'commit_missing' });
    expect(search.unapplied).toEqual([]);
  });

  it('T-UI-383 another value is not applied (the chip says so) and asks nothing', () => {
    const points = toXlogPointFilters([f('connection_leaked')]);
    expect(points.jdbcIssue).toBeUndefined();
    expect(points.unapplied.map((u) => u.reason)).toEqual(['invalid_value']);
    expect(toTransactionSearchRequest(1, query([f('false')])).body.filters?.jdbc_issue).toBe(
      undefined,
    );
  });

  it('T-UI-383 the chip names the kind with the translated label', () => {
    const label = xlogFilterValueLabel(DICTIONARY, new Map(), (value) =>
      value === 'true'
        ? enCommon.term.jdbcIssue.any
        : ((enCommon.term.jdbcIssue.kind as Record<string, string>)[value] ?? value),
    );
    expect(label(f('commit_missing'))).toBe(enCommon.term.jdbcIssue.kind.commit_missing);
    expect(label(f('true'))).toBe(enCommon.term.jdbcIssue.any);
    // Without a translator the value stays the key (other screens).
    expect(xlogFilterValueLabel(DICTIONARY, new Map())(f('true'))).toBeNull();
  });

  it('T-UI-383 the live view keeps the pushed points with the kind bit', () => {
    expect(jdbcIssueMask('connection_not_closed')).toBe(0x01);
    expect(jdbcIssueMask('connection_held_long')).toBe(0x20);
    expect(jdbcIssueMask('true')).toBe(0x3f);
    expect(livePointAccepts({ jdbcIssue: 'connection_not_closed' }, 10, 0, 0x21)).toBe(true);
    expect(livePointAccepts({ jdbcIssue: 'fetch_excess' }, 10, 0, 0x21)).toBe(false);
    expect(livePointAccepts({ jdbcIssue: 'true' }, 10, 0, 0)).toBe(false);
    expect(livePointAccepts({ jdbcIssue: 'true' }, 10, 0, 0x08)).toBe(true);
    // A push without the column (an older server or no issue) has no bits.
    expect(livePointAccepts({ jdbcIssue: 'true' }, 10, 0)).toBe(false);
    expect(livePointAccepts({}, 10, 0)).toBe(true);
  });
});
