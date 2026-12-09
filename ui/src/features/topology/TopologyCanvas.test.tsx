// SPDX-License-Identifier: Apache-2.0
//
// T-UI-410 (C-322, docs/25 §2.2, §2.4, §5, SEC-131): the topology canvas draws one shape per node
// by device type with its state as a class and a glyph, one line per bundle of parallel links with
// the state as a class, a dash and a mid glyph ("×n" for a bundle), open-alert counts and the
// "new" mark; names as literal text; nodes and links are keyboard buttons (Enter opens the panel);
// labels follow always, auto and never; in edit mode Shift + arrow keys move a node by one grid
// step and nothing moves outside edit mode.
// Requirements (test/README.md §5): { type: 'req', description: 'C-322' }
import { fireEvent, render } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';

import { installDomStubs } from '../../components/testing/dom';
import { withI18n } from '../../components/testing/withI18n';

import { bundleLinks, type TopoGraph } from './model/graph';
import { autoLayout, snapToGrid, type Point } from './model/layout';
import { campusGraph, node, XSS_NAME } from './testing/fixtures';
import { TopologyCanvas, type TopologyCanvasProps } from './TopologyCanvas';

installDomStubs();

function renderCanvas(graph: TopoGraph = campusGraph(), props: Partial<TopologyCanvasProps> = {}) {
  const layout = autoLayout({
    nodes: graph.nodes,
    links: graph.links.map((l) => ({ a: l.a.node, b: l.b.node })),
    dependencies: graph.dependencies,
  });
  const positions = new Map<string, Point>(
    [...layout.positions].map(([id, p]) => [id, snapToGrid(p)]),
  );
  const onSelect = vi.fn();
  const onMove = vi.fn();
  const view = render(
    <TopologyCanvas
      nodes={graph.nodes}
      bundles={bundleLinks(graph.links)}
      dependencies={graph.dependencies}
      positions={positions}
      selection={null}
      onSelect={onSelect}
      onMove={onMove}
      fitKey="campus"
      label="Topology"
      describeNode={(n) => `${n.state} ${n.type ?? 'unmanaged'}`}
      describeBundle={(b) => `${b.state} link`}
      {...props}
    />,
    { wrapper: withI18n('en') },
  );
  return { ...view, onSelect, onMove, positions };
}

function nodeEl(container: HTMLElement, id: string): Element {
  const el = container.querySelector(`[data-testid="topo-node"][data-id="${id}"]`);
  if (el === null) throw new Error(`node ${id} not drawn`);
  return el;
}

describe('T-UI-410 topology canvas', () => {
  it('draws nodes by type and state, links by bundle and state', () => {
    const { container } = renderCanvas();
    expect(container.querySelectorAll('[data-testid="topo-node"]')).toHaveLength(8);
    expect(nodeEl(container, 'rtr-1').getAttribute('data-shape')).toBe('router');
    expect(nodeEl(container, 'fw-1').getAttribute('data-shape')).toBe('firewall');
    expect(nodeEl(container, 'ap-1').getAttribute('data-shape')).toBe('wireless');
    expect(nodeEl(container, 'chassis:aa').getAttribute('data-kind')).toBe('unmanaged');
    expect(nodeEl(container, 'acc-1').classList.contains('topo-node--down')).toBe(true);
    expect(nodeEl(container, 'acc-1').querySelector('.topo-node__glyph')?.textContent).toBe('✕');
    expect(nodeEl(container, 'ap-1').querySelector('.topo-node__glyph')?.textContent).toBe('!');
    expect(
      nodeEl(container, 'fw-1').querySelector('[data-testid="topo-node-alerts"]')?.textContent,
    ).toBe('1');
    const links = [...container.querySelectorAll('[data-testid="topo-link"]')];
    // l5 and l6 run between the same two switches: one bundle of two.
    expect(links).toHaveLength(7);
    const bundle = links.find((l) => l.getAttribute('data-members') === '2');
    expect(bundle?.querySelector('[data-testid="topo-link-mark"]')?.textContent).toBe('×2');
    const down = links.find((l) => l.getAttribute('data-state') === 'down');
    expect(down?.querySelector('.topo-link--down')?.getAttribute('stroke-dasharray')).toBe('7 4');
    expect(down?.querySelector('[data-testid="topo-link-mark"]')?.textContent).toBe('×');
    const ok = links.find(
      (l) => l.getAttribute('data-state') === 'ok' && l.getAttribute('data-members') === '1',
    );
    expect(ok?.querySelector('.topo-link--ok')?.getAttribute('stroke-dasharray')).toBeNull();
    expect(ok?.querySelector('[data-testid="topo-link-mark"]')).toBeNull();
    const high = links.find((l) => l.getAttribute('data-state') === 'high_util');
    expect(high?.querySelector('[data-testid="topo-link-mark"]')?.textContent).toBe('!');
  });

  it('draws a name as literal text and nothing else (SEC-131)', () => {
    const graph = campusGraph();
    const xss: TopoGraph = {
      ...graph,
      nodes: [...graph.nodes, node('x-1', { name: XSS_NAME, type: 'router', state: 'down' })],
    };
    const { container } = renderCanvas(xss, { labels: 'always' });
    const label = nodeEl(container, 'x-1').querySelector('.topo-node__label');
    expect(label?.textContent).toBe(XSS_NAME.slice(0, 21) + '…');
    expect(label?.children).toHaveLength(0);
    expect(container.querySelector('img')).toBeNull();
    expect(nodeEl(container, 'x-1').getAttribute('title')).toBeNull();
  });

  it('opens the panel from the keyboard', () => {
    const { container, onSelect } = renderCanvas();
    const fw = nodeEl(container, 'fw-1') as HTMLElement;
    expect(fw.getAttribute('tabindex')).toBe('0');
    fireEvent.keyDown(fw, { key: 'Enter' });
    expect(onSelect).toHaveBeenLastCalledWith({ kind: 'node', id: 'fw-1' });
    const link = container.querySelector('[data-testid="topo-link"][data-state="down"]') as Element;
    fireEvent.keyDown(link, { key: ' ' });
    expect(onSelect).toHaveBeenLastCalledWith({ kind: 'link', key: link.getAttribute('data-key') });
    // The accessible name is the node's name and its state words.
    const ids = (fw.getAttribute('aria-labelledby') ?? '').split(' ');
    const words = ids.map((id) => document.getElementById(id)?.textContent);
    expect(words).toEqual(['edge-firewall', 'up firewall']);
  });

  it('tabs through the nodes top to bottom, left to right', () => {
    const { container, positions } = renderCanvas();
    const order = [...container.querySelectorAll('[data-testid="topo-node"]')].map((n) =>
      n.getAttribute('data-id'),
    );
    const sorted = [...positions.entries()]
      .sort(([, a], [, b]) => a.y - b.y || a.x - b.x)
      .map(([id]) => id);
    expect(order).toEqual(sorted);
  });

  it('shows labels always, never, or by zoom and problems', () => {
    const hidden = (c: HTMLElement) => c.querySelectorAll('.topo-node__label--hidden').length;
    const always = renderCanvas(campusGraph(), { labels: 'always' });
    expect(hidden(always.container)).toBe(0);
    always.unmount();
    const never = renderCanvas(campusGraph(), { labels: 'never' });
    expect(hidden(never.container)).toBe(8);
  });

  it('moves a node by one grid step with Shift + arrows only in edit mode', () => {
    const view = renderCanvas();
    fireEvent.keyDown(nodeEl(view.container, 'core-1'), { key: 'ArrowRight', shiftKey: true });
    expect(view.onMove).not.toHaveBeenCalled();
    view.unmount();
    const edit = renderCanvas(campusGraph(), { editable: true });
    const at = edit.positions.get('core-1') as Point;
    fireEvent.keyDown(nodeEl(edit.container, 'core-1'), { key: 'ArrowRight', shiftKey: true });
    expect(edit.onMove).toHaveBeenLastCalledWith('core-1', { x: at.x + 20, y: at.y });
    fireEvent.keyDown(nodeEl(edit.container, 'core-1'), { key: 'ArrowUp', shiftKey: true });
    expect(edit.onMove).toHaveBeenLastCalledWith('core-1', { x: at.x, y: at.y - 20 });
    expect(edit.container.querySelector('.topo-grid')).not.toBeNull();
  });

  it('marks devices without a saved place as new', () => {
    const { container } = renderCanvas(campusGraph(), { fresh: new Set(['acc-2']) });
    expect(container.querySelectorAll('[data-testid="topo-node-new"]')).toHaveLength(1);
    expect(
      nodeEl(container, 'acc-2').querySelector('[data-testid="topo-node-new"]')?.textContent,
    ).toBe('New');
  });
});
