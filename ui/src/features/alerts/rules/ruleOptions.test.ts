// SPDX-License-Identifier: Apache-2.0
//
// The outage preparedness options of a rule (ADR-0010 C-285 (3), (6), (7)): the renotification
// limit (0 to 100, 0 = no limit), the automatic evidence on a critical firing (not for server
// self rules) and the incident declaration, through the form, the request and back; the stuck
// request metric in the catalog.
import { describe, expect, it } from 'vitest';

import { METRIC_CATALOG } from './metricCatalog';
import { emptyForm, formFromRule, toRequest, validateForm, type RuleForm } from './ruleForm';
import { ruleBody } from './testing/fixtures';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'F-U09' };

function form(overrides: Partial<RuleForm> = {}): RuleForm {
  return { ...emptyForm(1), ...overrides };
}

describe('rule preparedness options (ADR-0010 C-285)', () => {
  it('T-UI-106a a new rule has no renotification limit, no automatic evidence and no incident', () => {
    const f = emptyForm(1);
    expect([f.renotifyMax, f.onFireCapture, f.declareIncident]).toEqual(['0', 'none', 'off']);
  });

  it('T-UI-106a the renotification limit is 0 to 100 and evidence is not for server rules', () => {
    expect(validateForm(form({ renotifyMax: '100' })).renotify_max).toBeUndefined();
    expect(validateForm(form({ renotifyMax: '101' })).renotify_max).toBe('outOfRange');
    expect(validateForm(form({ renotifyMax: '-1' })).renotify_max).toBe('outOfRange');
    expect(validateForm(form({ renotifyMax: 'x' })).renotify_max).toBe('outOfRange');
    expect(
      validateForm(form({ onFireCapture: 'thread_dump', targetType: 'server' })).on_fire_capture,
    ).toBe('notForTarget');
    expect(validateForm(form({ onFireCapture: 'thread_dump' })).on_fire_capture).toBeUndefined();
  });

  it('T-UI-106a the options go into the request and come back from a stored rule', () => {
    const request = toRequest(
      form({
        renotifyMax: '5',
        onFireCapture: 'thread_dump_and_histogram',
        declareIncident: 'on_critical',
      }),
    );
    expect(request).toMatchObject({
      renotify_max: 5,
      on_fire_capture: 'thread_dump_and_histogram',
      declare_incident: 'on_critical',
    });
    const back = formFromRule({
      ...ruleBody(),
      renotify_max: 3,
      on_fire_capture: 'thread_dump',
      declare_incident: 'on_critical',
    });
    expect([back.renotifyMax, back.onFireCapture, back.declareIncident]).toEqual([
      '3',
      'thread_dump',
      'on_critical',
    ]);
  });

  it('T-UI-106a the stuck request metric is the longest active request in milliseconds', () => {
    expect(METRIC_CATALOG.active_longest_ms).toMatchObject({
      unit: 'ms',
      targets: ['app', 'instance'],
    });
  });
});
