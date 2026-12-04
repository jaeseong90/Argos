// SPDX-License-Identifier: Apache-2.0
//
// The trace page's plain-language overview (round 4 review P3 4): the slowest path as the
// applications it crosses, the legend limited to the bar styles drawn, the calls between
// applications (a small application map of the trace) from the trace response alone.
// Requirements (test/README.md §5): { type: 'req', description: 'F-U03' }
import { describe, expect, it } from 'vitest';

import { untrusted } from '../../../api/untrusted';
import { traceFixture, traceNodeFixture } from '../data/testing/fixtures';

import { appFlows, criticalPathApps, legendPresence } from './traceOverview';
import { buildTraceTree } from './traceTree';

const T0 = Date.parse('2026-11-14T00:00:01.000Z');

function at(offsetMs: number): string {
  return new Date(T0 + offsetMs).toISOString();
}

/** order-api (3) → stock-api (4) → price-api (5), and order-api → stock-api once more (failed). */
function chain() {
  return traceFixture({
    nodes: [
      traceNodeFixture({ tx_id: '100', ts: at(0), elapsed_ms: 300 }),
      traceNodeFixture({
        tx_id: '200',
        app_id: 4,
        app: untrusted('stock-api'),
        ts: at(20),
        elapsed_ms: 200,
        parent_tx_id: '100',
        caller_step: { elapsed_ms: 240, network_wait_ms: 40 },
      }),
      traceNodeFixture({
        tx_id: '210',
        app_id: 4,
        app: untrusted('stock-api'),
        ts: at(60),
        elapsed_ms: 20,
        parent_tx_id: '200',
      }),
      traceNodeFixture({
        tx_id: '300',
        app_id: 5,
        app: untrusted('price-api'),
        ts: at(100),
        elapsed_ms: 100,
        parent_tx_id: '200',
        caller_step: { elapsed_ms: 100, network_wait_ms: 0 },
      }),
      traceNodeFixture({
        tx_id: '150',
        app_id: 4,
        app: untrusted('stock-api'),
        ts: at(270),
        elapsed_ms: 20,
        error: true,
        parent_tx_id: '100',
        caller_step: { elapsed_ms: 26, network_wait_ms: 6 },
      }),
    ],
    external_nodes: [],
    missing: [],
    root_tx_id: '100',
    critical_path: ['100', '200', '210', '300'],
  });
}

describe('criticalPathApps', () => {
  it('names the applications of the slowest path once per consecutive run, root first', () => {
    const apps = criticalPathApps(buildTraceTree(chain()));
    expect(apps.map((app) => app.appId)).toEqual([3, 4, 5]);
    expect(apps.map((app) => String(app.app))).toEqual(['order-api', 'stock-api', 'price-api']);
  });

  it('is empty without a critical path', () => {
    const tree = buildTraceTree(traceFixture({ nodes: [], root_tx_id: null, critical_path: [] }));
    expect(criticalPathApps(tree)).toEqual([]);
  });
});

describe('legendPresence', () => {
  it('lists only the bar styles the timeline draws', () => {
    expect(legendPresence(buildTraceTree(chain()))).toEqual({
      call: true,
      wait: true,
      external: false,
      critical: true,
      failed: true,
      estimated: true,
    });
  });

  it('a lone transaction draws none of them', () => {
    const tree = buildTraceTree(
      traceFixture({
        nodes: [traceNodeFixture({ tx_id: '1' })],
        external_nodes: [],
        missing: [],
        root_tx_id: '1',
        critical_path: ['1'],
      }),
    );
    expect(legendPresence(tree)).toEqual({
      call: false,
      wait: false,
      external: false,
      critical: false,
      failed: false,
      estimated: false,
    });
  });
});

describe('appFlows (the application map of the trace)', () => {
  it('one entry per caller → callee application pair with calls, time, failures and the path', () => {
    const flows = appFlows(buildTraceTree(chain()));
    expect(
      flows.map((flow) => ({
        from: flow.from.appId,
        to: flow.to.appId,
        calls: flow.calls,
        ms: flow.elapsedMs,
        errors: flow.errors,
        critical: flow.critical,
      })),
    ).toEqual([
      { from: 3, to: 4, calls: 2, ms: 220, errors: 1, critical: true },
      { from: 4, to: 4, calls: 1, ms: 20, errors: 0, critical: true },
      { from: 4, to: 5, calls: 1, ms: 100, errors: 0, critical: true },
    ]);
  });

  it('a trace of one transaction has no calls between applications', () => {
    const tree = buildTraceTree(
      traceFixture({ nodes: [traceNodeFixture({ tx_id: '1' })], root_tx_id: '1' }),
    );
    expect(appFlows(tree)).toEqual([]);
  });
});
