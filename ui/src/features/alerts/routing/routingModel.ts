// SPDX-License-Identifier: Apache-2.0
//
// The editable state of notification policies and inhibition rules (docs/15 §9.9 routing screen,
// ADR-0010 C-274): matcher rows, form ↔ request conversion and the client checks that mirror the
// server's RoutingCodec (label keys, operators, limits), so the editor shows an error while typing
// and the server's 400 details map to the same fields. Pure functions only (Vitest).
import {
  MATCHER_OPS,
  ROUTING_LIMITS,
  type AlertInhibition,
  type AlertInhibitionRequest,
  type AlertLabelMatcher,
  type AlertLabelMatcherRequest,
  type AlertPolicy,
  type AlertPolicyRequest,
  type MatcherOp,
} from '../../../api/alertRouting';
import { isApiError } from '../../../api/errors';
import {
  checkRows,
  ESCALATION_LIMITS,
  rowsOf,
  stepsOf,
  type EscalationRow,
} from '../common/escalation';

/** A label key: lower case letters, digits and underscores (server AlertLabels.KEY). */
export const LABEL_KEY = /^[a-z_][a-z0-9_]{0,31}$/;

/** The labels the engine sets on every notification (C-274 (1)); a rule label may not use them. */
export const BUILTIN_LABELS = [
  'app',
  'env',
  'app_group',
  'severity',
  'rule',
  'metric',
  'target_type',
  'instance',
  'service',
  'host',
] as const;

/** Grouping of a policy without group_by (the engine's default). */
export const DEFAULT_GROUP_BY = ['app', 'env', 'severity'] as const;

/** One matcher as the editor shows it; `in` values are comma separated. */
export interface MatcherRow {
  readonly label: string;
  readonly op: MatcherOp;
  readonly value: string;
}

export interface PolicyForm {
  readonly name: string;
  readonly enabled: boolean;
  readonly matchers: readonly MatcherRow[];
  readonly channels: readonly string[];
  /** Team targets (ADR-0010 C-284 (5)): each team is notified by its notification settings. */
  readonly teams: readonly string[];
  /** User targets (C-284 (5)): each user gets an e-mail. */
  readonly users: readonly string[];
  readonly continueMatching: boolean;
  /** Comma separated label keys; '' = the default grouping. */
  readonly groupBy: string;
  /** Duration such as 15m, '0s' never; '' = the rule's interval. */
  readonly renotify: string;
  /** Renotifications of the policy's own interval per firing at most, '0' unlimited (C-285 (3)). */
  readonly renotifyMax: string;
  /** Escalation steps (C-285 (3)). */
  readonly escalation: readonly EscalationRow[];
}

export interface InhibitionForm {
  readonly name: string;
  readonly enabled: boolean;
  readonly source: readonly MatcherRow[];
  readonly target: readonly MatcherRow[];
  /** Comma separated label keys. */
  readonly equal: string;
}

/** Error codes of the client checks; the editor translates them. */
export type RoutingError =
  | 'required'
  | 'length'
  | 'labelKey'
  | 'value'
  | 'globLength'
  | 'tooMany'
  | 'duration'
  | 'outOfRange'
  | 'channelMissing'
  | 'teamMissing'
  | 'userMissing'
  | 'invalid';

/** Field ids: `name`, `matchers`, `matchers[2].label`, `source[0].value`, `group_by`, ... */
export type RoutingErrors = Readonly<Record<string, RoutingError>>;

export function emptyMatcher(): MatcherRow {
  return { label: '', op: '=', value: '' };
}

export function emptyPolicyForm(): PolicyForm {
  return {
    name: '',
    enabled: true,
    matchers: [emptyMatcher()],
    channels: [],
    teams: [],
    users: [],
    continueMatching: false,
    groupBy: '',
    renotify: '',
    renotifyMax: '0',
    escalation: [],
  };
}

export function emptyInhibitionForm(): InhibitionForm {
  return {
    name: '',
    enabled: true,
    source: [emptyMatcher()],
    target: [emptyMatcher()],
    equal: 'app, env',
  };
}

/** Comma separated values or label keys, trimmed, empty ones dropped, each once. */
export function splitList(text: string): string[] {
  const out: string[] = [];
  for (const part of text.split(',')) {
    const value = part.trim();
    if (value !== '' && !out.includes(value)) {
      out.push(value);
    }
  }
  return out;
}

export function matcherRowOf(m: AlertLabelMatcher): MatcherRow {
  return {
    label: m.label,
    op: m.op,
    value: m.op === 'in' ? (m.values ?? []).join(', ') : (m.value ?? ''),
  };
}

export function matcherRequest(row: MatcherRow): AlertLabelMatcherRequest {
  return row.op === 'in'
    ? { label: row.label.trim(), op: 'in', values: splitList(row.value) }
    : { label: row.label.trim(), op: row.op, value: row.value };
}

export function policyFormOf(p: AlertPolicy): PolicyForm {
  return {
    name: p.name,
    enabled: p.enabled,
    matchers: p.matchers.map(matcherRowOf),
    channels: [...p.channels],
    teams: [...p.teams],
    users: [...p.users],
    continueMatching: p.continue,
    groupBy: p.group_by === null ? '' : p.group_by.join(', '),
    renotify: p.renotify_interval ?? '',
    renotifyMax: String(p.renotify_max),
    escalation: rowsOf(p.escalation),
  };
}

export function inhibitionFormOf(r: AlertInhibition): InhibitionForm {
  return {
    name: r.name,
    enabled: r.enabled,
    source: r.source.map(matcherRowOf),
    target: r.target.map(matcherRowOf),
    equal: r.equal.join(', '),
  };
}

/** Matcher rows without an entered label are left out of the request. */
function filledMatchers(rows: readonly MatcherRow[]): MatcherRow[] {
  return rows.filter((row) => row.label.trim() !== '' || row.value.trim() !== '');
}

export function policyRequest(form: PolicyForm): AlertPolicyRequest {
  const body: AlertPolicyRequest = {
    name: form.name.trim(),
    enabled: form.enabled,
    matchers: filledMatchers(form.matchers).map(matcherRequest),
    channels: [...form.channels],
    teams: [...form.teams],
    users: [...form.users],
    continue: form.continueMatching,
  };
  if (form.groupBy.trim() !== '') {
    body.group_by = splitList(form.groupBy);
  }
  if (form.renotify.trim() !== '') {
    body.renotify_interval = form.renotify.trim();
  }
  body.renotify_max = Number(form.renotifyMax.trim() === '' ? '0' : form.renotifyMax.trim());
  body.escalation = stepsOf(form.escalation);
  return body;
}

export function inhibitionRequest(form: InhibitionForm): AlertInhibitionRequest {
  return {
    name: form.name.trim(),
    enabled: form.enabled,
    source: filledMatchers(form.source).map(matcherRequest),
    target: filledMatchers(form.target).map(matcherRequest),
    equal: splitList(form.equal),
  };
}

const DURATION = /^(?:\d{1,6}[dhms])+$/;
const DURATION_PART = /(\d{1,6})([dhms])/g;
const UNIT_SECONDS: Readonly<Record<string, number>> = { d: 86_400, h: 3_600, m: 60, s: 1 };

function seconds(text: string): number | null {
  const t = text.trim();
  if (t === '0') {
    return 0;
  }
  if (!DURATION.test(t)) {
    return null;
  }
  let total = 0;
  for (const match of t.matchAll(DURATION_PART)) {
    total += Number(match[1]) * (UNIT_SECONDS[match[2] ?? 's'] ?? 1);
  }
  return total;
}

function codePoints(text: string): number {
  return Array.from(text).length;
}

function hasControl(text: string): boolean {
  for (const ch of text) {
    const code = ch.codePointAt(0) ?? 0;
    if (code < 0x20 || (code >= 0x7f && code < 0xa0)) {
      return true;
    }
  }
  return false;
}

function checkName(errors: Record<string, RoutingError>, name: string): void {
  if (name.trim() === '') {
    errors.name = 'required';
  } else if (name.length > ROUTING_LIMITS.nameChars) {
    errors.name = 'length';
  }
}

function checkMatchers(
  errors: Record<string, RoutingError>,
  field: string,
  rows: readonly MatcherRow[],
  min: number,
): void {
  const filled = filledMatchers(rows);
  if (filled.length > ROUTING_LIMITS.matchers) {
    errors[field] = 'tooMany';
    return;
  }
  if (filled.length < min) {
    errors[field] = 'required';
    return;
  }
  rows.forEach((row, index) => {
    if (row.label.trim() === '' && row.value.trim() === '') {
      return;
    }
    const at = `${field}[${String(index)}]`;
    if (!LABEL_KEY.test(row.label.trim())) {
      errors[`${at}.label`] = 'labelKey';
    }
    if (!MATCHER_OPS.includes(row.op)) {
      errors[`${at}.op`] = 'invalid';
    }
    if (row.op === 'in') {
      const values = splitList(row.value);
      if (values.length === 0) {
        errors[`${at}.value`] = 'required';
      } else if (values.length > ROUTING_LIMITS.inValues) {
        errors[`${at}.value`] = 'tooMany';
      } else if (
        values.some((value) => value.length > ROUTING_LIMITS.matchValueChars || hasControl(value))
      ) {
        errors[`${at}.value`] = 'value';
      }
    } else if (row.value === '') {
      errors[`${at}.value`] = 'required';
    } else if (row.op === 'glob' && codePoints(row.value) > ROUTING_LIMITS.globChars) {
      errors[`${at}.value`] = 'globLength';
    } else if (row.value.length > ROUTING_LIMITS.matchValueChars || hasControl(row.value)) {
      errors[`${at}.value`] = 'value';
    }
  });
}

function checkLabelList(errors: Record<string, RoutingError>, field: string, text: string): void {
  const keys = splitList(text);
  if (keys.length > ROUTING_LIMITS.labelList) {
    errors[field] = 'tooMany';
  } else if (keys.some((key) => !LABEL_KEY.test(key))) {
    errors[field] = 'labelKey';
  }
}

/** Client checks of a policy (the server's RoutingCodec rules). */
export function validatePolicyForm(
  form: PolicyForm,
  knownChannels: readonly string[] | null,
): RoutingErrors {
  const errors: Record<string, RoutingError> = {};
  checkName(errors, form.name);
  checkMatchers(errors, 'matchers', form.matchers, 0);
  if (form.channels.length > ROUTING_LIMITS.channels) {
    errors.channels = 'tooMany';
  } else if (
    knownChannels !== null &&
    form.channels.some((channel) => !knownChannels.includes(channel))
  ) {
    errors.channels = 'channelMissing';
  }
  if (form.teams.length > ROUTING_LIMITS.teams) {
    errors.teams = 'tooMany';
  }
  if (form.users.length > ROUTING_LIMITS.users) {
    errors.users = 'tooMany';
  }
  if (form.groupBy.trim() !== '') {
    checkLabelList(errors, 'group_by', form.groupBy);
  }
  if (form.renotify.trim() !== '') {
    const s = seconds(form.renotify);
    if (s === null) {
      errors.renotify_interval = 'duration';
    } else if (s !== 0 && s < ROUTING_LIMITS.minRenotifyS) {
      errors.renotify_interval = 'outOfRange';
    }
  }
  if (!/^\d{1,3}$/.test(form.renotifyMax.trim()) || Number(form.renotifyMax.trim()) > 100) {
    errors.renotify_max = 'outOfRange';
  }
  for (const [field, e] of Object.entries(
    checkRows(form.escalation, ESCALATION_LIMITS.policySteps),
  )) {
    errors[field] = e === 'tooMany' ? 'tooMany' : 'outOfRange';
  }
  return errors;
}

/** Client checks of an inhibition rule. */
export function validateInhibitionForm(form: InhibitionForm): RoutingErrors {
  const errors: Record<string, RoutingError> = {};
  checkName(errors, form.name);
  checkMatchers(errors, 'source', form.source, 1);
  checkMatchers(errors, 'target', form.target, 1);
  checkLabelList(errors, 'equal', form.equal);
  return errors;
}

/** Error code of a server detail reason (RoutingCodec reasons). */
export function routingErrorOf(reason: string): RoutingError {
  switch (reason) {
    case 'required':
      return 'required';
    case 'length':
      return 'length';
    case 'invalid_key':
      return 'labelKey';
    case 'invalid_value':
      return 'value';
    case 'too_many':
      return 'tooMany';
    case 'invalid_duration':
      return 'duration';
    case 'out_of_range':
      return 'outOfRange';
    case 'channel_not_found':
      return 'channelMissing';
    case 'team_not_found':
      return 'teamMissing';
    case 'user_not_found':
      return 'userMissing';
    default:
      return 'invalid';
  }
}

/**
 * The form field of a server detail field: `matchers[1].values` → `matchers[1].value` (the editor
 * has one value field per row), others as they are.
 */
export function routingFieldOf(field: string): string {
  return field.replace(/\.values$/, '.value');
}

/** The field errors of a server 400 (one detail per field). */
export function serverErrors(error: unknown): RoutingErrors {
  if (!isApiError(error) || error.status !== 400) {
    return {};
  }
  const out: Record<string, RoutingError> = {};
  for (const detail of error.details) {
    if (detail.field !== null) {
      out[routingFieldOf(detail.field)] = routingErrorOf(detail.reason);
    }
  }
  return out;
}

/** True for 400 limit_exceeded (100 policies, 50 inhibition rules). */
export function isLimit(error: unknown): boolean {
  return isApiError(error) && error.code === 'limit_exceeded';
}

/**
 * The recommended inhibition (C-274 (3), docs/15 §9.9): an instance DOWN alert holds the other
 * alerts of the same application, environment and instance.
 */
export function recommendedInhibition(name: string): AlertInhibitionRequest {
  return {
    name,
    enabled: true,
    source: [{ label: 'metric', op: '=', value: 'instance_state' }],
    target: [{ label: 'metric', op: '!=', value: 'instance_state' }],
    equal: ['app', 'env', 'instance'],
  };
}

/** Whether a rule like the recommended one exists already (same conditions and labels). */
export function hasRecommended(rules: readonly AlertInhibition[]): boolean {
  const wanted = recommendedInhibition('');
  return rules.some(
    (rule) =>
      rule.equal.join(',') === wanted.equal?.join(',') &&
      rule.source.length === 1 &&
      rule.target.length === 1 &&
      rule.source[0]?.label === 'metric' &&
      rule.source[0].op === '=' &&
      rule.source[0].value === 'instance_state' &&
      rule.target[0]?.label === 'metric' &&
      rule.target[0].op === '!=' &&
      rule.target[0].value === 'instance_state',
  );
}

/** The ids with the one at `index` moved by `delta` (−1 up, +1 down); unchanged at an edge. */
export function moved(ids: readonly string[], index: number, delta: -1 | 1): string[] {
  const target = index + delta;
  if (index < 0 || index >= ids.length || target < 0 || target >= ids.length) {
    return [...ids];
  }
  const out = [...ids];
  const [item] = out.splice(index, 1);
  if (item !== undefined) {
    out.splice(target, 0, item);
  }
  return out;
}

/** One label of a rule as the editor shows it. */
export interface LabelRow {
  readonly key: string;
  readonly value: string;
}

/** Rule labels at most and value characters (server AlertLabels). */
export const RULE_LABEL_LIMITS = { labels: 10, valueChars: 64 } as const;

export type LabelError = 'labelKey' | 'labelReserved' | 'labelDuplicate' | 'labelValue' | 'tooMany';

/** Client checks of a rule's own labels: the first problem, or null. */
export function labelRowsError(rows: readonly LabelRow[]): LabelError | null {
  const filled = rows.filter((row) => row.key.trim() !== '' || row.value !== '');
  if (filled.length > RULE_LABEL_LIMITS.labels) {
    return 'tooMany';
  }
  const seen = new Set<string>();
  for (const row of filled) {
    const key = row.key.trim();
    if (!LABEL_KEY.test(key)) {
      return 'labelKey';
    }
    if ((BUILTIN_LABELS as readonly string[]).includes(key)) {
      return 'labelReserved';
    }
    if (seen.has(key)) {
      return 'labelDuplicate';
    }
    seen.add(key);
    if (
      row.value === '' ||
      row.value.length > RULE_LABEL_LIMITS.valueChars ||
      hasControl(row.value)
    ) {
      return 'labelValue';
    }
  }
  return null;
}

/** The labels object of a rule request (rows without a key are left out). */
export function labelsOf(rows: readonly LabelRow[]): Record<string, string> {
  const out: Record<string, string> = {};
  for (const row of rows) {
    const key = row.key.trim();
    if (key !== '') {
      out[key] = row.value;
    }
  }
  return out;
}

/** The rows of a rule's labels, in key order. */
export function labelRowsOf(labels: Readonly<Record<string, string>> | undefined): LabelRow[] {
  if (labels === undefined) {
    return [];
  }
  return Object.keys(labels)
    .sort()
    .map((key) => ({ key, value: labels[key] ?? '' }));
}
