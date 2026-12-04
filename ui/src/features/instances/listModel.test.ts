// SPDX-License-Identifier: Apache-2.0
//
// The instance health table model (docs/15 §3.1, ADR-0010 C-271): list rows joined with the
// comparison figures by instance id (no figures stays null, never zeros), and the header state
// counts worst first, states without instances left out.
import { describe, expect, it } from 'vitest';

import type { InstanceComparison } from '../../api/dashboard';
import type { Instance } from '../../api/instances';
import { untrusted } from '../../api/untrusted';

import { healthRows, stateCounts } from './listModel';

export const REQ = { type: 'req', description: 'F-U08' };

function instance(id: number, state: string): Instance {
  return { instance_id: id, state, name: untrusted(`i-${String(id)}`) } as unknown as Instance;
}

function figures(id: number, tps: number): InstanceComparison {
  return { instance_id: id, tps } as unknown as InstanceComparison;
}

describe('instance health table model', () => {
  it('joins the figures by instance id in the list order', () => {
    const rows = healthRows(
      [instance(2, 'UP'), instance(1, 'DOWN')],
      [figures(1, 3), figures(9, 1)],
    );
    expect(rows.map((r) => [r.instance.instance_id, r.figures?.tps ?? null])).toEqual([
      [2, null],
      [1, 3],
    ]);
    expect(healthRows([instance(1, 'UP')], null)[0]?.figures).toBeNull();
  });

  it('counts the states worst first and leaves empty states out', () => {
    const list = [instance(1, 'UP'), instance(2, 'down'), instance(3, 'UP'), instance(4, 'STALE')];
    expect(stateCounts(list)).toEqual([
      { state: 'DOWN', count: 1 },
      { state: 'STALE', count: 1 },
      { state: 'UP', count: 2 },
    ]);
    expect(stateCounts([])).toEqual([]);
  });
});
