// SPDX-License-Identifier: Apache-2.0
//
// T-UI-549 (ADR-0011 C-327, docs/26 §3.4) over the routed screen and the generated client: the
// editor saves the layout and the annotations of a saved map in one PUT with the version read (the
// map's name, description and scope kept); a map read with annotations keeps them when only the
// layout changes; a version conflict offers a reload; a refused part says so; leaving with unsaved
// changes asks in the screen's own dialog (stay keeps the editor, leave goes), never the browser's
// confirm; without changes nothing is asked.
// Requirements (test/README.md §5): { type: 'req', description: 'C-327' }
import { fireEvent, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';

import {
  envelope,
  errorBody,
  installApiStub,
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
import type { TopologyAnnotations, TopologyMapRequest } from '../../api/topology';
import { untrusted } from '../../api/untrusted';

import { campusAnswer, MAP_ID, mapDetail, mapSummary } from './testing/wireFixtures';

await vi.hoisted(async () => {
  (await import('../../charts/testing/uplotDom')).installUplotDom();
});

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'C-327' };

const FIND = { timeout: 5000 };
const GRAPH = 'GET /api/v1/network/topology';
const MAPS = 'GET /api/v1/network/topology/maps';
const MAP = `GET /api/v1/network/topology/maps/${MAP_ID}`;
const PUT = `PUT /api/v1/network/topology/maps/${MAP_ID}`;
const OTHER_MAP = '7a0a0000-0000-4000-8000-000000000002';

const SAVED: TopologyAnnotations = {
  areas: [{ id: 'a1', x: 0, y: 0, w: 400, h: 200, name: untrusted('Server room'), color: 'green' }],
  notes: [{ id: 'n1', x: 500, y: 0, text: untrusted('Carrier A') }],
  submaps: [{ id: 's1', x: 700, y: 300, map_id: OTHER_MAP }],
  utilization_labels: false,
};

let stub: ApiStub;

beforeAll(preloadRoutes, PRELOAD_TIMEOUT_MS);

beforeEach(() => {
  resetShellState();
  stub = installApiStub();
  stub.on('GET /api/v1/teams', () => envelope([]));
  stub.on('POST /api/v1/metrics/query', () => envelope({ series: [], warnings: [] }));
  stub.on(MAPS, () =>
    envelope([mapSummary(), mapSummary({ id: OTHER_MAP, name: untrusted('Branch') })]),
  );
  stub.on(GRAPH, () => {
    const map = mapDetail();
    return envelope(
      campusAnswer({
        map: {
          id: MAP_ID,
          name: map.name,
          layout_mode: 'manual',
          layout: map.layout,
          version: 3,
          annotations: SAVED,
          submaps: [
            {
              id: 's1',
              map_id: OTHER_MAP,
              name: untrusted('Branch'),
              status: 'warning',
              devices: 4,
              down: 0,
              warning: 1,
            },
          ],
        },
      }),
    );
  });
  stub.on(MAP, () =>
    envelope(mapDetail({ description: untrusted('Backbone'), annotations: SAVED })),
  );
});

afterEach(() => {
  uninstallApiStub();
});

describe('T-UI-549 saving and leaving the map editor', () => {
  it('T-UI-549e one PUT carries the layout, the annotations and the version; the rest of the map is kept', async () => {
    signedIn(stub, { roles: ['operator'] });
    stub.on(PUT, () => envelope(mapDetail({ version: 4 })));
    renderApp(`/network/topology/${MAP_ID}`);
    expect(await screen.findByTestId('topo-submap', {}, FIND)).toHaveAttribute(
      'data-status',
      'warning',
    );
    fireEvent.click(await screen.findByTestId('topo-edit', {}, FIND));
    fireEvent.click(screen.getByTestId('topo-add-note'));
    fireEvent.click(screen.getByTestId('topo-util-labels'));
    fireEvent.click(screen.getByTestId('topo-edit-save'));
    expect(await screen.findByTestId('topo-edit-saved', {}, FIND)).toBeInTheDocument();
    const puts = stub.calls(PUT);
    expect(puts).toHaveLength(1);
    const body = puts[0]?.body as TopologyMapRequest;
    expect(body.version).toBe(3);
    expect(body.name).toBe('Core network');
    expect(body.description).toBe('Backbone');
    expect(body.layout_mode).toBe('manual');
    expect(body.annotations?.areas).toEqual([
      { id: 'a1', x: 0, y: 0, w: 400, h: 200, name: 'Server room', color: 'green' },
    ]);
    expect(body.annotations?.notes?.map((n) => n.id)).toEqual(['n1', 'note-1']);
    expect(body.annotations?.submaps).toEqual([{ id: 's1', x: 700, y: 300, map_id: OTHER_MAP }]);
    expect(body.annotations?.utilization_labels).toBe(true);
  });

  it('T-UI-549f a version conflict says so and offers a reload; a refused part says so', async () => {
    signedIn(stub, { roles: ['operator'] });
    let answer = errorBody(409, 'version_conflict', {
      details: [{ field: 'version', reason: 'stale' }],
    });
    stub.on(PUT, () => answer);
    renderApp(`/network/topology/${MAP_ID}`);
    fireEvent.click(await screen.findByTestId('topo-edit', {}, FIND));
    fireEvent.click(screen.getByTestId('topo-add-area'));
    fireEvent.click(screen.getByTestId('topo-edit-save'));
    expect(await screen.findByTestId('topo-edit-conflict', {}, FIND)).toBeInTheDocument();
    const graphReads = stub.calls(GRAPH).length;
    fireEvent.click(screen.getByTestId('topo-edit-reload'));
    await waitFor(() => {
      expect(stub.calls(GRAPH).length).toBeGreaterThan(graphReads);
    }, FIND);
    expect(screen.queryByTestId('topo-editor-tools')).toBeNull();
    answer = errorBody(400, 'invalid_request', {
      details: [{ field: 'annotations.submaps[0].map_id', reason: 'not_found' }],
    });
    fireEvent.click(screen.getByTestId('topo-edit'));
    fireEvent.click(screen.getByTestId('topo-add-note'));
    fireEvent.click(screen.getByTestId('topo-edit-save'));
    expect(await screen.findByTestId('topo-edit-refused', {}, FIND)).toBeInTheDocument();
  });

  it('T-UI-549g leaving with unsaved changes asks in the screen: stay keeps them, leave goes', async () => {
    signedIn(stub, { roles: ['operator'] });
    const confirm = vi.spyOn(window, 'confirm');
    const view = renderApp(`/network/topology/${MAP_ID}`);
    fireEvent.click(await screen.findByTestId('topo-edit', {}, FIND));
    fireEvent.click(screen.getByTestId('topo-add-area'));
    const leave = view.router.navigate('/network');
    expect(await screen.findByTestId('topo-leave-dialog', {}, FIND)).toBeInTheDocument();
    expect(view.url()).toBe(`/network/topology/${MAP_ID}`);
    fireEvent.click(screen.getByTestId('topo-leave-stay'));
    await leave;
    await waitFor(() => {
      expect(screen.queryByTestId('topo-leave-dialog')).toBeNull();
    });
    // Stay keeps the change: the map's own area and the one just added.
    expect(screen.getAllByTestId('topo-area')).toHaveLength(2);
    expect(view.url()).toBe(`/network/topology/${MAP_ID}`);
    void view.router.navigate('/network');
    fireEvent.click(await screen.findByTestId('topo-leave-go', {}, FIND));
    await waitFor(() => {
      expect(view.url()).toBe('/network');
    }, FIND);
    expect(stub.calls(PUT)).toHaveLength(0);
    expect(confirm).not.toHaveBeenCalled();
    confirm.mockRestore();
  });

  it('T-UI-549h without unsaved changes nothing is asked; the address may still change the selection', async () => {
    signedIn(stub, { roles: ['operator'] });
    const view = renderApp(`/network/topology/${MAP_ID}`);
    fireEvent.click(await screen.findByTestId('topo-edit', {}, FIND));
    // A change and its undo: nothing unsaved.
    fireEvent.click(screen.getByTestId('topo-add-area'));
    fireEvent.click(screen.getByTestId('topo-undo'));
    await view.router.navigate('/network');
    await waitFor(() => {
      expect(view.url()).toBe('/network');
    }, FIND);
    expect(screen.queryByTestId('topo-leave-dialog')).toBeNull();
  });
});
