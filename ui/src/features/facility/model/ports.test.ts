// SPDX-License-Identifier: Apache-2.0
//
// T-UI-407 (C-322, docs/25 §3.2): the port panel lays the interfaces out in ifIndex order (odd
// positions on the top row, even ones on the bottom row, groups of columns), tells up, down,
// administratively down and not monitored apart by colour and glyph, and caps the panel at 96
// cells with "+n" for the rest.
// Requirements (test/README.md §5): { type: 'req', description: 'C-322' }
import { describe, expect, it } from 'vitest';

import { GROUP_COLUMNS, MAX_PORTS, portGlyph, portPanel, portState } from './ports';

function port(ifIndex: number, status = 'up', monitored = true) {
  return { ifIndex, entityId: `if-${String(ifIndex)}`, status, monitored };
}

describe('T-UI-407 port panel', () => {
  it('orders by ifIndex, odd positions on top, even below', () => {
    const panel = portPanel([port(3), port(1), port(2), port(10)]);
    expect(panel.cells.map((c) => c.port.ifIndex)).toEqual([1, 2, 3, 10]);
    expect(panel.cells.map((c) => [c.row, c.column])).toEqual([
      [0, 0],
      [1, 0],
      [0, 1],
      [1, 1],
    ]);
    expect(panel.columns).toBe(2);
    expect(panel.overflow).toBe(0);
  });

  it('groups columns for the gaps of the faceplate', () => {
    const panel = portPanel(Array.from({ length: 48 }, (_, i) => port(i + 1)));
    expect(panel.columns).toBe(24);
    expect(new Set(panel.cells.map((c) => c.group))).toEqual(new Set([0, 1, 2, 3]));
    expect(panel.cells.find((c) => c.column === GROUP_COLUMNS)?.group).toBe(1);
  });

  it('tells the states apart by colour class and glyph', () => {
    expect(portState({ status: 'up', monitored: true })).toBe('up');
    expect(portState({ status: 'down', monitored: true })).toBe('down');
    expect(portState({ status: 'off', monitored: true })).toBe('admin_down');
    expect(portState({ status: 'up', monitored: false })).toBe('unmonitored');
    expect(portState({ status: 'degraded', monitored: true })).toBe('degraded');
    expect(portState({ status: 'absent', monitored: true })).toBe('unknown');
    const glyphs = ['down', 'admin_down', 'unmonitored', 'degraded', 'unknown'].map((s) =>
      portGlyph(s as 'down'),
    );
    expect(new Set(glyphs).size).toBe(glyphs.length);
    const panel = portPanel([port(1, 'down'), port(2, 'off'), port(3, 'up', false), port(4)]);
    expect(panel.counts).toMatchObject({ down: 1, admin_down: 1, unmonitored: 1, up: 1 });
  });

  it('caps the panel at 96 cells', () => {
    const panel = portPanel(Array.from({ length: 130 }, (_, i) => port(130 - i)));
    expect(panel.cells).toHaveLength(MAX_PORTS);
    expect(panel.overflow).toBe(34);
    expect(panel.cells[0]?.port.ifIndex).toBe(1);
    expect(panel.cells.at(-1)?.port.ifIndex).toBe(96);
  });
});
