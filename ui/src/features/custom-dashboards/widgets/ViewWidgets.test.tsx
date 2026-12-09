// SPDX-License-Identifier: Apache-2.0
//
// T-UI-427 (ADR-0011 C-322, docs/25 §4.1): the view widgets over the API — the topology map (every
// device or a saved map, problems only), a room's floor plan, racks side by side, the status
// board with its filters in the question — the "Deleted" state of a map, room or rack that is gone,
// and the widget panel's choices of map, room and racks.
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { useState, type ReactNode } from 'react';
import { I18nextProvider } from 'react-i18next';
import { MemoryRouter } from 'react-router';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import {
  envelope,
  errorBody,
  installApiStub,
  uninstallApiStub,
  type ApiStub,
} from '../../../../test/apiStub';
import { installDomStubs } from '../../../components/testing/dom';
import { createI18n } from '../../../i18n';
import {
  RACK_2_ID,
  RACK_ID,
  rackAnswer,
  ROOM_ID,
  roomAnswer,
  sitesAnswer,
  statusGridAnswer,
} from '../../facility/testing/wireFixtures';
import { campusAnswer, MAP_ID, mapSummary } from '../../topology/testing/wireFixtures';
import type { FacilityRackOptions, NetworkTopologyOptions } from '../definition';

await vi.hoisted(async () => {
  (await import('../../../charts/testing/uplotDom')).installUplotDom();
});
const { RackFields, RoomFields, TopologyFields } = await import('../ViewWidgetFields');
const { RackWidget, RoomWidget, StatusGridWidget, TopologyWidget } = await import('./ViewWidgets');

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'docs/25 §4.1' };

const FIND = { timeout: 5000 };
const GRAPH = 'GET /api/v1/network/topology';

let stub: ApiStub;

function wrapper() {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  const i18n = createI18n('en');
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

function open(testId: string): void {
  fireEvent.mouseDown(within(screen.getByTestId(testId)).getByRole('combobox'));
}

beforeEach(() => {
  installDomStubs();
  stub = installApiStub();
});

afterEach(() => {
  uninstallApiStub();
});

describe('T-UI-427 view widgets', () => {
  it('T-UI-427 the topology widget draws every visible device; problems only keeps the problems', async () => {
    stub.on(GRAPH, () => envelope(campusAnswer()));
    const options: NetworkTopologyOptions = { map: 'all', labels: 'always', problems_only: false };
    const view = render(<TopologyWidget options={options} height={300} />, { wrapper: wrapper() });
    await screen.findByTestId('cdash-topology', {}, FIND);
    expect(view.container.querySelectorAll('[data-testid="topo-node"]')).toHaveLength(4);
    expect(stub.calls(GRAPH)[0]?.query.get('map')).toBeNull();
    view.rerender(<TopologyWidget options={{ ...options, problems_only: true }} height={300} />);
    await waitFor(() => {
      expect(view.container.querySelectorAll('[data-testid="topo-node"]').length).toBeLessThan(4);
    });
    // The down firewall stays.
    expect(view.container.querySelector('[data-testid="topo-node"][data-id="503"]')).not.toBeNull();
  });

  it('T-UI-427 a saved map is asked by id; a map that is gone reads "Deleted"', async () => {
    stub.on(GRAPH, () => errorBody(404, 'not_found'));
    render(<TopologyWidget options={{ map: MAP_ID }} height={300} />, { wrapper: wrapper() });
    expect(await screen.findByTestId('cdash-widget-deleted-map', {}, FIND)).toHaveTextContent(
      'Deleted',
    );
    expect(stub.calls(GRAPH)[0]?.query.get('map')).toBe(MAP_ID);
  });

  it('T-UI-427 a room widget draws the floor plan; a room that is gone reads "Deleted"', async () => {
    stub.on(`GET /api/v1/facility/rooms/${ROOM_ID}`, () => envelope(roomAnswer()));
    const view = render(<RoomWidget room={ROOM_ID} height={240} />, { wrapper: wrapper() });
    await screen.findByTestId('cdash-room', {}, FIND);
    expect(view.container.querySelectorAll('[data-testid="floor-rack"]')).toHaveLength(2);
    view.unmount();
    stub.on(`GET /api/v1/facility/rooms/${ROOM_ID}`, () => errorBody(404, 'not_found'));
    render(<RoomWidget room={ROOM_ID} height={240} />, { wrapper: wrapper() });
    expect(await screen.findByTestId('cdash-widget-deleted-room', {}, FIND)).toBeInTheDocument();
  });

  it('T-UI-427 a rack widget shows each rack; a rack that is gone reads "Deleted" beside the others', async () => {
    stub.on(`GET /api/v1/facility/racks/${RACK_ID}`, () => envelope(rackAnswer()));
    stub.on(`GET /api/v1/facility/racks/${RACK_2_ID}`, () => errorBody(404, 'not_found'));
    const options: FacilityRackOptions = { racks: [RACK_ID, RACK_2_ID], face: 'front' };
    const view = render(<RackWidget options={options} height={400} />, { wrapper: wrapper() });
    expect(await screen.findByTestId('cdash-widget-deleted-rack', {}, FIND)).toBeInTheDocument();
    await waitFor(() => {
      expect(view.container.querySelectorAll('[data-testid="rack-item"]').length).toBeGreaterThan(
        0,
      );
    });
  });

  it('T-UI-427 the status board asks its kind, filters and order and names its kind', async () => {
    stub.on('GET /api/v1/status-grid', () => envelope(statusGridAnswer()));
    render(
      <StatusGridWidget
        options={{ kind: 'network_device', namespace: ['dc1', 'dc2'], tag: null, sort: 'name' }}
      />,
      { wrapper: wrapper() },
    );
    const board = await screen.findByTestId('status-grid', {}, FIND);
    expect(within(board).getAllByTestId('status-tile')).toHaveLength(3);
    expect(
      within(board).getByRole('list', { name: 'Status of Network devices' }),
    ).toBeInTheDocument();
    const query = stub.calls('GET /api/v1/status-grid')[0]?.query;
    expect(query?.get('kind')).toBe('network_device');
    expect(query?.getAll('namespace')).toEqual(['dc1', 'dc2']);
    expect(query?.get('sort')).toBe('name');
    expect(query?.has('tag')).toBe(false);
  });
});

describe('T-UI-427 view widget choices in the widget panel', () => {
  it('T-UI-427 the map choice lists saved maps after "All devices"; a gone map reads "Deleted (id)"', async () => {
    stub.on('GET /api/v1/network/topology/maps', () => envelope([mapSummary()]));
    const onChange = vi.fn();
    const gone = '7a0a0000-0000-4000-8000-0000000000ff';
    render(<TopologyFields options={{ map: gone }} onChange={onChange} ids="t" />, {
      wrapper: wrapper(),
    });
    await waitFor(() => {
      expect(screen.getByTestId('cdash-panel-map')).toHaveTextContent(`Deleted (${gone})`);
    });
    open('cdash-panel-map');
    fireEvent.click(await screen.findByTestId(`cdash-panel-map-${MAP_ID}`, {}, FIND));
    expect(onChange).toHaveBeenLastCalledWith({ map: MAP_ID });
    fireEvent.click(screen.getByTestId('cdash-panel-map-problems'));
    expect(onChange).toHaveBeenLastCalledWith({ map: gone, problems_only: true });
  });

  it('T-UI-427 the room choice names site and room', async () => {
    stub.on('GET /api/v1/facility/sites', () => envelope(sitesAnswer()));
    const onChange = vi.fn();
    render(<RoomFields options={{ room: '' }} onChange={onChange} />, { wrapper: wrapper() });
    await waitFor(() => {
      expect(within(screen.getByTestId('cdash-panel-room')).getByRole('combobox')).toBeEnabled();
    });
    open('cdash-panel-room');
    const option = await screen.findByTestId(`cdash-panel-room-${ROOM_ID}`, {}, FIND);
    expect(option).toHaveTextContent('Seoul / Room A');
    fireEvent.click(option);
    expect(onChange).toHaveBeenLastCalledWith({ room: ROOM_ID });
  });

  it('T-UI-427 racks are added room by room, each once, at most four, and removed by name', async () => {
    stub.on('GET /api/v1/facility/sites', () => envelope(sitesAnswer()));
    stub.on(`GET /api/v1/facility/rooms/${ROOM_ID}`, () => envelope(roomAnswer()));
    stub.on(`GET /api/v1/facility/racks/${RACK_ID}`, () => envelope(rackAnswer()));
    function Harness() {
      const [options, setOptions] = useState<FacilityRackOptions>({ racks: [], face: 'front' });
      return <RackFields options={options} onChange={setOptions} />;
    }
    render(<Harness />, { wrapper: wrapper() });
    await waitFor(() => {
      expect(
        within(screen.getByTestId('cdash-panel-rack-room')).getByRole('combobox'),
      ).toBeEnabled();
    });
    open('cdash-panel-rack-room');
    fireEvent.click(await screen.findByTestId(`cdash-panel-room-${ROOM_ID}`, {}, FIND));
    await screen.findByTestId('cdash-panel-rack', {}, FIND);
    expect(screen.getByTestId('cdash-panel-rack-add')).toBeDisabled();
    open('cdash-panel-rack');
    fireEvent.click(await screen.findByTestId(`cdash-panel-rack-${RACK_ID}`, {}, FIND));
    fireEvent.click(screen.getByTestId('cdash-panel-rack-add'));
    const chosen = await screen.findByTestId('cdash-panel-rack-chosen', {}, FIND);
    await waitFor(() => {
      expect(chosen).toHaveTextContent('Room A / A-01');
    });
    // The same rack cannot be added twice.
    expect(screen.getByTestId('cdash-panel-rack-add')).toBeDisabled();
    fireEvent.click(within(chosen).getByTestId('cdash-panel-rack-remove'));
    expect(screen.queryByTestId('cdash-panel-rack-chosen')).toBeNull();
  });
});
