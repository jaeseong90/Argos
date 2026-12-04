// SPDX-License-Identifier: Apache-2.0
//
// T-UI-089a: defensive parsers of the diagnostic command results (F-A17, ADR-0010 C-279 (5)): the
// heap histogram (rows, totals, JDK 9+ module, a negative number is "not measured"), the loaded
// class list (prefix, truncation, the name filter) and the GC run, raw text for anything else, and
// the package prefix check of the loaded classes dialog.
// Requirements (test/README.md §5): { type: 'req', description: 'F-A17' }, { type: 'req', description: 'SEC-61' }
import { describe, expect, it } from 'vitest';

import { untrusted } from '../../../api/untrusted';

import {
  filterClassNames,
  parseGcRun,
  parseHeapHistogram,
  parseLoadedClasses,
  validPrefix,
} from './diagnostics';

describe('T-UI-089a diagnostic result parsers', () => {
  it('reads a heap histogram with totals and modules', () => {
    const parsed = parseHeapHistogram(
      untrusted(
        JSON.stringify({
          classes: [
            { rank: 1, instances: 38021, bytes: 3245192, name: '[B', module: 'java.base@17' },
            { rank: 2, instances: 12, bytes: 480, name: 'com.example.Order', module: null },
            { rank: 3, bytes: 5 },
          ],
          total_instances: 42035,
          total_bytes: 3733840,
          total_classes: 812,
          shown: 2,
          full_gc: true,
        }),
      ),
    );
    expect(parsed.kind).toBe('report');
    if (parsed.kind !== 'report') {
      return;
    }
    expect(parsed.report.rows).toHaveLength(2);
    expect(parsed.report.rows[0]).toMatchObject({
      rank: 1,
      bytes: 3245192,
      module: 'java.base@17',
    });
    expect(parsed.report.rows[1]?.module).toBeNull();
    expect(parsed.report.totalBytes).toBe(3733840);
    expect(parsed.report.totalClasses).toBe(812);
  });

  it('turns negative totals into missing values and other text into raw text', () => {
    const parsed = parseHeapHistogram(
      untrusted(JSON.stringify({ classes: [], total_instances: -1, total_bytes: -1 })),
    );
    expect(parsed.kind === 'report' && parsed.report.totalBytes).toBeNull();
    expect(parseHeapHistogram(untrusted('not json')).kind).toBe('text');
    expect(parseHeapHistogram(null).kind).toBe('text');
    expect(parseGcRun(untrusted('{"other":1}')).kind).toBe('text');
  });

  it('reads the loaded class list with its prefix and truncation, and filters names', () => {
    const parsed = parseLoadedClasses(
      untrusted(
        JSON.stringify({
          total: 9000,
          prefix: 'com.example.',
          matched: 6000,
          shown: 3,
          truncated: true,
          classes: ['com.example.A', 'com.example.order.OrderService', 'com.example.B', 7],
        }),
      ),
    );
    expect(parsed.kind).toBe('report');
    if (parsed.kind !== 'report') {
      return;
    }
    expect(parsed.report).toMatchObject({ total: 9000, prefix: 'com.example.', matched: 6000 });
    expect(parsed.report.truncated).toBe(true);
    expect(parsed.report.names).toEqual([
      'com.example.A',
      'com.example.order.OrderService',
      'com.example.B',
    ]);
    expect(filterClassNames(parsed.report.names, 'ORDER')).toEqual([
      'com.example.order.OrderService',
    ]);
    expect(filterClassNames(parsed.report.names, '  ')).toHaveLength(3);
  });

  it('reads the GC run report', () => {
    const parsed = parseGcRun(
      untrusted(
        JSON.stringify({
          heap_used_before_bytes: 900,
          heap_used_after_bytes: 300,
          heap_freed_bytes: 600,
          duration_ms: 42,
          collections: -1,
        }),
      ),
    );
    expect(parsed).toEqual({
      kind: 'report',
      report: { before: 900, after: 300, freed: 600, durationMs: 42, collections: null },
    });
  });

  it('checks the package prefix like the server', () => {
    expect(validPrefix('')).toBe(true);
    expect(validPrefix('com.example.')).toBe(true);
    expect(validPrefix('com.example.Outer$')).toBe(true);
    expect(validPrefix('com/example')).toBe(false);
    expect(validPrefix('a'.repeat(257))).toBe(false);
  });
});
