// SPDX-License-Identifier: Apache-2.0
//
// URL state of the live console (docs/15 §9.24, ADR-0011 C-329 (1)) and its application choice:
// the `apps` key keeps up to 12 valid ids in order without repeats and reports the rest (T-UI-555);
// without it the console shows every visible application by recent TPS, the first 12, and says it
// cut the list; chosen ids the viewer cannot see are left out and reported (T-UI-556).
import { describe, expect, it } from 'vitest';

import { untrusted } from '../api/untrusted';
import { defaultLiveApps, liveAppChoice } from '../features/live/appSelection';

import { LIVE_MAX_APPS, LiveQ, parseAppIds } from './liveUrlState';
import { defaultState, parseUrl, writeQuery } from './urlState';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'C-329' };

describe('live URL state (T-UI-555)', () => {
  it('T-UI-555 reads `apps` as ordered positive ids without repeats and writes them back unchanged', () => {
    const parsed = parseUrl(LiveQ, '?apps=7,3,7,12&lines=total');
    expect(parsed.state.apps).toEqual([7, 3, 12]);
    expect(parsed.state.lines).toBe('total');
    expect(parsed.issues).toEqual([]);
    expect(parsed.canonical).toContain('apps=7,3,12');
    expect(parsed.canonical).toContain('lines=total');
    // Defaults: no `apps` (the default choice), lines per application; neither is written.
    const fresh = parseUrl(LiveQ, '');
    expect(fresh.state.apps).toBeUndefined();
    expect(fresh.state.lines).toBe('apps');
    expect(writeQuery(LiveQ, defaultState(LiveQ))).not.toMatch(/apps=|lines=/);
  });

  it('T-UI-555 keeps the valid ids and reports invalid ones, more than 12 and a repeated key', () => {
    const invalid = parseUrl(LiveQ, '?apps=1,x,-2,0,3.5,2');
    expect(invalid.state.apps).toEqual([1, 2]);
    expect(invalid.issues).toEqual([{ key: 'apps', reason: 'invalid' }]);
    const many = Array.from({ length: 15 }, (_, i) => String(i + 1)).join(',');
    const tooMany = parseUrl(LiveQ, `?apps=${many}`);
    expect(tooMany.state.apps).toHaveLength(LIVE_MAX_APPS);
    expect(tooMany.state.apps?.[11]).toBe(12);
    expect(tooMany.issues).toEqual([{ key: 'apps', reason: 'too_many' }]);
    const nothing = parseUrl(LiveQ, '?apps=abc');
    expect(nothing.state.apps).toBeUndefined();
    expect(nothing.issues).toEqual([{ key: 'apps', reason: 'invalid' }]);
    expect(parseUrl(LiveQ, '?apps=1&apps=2').issues).toEqual([{ key: 'apps', reason: 'invalid' }]);
    // Ids up to 2^31 − 1 only (the server's app ids are int32).
    expect(parseAppIds('2147483647,2147483648')).toEqual({ ids: [2147483647], problem: 'invalid' });
    expect(parseUrl(LiveQ, '?lines=nope').state.lines).toBe('apps');
  });
});

describe('live application choice (T-UI-556)', () => {
  const app = (id: number, name: string, tps: number | null) => ({
    app_id: id,
    name: untrusted(name),
    tps,
  });

  it('T-UI-556 shows the visible applications by recent TPS (then name), the first 12, and says when it cut', () => {
    const apps = Array.from({ length: 14 }, (_, i) => app(i + 1, `app-${String(i + 1)}`, i));
    const choice = defaultLiveApps(apps);
    expect(choice.appIds).toEqual([14, 13, 12, 11, 10, 9, 8, 7, 6, 5, 4, 3]);
    expect(choice.truncated).toBe(true);
    const few = defaultLiveApps([app(1, 'b', 1), app(2, 'a', 1), app(3, 'c', null)]);
    expect(few).toEqual({ appIds: [2, 1, 3], truncated: false });
  });

  it('T-UI-556 keeps the chosen order, leaves out ids the viewer cannot see and reports them', () => {
    const visible = [app(1, 'a', 5), app(2, 'b', 9)];
    const chosen = liveAppChoice([2, 99, 1], visible);
    expect(chosen).toEqual({ appIds: [2, 1], truncated: false, unknown: [99], chosen: true });
    const fallback = liveAppChoice(undefined, visible);
    expect(fallback).toEqual({ appIds: [2, 1], truncated: false, unknown: [], chosen: false });
  });
});
