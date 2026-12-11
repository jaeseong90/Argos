// SPDX-License-Identifier: Apache-2.0
//
// URL state of the live console `/live` (docs/15 §9.24, docs/14 §6, ADR-0011 C-329 (1)). Built from
// the shared field kinds of urlState.ts in a file of its own (like viewsUrlState.ts), so the screen
// adds its keys without touching the others:
//   apps   the chosen applications, comma-separated ids (at most 12, no repeats); absent = the
//          default choice (every visible application by recent TPS, the first 12)
//   lines  the live lines per application (`apps`, default) or one total line (`total`)
//   color  the live XLog points by status (default) or by application (`app`)
// plus the global keys (env, kiosk, ...). Invalid ids or more than 12 are reported (restore notice)
// and the valid ones are kept.
import { z } from '../app/zod';

import {
  CommonQ,
  enumField,
  type UrlField,
  type UrlIssue,
  type UrlSchema,
  type UrlStateOf,
} from './urlState';

/** Applications of the console at most (the `pulse` subscription limit, docs/14 §5.3). */
export const LIVE_MAX_APPS = 12;

const APP_ID = /^[1-9]\d{0,9}$/;
const APP_ID_MAX = 2_147_483_647;

export interface ParsedAppIds {
  /** The valid ids in URL order, without repeats, at most 12. */
  readonly ids: readonly number[];
  /** Why something was left out: `invalid` (not an id), `too_many` (more than 12), or none. */
  readonly problem: 'invalid' | 'too_many' | null;
}

/** Parses `3,5,7`: positive ids below 2^31, repeats dropped, the first 12 kept. */
export function parseAppIds(text: string): ParsedAppIds {
  const ids: number[] = [];
  let problem: ParsedAppIds['problem'] = null;
  for (const part of text.split(',')) {
    const value = APP_ID.test(part) ? Number(part) : Number.NaN;
    if (!Number.isInteger(value) || value > APP_ID_MAX) {
      problem ??= 'invalid';
      continue;
    }
    if (ids.includes(value)) {
      continue;
    }
    if (ids.length >= LIVE_MAX_APPS) {
      problem ??= 'too_many';
      continue;
    }
    ids.push(value);
  }
  return { ids, problem };
}

/** The `apps` key: the chosen ids, or undefined for the default choice. */
export function appIdsField(key = 'apps'): UrlField<readonly number[] | undefined> {
  const schema = z.array(z.number().int().positive().max(APP_ID_MAX)).max(LIVE_MAX_APPS);
  return {
    schema: schema.optional(),
    defaultValue: undefined,
    owns: (k) => k === key,
    parse(params) {
      const all = params.getAll(key);
      const raw = all[0];
      if (raw === undefined) {
        return { value: undefined, issues: [] };
      }
      const { ids, problem } = parseAppIds(raw);
      const issues: UrlIssue[] = [];
      if (all.length > 1 || problem === 'invalid') {
        issues.push({ key, reason: 'invalid' });
      } else if (problem === 'too_many') {
        issues.push({ key, reason: 'too_many' });
      }
      return { value: ids.length === 0 ? undefined : ids, issues };
    },
    write: (value) =>
      value === undefined || value.length === 0
        ? []
        : [[key, value.slice(0, LIVE_MAX_APPS).map(String).join(',')]],
  };
}

export const LIVE_LINE_MODES = ['apps', 'total'] as const;
export type LiveLineMode = (typeof LIVE_LINE_MODES)[number];
/** Colours of the live XLog points: by status (default) or by application. */
export const LIVE_COLOR_MODES = ['status', 'app'] as const;
export type LiveColorMode = (typeof LIVE_COLOR_MODES)[number];

export const LiveQ = {
  ...CommonQ,
  apps: appIdsField(),
  lines: enumField('lines', LIVE_LINE_MODES, 'apps'),
  color: enumField('color', LIVE_COLOR_MODES, 'status'),
} as const satisfies UrlSchema;

export type LiveState = UrlStateOf<typeof LiveQ>;
