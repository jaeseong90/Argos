// SPDX-License-Identifier: Apache-2.0
//
// T-UI-080a: the routing editors' model (docs/15 §9.9, ADR-0010 C-274): matcher rows ↔ requests,
// the client checks that mirror the server's RoutingCodec (label keys, operators, limits, glob
// length, renotify), the server detail mapping, the recommended inhibition, the reorder helper and
// the rule labels' checks.
import { describe, expect, it } from 'vitest';

import type { AlertInhibition, AlertPolicy } from '../../../api/alertRouting';
import { ApiError } from '../../../api/errors';
import { untrusted } from '../../../api/untrusted';

import {
  emptyPolicyForm,
  hasRecommended,
  inhibitionRequest,
  labelRowsError,
  labelRowsOf,
  labelsOf,
  moved,
  policyFormOf,
  policyRequest,
  recommendedInhibition,
  routingErrorOf,
  serverErrors,
  splitList,
  validateInhibitionForm,
  validatePolicyForm,
  type PolicyForm,
} from './routingModel';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'F-S17' };

function policy(overrides: Partial<AlertPolicy> = {}): AlertPolicy {
  return {
    policy_id: 'p-1',
    position: 0,
    name: untrusted('payments'),
    enabled: true,
    matchers: [
      { label: untrusted('team'), op: '=', value: untrusted('payments'), values: null },
      {
        label: untrusted('env'),
        op: 'in',
        value: null,
        values: [untrusted('prod'), untrusted('stage')],
      },
    ],
    channels: ['c-1'],
    teams: [],
    users: [],
    continue: true,
    group_by: ['app', 'team'],
    renotify_interval: '15m',
    renotify_max: 0,
    escalation: [],
    version: 1,
    created_at: null,
    updated_at: null,
    updated_by_name: null,
    ...overrides,
  };
}

describe('T-UI-080a policy form ↔ request', () => {
  it('round-trips a saved policy: matchers (in values comma separated), channels, continue, group_by, renotify', () => {
    const form = policyFormOf(policy());
    expect(form.matchers).toEqual([
      { label: 'team', op: '=', value: 'payments' },
      { label: 'env', op: 'in', value: 'prod, stage' },
    ]);
    expect(form.groupBy).toBe('app, team');
    expect(policyRequest(form)).toEqual({
      name: 'payments',
      enabled: true,
      matchers: [
        { label: 'team', op: '=', value: 'payments' },
        { label: 'env', op: 'in', values: ['prod', 'stage'] },
      ],
      channels: ['c-1'],
      teams: [],
      users: [],
      continue: true,
      group_by: ['app', 'team'],
      renotify_interval: '15m',
      renotify_max: 0,
      escalation: [],
    });
  });

  it('leaves out empty rows, an empty group_by (default grouping) and an empty renotify (the rule interval)', () => {
    const form: PolicyForm = { ...emptyPolicyForm(), name: ' catch-all ' };
    expect(policyRequest(form)).toEqual({
      name: 'catch-all',
      enabled: true,
      matchers: [],
      channels: [],
      teams: [],
      users: [],
      continue: false,
      // 0 = no renotification limit; no escalation steps (ADR-0010 C-285 (3)).
      renotify_max: 0,
      escalation: [],
    });
    expect(splitList(' a, ,b , a ')).toEqual(['a', 'b']);
  });

  it('T-UI-099d keeps the team and user targets and checks their limits (10 teams, 20 users)', () => {
    const form: PolicyForm = {
      ...emptyPolicyForm(),
      name: 'people',
      teams: ['t-1'],
      users: ['u-1', 'u-2'],
    };
    expect(policyRequest(form)).toMatchObject({ teams: ['t-1'], users: ['u-1', 'u-2'] });
    expect(policyFormOf({ ...policy(), teams: ['t-9'], users: ['u-9'] })).toMatchObject({
      teams: ['t-9'],
      users: ['u-9'],
    });
    const many = (prefix: string, n: number) =>
      Array.from({ length: n }, (_, i) => `${prefix}-${String(i)}`);
    expect(
      validatePolicyForm({ ...form, teams: many('t', 11), users: many('u', 21) }, null),
    ).toEqual({ teams: 'tooMany', users: 'tooMany' });
    expect(routingErrorOf('team_not_found')).toBe('teamMissing');
    expect(routingErrorOf('user_not_found')).toBe('userMissing');
  });
});

describe('T-UI-080a client checks (server RoutingCodec)', () => {
  it('names, label keys, values, glob length, in values, matcher count, channels, group_by and renotify', () => {
    const base = { ...emptyPolicyForm(), name: 'p' };
    expect(validatePolicyForm(base, ['c-1'])).toEqual({});
    expect(validatePolicyForm({ ...base, name: ' ' }, null)).toEqual({ name: 'required' });
    const errors = validatePolicyForm(
      {
        ...base,
        matchers: [
          { label: 'Team', op: '=', value: 'x' },
          { label: 'app', op: 'glob', value: 'x'.repeat(65) },
          { label: 'env', op: 'in', value: ' , ' },
          { label: 'tier', op: '=', value: '' },
        ],
        channels: ['gone'],
        groupBy: 'app, Bad',
        renotify: '1m',
      },
      ['c-1'],
    );
    expect(errors).toEqual({
      'matchers[0].label': 'labelKey',
      'matchers[1].value': 'globLength',
      'matchers[2].value': 'required',
      'matchers[3].value': 'required',
      channels: 'channelMissing',
      group_by: 'labelKey',
      renotify_interval: 'outOfRange',
    });
    const nine = Array.from({ length: 9 }, (_, i) => ({
      label: `k${String(i)}`,
      op: '=' as const,
      value: 'v',
    }));
    expect(validatePolicyForm({ ...base, matchers: nine }, null).matchers).toBe('tooMany');
    expect(
      validatePolicyForm(
        {
          ...base,
          matchers: [
            {
              label: 'env',
              op: 'in',
              value: Array.from({ length: 21 }, (_, i) => `v${String(i)}`).join(','),
            },
          ],
        },
        null,
      )['matchers[0].value'],
    ).toBe('tooMany');
    expect(validatePolicyForm({ ...base, renotify: '0s' }, null)).toEqual({});
    expect(validatePolicyForm({ ...base, renotify: 'soon' }, null).renotify_interval).toBe(
      'duration',
    );
  });

  it('an inhibition rule needs one source and one target condition', () => {
    expect(
      validateInhibitionForm({
        name: 'x',
        enabled: true,
        source: [{ label: '', op: '=', value: '' }],
        target: [],
        equal: 'app, Env',
      }),
    ).toEqual({ source: 'required', target: 'required', equal: 'labelKey' });
  });

  it('maps the server details to the fields (values → the row value field)', () => {
    const error = new ApiError({
      kind: 'http',
      status: 400,
      code: 'invalid_request',
      message: 'x',
      details: [
        { field: 'matchers[1].values', reason: 'too_many' },
        { field: 'channels', reason: 'channel_not_found' },
        { field: 'name', reason: 'length' },
      ],
    });
    expect(serverErrors(error)).toEqual({
      'matchers[1].value': 'tooMany',
      channels: 'channelMissing',
      name: 'length',
    });
  });
});

describe('T-UI-080a recommended inhibition, order and rule labels', () => {
  it('the recommended rule: instance DOWN holds the other alerts of the same app, env and instance', () => {
    const rule = recommendedInhibition('down');
    expect(rule).toEqual({
      name: 'down',
      enabled: true,
      source: [{ label: 'metric', op: '=', value: 'instance_state' }],
      target: [{ label: 'metric', op: '!=', value: 'instance_state' }],
      equal: ['app', 'env', 'instance'],
    });
    const stored: AlertInhibition = {
      inhibition_id: 'i-1',
      name: untrusted('down'),
      enabled: true,
      source: [
        { label: untrusted('metric'), op: '=', value: untrusted('instance_state'), values: null },
      ],
      target: [
        { label: untrusted('metric'), op: '!=', value: untrusted('instance_state'), values: null },
      ],
      equal: ['app', 'env', 'instance'],
      version: 1,
      created_at: null,
      updated_at: null,
      updated_by_name: null,
    };
    expect(hasRecommended([stored])).toBe(true);
    expect(hasRecommended([{ ...stored, equal: ['app'] }])).toBe(false);
    expect(
      inhibitionRequest({ name: 'x', enabled: false, source: [], target: [], equal: '' }).equal,
    ).toEqual([]);
  });

  it('moves a policy one place and leaves the ends unchanged', () => {
    expect(moved(['a', 'b', 'c'], 2, -1)).toEqual(['a', 'c', 'b']);
    expect(moved(['a', 'b', 'c'], 0, 1)).toEqual(['b', 'a', 'c']);
    expect(moved(['a', 'b', 'c'], 0, -1)).toEqual(['a', 'b', 'c']);
    expect(moved(['a', 'b', 'c'], 2, 1)).toEqual(['a', 'b', 'c']);
  });

  it('rule labels: key syntax, built-in names reserved, each key once, values 1 to 64, at most 10', () => {
    expect(labelRowsError([{ key: 'team', value: 'payments' }])).toBeNull();
    expect(labelRowsError([{ key: 'Team', value: 'x' }])).toBe('labelKey');
    expect(labelRowsError([{ key: 'severity', value: 'x' }])).toBe('labelReserved');
    expect(
      labelRowsError([
        { key: 'team', value: 'a' },
        { key: 'team', value: 'b' },
      ]),
    ).toBe('labelDuplicate');
    expect(labelRowsError([{ key: 'team', value: 'x'.repeat(65) }])).toBe('labelValue');
    expect(labelRowsError([{ key: 'team', value: '' }])).toBe('labelValue');
    expect(
      labelRowsError(Array.from({ length: 11 }, (_, i) => ({ key: `k${String(i)}`, value: 'v' }))),
    ).toBe('tooMany');
    expect(labelRowsError([{ key: '', value: '' }])).toBeNull();
    expect(
      labelsOf([
        { key: ' team ', value: 'a' },
        { key: '', value: '' },
      ]),
    ).toEqual({ team: 'a' });
    expect(labelRowsOf({ tier: '1', app_role: 'x' })).toEqual([
      { key: 'app_role', value: 'x' },
      { key: 'tier', value: '1' },
    ]);
  });
});
