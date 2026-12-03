// SPDX-License-Identifier: Apache-2.0
//
// The facet panel of the transaction explorer (docs/15 §9.13 "패싯 패널"): groups of the XLog summary
// (docs/14 §4.5: the 10 largest groups by service, instance, exception class and HTTP status) with
// their count and share, and the error status (errors / no errors) when the error count is known.
// Each value maps to one `f.<field>` condition of the explorer's vocabulary (api/transactionSearch.ts:
// service key, instance id, HTTP status code, error class key, error true/false); checking it adds
// the condition, unchecking removes it. The service and instance groups come from a summary without
// their own conditions (explore.ts exploreSummaryCall `omit`), so the other values stay listed.
// Names are collected strings (Untrusted, SafeText only).
import type { XlogSummary } from '../../../api/transactionSearch';
import type { Untrusted } from '../../../api/untrusted';
import type { Filter } from '../../../state/urlState';

import { hasCondition } from './explore';

export type FacetId = 'status' | 'service' | 'instance' | 'http' | 'error_class';

/** Values the UI names itself (keys of explore:facets.*). */
export type FacetLabel = 'errors' | 'ok' | 'noHttp' | 'unknownClass';

/** A facet value: its condition, count and share of the group's base. */
export interface FacetRow {
  readonly key: string;
  /** Collected name (SafeText), or null with `labelKey` for a value the UI names. */
  readonly label: Untrusted | null;
  /** A value the UI names (errors, no errors, no HTTP status, unknown class). */
  readonly labelKey: FacetLabel | null;
  /** A value shown as it is (an HTTP status code), or null. */
  readonly code: string | null;
  /** Condition field and value; null when the value cannot be a condition (no key). */
  readonly field: string | null;
  readonly value: string | null;
  readonly count: number;
  /** count / base, 0..1. */
  readonly share: number;
  readonly checked: boolean;
  /** The value is an error state (red share bar). */
  readonly error: boolean;
}

export interface FacetGroup {
  readonly id: FacetId;
  readonly rows: readonly FacetRow[];
}

export interface FacetInput {
  /** The summary of all conditions. */
  readonly base: XlogSummary | null;
  /** The summary without the service conditions (service facet). */
  readonly withoutService: XlogSummary | null;
  /** The summary without the instance conditions (instance facet). */
  readonly withoutInstance: XlogSummary | null;
  /** Errors among the matches (explore.ts errorCount), null when not known. */
  readonly errors: number | null;
  /** All matches (the search total), null when not known. */
  readonly total: number | null;
  readonly filters: readonly Filter[];
}

function share(count: number, base: number): number {
  return base > 0 ? Math.min(1, Math.max(0, count / base)) : 0;
}

/** The facet groups in display order; a group without values is left out. */
export function facetGroups(input: FacetInput): FacetGroup[] {
  const { base, withoutService, withoutInstance, errors, total, filters } = input;
  const groups: FacetGroup[] = [];
  const checked = (field: string, value: string): boolean => hasCondition(filters, field, value);

  if (errors !== null && total !== null && total > 0) {
    const errorFiltered = filters.some((f) => f.field === 'error' && f.op === 'eq');
    groups.push({
      id: 'status',
      rows: [
        {
          key: 'errors',
          label: null,
          labelKey: 'errors' as const,
          code: null,
          field: 'error',
          value: 'true',
          count: errors,
          share: share(errors, total),
          checked: checked('error', 'true'),
          error: true,
        },
        {
          key: 'ok',
          label: null,
          labelKey: 'ok' as const,
          code: null,
          field: 'error',
          value: 'false',
          count: total - errors,
          share: share(total - errors, total),
          checked: checked('error', 'false'),
          error: false,
        },
      ].filter((row) => row.count > 0 || row.checked || !errorFiltered),
    });
  }

  if (withoutService !== null && withoutService.by_service.length > 0) {
    groups.push({
      id: 'service',
      rows: withoutService.by_service.map((group, index) => ({
        key: group.service_id ?? `none-${String(index)}`,
        label: group.name,
        labelKey: null,
        code: null,
        field: group.service_id === null ? null : 'service',
        value: group.service_id,
        count: group.count,
        share: share(group.count, withoutService.count),
        checked: group.service_id !== null && checked('service', group.service_id),
        error: false,
      })),
    });
  }

  if (withoutInstance !== null && withoutInstance.by_instance.length > 0) {
    groups.push({
      id: 'instance',
      rows: withoutInstance.by_instance.map((group) => ({
        key: String(group.instance_id),
        label: group.name,
        labelKey: null,
        code: null,
        field: 'instance',
        value: String(group.instance_id),
        count: group.count,
        share: share(group.count, withoutInstance.count),
        checked: checked('instance', String(group.instance_id)),
        error: false,
      })),
    });
  }

  if (base !== null && base.by_status.length > 0) {
    groups.push({
      id: 'http',
      rows: base.by_status.map((group) => ({
        key: String(group.http_status),
        label: null,
        labelKey: group.http_status > 0 ? null : ('noHttp' as const),
        code: group.http_status > 0 ? String(group.http_status) : null,
        field: group.http_status > 0 ? 'status' : null,
        value: group.http_status > 0 ? String(group.http_status) : null,
        count: group.count,
        share: share(group.count, base.count),
        checked: group.http_status > 0 && checked('status', String(group.http_status)),
        error: group.http_status >= 500,
      })),
    });
  }

  if (base !== null && base.by_error_class.length > 0) {
    const failed = base.by_error_class.reduce((sum, group) => sum + group.count, 0);
    groups.push({
      id: 'error_class',
      rows: base.by_error_class.map((group, index) => ({
        key: group.error_class_id ?? `none-${String(index)}`,
        label: group.name,
        labelKey: group.name === null ? ('unknownClass' as const) : null,
        code: null,
        field: group.error_class_id === null ? null : 'error_class',
        value: group.error_class_id,
        count: group.count,
        share: share(group.count, failed),
        checked: group.error_class_id !== null && checked('error_class', group.error_class_id),
        error: true,
      })),
    });
  }
  return groups.filter((group) => group.rows.length > 0);
}

/**
 * Names of the condition keys the summaries and rows know (service key, instance id, error class
 * key), for the condition chips. Newer sources win.
 */
export function conditionNames(
  summaries: readonly (XlogSummary | null)[],
  rows: readonly {
    readonly service_id: string | null;
    readonly service: Untrusted | null;
    readonly instance_id: number;
    readonly instance: Untrusted | null;
    readonly error_class_id: string | null;
    readonly error_class: Untrusted | null;
  }[],
): ReadonlyMap<string, Untrusted> {
  const names = new Map<string, Untrusted>();
  const put = (field: string, key: string | null, name: Untrusted | null): void => {
    if (key !== null && name !== null) {
      names.set(`${field}\u0000${key}`, name);
    }
  };
  for (const row of rows) {
    put('service', row.service_id, row.service);
    put('instance', String(row.instance_id), row.instance);
    put('error_class', row.error_class_id, row.error_class);
  }
  for (const summary of summaries) {
    if (summary === null) {
      continue;
    }
    for (const g of summary.by_service) put('service', g.service_id, g.name);
    for (const g of summary.by_instance) put('instance', String(g.instance_id), g.name);
    for (const g of summary.by_error_class) put('error_class', g.error_class_id, g.name);
  }
  return names;
}

/** The name of a condition's value, or null (not a key field, or not known). */
export function nameOf(
  names: ReadonlyMap<string, Untrusted>,
  field: string,
  value: string,
): Untrusted | null {
  return names.get(`${field}\u0000${value}`) ?? null;
}
