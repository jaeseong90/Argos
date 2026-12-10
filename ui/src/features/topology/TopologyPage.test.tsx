// SPDX-License-Identifier: Apache-2.0
//
// T-UI-425 (ADR-0011 C-322): the topology map screens over the API (the shell, the route and the
// generated client): the graph and its counts, the selection in the address (node, link detail
// read), a saved map's layout saved with the map's name, scope and version kept, a refused save,
// a missing map, the map form (create, change, delete asked first) and the viewer's read-only map.
import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';

import {
  envelope,
  errorBody,
  installApiStub,
  noContent,
  uninstallApiStub,
  type ApiStub,
} from '../../../test/apiStub';
import {
  PRELOAD_TIMEOUT_MS,
  preloadRoutes,
  renderApp,
  resetShellState,
  signedIn,
} from '../../../test/renderApp';
import type { TopologyMapRequest } from '../../api/topology';
import { untrusted } from '../../api/untrusted';
import { findInjectedMarkup, XSS_PAYLOADS, xssFired } from '../../components/testing/xssPayloads';

import {
  campusAnswer,
  LINK_CORE_ACCESS,
  linkDetailAnswer,
  MAP_ID,
  mapDetail,
  mapSummary,
} from './testing/wireFixtures';

await vi.hoisted(async () => {
  (await import('../../charts/testing/uplotDom')).installUplotDom();
});

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'docs/25 §2' };

const FIND = { timeout: 5000 };
const GRAPH = 'GET /api/v1/network/topology';
const MAPS = 'GET /api/v1/network/topology/maps';
const MAP = `GET /api/v1/network/topology/maps/${MAP_ID}`;
const NEW_MAP = '7a0a0000-0000-4000-8000-000000000009';

let stub: ApiStub;

beforeAll(preloadRoutes, PRELOAD_TIMEOUT_MS);

beforeEach(() => {
  resetShellState();
  stub = installApiStub();
  stub.on('GET /api/v1/teams', () => envelope([]));
  stub.on('POST /api/v1/metrics/query', () => envelope({ series: [], warnings: [] }));
  stub.on(MAPS, () => envelope([mapSummary()]));
});

afterEach(() => {
  uninstallApiStub();
  Reflect.deleteProperty(window, '__xss');
});

function savedMapGraph() {
  const map = mapDetail();
  return campusAnswer({
    map: {
      id: MAP_ID,
      name: map.name,
      layout_mode: 'manual',
      layout: map.layout,
      version: 3,
      annotations: map.annotations,
      submaps: [],
    },
  });
}

describe('T-UI-425 topology map screens', () => {
  it('T-UI-425 a viewer sees every visible device with counts and no edit controls', async () => {
    signedIn(stub, { roles: ['viewer'] });
    stub.on(GRAPH, () => envelope(campusAnswer()));
    renderApp('/network/topology');
    expect(await screen.findByTestId('topo-counts', {}, FIND)).toHaveTextContent(
      '4 devices, 3 links',
    );
    expect(stub.calls(GRAPH)[0]?.query.get('map')).toBeNull();
    expect(screen.getByTestId('topo-page')).toBeInTheDocument();
    expect(screen.queryByTestId('topo-edit')).toBeNull();
    expect(screen.queryByTestId('topo-map-new')).toBeNull();
    expect(screen.queryByTestId('topo-map-settings')).toBeNull();
  });

  it('T-UI-425 the address selects a node and opens its panel; a link reads its detail', async () => {
    signedIn(stub, { roles: ['viewer'] });
    stub.on(GRAPH, () => envelope(campusAnswer()));
    stub.on(`GET /api/v1/network/topology/links/${LINK_CORE_ACCESS}`, () =>
      envelope(linkDetailAnswer()),
    );
    const first = renderApp('/network/topology?node=503');
    const panel = await screen.findByTestId('topo-panel', {}, FIND);
    expect(within(panel).getByTestId('topo-panel-title')).toHaveTextContent('fw-1');
    fireEvent.click(within(panel).getByTestId('topo-panel-close'));
    await waitFor(() => {
      expect(first.url()).toBe('/network/topology');
    });
    first.unmount();

    renderApp(`/network/topology?link=${LINK_CORE_ACCESS}`);
    const linkPanel = await screen.findByTestId('topo-panel', {}, FIND);
    expect(await within(linkPanel).findAllByTestId('topo-link-member', {}, FIND)).toHaveLength(1);
    expect(stub.calls(`GET /api/v1/network/topology/links/${LINK_CORE_ACCESS}`)).not.toHaveLength(
      0,
    );
  });

  it('T-UI-425 saving a layout keeps the map name and scope and sends the version read', async () => {
    signedIn(stub, { roles: ['operator'] });
    stub.on(GRAPH, () => envelope(savedMapGraph()));
    stub.on(MAP, () => envelope(mapDetail({ description: untrusted('Backbone') })));
    stub.on(`PUT /api/v1/network/topology/maps/${MAP_ID}`, () =>
      envelope(mapDetail({ version: 4 })),
    );
    renderApp(`/network/topology/${MAP_ID}`);
    fireEvent.click(await screen.findByTestId('topo-edit', {}, FIND));
    fireEvent.click(screen.getByTestId('topo-edit-save'));
    expect(await screen.findByTestId('topo-edit-saved', {}, FIND)).toBeInTheDocument();
    expect(stub.calls(GRAPH)[0]?.query.get('map')).toBe(MAP_ID);
    const body = stub.calls(`PUT /api/v1/network/topology/maps/${MAP_ID}`)[0]
      ?.body as TopologyMapRequest;
    expect(body.name).toBe('Core network');
    expect(body.description).toBe('Backbone');
    expect(body.version).toBe(3);
    expect(body.layout_mode).toBe('manual');
    expect(Object.keys(body.layout ?? {}).sort()).toEqual([
      '501',
      '502',
      '503',
      'u:0000000000000abc',
    ]);
    expect(body.scope).toEqual({
      teams: [],
      namespaces: [],
      device_types: [],
      tags: [],
      devices: [],
      include_unmanaged: true,
      include_dependencies: true,
      util_threshold: 80,
    });
  });

  it('T-UI-425 a save refused with version_conflict says so and overwrites nothing', async () => {
    signedIn(stub, { roles: ['operator'] });
    stub.on(GRAPH, () => envelope(savedMapGraph()));
    stub.on(MAP, () => envelope(mapDetail()));
    stub.on(`PUT /api/v1/network/topology/maps/${MAP_ID}`, () =>
      errorBody(409, 'version_conflict', { details: [{ field: 'version', reason: 'stale' }] }),
    );
    renderApp(`/network/topology/${MAP_ID}`);
    fireEvent.click(await screen.findByTestId('topo-edit', {}, FIND));
    fireEvent.click(screen.getByTestId('topo-edit-save'));
    expect(await screen.findByTestId('topo-edit-conflict', {}, FIND)).toBeInTheDocument();
    expect(stub.calls(`PUT /api/v1/network/topology/maps/${MAP_ID}`)).toHaveLength(1);
  });

  it('T-UI-425 a missing map and a malformed id show "not found" with the way back', async () => {
    signedIn(stub, { roles: ['viewer'] });
    stub.on(GRAPH, () => errorBody(404, 'not_found'));
    const first = renderApp(`/network/topology/${MAP_ID}`);
    expect(await screen.findByTestId('topo-map-not-found', {}, FIND)).toBeInTheDocument();
    first.unmount();
    const before = stub.calls(GRAPH).length;
    const second = renderApp('/network/topology/not-a-map');
    expect(await screen.findByTestId('topo-map-not-found', {}, FIND)).toBeInTheDocument();
    expect(stub.calls(GRAPH)).toHaveLength(before);
    fireEvent.click(within(screen.getByTestId('topo-map-not-found')).getByRole('button'));
    await waitFor(() => {
      expect(second.url()).toBe('/network/topology');
    });
  });

  it('T-UI-425 an operator creates a map with a scope; the screen opens it', async () => {
    signedIn(stub, { roles: ['operator'] });
    stub.on(GRAPH, () => envelope(campusAnswer()));
    stub.on('POST /api/v1/network/topology/maps', () =>
      envelope(mapDetail({ id: NEW_MAP, version: 0 }), {}, 201),
    );
    const view = renderApp('/network/topology');
    fireEvent.click(await screen.findByTestId('topo-map-new', {}, FIND));
    const form = await screen.findByTestId('topo-map-form', {}, FIND);
    // Nothing is sent before the form is valid.
    fireEvent.click(within(form).getByTestId('topo-map-save'));
    expect(await within(form).findByTestId('topo-map-problem', {}, FIND)).toHaveTextContent(
      'Required.',
    );
    fireEvent.change(within(form).getByTestId('topo-map-name'), {
      target: { value: 'Firewalls' },
    });
    fireEvent.change(within(form).getByTestId('topo-map-namespaces'), {
      target: { value: 'dc1, dc2 ,, dc1' },
    });
    fireEvent.click(within(form).getByTestId('topo-map-type-firewall'));
    fireEvent.click(within(form).getByTestId('topo-map-unmanaged'));
    fireEvent.change(within(form).getByTestId('topo-map-threshold'), { target: { value: '120' } });
    fireEvent.click(within(form).getByTestId('topo-map-save'));
    expect(await within(form).findByTestId('topo-map-problem', {}, FIND)).toHaveTextContent(
      'Between 50 and 99.',
    );
    fireEvent.change(within(form).getByTestId('topo-map-threshold'), { target: { value: '90' } });
    fireEvent.click(within(form).getByTestId('topo-map-save'));
    await waitFor(() => {
      expect(view.url()).toBe(`/network/topology/${NEW_MAP}`);
    });
    const body = stub.calls('POST /api/v1/network/topology/maps')[0]?.body as TopologyMapRequest;
    expect(body).toEqual({
      name: 'Firewalls',
      scope: {
        teams: [],
        namespaces: ['dc1', 'dc2'],
        device_types: ['firewall'],
        tags: [],
        devices: [],
        include_unmanaged: false,
        include_dependencies: true,
        util_threshold: 90,
      },
      layout_mode: 'auto',
      layout: {},
    });
  });

  it('T-UI-425 the map settings show the saved scope; deleting asks first and sends the version', async () => {
    signedIn(stub, { roles: ['operator'] });
    stub.on(GRAPH, () => envelope(savedMapGraph()));
    stub.on(MAP, () =>
      envelope(
        mapDetail({
          scope: {
            ...mapSummary().scope,
            namespaces: ['dc1'],
            devices: ['501'],
            util_threshold: 70,
          },
        }),
      ),
    );
    stub.on(`DELETE /api/v1/network/topology/maps/${MAP_ID}`, () => noContent());
    const view = renderApp(`/network/topology/${MAP_ID}`);
    fireEvent.click(await screen.findByTestId('topo-map-settings', {}, FIND));
    // The dialog says it is reading the map first, then shows the form with what it read.
    expect(await screen.findByTestId('topo-map-name', {}, FIND)).toHaveValue('Core network');
    const form = screen.getByTestId('topo-map-form');
    expect(within(form).getByTestId('topo-map-namespaces')).toHaveValue('dc1');
    expect(within(form).getByTestId('topo-map-threshold')).toHaveValue(70);
    // The scope's device shows by the name the map knows.
    expect(within(form).getByTestId('topo-map-devices')).toHaveTextContent('core-1');
    fireEvent.click(within(form).getByTestId('topo-map-delete'));
    expect(within(form).getByTestId('topo-map-delete-warning')).toHaveTextContent(
      'Delete this map?',
    );
    expect(stub.calls(`DELETE /api/v1/network/topology/maps/${MAP_ID}`)).toHaveLength(0);
    fireEvent.click(within(form).getByTestId('topo-map-delete-confirm'));
    await waitFor(() => {
      expect(view.url()).toBe('/network/topology');
    });
    expect(
      stub.calls(`DELETE /api/v1/network/topology/maps/${MAP_ID}`)[0]?.query.get('version'),
    ).toBe('3');
  });

  it('T-UI-425 a name taken by another map is said on the form', async () => {
    signedIn(stub, { roles: ['admin'] });
    stub.on(GRAPH, () => envelope(campusAnswer()));
    stub.on('POST /api/v1/network/topology/maps', () =>
      errorBody(409, 'already_exists', { details: [{ field: 'name', reason: 'taken' }] }),
    );
    renderApp('/network/topology');
    fireEvent.click(await screen.findByTestId('topo-map-new', {}, FIND));
    const form = await screen.findByTestId('topo-map-form', {}, FIND);
    fireEvent.change(within(form).getByTestId('topo-map-name'), { target: { value: 'Core' } });
    fireEvent.click(within(form).getByTestId('topo-map-save'));
    expect(await within(form).findByTestId('topo-map-nameTaken', {}, FIND)).toHaveTextContent(
      'Another map has this name.',
    );
  });

  it('T-UI-425 SEC-131: collected names on the map and in the panel render as text', async () => {
    signedIn(stub, { roles: ['viewer'] });
    const payload = XSS_PAYLOADS[0] ?? '<img src=x onerror=alert(1)>';
    const answer = campusAnswer();
    stub.on(GRAPH, () =>
      envelope({
        ...answer,
        nodes: answer.nodes.map((n) => ({
          ...n,
          name: untrusted(payload),
          vendor: untrusted(payload),
        })),
      }),
    );
    renderApp('/network/topology?node=501');
    await screen.findByTestId('topo-panel', {}, FIND);
    // The page (the shell around it has its own search form).
    expect(findInjectedMarkup(screen.getByTestId('topo-page'))).toEqual([]);
    expect(xssFired()).toBe(false);
  });
});
