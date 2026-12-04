// SPDX-License-Identifier: Apache-2.0
//
// Groups of the alert rule list (ADR-0010 C-271): one per application and environment, the server's
// rules last, firing groups first; counts of firing, channel-less and disabled rules; which groups
// start open.
import { describe, expect, it } from 'vitest';

import { untrusted } from '../../../api/untrusted';

import { groupRules, hasNoChannel, openByDefault } from './ruleGroups';
import { ruleBody } from './testing/fixtures';

/** Requirement of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'F-U09' };

const NAMES = new Map([
  [1, 'order-api'],
  [2, 'billing'],
]);
const appName = (id: number): string | undefined => NAMES.get(id);

function rule(
  id: string,
  appId: number | null,
  env: string | null,
  extra: Partial<Parameters<typeof ruleBody>[0]> = {},
) {
  return ruleBody({
    rule_id: id,
    target:
      appId === null
        ? { app_id: null, env: null, type: 'server', ids: [] }
        : { app_id: appId, env: env === null ? null : untrusted(env), type: 'app', ids: [] },
    ...extra,
  });
}

describe('rule groups', () => {
  it('groups by application and environment, by name, the server last', () => {
    const groups = groupRules(
      [
        rule('a', null, null),
        rule('b', 1, 'prod'),
        rule('c', 2, 'prod'),
        rule('d', 1, 'prod'),
        rule('e', 1, null),
      ],
      new Set(),
      appName,
    );
    expect(groups.map((group) => [group.key, group.rules.map((r) => r.rule_id)])).toEqual([
      ['app:2:prod', ['c']],
      ['app:1:*', ['e']],
      ['app:1:prod', ['b', 'd']],
      ['server', ['a']],
    ]);
    expect(groups[3]?.kind).toBe('server');
    expect(groups[1]?.env).toBeNull();
  });

  it('puts firing groups first and counts firing, channel-less and disabled rules', () => {
    const noChannels = { channels: { warn: [], critical: [] } };
    const groups = groupRules(
      [
        rule('a', 1, 'prod', noChannels),
        rule('b', 2, 'prod', { enabled: false }),
        rule('c', 2, 'prod', noChannels),
      ],
      new Set(['c']),
      appName,
    );
    expect(groups[0]).toMatchObject({
      key: 'app:2:prod',
      firing: 1,
      withoutChannel: 1,
      disabled: 1,
    });
    expect(groups[1]).toMatchObject({
      key: 'app:1:prod',
      firing: 0,
      withoutChannel: 1,
      disabled: 0,
    });
    expect(hasNoChannel(rule('x', 1, 'prod', noChannels))).toBe(true);
    expect(hasNoChannel(rule('y', 1, 'prod'))).toBe(false);
  });

  it('opens every group of a short list, only firing ones of a long list', () => {
    const [quiet] = groupRules([rule('a', 1, 'prod')], new Set(), appName);
    const [firing] = groupRules([rule('b', 1, 'prod')], new Set(['b']), appName);
    if (quiet === undefined || firing === undefined) {
      throw new Error('groups expected');
    }
    expect(openByDefault(quiet, 3, 117)).toBe(true);
    expect(openByDefault(quiet, 12, 30)).toBe(true);
    expect(openByDefault(quiet, 12, 117)).toBe(false);
    expect(openByDefault(firing, 12, 117)).toBe(true);
  });
});
