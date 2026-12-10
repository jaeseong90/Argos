// SPDX-License-Identifier: Apache-2.0
//
// The map tools on the topology screen (docs/26 §3.3 and §3.4, ADR-0011 C-327), over the API stub:
// T-UI-544 (impact range): a device that is down shows its impact at once (the answer's affected
// nodes and links marked with rings and a dashed halo, the rest faded, a legend entry), any other
// device on request; the panel says the root and its basis, the affected devices and neighbours
// worst first with links to their screens, and the hidden count.
// T-UI-545 (manual links): drawing a link (two devices picked on the map, unmanaged and the same
// device refused, an interface of each end from GET /network/devices/{id}/interfaces, a
// description) sends one POST; a manual link is drawn dash-dotted with its "manual" note, its
// panel lists it with the way to change it (PUT with the version read) or delete it (DELETE with
// the version, asked first); an observation that supersedes it says "observed"; refusals say what
// to fix and a version conflict offers a reload.
// T-UI-546 (annotations on the map): areas, notes and sub-map nodes are drawn with their names and
// states (a mark next to the colour); a sub-map opens its map; a deleted one does not.
// T-UI-547 (editor): Enter selects, Shift + Enter adds, Shift + arrows move the selection
// together, Ctrl + A selects everything, Delete removes only annotations; the editor panel edits
// the name, colour, size, note text and sub-map map.
// T-UI-548 (undo and redo): Ctrl + Z, Ctrl + Y and Ctrl + Shift + Z walk the steps (the buttons
// say how many); typing into a field is left to the field.
// T-UI-549 (save): one save sends the layout, the annotations and the version together; problems
// stop the save and select the item; the utilisation labels switch is saved with the map.
// T-SEC-136h (SEC-131, SEC-136): markup in an area name, a note and a manual link description is
// text on the map, in the panels and in the forms.
// Requirements (test/README.md §5): { type: 'req', description: 'C-327' }
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { useState, type ReactNode } from 'react';
import { I18nextProvider } from 'react-i18next';
import { MemoryRouter } from 'react-router';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import {
  envelope,
  errorBody,
  installApiStub,
  noContent,
  uninstallApiStub,
  type ApiStub,
} from '../../../test/apiStub';
import type { TopologyImpact, TopologyManualLink } from '../../api/topology';
import { untrusted } from '../../api/untrusted';
import { installDomStubs } from '../../components/testing/dom';
import { findInjectedMarkup, xssFired } from '../../components/testing/xssPayloads';
import { createI18n } from '../../i18n';
import { ifaceRow } from '../network/testing/fixtures';

import type { MapAnnotations, SubmapState } from './model/annotations';
import { MANUAL_DASH, pairKey, type TopoGraph } from './model/graph';
import { campusGraph, link } from './testing/fixtures';
import type { TopoSelection } from './TopologyCanvas';
import type { LayoutSave, TopologyMapInfo, TopologyViewProps } from './TopologyView';

// uPlot (the link chart of the side panel) reads matchMedia when it is imported.
await vi.hoisted(async () => {
  (await import('../../charts/testing/uplotDom')).installUplotDom();
});
const { TopologyView } = await import('./TopologyView');

const FIND = { timeout: 5000 };
const MAP_ID = '7a0a0000-0000-4000-8000-000000000001';
const OTHER_MAP = '7a0a0000-0000-4000-8000-000000000002';
const GONE_MAP = '7a0a0000-0000-4000-8000-000000000003';
const IMPACT = 'GET /api/v1/network/topology/impact';
const MANUAL = 'GET /api/v1/network/topology/manual-links';
const CREATE = 'POST /api/v1/network/topology/manual-links';
const LINK_ID = '9b0a0000-0000-4000-8000-000000000001';
const MARKUP = '<img src=x onerror="window.__xss=1"><b>bold</b>';

let stub: ApiStub;

beforeEach(() => {
  installDomStubs();
  stub = installApiStub();
  stub.on('POST /api/v1/metrics/query', () => envelope({ series: [], warnings: [] }));
});

afterEach(() => {
  uninstallApiStub();
  Reflect.deleteProperty(window, '__xss');
});

function wrapper({ children }: { readonly children: ReactNode }) {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return (
    <QueryClientProvider client={queryClient}>
      <I18nextProvider i18n={createI18n('en')}>
        <MemoryRouter>{children}</MemoryRouter>
      </I18nextProvider>
    </QueryClientProvider>
  );
}

const NO_NOTES: MapAnnotations = {
  areas: [],
  notes: [],
  submaps: [],
  utilizationLabels: false,
};

function savedMap(overrides: Partial<TopologyMapInfo> = {}): TopologyMapInfo {
  return {
    id: MAP_ID,
    name: untrusted('Campus'),
    layoutMode: 'manual',
    layout: new Map([['rtr-1', { x: 100, y: 100 }]]),
    version: 3,
    annotations: NO_NOTES,
    submaps: new Map(),
    ...overrides,
  };
}

/** The screen with the selection kept as the page keeps it (in the address). */
function Harness(props: TopologyViewProps & { readonly initial: TopoSelection | null }) {
  const { initial, ...rest } = props;
  const [selection, setSelection] = useState<TopoSelection | null>(initial);
  return (
    <TopologyView
      {...rest}
      selection={selection}
      onSelect={(next) => {
        setSelection(next);
        rest.onSelect(next);
      }}
    />
  );
}

function renderTools(props: Partial<TopologyViewProps> = {}, initial: TopoSelection | null = null) {
  const callbacks = {
    onMapChange: vi.fn(),
    onQuery: vi.fn(),
    onProblems: vi.fn(),
    onSelect: vi.fn(),
    onReload: vi.fn(),
    onSaveLayout: vi.fn<TopologyViewProps['onSaveLayout']>(() => Promise.resolve('saved')),
    onDirtyChange: vi.fn(),
  };
  const all: TopologyViewProps = {
    graph: campusGraph(),
    map: null,
    maps: [
      { id: MAP_ID, name: untrusted('Campus') },
      { id: OTHER_MAP, name: untrusted('Branch') },
    ],
    q: '',
    problems: false,
    selection: null,
    linkDetail: null,
    updatedAt: Date.parse('2026-12-09T09:00:05Z'),
    refreshFailed: false,
    canEdit: true,
    canRegister: false,
    ...callbacks,
    ...props,
  };
  const view = render(<Harness {...all} initial={initial} />, { wrapper });
  return { ...view, ...callbacks };
}

function nodeEl(container: HTMLElement, id: string): SVGGElement {
  const el = container.querySelector<SVGGElement>(`[data-testid="topo-node"][data-id="${id}"]`);
  if (el === null) throw new Error(`node ${id}`);
  return el;
}

function bundleEl(container: HTMLElement, a: string, b: string): SVGGElement {
  const el = container.querySelector<SVGGElement>(
    `[data-testid="topo-link"][data-key="${pairKey(a, b)}"]`,
  );
  if (el === null) throw new Error(`bundle ${a}-${b}`);
  return el;
}

function press(el: Element, key: string, init: Partial<KeyboardEventInit> = {}): void {
  fireEvent.keyDown(el, { key, ...init });
}

function impactAnswer(overrides: Partial<TopologyImpact> = {}): TopologyImpact {
  return {
    device: 'acc-1',
    state: 'down',
    root: { id: 'rtr-1', name: untrusted('edge-router') },
    root_basis: 'core',
    affected: [
      {
        id: 'chassis:aa',
        kind: 'unmanaged',
        name: untrusted('printer-floor-3'),
        state: 'unknown',
        reason: 'path',
      },
    ],
    affected_devices: 0,
    affected_unmanaged: 1,
    hidden_affected: 2,
    links: ['l8'],
    truncated: false,
    as_of: '2026-12-10T01:00:00Z',
    ...overrides,
  };
}

function manualWire(overrides: Partial<TopologyManualLink> = {}): TopologyManualLink {
  return {
    id: LINK_ID,
    a: {
      device: 'rtr-1',
      device_name: untrusted('edge-router'),
      if_index: 3,
      interface: untrusted('Gi0/3'),
      interface_entity_id: null,
      interface_status: 'up',
    },
    b: {
      device: 'core-2',
      device_name: untrusted('core-b'),
      if_index: null,
      interface: null,
      interface_entity_id: null,
      interface_status: null,
    },
    description: untrusted('Carrier line'),
    status: 'ok',
    observed: false,
    link_id: 'm1',
    version: 4,
    created_at: '2026-12-10T01:00:00Z',
    created_by: untrusted('operator'),
    updated_at: '2026-12-10T01:00:00Z',
    updated_by: null,
    ...overrides,
  };
}

/** The campus with a manual link between the edge router and core-b. */
function manualGraph(observed: 'manual' | 'both' = 'manual'): TopoGraph {
  const g = campusGraph();
  return {
    ...g,
    links: [...g.links, link('m1', 'rtr-1', 'core-2', { observed, manualLinks: 1 })],
  };
}

describe('T-UI-544 impact range on the map', () => {
  it('T-UI-544e a device that is down shows its impact at once: rings, halo, faded rest, legend', async () => {
    stub.on(IMPACT, () => envelope(impactAnswer()));
    const { container } = renderTools({}, { kind: 'node', id: 'acc-1' });
    await waitFor(() => {
      expect(nodeEl(container, 'chassis:aa').getAttribute('data-impact')).toBe('affected');
    }, FIND);
    expect(stub.calls(IMPACT)[0]?.query.get('device')).toBe('acc-1');
    expect(nodeEl(container, 'acc-1').getAttribute('data-impact')).toBe('origin');
    // The affected set equals the answer: nothing else is marked.
    const marked = [...container.querySelectorAll('[data-testid="topo-node"][data-impact]')].map(
      (el) => el.getAttribute('data-id'),
    );
    expect(marked.sort()).toEqual(['acc-1', 'chassis:aa']);
    // Not colour alone: rings around the nodes and a dashed halo along the link.
    expect(
      nodeEl(container, 'chassis:aa').querySelector('[data-testid="topo-node-impact"]'),
    ).not.toBeNull();
    const affectedLink = bundleEl(container, 'acc-1', 'chassis:aa');
    expect(affectedLink.getAttribute('data-impact')).toBe('affected');
    expect(
      affectedLink
        .querySelector('[data-testid="topo-link-impact"]')
        ?.getAttribute('stroke-dasharray'),
    ).toBe('2 5');
    expect(bundleEl(container, 'rtr-1', 'fw-1').classList.contains('topo-bundle--dimmed')).toBe(
      true,
    );
    expect(nodeEl(container, 'rtr-1').classList.contains('topo-node--dimmed')).toBe(true);
    expect(screen.getByTestId('topo-legend-impact')).toBeInTheDocument();
    // The panel: summary, root and basis, the list, the hidden count.
    const impact = screen.getByTestId('topo-impact');
    expect(impact).toHaveAttribute('data-shown', 'true');
    expect(within(impact).getByTestId('topo-impact-summary')).toHaveTextContent(
      '0 devices and 1 unmanaged neighbour would lose their connection.',
    );
    expect(within(impact).getByTestId('topo-impact-root')).toHaveAttribute('data-basis', 'core');
    expect(within(impact).getByTestId('topo-impact-root-link')).toHaveTextContent('edge-router');
    const rows = within(impact).getAllByTestId('topo-impact-node');
    expect(rows.map((r) => r.getAttribute('data-id'))).toEqual(['chassis:aa']);
    expect(rows[0]).toHaveAttribute('data-kind', 'unmanaged');
    expect(within(impact).getByTestId('topo-impact-hidden')).toHaveTextContent(
      '2 more affected devices are hidden from you.',
    );
  });

  it('T-UI-544f any other device shows its impact on request; hiding it clears the map', async () => {
    stub.on(IMPACT, () =>
      envelope(
        impactAnswer({
          device: 'core-1',
          state: 'up',
          root_basis: 'dependency',
          affected: [
            {
              id: 'acc-1',
              kind: 'device',
              name: untrusted('access-1'),
              state: 'down',
              reason: 'path',
            },
            {
              id: 'ap-1',
              kind: 'device',
              name: untrusted('ap-lobby'),
              state: 'up',
              reason: 'dependency',
            },
          ],
          affected_devices: 2,
          affected_unmanaged: 0,
          hidden_affected: 0,
          links: ['l4'],
        }),
      ),
    );
    const { container } = renderTools({}, { kind: 'node', id: 'core-1' });
    const impact = await screen.findByTestId('topo-impact', {}, FIND);
    expect(impact).toHaveAttribute('data-shown', 'false');
    expect(stub.calls(IMPACT)).toHaveLength(0);
    fireEvent.click(within(impact).getByTestId('topo-impact-toggle'));
    await waitFor(() => {
      expect(nodeEl(container, 'acc-1').getAttribute('data-impact')).toBe('affected');
    }, FIND);
    expect(stub.calls(IMPACT)[0]?.query.get('device')).toBe('core-1');
    // Worst state first, each device a link to its screen; no hidden note at 0.
    const rows = screen.getAllByTestId('topo-impact-node');
    expect(rows.map((r) => r.getAttribute('data-id'))).toEqual(['acc-1', 'ap-1']);
    expect(within(rows[0] as HTMLElement).getByRole('link')).toHaveAttribute(
      'href',
      expect.stringContaining('acc-1'),
    );
    expect(screen.queryByTestId('topo-impact-hidden')).toBeNull();
    expect(bundleEl(container, 'core-1', 'acc-1').getAttribute('data-impact')).toBe('affected');
    fireEvent.click(screen.getByTestId('topo-impact-toggle'));
    expect(container.querySelector('[data-testid="topo-node"][data-impact]')).toBeNull();
    expect(screen.queryByTestId('topo-legend-impact')).toBeNull();
  });
});

describe('T-UI-545 manual links', () => {
  it('T-UI-545e drawing a link: pick two devices, an interface, a description; one POST', async () => {
    stub.on('GET /api/v1/network/devices/rtr-1/interfaces', () =>
      envelope([ifaceRow(3, 'Gi0/3'), ifaceRow(4, 'Gi0/4')], { next_cursor: null }),
    );
    stub.on('GET /api/v1/network/devices/core-2/interfaces', () =>
      envelope([], { next_cursor: null }),
    );
    stub.on(CREATE, () => envelope(manualWire(), {}, 201));
    const { container, onSelect } = renderTools();
    fireEvent.click(screen.getByTestId('topo-link-draw'));
    expect(screen.getByTestId('topo-draw-hint')).toHaveAttribute('data-step', '1');
    press(nodeEl(container, 'rtr-1'), 'Enter');
    expect(screen.getByTestId('topo-draw-hint')).toHaveAttribute('data-step', '2');
    expect(screen.getByTestId('topo-draw-hint')).toHaveTextContent('edge-router');
    expect(nodeEl(container, 'rtr-1').getAttribute('data-picked')).toBe('true');
    // An unmanaged neighbour and the same device are refused with a reason.
    press(nodeEl(container, 'chassis:aa'), 'Enter');
    expect(screen.getByTestId('topo-draw-problem')).toHaveTextContent(
      'Only monitored devices can be linked.',
    );
    press(nodeEl(container, 'rtr-1'), 'Enter');
    expect(screen.getByTestId('topo-draw-problem')).toHaveTextContent('Choose a different device.');
    // Picking does not open the device panel.
    expect(onSelect).not.toHaveBeenCalled();
    press(nodeEl(container, 'core-2'), 'Enter');
    const dialog = await screen.findByTestId('topo-manual-dialog', {}, FIND);
    expect(screen.queryByTestId('topo-draw-hint')).toBeNull();
    expect(within(dialog).getByTestId('topo-manual-a-if-device')).toHaveTextContent('edge-router');
    expect(within(dialog).getByTestId('topo-manual-b-if-device')).toHaveTextContent('core-b');
    const user = userEvent.setup();
    await waitFor(() => {
      expect(
        within(within(dialog).getByTestId('topo-manual-a-if')).getByRole('combobox'),
      ).toBeEnabled();
    }, FIND);
    await user.click(within(within(dialog).getByTestId('topo-manual-a-if')).getByRole('combobox'));
    await user.click(await screen.findByTestId('topo-manual-a-if-option-3', {}, FIND));
    fireEvent.change(within(dialog).getByTestId('topo-manual-description'), {
      target: { value: '  Carrier line  ' },
    });
    expect(within(dialog).getByTestId('topo-manual-description-count')).toHaveTextContent(
      '12 / 128',
    );
    fireEvent.click(within(dialog).getByTestId('topo-manual-save'));
    expect(await screen.findByTestId('topo-manual-done', {}, FIND)).toHaveTextContent(
      'The link is saved.',
    );
    expect(stub.calls(CREATE)).toHaveLength(1);
    expect(stub.calls(CREATE)[0]?.body).toEqual({
      a_device: 'rtr-1',
      a_if_index: 3,
      b_device: 'core-2',
      description: 'Carrier line',
    });
    // The saved link is selected.
    expect(onSelect).toHaveBeenLastCalledWith({ kind: 'link', key: pairKey('rtr-1', 'core-2') });
  });

  it('T-UI-545f a description over 128 characters is refused before sending; Esc stops picking', async () => {
    stub.on('GET /api/v1/network/devices/rtr-1/interfaces', () => envelope([]));
    stub.on('GET /api/v1/network/devices/core-2/interfaces', () => envelope([]));
    const { container } = renderTools();
    fireEvent.click(screen.getByTestId('topo-link-draw'));
    fireEvent.keyDown(window, { key: 'Escape' });
    expect(screen.queryByTestId('topo-draw-hint')).toBeNull();
    fireEvent.click(screen.getByTestId('topo-link-draw'));
    press(nodeEl(container, 'rtr-1'), 'Enter');
    press(nodeEl(container, 'core-2'), 'Enter');
    const dialog = await screen.findByTestId('topo-manual-dialog', {}, FIND);
    fireEvent.change(within(dialog).getByTestId('topo-manual-description'), {
      target: { value: 'x'.repeat(129) },
    });
    expect(within(dialog).getByTestId('topo-manual-problem')).toHaveAttribute(
      'data-reason',
      'descriptionLength',
    );
    fireEvent.click(within(dialog).getByTestId('topo-manual-save'));
    expect(stub.calls(CREATE)).toHaveLength(0);
  });

  it('T-UI-545g a manual link is drawn dash-dotted; its panel lists it and changes it with the version read', async () => {
    stub.on(MANUAL, () => envelope({ links: [manualWire()], hidden_links: 0 }));
    stub.on('GET /api/v1/network/devices/rtr-1/interfaces', () => envelope([ifaceRow(3, 'Gi0/3')]));
    stub.on('GET /api/v1/network/devices/core-2/interfaces', () => envelope([]));
    stub.on(`PUT /api/v1/network/topology/manual-links/${LINK_ID}`, () =>
      envelope(manualWire({ version: 5, description: untrusted('Carrier B') })),
    );
    const { container } = renderTools({ graph: manualGraph() });
    const drawn = bundleEl(container, 'rtr-1', 'core-2');
    expect(drawn).toHaveAttribute('data-observed', 'manual');
    expect(drawn.querySelector('.topo-link--manual')?.getAttribute('stroke-dasharray')).toBe(
      MANUAL_DASH,
    );
    expect(drawn.getAttribute('aria-label')).toContain('drawn manually');
    expect(screen.getByTestId('topo-legend-manual')).toBeInTheDocument();
    press(drawn, 'Enter');
    expect(await screen.findByTestId('topo-panel-manual', {}, FIND)).toHaveTextContent(
      'Drawn manually',
    );
    const item = await screen.findByTestId('topo-manual-link', {}, FIND);
    expect(item).toHaveAttribute('data-observed', 'false');
    expect(within(item).getByTestId('topo-manual-link-description')).toHaveTextContent(
      'Carrier line',
    );
    // One end's list, kept to this pair.
    expect(['rtr-1', 'core-2']).toContain(stub.calls(MANUAL)[0]?.query.get('device'));
    fireEvent.click(within(item).getByTestId('topo-manual-edit'));
    const dialog = await screen.findByTestId('topo-manual-dialog', {}, FIND);
    expect(within(dialog).getByTestId('topo-manual-description')).toHaveValue('Carrier line');
    fireEvent.change(within(dialog).getByTestId('topo-manual-description'), {
      target: { value: 'Carrier B' },
    });
    fireEvent.click(within(dialog).getByTestId('topo-manual-save'));
    await screen.findByTestId('topo-manual-done', {}, FIND);
    expect(stub.calls(`PUT /api/v1/network/topology/manual-links/${LINK_ID}`)[0]?.body).toEqual({
      a_device: 'rtr-1',
      a_if_index: 3,
      b_device: 'core-2',
      description: 'Carrier B',
      version: 4,
    });
  });

  it('T-UI-545h deleting a manual link asks first and sends the version read', async () => {
    stub.on(MANUAL, () => envelope({ links: [manualWire()], hidden_links: 0 }));
    stub.on('GET /api/v1/network/devices/rtr-1/interfaces', () => envelope([]));
    stub.on('GET /api/v1/network/devices/core-2/interfaces', () => envelope([]));
    stub.on(`DELETE /api/v1/network/topology/manual-links/${LINK_ID}`, () => noContent());
    const { container } = renderTools({ graph: manualGraph() });
    press(bundleEl(container, 'rtr-1', 'core-2'), 'Enter');
    fireEvent.click(await screen.findByTestId('topo-manual-edit', {}, FIND));
    const dialog = await screen.findByTestId('topo-manual-dialog', {}, FIND);
    fireEvent.click(within(dialog).getByTestId('topo-manual-delete'));
    fireEvent.click(within(dialog).getByTestId('topo-manual-delete-keep'));
    expect(stub.calls(`DELETE /api/v1/network/topology/manual-links/${LINK_ID}`)).toHaveLength(0);
    fireEvent.click(within(dialog).getByTestId('topo-manual-delete'));
    fireEvent.click(within(dialog).getByTestId('topo-manual-delete-confirm'));
    const done = await screen.findByTestId('topo-manual-done', {}, FIND);
    expect(done.querySelector('[data-kind]')).toHaveAttribute('data-kind', 'deleted');
    const calls = stub.calls(`DELETE /api/v1/network/topology/manual-links/${LINK_ID}`);
    expect(calls).toHaveLength(1);
    expect(calls[0]?.query.get('version')).toBe('4');
  });

  it('T-UI-545i an observation that supersedes a manual link is drawn solid and listed as observed', async () => {
    stub.on(MANUAL, () => envelope({ links: [manualWire({ observed: true })], hidden_links: 0 }));
    const { container } = renderTools({ graph: manualGraph('both') });
    const drawn = bundleEl(container, 'rtr-1', 'core-2');
    expect(drawn).toHaveAttribute('data-observed', 'both');
    expect(drawn.querySelector('.topo-link--manual')).toBeNull();
    press(drawn, 'Enter');
    const item = await screen.findByTestId('topo-manual-link', {}, FIND);
    expect(item).toHaveAttribute('data-observed', 'true');
    expect(within(item).getByTestId('topo-manual-observed')).toHaveTextContent('Observed');
    expect(screen.queryByTestId('topo-panel-manual')).toBeNull();
  });

  it('T-UI-545j refusals say what to fix; a version conflict offers a reload', async () => {
    stub.on(MANUAL, () => envelope({ links: [manualWire()], hidden_links: 0 }));
    stub.on('GET /api/v1/network/devices/rtr-1/interfaces', () => envelope([]));
    stub.on('GET /api/v1/network/devices/core-2/interfaces', () => envelope([]));
    stub.on(`PUT /api/v1/network/topology/manual-links/${LINK_ID}`, () =>
      errorBody(409, 'version_conflict', { details: [{ field: 'version', reason: 'stale' }] }),
    );
    const { container } = renderTools({ graph: manualGraph() });
    press(bundleEl(container, 'rtr-1', 'core-2'), 'Enter');
    fireEvent.click(await screen.findByTestId('topo-manual-edit', {}, FIND));
    const dialog = await screen.findByTestId('topo-manual-dialog', {}, FIND);
    fireEvent.click(within(dialog).getByTestId('topo-manual-save'));
    const refused = await within(dialog).findByTestId('topo-manual-refused', {}, FIND);
    expect(refused.querySelector('[data-reason]')).toHaveAttribute(
      'data-reason',
      'versionConflict',
    );
    fireEvent.click(within(refused).getByTestId('topo-manual-reload'));
    await waitFor(() => {
      expect(screen.queryByTestId('topo-manual-dialog')).toBeNull();
    });
  });

  it('T-UI-545k a duplicate is refused by the server and said so; viewers cannot draw', async () => {
    stub.on('GET /api/v1/network/devices/rtr-1/interfaces', () => envelope([]));
    stub.on('GET /api/v1/network/devices/core-2/interfaces', () => envelope([]));
    stub.on(CREATE, () => errorBody(409, 'already_exists'));
    const { container, unmount } = renderTools();
    fireEvent.click(screen.getByTestId('topo-link-draw'));
    press(nodeEl(container, 'rtr-1'), 'Enter');
    press(nodeEl(container, 'core-2'), 'Enter');
    const dialog = await screen.findByTestId('topo-manual-dialog', {}, FIND);
    fireEvent.click(within(dialog).getByTestId('topo-manual-save'));
    const refused = await within(dialog).findByTestId('topo-manual-refused', {}, FIND);
    expect(refused).toHaveTextContent('already linked');
    unmount();
    renderTools({ canEdit: false }, { kind: 'node', id: 'rtr-1' });
    expect(screen.queryByTestId('topo-link-draw')).toBeNull();
    expect(screen.queryByTestId('topo-panel-draw-link')).toBeNull();
  });
});

describe('T-UI-546 annotations on the map', () => {
  const annotations: MapAnnotations = {
    areas: [
      { id: 'a1', x: 0, y: 0, w: 400, h: 200, name: untrusted('Server room'), color: 'green' },
    ],
    notes: [{ id: 'n1', x: 500, y: 0, text: untrusted('Carrier A\nCircuit 42') }],
    submaps: [
      { id: 's1', x: 700, y: 300, mapId: OTHER_MAP },
      { id: 's2', x: 800, y: 300, mapId: GONE_MAP },
    ],
    utilizationLabels: true,
  };
  const submaps = new Map<string, SubmapState>([
    [
      's1',
      {
        id: 's1',
        mapId: OTHER_MAP,
        name: untrusted('Branch'),
        status: 'down',
        devices: 9,
        down: 2,
        warning: 1,
      },
    ],
    [
      's2',
      { id: 's2', mapId: GONE_MAP, name: null, status: 'deleted', devices: 0, down: 0, warning: 0 },
    ],
  ]);

  it('T-UI-546i areas, notes and sub-maps are drawn with their names, marks and counts', () => {
    const { container } = renderTools({ map: savedMap({ annotations, submaps }) });
    const area = screen.getByTestId('topo-area');
    expect(area).toHaveAttribute('data-color', 'green');
    expect(within(area).getByTestId('topo-area-name')).toHaveTextContent('Server room');
    expect(
      within(screen.getByTestId('topo-note'))
        .getAllByTestId('topo-note-line')
        .map((l) => l.textContent),
    ).toEqual(['Carrier A', 'Circuit 42']);
    const [branch, gone] = screen.getAllByTestId('topo-submap');
    expect(branch).toHaveAttribute('data-status', 'down');
    expect(branch).toHaveTextContent('✕');
    expect(within(branch as HTMLElement).getByTestId('topo-submap-name')).toHaveTextContent(
      'Branch',
    );
    expect(within(branch as HTMLElement).getByTestId('topo-submap-count')).toHaveTextContent('2');
    expect(gone).toHaveAttribute('data-status', 'deleted');
    expect(within(gone as HTMLElement).getByTestId('topo-submap-name')).toHaveTextContent(
      'Deleted map',
    );
    // The utilisation labels of the saved map: one per bundle with a known utilisation.
    expect(container.querySelectorAll('[data-testid="topo-link-util"]').length).toBeGreaterThan(0);
  });

  it('T-UI-546j a sub-map opens its map; a deleted one is not a link', () => {
    const { onMapChange } = renderTools({ map: savedMap({ annotations, submaps }) });
    const [branch, gone] = screen.getAllByTestId('topo-submap');
    expect(branch).toHaveAttribute('role', 'link');
    press(branch as HTMLElement, 'Enter');
    expect(onMapChange).toHaveBeenCalledWith(OTHER_MAP);
    expect(gone).not.toHaveAttribute('role', 'link');
  });
});

/** Starts the editor of the saved map. */
function startEditing(map: TopologyMapInfo = savedMap()) {
  const view = renderTools({ map });
  fireEvent.click(screen.getByTestId('topo-edit'));
  return view;
}

describe('T-UI-547 editing the map', () => {
  it('T-UI-547i adding an area and a note selects them; the panel edits name, colour, size and text', () => {
    startEditing();
    fireEvent.click(screen.getByTestId('topo-add-area'));
    const area = screen.getByTestId('topo-area');
    expect(area.classList.contains('topo-item--selected')).toBe(true);
    const panel = screen.getByTestId('topo-editor-panel');
    expect(panel).toHaveAttribute('data-kind', 'area');
    fireEvent.change(within(panel).getByTestId('topo-area-name-input'), {
      target: { value: 'DMZ' },
    });
    expect(within(area).getByTestId('topo-area-name')).toHaveTextContent('DMZ');
    const purple = within(panel)
      .getAllByTestId('topo-area-color')
      .find((r) => (r as HTMLInputElement).value === 'purple');
    if (purple === undefined) throw new Error('purple');
    fireEvent.click(purple);
    expect(screen.getByTestId('topo-area')).toHaveAttribute('data-color', 'purple');
    fireEvent.change(within(panel).getByTestId('topo-area-width'), { target: { value: '500' } });
    fireEvent.click(screen.getByTestId('topo-add-note'));
    const notePanel = screen.getByTestId('topo-editor-panel');
    expect(notePanel).toHaveAttribute('data-kind', 'note');
    fireEvent.change(within(notePanel).getByTestId('topo-note-text-input'), {
      target: { value: 'Line 1\nLine 2' },
    });
    expect(within(screen.getByTestId('topo-note')).getAllByTestId('topo-note-line')).toHaveLength(
      2,
    );
  });

  it('T-UI-547j Shift + Enter adds to the selection and Shift + arrows move it together', async () => {
    const { container, onSaveLayout } = startEditing();
    fireEvent.click(screen.getByTestId('topo-add-note'));
    const note = screen.getByTestId('topo-note');
    const box = note.querySelector('.topo-note__box');
    const before = { x: Number(box?.getAttribute('x')), y: Number(box?.getAttribute('y')) };
    const router = nodeEl(container, 'rtr-1');
    press(router, 'Enter');
    press(note, 'Enter', { shiftKey: true });
    expect(screen.getByTestId('topo-editor-selected')).toHaveTextContent('2 selected');
    expect(screen.getByTestId('topo-editor-panel')).toBeInTheDocument();
    press(router, 'ArrowRight', { shiftKey: true });
    press(router, 'ArrowDown', { shiftKey: true });
    fireEvent.click(screen.getByTestId('topo-edit-save'));
    await waitFor(() => {
      expect(onSaveLayout).toHaveBeenCalledTimes(1);
    });
    const save = onSaveLayout.mock.calls[0]?.[0] as LayoutSave;
    expect(save.layout['rtr-1']).toEqual([120, 120]);
    // The note moved by the same steps as the router.
    expect(save.annotations?.notes?.[0]).toMatchObject({ x: before.x + 20, y: before.y + 20 });
  });

  it('T-UI-547k Ctrl + A selects everything; Delete removes only the annotations', () => {
    const { container } = startEditing();
    fireEvent.click(screen.getByTestId('topo-add-area'));
    fireEvent.click(screen.getByTestId('topo-add-note'));
    const router = nodeEl(container, 'rtr-1');
    press(router, 'a', { ctrlKey: true });
    expect(screen.getByTestId('topo-editor-selected')).toHaveTextContent('10 selected');
    expect(screen.getByTestId('topo-editor-delete-selected')).toHaveTextContent(
      'Delete 2 annotations',
    );
    press(router, 'Delete');
    expect(screen.queryByTestId('topo-area')).toBeNull();
    expect(screen.queryByTestId('topo-note')).toBeNull();
    expect(container.querySelectorAll('[data-testid="topo-node"]')).toHaveLength(8);
  });
});

describe('T-UI-548 undo and redo on the screen', () => {
  it('T-UI-548f Ctrl + Z undoes, Ctrl + Y and Ctrl + Shift + Z redo; the buttons count the steps', () => {
    startEditing();
    fireEvent.click(screen.getByTestId('topo-add-area'));
    fireEvent.click(screen.getByTestId('topo-add-note'));
    expect(screen.getByTestId('topo-undo')).toHaveAttribute('data-steps', '2');
    const view = screen.getByTestId('topo-view');
    press(view, 'z', { ctrlKey: true });
    expect(screen.queryByTestId('topo-note')).toBeNull();
    expect(screen.getByTestId('topo-area')).toBeInTheDocument();
    press(view, 'z', { ctrlKey: true });
    expect(screen.queryByTestId('topo-area')).toBeNull();
    expect(screen.getByTestId('topo-undo')).toBeDisabled();
    expect(screen.getByTestId('topo-redo')).toHaveAttribute('data-steps', '2');
    press(view, 'y', { ctrlKey: true });
    expect(screen.getByTestId('topo-area')).toBeInTheDocument();
    press(view, 'z', { ctrlKey: true, shiftKey: true });
    expect(screen.getByTestId('topo-note')).toBeInTheDocument();
    fireEvent.click(screen.getByTestId('topo-undo'));
    expect(screen.queryByTestId('topo-note')).toBeNull();
    fireEvent.click(screen.getByTestId('topo-redo'));
    expect(screen.getByTestId('topo-note')).toBeInTheDocument();
  });

  it('T-UI-548g typing into a field is one step and Ctrl + Z in the field is left to it', () => {
    startEditing();
    fireEvent.click(screen.getByTestId('topo-add-area'));
    const input = screen.getByTestId('topo-area-name-input');
    for (const value of ['D', 'DM', 'DMZ']) fireEvent.change(input, { target: { value } });
    expect(screen.getByTestId('topo-undo')).toHaveAttribute('data-steps', '2');
    press(input, 'z', { ctrlKey: true });
    expect(screen.getByTestId('topo-area-name')).toHaveTextContent('DMZ');
    fireEvent.click(screen.getByTestId('topo-undo'));
    expect(screen.getByTestId('topo-area-name')).toHaveTextContent('Area 1');
  });
});

describe('T-UI-549 saving the map', () => {
  it('T-UI-549a one save sends the layout, the annotations and the version; then the editor closes', async () => {
    const { onSaveLayout, onDirtyChange } = startEditing();
    expect(screen.getByTestId('topo-edit-save')).toHaveAttribute('data-dirty', 'false');
    fireEvent.click(screen.getByTestId('topo-add-area'));
    fireEvent.click(screen.getByTestId('topo-util-labels'));
    expect(screen.getByTestId('topo-edit-save')).toHaveAttribute('data-dirty', 'true');
    expect(onDirtyChange).toHaveBeenLastCalledWith(true);
    fireEvent.click(screen.getByTestId('topo-edit-save'));
    expect(await screen.findByTestId('topo-edit-saved', {}, FIND)).toBeInTheDocument();
    expect(onSaveLayout).toHaveBeenCalledTimes(1);
    const save = onSaveLayout.mock.calls[0]?.[0] as LayoutSave;
    expect(save.version).toBe(3);
    expect(save.layoutMode).toBe('manual');
    expect(Object.keys(save.layout)).toHaveLength(8);
    expect(save.annotations).toMatchObject({
      areas: [{ id: 'area-1', name: 'Area 1', color: 'blue', w: 360, h: 220 }],
      notes: [],
      submaps: [],
      utilization_labels: true,
    });
    expect(screen.queryByTestId('topo-editor-tools')).toBeNull();
    expect(onDirtyChange).toHaveBeenLastCalledWith(false);
  });

  it('T-UI-549b problems stop the save and select the item with its field', async () => {
    const { onSaveLayout } = startEditing();
    fireEvent.click(screen.getByTestId('topo-add-area'));
    fireEvent.change(screen.getByTestId('topo-area-name-input'), { target: { value: '   ' } });
    fireEvent.click(screen.getByTestId('topo-add-note'));
    fireEvent.click(screen.getByTestId('topo-edit-save'));
    expect(await screen.findByTestId('topo-edit-invalid', {}, FIND)).toHaveTextContent(
      '1 annotation needs fixing',
    );
    expect(onSaveLayout).not.toHaveBeenCalled();
    expect(screen.getByTestId('topo-editor-panel')).toHaveAttribute('data-kind', 'area');
    expect(screen.getByTestId('topo-area-problem')).toHaveAttribute('data-reason', 'required');
  });

  it('T-UI-549c a sub-map node chooses another saved map; a refused save says so', async () => {
    const { onSaveLayout } = startEditing();
    onSaveLayout.mockResolvedValueOnce('invalid');
    fireEvent.click(screen.getByTestId('topo-add-submap'));
    const panel = screen.getByTestId('topo-editor-panel');
    expect(panel).toHaveAttribute('data-kind', 'submap');
    // The current map is not offered.
    const user = userEvent.setup();
    await user.click(within(within(panel).getByTestId('topo-submap-map')).getByRole('combobox'));
    expect(
      await screen.findByTestId(`topo-submap-option-${OTHER_MAP}`, {}, FIND),
    ).toBeInTheDocument();
    expect(screen.queryByTestId(`topo-submap-option-${MAP_ID}`)).toBeNull();
    fireEvent.click(screen.getByTestId('topo-edit-save'));
    expect(await screen.findByTestId('topo-edit-refused', {}, FIND)).toBeInTheDocument();
    const save = onSaveLayout.mock.calls[0]?.[0] as LayoutSave;
    expect(save.annotations?.submaps).toEqual([
      expect.objectContaining({ id: 'sub-1', map_id: OTHER_MAP }),
    ]);
    // Still editing: nothing is lost.
    expect(screen.getByTestId('topo-submap')).toBeInTheDocument();
  });

  it('T-UI-549d a map without other maps cannot add a sub-map and says why', () => {
    renderTools({ map: savedMap(), maps: [{ id: MAP_ID, name: untrusted('Campus') }] });
    fireEvent.click(screen.getByTestId('topo-edit'));
    expect(screen.getByTestId('topo-add-submap')).toBeDisabled();
    expect(screen.getByTestId('topo-add-submap')).toHaveAccessibleDescription(
      'Save another map first to link it here.',
    );
  });
});

describe('T-SEC-136h markup in annotations and manual links is text', () => {
  it('T-SEC-136h an area name, a note and a link description render as text everywhere', async () => {
    stub.on(MANUAL, () =>
      envelope({ links: [manualWire({ description: untrusted(MARKUP) })], hidden_links: 0 }),
    );
    stub.on('GET /api/v1/network/devices/rtr-1/interfaces', () => envelope([]));
    stub.on('GET /api/v1/network/devices/core-2/interfaces', () => envelope([]));
    const annotations: MapAnnotations = {
      // Wide enough that the whole name is drawn (a narrow box cuts it with an ellipsis).
      areas: [{ id: 'a1', x: 0, y: 0, w: 1200, h: 200, name: untrusted(MARKUP), color: 'red' }],
      notes: [
        { id: 'n1', x: 500, y: 0, text: untrusted(`${MARKUP}\n<script>window.__xss=2</script>`) },
      ],
      submaps: [],
      utilizationLabels: false,
    };
    const { container } = renderTools({ graph: manualGraph(), map: savedMap({ annotations }) });
    expect(screen.getByTestId('topo-area-name')).toHaveTextContent(MARKUP);
    expect(screen.getByTestId('topo-note')).toHaveTextContent('<script>window.__xss=2</script>');
    press(bundleEl(container, 'rtr-1', 'core-2'), 'Enter');
    const item = await screen.findByTestId('topo-manual-link', {}, FIND);
    expect(within(item).getByTestId('topo-manual-link-description')).toHaveTextContent(MARKUP);
    fireEvent.click(within(item).getByTestId('topo-manual-edit'));
    const dialog = await screen.findByTestId('topo-manual-dialog', {}, FIND);
    expect(within(dialog).getByTestId('topo-manual-description')).toHaveValue(MARKUP);
    fireEvent.click(within(dialog).getByTestId('topo-manual-cancel'));
    // The editor panel shows the name in its field, not as markup.
    fireEvent.click(screen.getByTestId('topo-edit'));
    press(screen.getByTestId('topo-area'), 'Enter');
    expect(screen.getByTestId('topo-area-name-input')).toHaveValue(MARKUP);
    await act(async () => {
      await Promise.resolve();
    });
    expect(findInjectedMarkup(document.body)).toEqual([]);
    expect(xssFired()).toBe(false);
  });
});
