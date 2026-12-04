// SPDX-License-Identifier: Apache-2.0
//
// Defensive parsers of the diagnostic command results (F-A17, ADR-0010 C-279 (5), docs/10 §12.1):
//   heap_histogram  {classes: [{rank, instances, bytes, name, module}], total_instances,
//                   total_bytes, total_classes, shown, full_gc}
//   loaded_classes  {total, prefix, matched, shown, truncated, classes: [name]}
//   gc_run          {heap_used_before_bytes, heap_used_after_bytes, heap_freed_bytes, duration_ms,
//                   collections}
// A result that is not the expected JSON object comes back as its raw text. Class and module
// names are collected strings (Untrusted): render them through SafeText or CodeBlock only. A
// negative number is the agent's "not measured" and becomes null.
import { untrusted, type Untrusted } from '../../../api/untrusted';

/** Rows kept from a histogram (the agent sends at most 100). */
const MAX_HISTOGRAM_ROWS = 100;
/** Names kept from a class list (the agent sends at most 5,000). */
const MAX_CLASS_NAMES = 5_000;
/** Characters kept of one name. */
const MAX_NAME = 1_024;

export interface HistogramRow {
  readonly rank: number;
  readonly instances: number;
  readonly bytes: number;
  readonly name: Untrusted;
  readonly module: Untrusted | null;
}

export interface HeapHistogram {
  readonly rows: readonly HistogramRow[];
  readonly totalInstances: number | null;
  readonly totalBytes: number | null;
  /** Classes in the JVM's histogram (rows beyond the first 100 are only counted). */
  readonly totalClasses: number | null;
}

export interface LoadedClasses {
  readonly total: number | null;
  readonly prefix: Untrusted | null;
  readonly matched: number | null;
  readonly truncated: boolean;
  readonly names: readonly Untrusted[];
}

export interface GcRun {
  readonly before: number | null;
  readonly after: number | null;
  readonly freed: number | null;
  readonly durationMs: number | null;
  readonly collections: number | null;
}

export type Parsed<T> =
  | { readonly kind: 'report'; readonly report: T }
  | { readonly kind: 'text'; readonly text: Untrusted };

function isObject(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

function count(value: unknown): number | null {
  return typeof value === 'number' && Number.isFinite(value) && value >= 0 ? value : null;
}

function name(value: unknown): Untrusted | null {
  if (typeof value !== 'string' || value === '') {
    return null;
  }
  return untrusted(value.length > MAX_NAME ? value.slice(0, MAX_NAME) : value);
}

function object(text: Untrusted | null): Record<string, unknown> | null {
  if (text === null) {
    return null;
  }
  try {
    const value: unknown = JSON.parse(text);
    return isObject(value) ? value : null;
  } catch {
    return null;
  }
}

function raw<T>(text: Untrusted | null): Parsed<T> {
  return { kind: 'text', text: text ?? untrusted('') };
}

/** The heap histogram of a result text. */
export function parseHeapHistogram(text: Untrusted | null): Parsed<HeapHistogram> {
  const value = object(text);
  if (value === null || !Array.isArray(value.classes)) {
    return raw(text);
  }
  const rows: HistogramRow[] = [];
  for (const entry of value.classes as unknown[]) {
    if (rows.length >= MAX_HISTOGRAM_ROWS || !isObject(entry)) {
      continue;
    }
    const className = name(entry.name);
    if (className === null) {
      continue;
    }
    rows.push({
      rank: count(entry.rank) ?? rows.length + 1,
      instances: count(entry.instances) ?? 0,
      bytes: count(entry.bytes) ?? 0,
      name: className,
      module: name(entry.module),
    });
  }
  return {
    kind: 'report',
    report: {
      rows,
      totalInstances: count(value.total_instances),
      totalBytes: count(value.total_bytes),
      totalClasses: count(value.total_classes),
    },
  };
}

/** The loaded class list of a result text. */
export function parseLoadedClasses(text: Untrusted | null): Parsed<LoadedClasses> {
  const value = object(text);
  if (value === null || !Array.isArray(value.classes)) {
    return raw(text);
  }
  const names: Untrusted[] = [];
  for (const entry of value.classes as unknown[]) {
    if (names.length >= MAX_CLASS_NAMES) {
      break;
    }
    const className = name(entry);
    if (className !== null) {
      names.push(className);
    }
  }
  return {
    kind: 'report',
    report: {
      total: count(value.total),
      prefix: name(value.prefix),
      matched: count(value.matched),
      truncated: value.truncated === true,
      names,
    },
  };
}

/** The GC run report of a result text. */
export function parseGcRun(text: Untrusted | null): Parsed<GcRun> {
  const value = object(text);
  if (value === null || !('heap_used_before_bytes' in value)) {
    return raw(text);
  }
  return {
    kind: 'report',
    report: {
      before: count(value.heap_used_before_bytes),
      after: count(value.heap_used_after_bytes),
      freed: count(value.heap_freed_bytes),
      durationMs: count(value.duration_ms),
      collections: count(value.collections),
    },
  };
}

/** The class names that contain `filter` (case-insensitive); all of them for an empty filter. */
export function filterClassNames(
  names: readonly Untrusted[],
  filter: string,
): readonly Untrusted[] {
  const needle = filter.trim().toLowerCase();
  if (needle === '') {
    return names;
  }
  return names.filter((n) => n.toLowerCase().includes(needle));
}

/** A package prefix the server accepts for loaded_classes (empty: every class). */
export function validPrefix(prefix: string): boolean {
  return /^[A-Za-z0-9_$.]{0,256}$/.test(prefix);
}
