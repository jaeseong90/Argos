// SPDX-License-Identifier: Apache-2.0
//
// Groups of the alert rule list (docs/15 §9.9, ADR-0010 C-271): one collapsible card per
// application and environment of the rules' targets (the server's own rules last), the groups
// with a firing rule first. Each group counts its firing rules (from the active alerts of
// GET /overview/alerts), the rules that reach nobody (no notification channel) and the disabled
// ones, so the collapsed list still says where to look. Pure functions, unit-tested. The metric
// query rules (no application, ADR-0011 C-295 (3)) form one group after the applications and
// before the server's own rules.
import type { AlertRule } from '../../../api/alertRules';
import type { Untrusted } from '../../../api/untrusted';

export interface RuleGroup {
  /** Stable key: `app:<id>:<env or *>`, `metric` or `server`. */
  readonly key: string;
  readonly kind: 'app' | 'metric' | 'server';
  readonly appId: number | null;
  /** The rules' environment; null = every environment. */
  readonly env: Untrusted | null;
  readonly rules: readonly AlertRule[];
  /** Rules with an active (firing or acknowledged) alert now. */
  readonly firing: number;
  /** Rules without any notification channel (their alerts reach nobody). */
  readonly withoutChannel: number;
  readonly disabled: number;
}

/** True when the rule sends its alerts to no channel at all. */
export function hasNoChannel(rule: AlertRule): boolean {
  return rule.channels.warn.length === 0 && rule.channels.critical.length === 0;
}

function groupKey(rule: AlertRule): string {
  if (rule.target.type === 'server') {
    return 'server';
  }
  if (rule.target.type === 'metric') {
    return 'metric';
  }
  return `app:${String(rule.target.app_id ?? '?')}:${rule.target.env ?? '*'}`;
}

/**
 * The rules in groups: firing groups first, then applications by name (unknown applications by
 * id) and environment, the server's rules last. The rules keep the server's order inside a group.
 */
export function groupRules(
  rules: readonly AlertRule[],
  activeRuleIds: ReadonlySet<string>,
  appName: (appId: number) => string | undefined,
): RuleGroup[] {
  const byKey = new Map<string, AlertRule[]>();
  for (const rule of rules) {
    const key = groupKey(rule);
    const list = byKey.get(key);
    if (list === undefined) {
      byKey.set(key, [rule]);
    } else {
      list.push(rule);
    }
  }
  const groups: RuleGroup[] = [];
  for (const [key, list] of byKey) {
    const first = list[0];
    if (first === undefined) {
      continue;
    }
    const kind =
      first.target.type === 'server' || first.target.type === 'metric' ? first.target.type : 'app';
    groups.push({
      key,
      kind,
      appId: kind === 'app' ? first.target.app_id : null,
      env: kind === 'app' ? first.target.env : null,
      rules: list,
      firing: list.filter((rule) => activeRuleIds.has(rule.rule_id)).length,
      withoutChannel: list.filter(hasNoChannel).length,
      disabled: list.filter((rule) => !rule.enabled).length,
    });
  }
  const name = (group: RuleGroup): string =>
    group.appId === null ? '' : (appName(group.appId) ?? `#${String(group.appId)}`);
  return groups.sort((a, b) => {
    if (a.firing > 0 !== b.firing > 0) {
      return a.firing > 0 ? -1 : 1;
    }
    if (a.kind !== b.kind) {
      const order = { app: 0, metric: 1, server: 2 } as const;
      return order[a.kind] - order[b.kind];
    }
    const byName = name(a).localeCompare(name(b), undefined, { sensitivity: 'base' });
    if (byName !== 0) {
      return byName;
    }
    return (a.env ?? '').localeCompare(b.env ?? '');
  });
}

/** Rule lists up to this size open every group. */
export const OPEN_ALL_RULES_MAX = 30;
/** Up to this many groups every group is open. */
export const OPEN_ALL_GROUPS_MAX = 3;

/**
 * Whether a group starts open: one with a firing rule always does; with a short list (few rules
 * or few groups, e.g. one application chosen) every group does; otherwise the list starts as a
 * summary of the applications.
 */
export function openByDefault(group: RuleGroup, groupCount: number, ruleCount: number): boolean {
  return group.firing > 0 || groupCount <= OPEN_ALL_GROUPS_MAX || ruleCount <= OPEN_ALL_RULES_MAX;
}
