// SPDX-License-Identifier: Apache-2.0
//
// T-UI-417 (C-322, docs/25 §2, §5): the topology map screen around the canvas: the map choice,
// the search that centres the best match (Enter opens it, "next" walks the matches, no match says
// so), "problems only" (off while editing), the counts, the last update and the stale band after a
// failed refresh, the hidden and truncated notes, the empty state, and the edit mode of a saved map
// for operators (no edit on "all devices" or for viewers; drag draft, reset to automatic, save with
// the map version, saved / version conflict with reload / failed).
// T-UI-418 (C-322, docs/25 §2.4, §5, SEC-131): the side panel: a device's state with glyph and
// word, address, vendor, alerts, location with links to the room and the rack, its links (each
// opens the link) and the way to its screen; an unmanaged neighbour with the register shortcut for
// administrators only; a link's two ends per member with interface links, speed, traffic,
// utilisation and errors, the down count, the one-side note, the 1-hour chart of a monitored end
// (none when neither end is monitored), loading and failure; collected names as text.
// T-UI-419 (C-322, docs/25 §2.1, §5): the words of a node and of a bundle (type, state, alerts,
// parallel and down members, one side, stale) and the legend: every state with its glyph or dash
// and the count on the map, never colour alone.
// Requirements (test/README.md §5): { type: 'req', description: 'C-322' }
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { fireEvent, render, renderHook, screen, waitFor, within } from '@testing-library/react';
import type { ReactNode } from 'react';
import { I18nextProvider } from 'react-i18next';
import { MemoryRouter } from 'react-router';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { envelope, installApiStub, uninstallApiStub, type ApiStub } from '../../../test/apiStub';
import { untrusted } from '../../api/untrusted';
import { installDomStubs } from '../../components/testing/dom';
import { findInjectedMarkup } from '../../components/testing/xssPayloads';
import { createI18n } from '../../i18n';

import { useTopologyWords } from './labels';
import { chartEnd, higher, type LinkEndDetail, type TopoLinkDetail } from './model/detail';
import { bundleLinks, graphCounts, pairKey, type TopoGraph } from './model/graph';
import { campusGraph, link, node, XSS_NAME } from './testing/fixtures';
import type { LinkDetailRead } from './TopologyPanel';
import type { SaveOutcome, TopologyMapInfo, TopologyViewProps } from './TopologyView';

// uPlot (the link chart of the side panel) reads matchMedia when it is imported: install the
// jsdom stand-ins first.
await vi.hoisted(async () => {
  (await import('../../charts/testing/uplotDom')).installUplotDom();
});
const { TopologyLegend } = await import('./TopologyLegend');
const { registerHref, TopologyPanel } = await import('./TopologyPanel');
const { selectedLinkIds, TopologyView } = await import('./TopologyView');

const FIND = { timeout: 5000 };
let stub: ApiStub;

function wrapperFor(lang: 'en' | 'ko' = 'en') {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  const i18n = createI18n(lang);
  return function Wrapper({ children }: { readonly children: ReactNode }) {
    return (
      <QueryClientProvider client={queryClient}>
        <I18nextProvider i18n={i18n}>
          <MemoryRouter>{children}</MemoryRouter>
        </I18nextProvider>
      </QueryClientProvider>
    );
  };
}

beforeEach(() => {
  installDomStubs();
  stub = installApiStub();
  stub.on('POST /api/v1/metrics/query', () => envelope({ series: [], warnings: [] }));
});

afterEach(() => {
  uninstallApiStub();
  Reflect.deleteProperty(window, '__xss');
});

const SAVED_MAP: TopologyMapInfo = {
  id: '7a0a0000-0000-4000-8000-000000000001',
  name: untrusted('Campus'),
  layoutMode: 'manual',
  layout: new Map([['rtr-1', { x: 0, y: 0 }]]),
  version: 3,
};

function renderView(props: Partial<TopologyViewProps> = {}, lang: 'en' | 'ko' = 'en') {
  const callbacks = {
    onMapChange: vi.fn(),
    onQuery: vi.fn(),
    onProblems: vi.fn(),
    onSelect: vi.fn(),
    onReload: vi.fn(),
    onSaveLayout: vi.fn<TopologyViewProps['onSaveLayout']>(() => Promise.resolve('saved')),
  };
  const all: TopologyViewProps = {
    graph: campusGraph(),
    map: null,
    maps: [{ id: SAVED_MAP.id, name: SAVED_MAP.name }],
    q: '',
    problems: false,
    selection: null,
    linkDetail: null,
    updatedAt: Date.parse('2026-12-09T09:00:05Z'),
    refreshFailed: false,
    canEdit: false,
    canRegister: false,
    ...callbacks,
    ...props,
  };
  const view = render(<TopologyView {...all} />, { wrapper: wrapperFor(lang) });
  return { ...view, ...callbacks, props: all };
}

function drawnNodes(container: HTMLElement): string[] {
  return [...container.querySelectorAll('[data-testid="topo-node"]')].map(
    (el) => el.getAttribute('data-id') ?? '',
  );
}

describe('T-UI-417 topology map screen', () => {
  it('T-UI-417 shows the counts, the last update and every device of the map', () => {
    const { container } = renderView();
    expect(screen.getByTestId('topo-counts')).toHaveTextContent('8 devices, 8 links');
    expect(screen.getByTestId('topo-counts')).toHaveTextContent('5 problems');
    expect(screen.getByTestId('topo-updated')).toBeInTheDocument();
    expect(drawnNodes(container)).toHaveLength(8);
    expect(screen.getByTestId('topo-hidden')).toHaveTextContent('2');
    expect(screen.queryByTestId('topo-stale')).toBeNull();
    expect(screen.queryByTestId('topo-truncated')).toBeNull();
    // No edit on "all devices", nor for a viewer.
    expect(screen.queryByTestId('topo-edit')).toBeNull();
  });

  it('T-UI-417 keeps the last data under a stale band when a refresh fails', () => {
    const graph: TopoGraph = { ...campusGraph(), truncated: true, hiddenDevices: 0 };
    renderView({ graph, refreshFailed: true });
    const band = screen.getByTestId('topo-stale');
    expect(band).toHaveAttribute('role', 'status');
    expect(band).toHaveTextContent('!');
    expect(screen.getByTestId('topo-truncated')).toBeInTheDocument();
    expect(screen.queryByTestId('topo-hidden')).toBeNull();
  });

  it('T-UI-417 says what to do when nothing is visible', () => {
    const graph: TopoGraph = { ...campusGraph(), nodes: [], links: [], hiddenDevices: 0 };
    renderView({ graph });
    expect(screen.getByTestId('topo-empty')).toBeInTheDocument();
    expect(screen.queryByTestId('topo-canvas')).toBeNull();
  });

  it('T-UI-417 problems only draws the devices with a problem and their neighbours', () => {
    const { container } = renderView({ problems: true });
    const drawn = drawnNodes(container);
    expect(drawn).toContain('acc-1');
    expect(drawn).toContain('ap-1');
    expect(drawn).toContain('fw-1');
    expect(drawn.length).toBeLessThan(8);
    expect(screen.getByTestId('topo-problems')).toBeChecked();
  });

  it('T-UI-417 the toolbar sends the map, the search and problems only up', () => {
    const view = renderView();
    fireEvent.change(screen.getByTestId('topo-search'), { target: { value: 'core' } });
    expect(view.onQuery).toHaveBeenCalledWith('core');
    fireEvent.click(screen.getByTestId('topo-problems'));
    expect(view.onProblems).toHaveBeenCalledWith(true);
  });

  it('T-UI-417 search: counts the matches, Enter opens the best one, next walks, none says so', () => {
    const view = renderView({ q: 'core' });
    expect(screen.getByTestId('topo-search-count')).toHaveTextContent('1 of 2');
    fireEvent.keyDown(screen.getByTestId('topo-search'), { key: 'Enter' });
    expect(view.onSelect).toHaveBeenLastCalledWith({ kind: 'node', id: 'core-1' });
    fireEvent.click(screen.getByTestId('topo-search-next'));
    expect(screen.getByTestId('topo-search-count')).toHaveTextContent('2 of 2');
    fireEvent.keyDown(screen.getByTestId('topo-search'), { key: 'Enter' });
    expect(view.onSelect).toHaveBeenLastCalledWith({ kind: 'node', id: 'core-2' });
    view.rerender(<TopologyView {...view.props} q="nothing-like-this" />);
    expect(screen.getByTestId('topo-search-none')).toBeInTheDocument();
    expect(screen.queryByTestId('topo-search-next')).toBeNull();
  });

  it('T-UI-417 a selection opens the side panel; an unknown selection does not', () => {
    const first = renderView({ selection: { kind: 'node', id: 'core-1' } });
    expect(screen.getByTestId('topo-panel')).toHaveAttribute('data-kind', 'node');
    first.unmount();
    renderView({ selection: { kind: 'node', id: 'gone' } });
    expect(screen.queryByTestId('topo-panel')).toBeNull();
  });

  it('T-UI-417 edit mode of a saved map: draft, reset to automatic, save with the version', async () => {
    const view = renderView({ map: SAVED_MAP, canEdit: true, problems: true });
    fireEvent.click(screen.getByTestId('topo-edit'));
    expect(screen.getByTestId('topo-edit-hint')).toBeInTheDocument();
    // Problems only and the map choice wait while editing (every node may move).
    expect(screen.getByTestId('topo-problems')).toBeDisabled();
    expect(drawnNodes(view.container)).toHaveLength(8);
    // Shift + arrow moves the focused node one grid step in edit mode.
    const rtr = view.container.querySelector('[data-testid="topo-node"][data-id="rtr-1"]');
    if (rtr === null) throw new Error('rtr-1 not drawn');
    fireEvent.keyDown(rtr, { key: 'ArrowRight', shiftKey: true });
    fireEvent.click(screen.getByTestId('topo-edit-save'));
    await waitFor(() => {
      expect(view.onSaveLayout).toHaveBeenCalledTimes(1);
    });
    const save = view.onSaveLayout.mock.calls[0]?.[0];
    expect(save?.layoutMode).toBe('manual');
    expect(save?.version).toBe(3);
    expect(Object.keys(save?.layout ?? {}).sort()).toEqual(
      campusGraph()
        .nodes.map((n) => n.id)
        .sort(),
    );
    expect(await screen.findByTestId('topo-edit-saved', {}, FIND)).toBeInTheDocument();
    expect(screen.queryByTestId('topo-edit-save')).toBeNull();

    // Reset to automatic saves the automatic mode with no positions.
    fireEvent.click(screen.getByTestId('topo-edit'));
    fireEvent.click(screen.getByTestId('topo-edit-reset'));
    fireEvent.click(screen.getByTestId('topo-edit-save'));
    await waitFor(() => {
      expect(view.onSaveLayout).toHaveBeenCalledTimes(2);
    });
    expect(view.onSaveLayout.mock.calls[1]?.[0]).toEqual({
      layoutMode: 'auto',
      layout: {},
      version: 3,
    });
  });

  it('T-UI-417 a version conflict keeps nothing of the draft and offers to reload; a failure says so', async () => {
    let answer: SaveOutcome = 'conflict';
    const view = renderView({
      map: SAVED_MAP,
      canEdit: true,
      onSaveLayout: () => Promise.resolve(answer),
    });
    fireEvent.click(screen.getByTestId('topo-edit'));
    fireEvent.click(screen.getByTestId('topo-edit-save'));
    const conflict = await screen.findByTestId('topo-edit-conflict', {}, FIND);
    expect(conflict).toHaveTextContent(/changed/i);
    // Still editing: the draft is not lost until the user reloads.
    expect(screen.getByTestId('topo-edit-save')).toBeInTheDocument();
    fireEvent.click(screen.getByTestId('topo-edit-reload'));
    expect(view.onReload).toHaveBeenCalledTimes(1);
    expect(screen.queryByTestId('topo-edit-save')).toBeNull();
    answer = 'failed';
    fireEvent.click(screen.getByTestId('topo-edit'));
    fireEvent.click(screen.getByTestId('topo-edit-save'));
    expect(await screen.findByTestId('topo-edit-failed', {}, FIND)).toBeInTheDocument();
    fireEvent.click(screen.getByTestId('topo-edit-cancel'));
    expect(screen.queryByTestId('topo-edit-hint')).toBeNull();
  });

  it('T-UI-417 a viewer has no edit, even on a saved map', () => {
    renderView({ map: SAVED_MAP, canEdit: false });
    expect(screen.queryByTestId('topo-edit')).toBeNull();
  });

  it('T-UI-417 the selected link stands for every member of its bundle', () => {
    const graph = campusGraph();
    expect(
      [...selectedLinkIds({ kind: 'link', key: pairKey('acc-2', 'core-2') }, graph.links)].sort(),
    ).toEqual(['l5', 'l6']);
    expect(selectedLinkIds({ kind: 'node', id: 'core-2' }, graph.links)).toEqual([]);
    expect(selectedLinkIds(null, graph.links)).toEqual([]);
  });

  it('T-UI-417 renders in Korean without a missing key', () => {
    renderView({ map: SAVED_MAP, canEdit: true, refreshFailed: true }, 'ko');
    const toolbars = screen.getAllByRole('toolbar');
    expect(toolbars.length).toBeGreaterThan(0);
    for (const toolbar of toolbars) {
      expect(toolbar.textContent).not.toMatch(/topology:|facility\./);
    }
    expect(screen.getByTestId('topo-stale').textContent).not.toMatch(/topology:/);
  });
});

function end(nodeId: string, overrides: Partial<LinkEndDetail> = {}): LinkEndDetail {
  return {
    node: nodeId,
    nodeName: untrusted(nodeId),
    interfaceName: untrusted('Gi1/0/1'),
    interfaceId: `${nodeId}-if`,
    ifIndex: 1,
    monitored: true,
    status: 'up',
    speedBps: 1e9,
    inBps: 2e8,
    outBps: 1e8,
    inUtilization: 20,
    outUtilization: 10,
    inErrors: 0,
    outErrors: 0,
    ...overrides,
  };
}

function renderPanel(
  graph: TopoGraph,
  selection: Parameters<typeof TopologyPanel>[0]['selection'],
  props: { linkDetail?: LinkDetailRead | null; canRegister?: boolean } = {},
) {
  const onSelect = vi.fn();
  const bundles = new Map(bundleLinks(graph.links).map((b) => [b.key, b]));
  const view = render(
    <TopologyPanel
      selection={selection}
      nodes={new Map(graph.nodes.map((n) => [n.id, n]))}
      links={graph.links}
      bundles={bundles}
      linkDetail={props.linkDetail ?? null}
      canRegister={props.canRegister ?? false}
      onSelect={onSelect}
    />,
    { wrapper: wrapperFor() },
  );
  return { ...view, onSelect };
}

describe('T-UI-418 topology side panel', () => {
  it('T-UI-418 a device: state as glyph and word, facts, location links and its links', () => {
    const graph = campusGraph();
    const located = graph.nodes.map((n) =>
      n.id === 'acc-1'
        ? {
            ...n,
            openAlerts: 2,
            location: {
              site: untrusted('Seoul DC'),
              room: untrusted('Room 3'),
              roomId: '7b0a0000-0000-4000-8000-000000000001',
              rack: untrusted('A01'),
              rackId: '7c0a0000-0000-4000-8000-000000000001',
              uStart: 40,
            },
          }
        : n,
    );
    const view = renderPanel({ ...graph, nodes: located }, { kind: 'node', id: 'acc-1' });
    expect(screen.getByTestId('topo-panel-title')).toHaveTextContent('access-1');
    const state = screen.getByTestId('topo-panel-state');
    expect(state).toHaveAttribute('data-state', 'down');
    expect(state).toHaveTextContent('Down');
    expect(state).toHaveTextContent('Switch');
    expect(state.querySelector('[aria-hidden="true"]')?.textContent).not.toBe('');
    expect(screen.getByTestId('topo-panel-address')).toHaveTextContent('10.0.2.1');
    expect(screen.getByTestId('topo-panel-alerts')).toHaveTextContent('2 open alerts');
    const location = screen.getByTestId('topo-panel-location');
    expect(location).toHaveTextContent('Seoul DC / Room 3 / A01 / U40');
    const hrefs = within(location)
      .getAllByRole('link')
      .map((a) => a.getAttribute('href'));
    expect(hrefs).toEqual([
      '/network/facility/rooms/7b0a0000-0000-4000-8000-000000000001',
      '/network/facility/racks/7c0a0000-0000-4000-8000-000000000001',
    ]);
    expect(screen.getByTestId('topo-panel-open')).toHaveAttribute('href', '/network/devices/acc-1');
    const links = screen.getAllByTestId('topo-panel-link');
    expect(links).toHaveLength(2);
    expect(links[0]).toHaveAccessibleName(/core-a/);
    fireEvent.click(links[0] as HTMLElement);
    expect(view.onSelect).toHaveBeenCalledWith({ kind: 'link', key: pairKey('acc-1', 'core-1') });
  });

  it('T-UI-418 a device not in a rack says so', () => {
    renderPanel(campusGraph(), { kind: 'node', id: 'core-1' });
    expect(screen.getByTestId('topo-panel-location')).toHaveTextContent('Not placed in a rack');
  });

  it('T-UI-418 an unmanaged neighbour: what is known, register for administrators only', () => {
    const graph = campusGraph();
    const nodes = graph.nodes.map((n) =>
      n.id === 'chassis:aa' ? { ...n, address: '10.9.9.9' } : n,
    );
    const first = renderPanel({ ...graph, nodes }, { kind: 'node', id: 'chassis:aa' });
    expect(screen.getByTestId('topo-panel-state')).toHaveTextContent('Not monitored');
    expect(screen.queryByTestId('topo-panel-register')).toBeNull();
    expect(screen.queryByTestId('topo-panel-open')).toBeNull();
    first.unmount();
    renderPanel({ ...graph, nodes }, { kind: 'node', id: 'chassis:aa' }, { canRegister: true });
    expect(screen.getByTestId('topo-panel-register')).toHaveAttribute(
      'href',
      '/admin/network?tab=devices&register=10.9.9.9',
    );
    expect(registerHref(null)).toBe('/admin/network?tab=devices&register=1');
    expect(registerHref('fe80::1')).toBe('/admin/network?tab=devices&register=fe80%3A%3A1');
  });

  it('T-UI-418 a link: both ends of every member, figures, down count and the 1-hour chart', async () => {
    const graph = campusGraph();
    const key = pairKey('acc-2', 'core-2');
    const detail: TopoLinkDetail = {
      id: 'ab12cd34ef567890',
      state: 'ok',
      utilThreshold: 80,
      members: [
        {
          id: 'l5',
          a: end('core-2', { nodeName: untrusted('core-b') }),
          b: end('acc-2', { nodeName: untrusted('access-2'), inErrors: 12 }),
          state: 'ok',
          oneSide: false,
          stale: false,
          protocols: ['lldp'],
          lastSeen: '2026-12-09T09:00:00Z',
        },
        {
          id: 'l6',
          a: end('core-2', { interfaceName: untrusted('Gi1/0/2'), status: 'down', inBps: null }),
          b: end('acc-2', { monitored: false, interfaceId: null, status: null }),
          state: 'down',
          oneSide: true,
          stale: false,
          protocols: ['lldp'],
          lastSeen: '2026-12-09T09:00:00Z',
        },
      ],
    };
    renderPanel(graph, { kind: 'link', key }, { linkDetail: { status: 'ready', detail } });
    expect(screen.getByTestId('topo-panel')).toHaveAttribute('data-kind', 'link');
    const members = screen.getAllByTestId('topo-link-member');
    expect(members).toHaveLength(2);
    const ifLinks = within(members[0] as HTMLElement).getAllByTestId('topo-link-end-if');
    expect(ifLinks.map((a) => a.getAttribute('href'))).toEqual([
      '/network/interfaces/core-2-if',
      '/network/interfaces/acc-2-if',
    ]);
    // The unmonitored end says so in words.
    expect(members[1]).toHaveTextContent('Not monitored');
    expect(within(members[1] as HTMLElement).getAllByTestId('topo-link-end-if')).toHaveLength(1);
    expect(members[0]).toHaveTextContent('12');
    expect(await screen.findByTestId('topo-panel-chart', {}, FIND)).toBeInTheDocument();
    await waitFor(() => {
      expect(stub.calls('POST /api/v1/metrics/query').length).toBeGreaterThan(0);
    }, FIND);
  });

  it('T-UI-418 a link with no monitored end has no chart; loading and failure are said', () => {
    const graph = campusGraph();
    const key = pairKey('acc-1', 'chassis:aa');
    const detail: TopoLinkDetail = {
      id: 'ab12cd34ef567891',
      state: 'unknown',
      utilThreshold: 80,
      members: [
        {
          id: 'l8',
          a: end('acc-1', { monitored: false, interfaceId: null }),
          b: end('chassis:aa', { monitored: false, interfaceId: null, interfaceName: null }),
          state: 'unknown',
          oneSide: true,
          stale: false,
          protocols: ['lldp'],
          lastSeen: null,
        },
      ],
    };
    const ready = renderPanel(
      graph,
      { kind: 'link', key },
      { linkDetail: { status: 'ready', detail } },
    );
    expect(screen.getByTestId('topo-panel-no-traffic')).toBeInTheDocument();
    expect(screen.queryByTestId('topo-panel-chart')).toBeNull();
    ready.unmount();
    const loading = renderPanel(
      graph,
      { kind: 'link', key },
      { linkDetail: { status: 'loading' } },
    );
    expect(screen.queryByTestId('topo-link-member')).toBeNull();
    loading.unmount();
    renderPanel(graph, { kind: 'link', key }, { linkDetail: { status: 'error' } });
    expect(screen.getByTestId('topo-panel-error')).toHaveAttribute('role', 'alert');
  });

  it('T-UI-418 the close button clears the selection', () => {
    const view = renderPanel(campusGraph(), { kind: 'node', id: 'core-1' });
    fireEvent.click(screen.getByTestId('topo-panel-close'));
    expect(view.onSelect).toHaveBeenCalledWith(null);
  });

  it('T-UI-418 renders collected names, vendors, interfaces and locations as text (SEC-131)', () => {
    const graph: TopoGraph = {
      nodes: [
        node('x-1', {
          name: XSS_NAME,
          vendor: untrusted(XSS_NAME),
          location: {
            site: untrusted(XSS_NAME),
            room: untrusted(XSS_NAME),
            roomId: '7b0a0000-0000-4000-8000-000000000001',
            rack: untrusted(XSS_NAME),
            rackId: '7c0a0000-0000-4000-8000-000000000001',
            uStart: 1,
          },
        }),
        node('x-2', { name: XSS_NAME }),
      ],
      links: [link('lx', 'x-1', 'x-2', { aIf: XSS_NAME, bIf: XSS_NAME })],
      dependencies: [],
      hiddenDevices: 0,
      truncated: false,
      asOf: '2026-12-09T09:00:00Z',
    };
    const first = renderPanel(graph, { kind: 'node', id: 'x-1' });
    expect(screen.getByTestId('topo-panel-title')).toHaveTextContent(XSS_NAME);
    expect(findInjectedMarkup(first.container)).toEqual([]);
    first.unmount();
    const detail: TopoLinkDetail = {
      id: 'ab12cd34ef567892',
      state: 'ok',
      utilThreshold: 80,
      members: [
        {
          id: 'lx',
          a: end('x-1', { nodeName: untrusted(XSS_NAME), interfaceName: untrusted(XSS_NAME) }),
          b: end('x-2', { nodeName: untrusted(XSS_NAME), interfaceName: untrusted(XSS_NAME) }),
          state: 'ok',
          oneSide: false,
          stale: false,
          protocols: ['lldp'],
          lastSeen: null,
        },
      ],
    };
    const second = renderPanel(
      graph,
      { kind: 'link', key: pairKey('x-1', 'x-2') },
      { linkDetail: { status: 'ready', detail } },
    );
    expect(findInjectedMarkup(second.container)).toEqual([]);
    expect(Reflect.get(window, '__xss')).toBeUndefined();
  });

  it('T-UI-418 the chart reads the preferred monitored end, else the first monitored one', () => {
    const member = (a: LinkEndDetail, b: LinkEndDetail) => ({
      id: 'm',
      a,
      b,
      state: 'ok' as const,
      oneSide: false,
      stale: false,
      protocols: [],
      lastSeen: null,
    });
    const detail: TopoLinkDetail = {
      id: 'x',
      state: 'ok',
      utilThreshold: 80,
      members: [member(end('a', { monitored: false }), end('b'))],
    };
    expect(chartEnd(detail, 'a')?.node).toBe('b');
    expect(chartEnd(detail, 'b')?.node).toBe('b');
    expect(chartEnd({ ...detail, members: [member(end('a'), end('b'))] }, 'b')?.node).toBe('b');
    expect(
      chartEnd(
        {
          ...detail,
          members: [member(end('a', { monitored: false }), end('b', { interfaceName: null }))],
        },
        null,
      ),
    ).toBeNull();
    expect(higher(null, null)).toBeNull();
    expect(higher(3, null)).toBe(3);
    expect(higher(null, 4)).toBe(4);
    expect(higher(3, 4)).toBe(4);
  });
});

describe('T-UI-419 topology words and legend', () => {
  it('T-UI-419 describes a node and a bundle in words', () => {
    const { result } = renderHook(() => useTopologyWords(), { wrapper: wrapperFor() });
    const words = result.current;
    expect(words.describeNode(node('n', { type: 'firewall', state: 'down', openAlerts: 2 }))).toBe(
      'Firewall, Down, 2 open alerts',
    );
    expect(words.describeNode(node('n', { type: 'gizmo', stale: true }))).toMatch(/^Device, Up, /);
    expect(words.nodeType(node('u', { kind: 'unmanaged', type: null }))).toBe('Neighbour');
    const bundle = bundleLinks([
      link('a', 'x', 'y', { state: 'down' }),
      link('b', 'x', 'y', { observed: 'one_side' }),
    ])[0];
    if (bundle === undefined) throw new Error('no bundle');
    const said = words.describeBundle(bundle);
    expect(said).toContain('Down');
    expect(said).toContain('2 parallel links');
    expect(said).toContain('1 of 2 down');
    // Seen from one side only when no member is seen from both.
    expect(said).not.toMatch(/one side/i);
    const oneSide = bundleLinks([
      link('a', 'x', 'y', { observed: 'one_side' }),
      link('b', 'x', 'y', { observed: 'one_side' }),
    ])[0];
    if (oneSide === undefined) throw new Error('no bundle');
    expect(words.describeBundle(oneSide)).toMatch(/one side/i);
  });

  it('T-UI-419 the legend lists each state with a mark and its count', () => {
    const graph = campusGraph();
    render(
      <TopologyLegend
        nodeCounts={graphCounts(graph).nodes}
        linkCounts={graphCounts(graph).links}
        showFresh
        showDependencies={graph.dependencies.length > 0}
      />,
      { wrapper: wrapperFor() },
    );
    const legend = screen.getByTestId('topo-legend');
    const nodeRows = within(legend).getAllByTestId('topo-legend-node');
    const linkRows = within(legend).getAllByTestId('topo-legend-link');
    expect(nodeRows.map((r) => r.getAttribute('data-state'))).toEqual(
      expect.arrayContaining(['up', 'down', 'unresponsive', 'unmanaged']),
    );
    expect(linkRows.map((r) => r.getAttribute('data-state'))).toEqual(
      expect.arrayContaining(['ok', 'high_util', 'down', 'unknown']),
    );
    const down = nodeRows.find((r) => r.getAttribute('data-state') === 'down');
    expect(down).toHaveTextContent('Down');
    expect(down).toHaveTextContent('1');
    // Every row has its words next to the swatch: never colour alone.
    for (const row of [...nodeRows, ...linkRows]) {
      expect(row.textContent.trim()).not.toBe('');
    }
  });

  it('T-UI-419 the words switch with the language', () => {
    const { result } = renderHook(() => useTopologyWords(), { wrapper: wrapperFor('ko') });
    const said = result.current.describeNode(node('n', { type: 'router', state: 'down' }));
    expect(said).not.toMatch(/topology:/);
    expect(said).not.toBe('Router, Down');
  });
});
