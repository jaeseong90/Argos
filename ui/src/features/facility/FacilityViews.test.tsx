// SPDX-License-Identifier: Apache-2.0
//
// T-UI-411 (C-322, docs/25 §3.1, §3.3, SEC-131): the floor plan draws every rack with its state as
// a class and a glyph (never colour alone) and its down and warning badges, structures with their
// labels, names as literal text; Enter selects a rack; in edit mode the arrow keys move an item
// cell by cell, R turns a rack, and a move outside the room or onto another item is refused
// before any request; without edit mode the keys move nothing.
// T-UI-412 (C-322, docs/25 §3.2, SEC-131, SEC-132): the rack elevation numbers the units both ways,
// draws a full-depth item in both columns and a rear item only in the rear column, shows the
// key figures (over-threshold ones marked), "Hidden" without name or figures for an entity the
// viewer may not see, "Deleted" with the last name, and moves an item by units with the arrow keys
// (up the drawing in either numbering), refusing overlaps.
// T-UI-413 (C-322, docs/25 §3.2): the port panel links monitored ports to their interface screen,
// tells the states apart by class, glyph and accessible name, and shows the interface name only as
// text.
// Requirements (test/README.md §5): { type: 'req', description: 'C-322' }
import { fireEvent, render, screen, within } from '@testing-library/react';
import { MemoryRouter } from 'react-router';
import { describe, expect, it, vi } from 'vitest';

import { untrusted } from '../../api/untrusted';
import { installDomStubs } from '../../components/testing/dom';
import { withI18n } from '../../components/testing/withI18n';

import { FloorPlan } from './FloorPlan';
import type { FloorItem } from './model/floor';
import type { RackItem } from './model/rack';
import { PortPanel, type PortPanelPort } from './PortPanel';
import { RackElevation } from './RackElevation';
import { RACK, rackItems, ROOM, roomItems, XSS_NAME } from './testing/fixtures';

installDomStubs();

const FIGURE_LABELS = {
  cpu: 'CPU',
  memory: 'Mem',
  disk: 'Disk',
  temperature: 'Temp',
  interfaces: 'Ports up',
  alerts: (n: number) => `${String(n)} alerts`,
  instances: (n: number) => `${String(n)} instances`,
  load: 'Load',
  blocked: (n: number) => `${String(n)} blocked`,
  collection: (s: string) => `Collection ${s}`,
};

function renderFloor(props: Partial<Parameters<typeof FloorPlan>[0]> = {}) {
  const onSelect = vi.fn();
  const onChange = vi.fn();
  const onRefused = vi.fn();
  const view = render(
    <FloorPlan
      room={ROOM}
      items={roomItems()}
      label="Room"
      describeRack={(rack) => rack.health}
      onSelect={onSelect}
      onChange={onChange}
      onRefused={onRefused}
      {...props}
    />,
    { wrapper: withI18n('en') },
  );
  return { ...view, onSelect, onChange, onRefused };
}

function rackNode(container: HTMLElement, id: string): Element {
  const node = container.querySelector(`[data-testid="floor-rack"][data-id="${id}"]`);
  if (node === null) throw new Error(`rack ${id} not drawn`);
  return node;
}

describe('T-UI-411 floor plan', () => {
  it('draws racks by state with glyphs and badges, structures with labels', () => {
    const { container } = renderFloor();
    const racks = container.querySelectorAll('[data-testid="floor-rack"]');
    expect(racks).toHaveLength(4);
    expect(rackNode(container, 'r1').getAttribute('data-health')).toBe('down');
    expect(rackNode(container, 'r1').classList.contains('floor-rack--down')).toBe(true);
    expect(rackNode(container, 'r1').querySelector('.floor-rack__glyph')?.textContent).toBe('✕');
    expect(rackNode(container, 'r2').querySelector('.floor-rack__glyph')?.textContent).toBe('!');
    expect(
      rackNode(container, 'r1').querySelector('[data-testid="floor-rack-badges"]')?.textContent,
    ).toBe('✕1 !2');
    // An empty rack has no glyph but its own class.
    expect(rackNode(container, 'r4').querySelector('.floor-rack__glyph')).toBeNull();
    expect(rackNode(container, 'r4').classList.contains('floor-rack--empty')).toBe(true);
    const structures = container.querySelectorAll('[data-testid="floor-structure"]');
    expect([...structures].map((s) => s.textContent)).toEqual(['Cold aisle', 'Pillar', 'Cooling']);
    // The front of a rack facing south is marked on its lower edge.
    const front = rackNode(container, 'r1').querySelector('.floor-rack__front');
    expect(front?.getAttribute('y1')).toBe(front?.getAttribute('y2'));
  });

  it('draws a name as literal text, cut to the rack width (SEC-131)', () => {
    const { container } = renderFloor();
    const name = rackNode(container, 'r3').querySelector('.floor-rack__name');
    const text = name?.textContent ?? '';
    // A one-cell rack holds a few characters: the start of the payload and an ellipsis.
    expect(text.endsWith('…')).toBe(true);
    expect(XSS_NAME.startsWith(text.slice(0, -1))).toBe(true);
    expect(name?.children).toHaveLength(0);
    expect(container.querySelector('img')).toBeNull();
    // A wide rack shows the whole payload as text.
    const wide = roomItems().map((i) => (i.id === 'r3' ? { ...i, x: 3, y: 5, w: 2 } : i));
    const again = renderFloor({ items: wide, maxCell: 200 });
    const full = rackNode(again.container, 'r3').querySelector('.floor-rack__name');
    expect(full?.textContent.length).toBeGreaterThan(text.length);
  });

  it('selects a rack with Enter and moves nothing without edit mode', () => {
    const { container, onSelect, onChange } = renderFloor();
    fireEvent.keyDown(rackNode(container, 'r2'), { key: 'Enter' });
    expect(onSelect).toHaveBeenCalledWith(expect.objectContaining({ id: 'r2' }));
    fireEvent.keyDown(rackNode(container, 'r2'), { key: 'ArrowDown' });
    expect(onChange).not.toHaveBeenCalled();
    // Structures are not focusable outside edit mode.
    expect(container.querySelector('[data-testid="floor-structure"][tabindex]')).toBeNull();
  });

  it('moves, turns and refuses in edit mode', () => {
    const { container, onChange, onRefused } = renderFloor({ editable: true });
    fireEvent.keyDown(rackNode(container, 'r4'), { key: 'ArrowRight' });
    expect(onChange).toHaveBeenLastCalledWith(expect.objectContaining({ id: 'r4', x: 5, y: 1 }));
    fireEvent.keyDown(rackNode(container, 'r2'), { key: 'ArrowLeft' });
    expect(onRefused).toHaveBeenLastCalledWith('overlap');
    fireEvent.keyDown(rackNode(container, 'r1'), { key: 'ArrowUp' });
    fireEvent.keyDown(rackNode(container, 'r1'), { key: 'ArrowUp' });
    expect(onRefused).toHaveBeenCalledTimes(1);
    expect(onChange).toHaveBeenLastCalledWith(expect.objectContaining({ id: 'r1', y: 0 }));
    // R turns a rack: the facing changes and the width and depth swap.
    fireEvent.keyDown(rackNode(container, 'r4'), { key: 'r' });
    expect(onChange).toHaveBeenLastCalledWith(
      expect.objectContaining({ id: 'r4', facing: 'W', w: 2, h: 1 }),
    );
    // A turn onto another rack is refused.
    fireEvent.keyDown(rackNode(container, 'r2'), { key: 'R' });
    expect(onRefused).toHaveBeenLastCalledWith('overlap');
  });

  it('refuses a move out of the room', () => {
    const items: FloorItem[] = roomItems().map((i) => (i.id === 'r1' ? { ...i, x: 0, y: 0 } : i));
    const { container, onRefused } = renderFloor({ editable: true, items });
    fireEvent.keyDown(rackNode(container, 'r1'), { key: 'ArrowLeft' });
    expect(onRefused).toHaveBeenLastCalledWith('outside');
  });
});

function renderRack(props: Partial<Parameters<typeof RackElevation>[0]> = {}) {
  const onSelect = vi.fn();
  const onMove = vi.fn();
  const onRefused = vi.fn();
  const view = render(
    <RackElevation
      rack={RACK}
      items={rackItems()}
      figureLabels={FIGURE_LABELS}
      onSelect={onSelect}
      onMove={onMove}
      onRefused={onRefused}
      {...props}
    />,
    { wrapper: withI18n('en') },
  );
  return { ...view, onSelect, onMove, onRefused };
}

function itemNodes(container: HTMLElement, id: string): Element[] {
  return [...container.querySelectorAll(`[data-testid="rack-item"][data-id="${id}"]`)];
}

describe('T-UI-412 rack elevation', () => {
  it('numbers the units bottom up and top down', () => {
    const { container, unmount } = renderRack();
    const labels = [...container.querySelectorAll('.rack-elevation__unit')].map(
      (g) => g.querySelector('text')?.textContent,
    );
    expect(labels[0]).toBe('42');
    expect(labels.at(-1)).toBe('1');
    // U40 of a bottom-up 42 U rack is the third row from the top.
    expect(itemNodes(container, 'i-sw')[0]?.getAttribute('transform')).toBe('translate(30 32)');
    unmount();
    const topDown = renderRack({ rack: { ...RACK, numbering: 'top_down' } });
    const top = [...topDown.container.querySelectorAll('.rack-elevation__unit')].map(
      (g) => g.querySelector('text')?.textContent,
    );
    expect(top[0]).toBe('1');
    expect(itemNodes(topDown.container, 'i-sw')[0]?.getAttribute('transform')).toBe(
      'translate(30 624)',
    );
  });

  it('draws full-depth items in both columns and rear items only at the rear', () => {
    const { container, unmount } = renderRack();
    expect(itemNodes(container, 'i-pdu').map((n) => n.getAttribute('data-side'))).toEqual([
      'front',
      'rear',
    ]);
    expect(itemNodes(container, 'i-patch').map((n) => n.getAttribute('data-side'))).toEqual([
      'rear',
    ]);
    expect(itemNodes(container, 'i-sw').map((n) => n.getAttribute('data-side'))).toEqual(['front']);
    unmount();
    const front = renderRack({ faces: 'front' });
    expect(itemNodes(front.container, 'i-patch')).toHaveLength(0);
    expect(itemNodes(front.container, 'i-pdu')).toHaveLength(1);
  });

  it('shows states, figures, hidden and deleted items, names as text', () => {
    const { container } = renderRack();
    const sw = itemNodes(container, 'i-sw')[0];
    expect(sw?.getAttribute('data-health')).toBe('down');
    expect(sw?.querySelector('.rack-item__glyph')?.textContent).toBe('✕');
    expect(sw?.querySelector('.rack-item__name')?.textContent).toBe('core-a');
    // A 1 U item has no room for the figures line; its accessible name still carries them.
    expect(sw?.querySelector('[data-testid="rack-item-figures"]')).toBeNull();
    const srv = itemNodes(container, 'i-srv')[0];
    const figures = srv?.querySelector('[data-testid="rack-item-figures"]');
    expect(figures?.textContent).toBe('CPU 35% · Mem 52% · Disk 88% · 3 instances');
    expect(figures?.classList.contains('rack-item__figures--warn')).toBe(true);
    const hidden = itemNodes(container, 'i-hidden')[0];
    expect(hidden?.querySelector('.rack-item__name')?.textContent).toBe('Hidden');
    expect(hidden?.querySelector('[data-testid="rack-item-figures"]')).toBeNull();
    expect(hidden?.getAttribute('data-health')).toBe('unknown');
    const gone = itemNodes(container, 'i-gone')[0];
    expect(gone?.querySelector('.rack-item__name')?.textContent).toBe('old-switch');
    expect(gone?.querySelector('.rack-item__tag')?.textContent).toBe('Deleted');
    const pdu = itemNodes(container, 'i-pdu')[0];
    expect(pdu?.querySelector('.rack-item__name')?.textContent).toBe('PDU');
    const patch = itemNodes(container, 'i-patch')[0];
    expect(patch?.querySelector('.rack-item__name')?.textContent).toBe(XSS_NAME);
    expect(container.querySelector('img')).toBeNull();
  });

  it('moves an item by units with the arrow keys and refuses overlaps', () => {
    const { container, onMove, onRefused, onSelect } = renderRack({ editable: true });
    const srv = itemNodes(container, 'i-srv')[0] as Element;
    fireEvent.keyDown(srv, { key: 'ArrowUp' });
    expect(onMove).toHaveBeenLastCalledWith(expect.objectContaining({ id: 'i-srv' }), 31);
    fireEvent.keyDown(srv, { key: 'ArrowDown' });
    expect(onMove).toHaveBeenLastCalledWith(expect.objectContaining({ id: 'i-srv' }), 29);
    const sw = itemNodes(container, 'i-sw')[0] as Element;
    // U41 front is free (the patch panel is at the rear); the hidden item holds U20 and U21.
    fireEvent.keyDown(sw, { key: 'ArrowUp' });
    expect(onMove).toHaveBeenLastCalledWith(expect.objectContaining({ id: 'i-sw' }), 41);
    const gone = itemNodes(container, 'i-gone')[0] as Element;
    fireEvent.keyDown(gone, { key: 'ArrowUp' });
    expect(onRefused).toHaveBeenLastCalledWith('overlap');
    fireEvent.keyDown(gone, { key: 'Enter' });
    expect(onSelect).toHaveBeenCalledWith(expect.objectContaining({ id: 'i-gone' }));
  });

  it('moves the drawing the same way in a top-down rack', () => {
    const items: RackItem[] = rackItems();
    const { container, onMove } = renderRack({
      editable: true,
      rack: { ...RACK, numbering: 'top_down' },
      items,
    });
    fireEvent.keyDown(itemNodes(container, 'i-srv')[0] as Element, { key: 'ArrowUp' });
    expect(onMove).toHaveBeenLastCalledWith(expect.objectContaining({ id: 'i-srv' }), 29);
  });
});

function port(
  ifIndex: number,
  status: string,
  monitored = true,
  name = `Gi1/0/${String(ifIndex)}`,
) {
  return {
    ifIndex,
    entityId: monitored ? `if-${String(ifIndex)}` : null,
    status,
    monitored,
    name: untrusted(name),
  } satisfies PortPanelPort;
}

describe('T-UI-413 port panel', () => {
  it('links monitored ports, marks states and shows names as text', () => {
    const ports = [port(1, 'up'), port(2, 'down'), port(3, 'off'), port(4, 'up', false, XSS_NAME)];
    const { container } = render(
      <MemoryRouter>
        <PortPanel ports={ports} />
      </MemoryRouter>,
      { wrapper: withI18n('en') },
    );
    const cells = screen.getAllByTestId('port-cell');
    expect(cells.map((c) => c.getAttribute('data-state'))).toEqual([
      'up',
      'down',
      'admin_down',
      'unmonitored',
    ]);
    expect(cells[0]?.tagName).toBe('A');
    expect(cells[0]?.getAttribute('href')).toBe('/network/interfaces/if-1');
    expect(cells[3]?.tagName).toBe('BUTTON');
    expect(cells[1]?.getAttribute('aria-label')).toBe('Port 2, Down');
    const glyphs = cells.map((c) => c.querySelector('.port-panel__glyph')?.textContent);
    expect(new Set(glyphs.slice(1)).size).toBe(3);
    fireEvent.focus(cells[3] as Element);
    const info = container.querySelector('.port-panel__info') as HTMLElement;
    expect(within(info).getByText(XSS_NAME)).toBeTruthy();
    expect(container.querySelector('img')).toBeNull();
    const legend = screen.getByRole('list', { name: 'Port states' });
    expect(within(legend).getAllByRole('listitem')).toHaveLength(4);
  });
});
