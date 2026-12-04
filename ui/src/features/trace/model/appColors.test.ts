// SPDX-License-Identifier: Apache-2.0
//
// One colour per application in the trace view (docs/15 §9.5, §13.1): applications in order of
// first appearance (root first, depth first), each with the next series token; external calls
// count for their caller's application.
// Requirements (test/README.md §5): { type: 'req', description: 'F-U03' }
import { describe, expect, it } from 'vitest';

import { untrusted } from '../../../api/untrusted';
import { traceFixture, traceNodeFixture } from '../data/testing/fixtures';

import { appColorMap, traceAppColors } from './appColors';
import { buildTraceTree } from './traceTree';

describe('traceAppColors', () => {
  it('gives the root application series-1 and every next application the next colour', () => {
    const tree = buildTraceTree(
      traceFixture({
        nodes: [
          traceNodeFixture({ tx_id: '100' }),
          traceNodeFixture({
            tx_id: '200',
            app_id: 9,
            app: untrusted('pay-api'),
            parent_tx_id: '100',
            caller_step: { elapsed_ms: 50, network_wait_ms: 5 },
          }),
          traceNodeFixture({
            tx_id: '300',
            parent_tx_id: '200',
            caller_step: { elapsed_ms: 20, network_wait_ms: 2 },
          }),
        ],
        root_tx_id: '100',
        critical_path: ['100', '200', '300'],
      }),
    );
    const colors = traceAppColors(tree);
    expect(colors.map((c) => [c.appId, c.token])).toEqual([
      [3, 'series-1'],
      [9, 'series-2'],
    ]);
    expect(String(colors[1]?.app)).toBe('pay-api');
    const map = appColorMap(colors);
    expect(map.get(3)).toBe('series-1');
    expect(map.get(9)).toBe('series-2');
    expect(map.get(7)).toBeUndefined();
  });
});
