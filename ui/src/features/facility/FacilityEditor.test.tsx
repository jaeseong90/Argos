// SPDX-License-Identifier: Apache-2.0
//
// The facility edit sessions over the API (docs/26 4, 3.1.6, ADR-0011 C-328):
// - T-UI-541: the floor plan edited with the keyboard only (cursor, select, move by 1 and 5 cells,
//   turn, undo and redo, duplicate with the next name, delete, clear, tool keys) and a structure
//   drawn from the keyboard and saved as one batch; a rack wider than two cells is refused.
// - T-UI-542: leaving with unsaved changes asks in the screen (stay, discard, save and leave), a
//   stale save opens the comparison and "reapply mine" saves on top of the other side's version,
//   and the server's field refusals are marked on the objects they belong to.
// - T-UI-543: the rack session: unplaced equipment (pages, kind filter, keyboard placement, drop on
//   a unit), built-in device types, a refused drop, R and Delete on an item, one rack batch; find in
//   the facility points out the rack on the plan and the item on the elevation.
// - T-SEC-136g: markup in rack names and notes, structure labels, room notes, a pasted layout,
//   unplaced equipment names and find hits renders as text.
import { act, fireEvent, screen, waitFor, within } from '@testing-library/react';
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
import type { FacilitySearchHit, FacilityUnplacedEntity } from '../../api/facility';
import { untrusted } from '../../api/untrusted';
import { findInjectedMarkup, XSS_PAYLOADS, xssFired } from '../../components/testing/xssPayloads';

import {
  ITEM_ROUTER,
  RACK_ID,
  rackAnswer,
  ROOM_ID,
  roomAnswer,
  SITE_ID,
  sitesAnswer,
  STRUCTURE_ID,
} from './testing/wireFixtures';

await vi.hoisted(async () => {
  (await import('../../charts/testing/uplotDom')).installUplotDom();
});

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'C-328' };

const FIND = { timeout: 5000 };
const SITES = 'GET /api/v1/facility/sites';
const ROOM = `GET /api/v1/facility/rooms/${ROOM_ID}`;
const RACK = `GET /api/v1/facility/racks/${RACK_ID}`;
const ROOM_BATCH = `POST /api/v1/facility/rooms/${ROOM_ID}/batch`;
const RACK_BATCH = `POST /api/v1/facility/racks/${RACK_ID}/batch`;
const UNPLACED = 'GET /api/v1/facility/unplaced';
const SEARCH = 'GET /api/v1/facility/search';
const DRAG_TYPE = 'application/x-argos-facility';

let stub: ApiStub;

beforeAll(preloadRoutes, PRELOAD_TIMEOUT_MS);

beforeEach(() => {
  resetShellState();
  stub = installApiStub();
  stub.on('GET /api/v1/teams', () => envelope([]));
  stub.on(SITES, () => envelope(sitesAnswer()));
  stub.on(ROOM, () => envelope(roomAnswer()));
  stub.on(RACK, () => envelope(rackAnswer()));
});

afterEach(() => {
  uninstallApiStub();
  Reflect.deleteProperty(window, '__xss');
});

function press(target: Element, key: string, init: Record<string, boolean> = {}): void {
  fireEvent.keyDown(target, { key, ...init });
}

function times(target: Element, key: string, n: number): void {
  for (let i = 0; i < n; i += 1) press(target, key);
}

function editorRack(key: string): Element {
  const node = document.querySelector(`[data-testid="editor-rack"][data-key="${key}"]`);
  if (node === null) throw new Error(`rack ${key} not drawn in the editor`);
  return node;
}

/** The faces an item is drawn on (both for a full-depth item). */
function sidesOf(id: string): string[] {
  return [...document.querySelectorAll(`[data-testid="rack-item"][data-id="${id}"]`)]
    .map((n) => n.getAttribute('data-side') ?? '')
    .sort();
}

function rackItem(id: string): Element {
  const node = document.querySelector(`[data-testid="rack-item"][data-id="${id}"]`);
  if (node === null) throw new Error(`item ${id} not drawn`);
  return node;
}

/** Opens the room's edit session and returns the floor plan editor (cursor at 0, 0). */
async function openRoomEditor(): Promise<HTMLElement> {
  fireEvent.click(await screen.findByTestId('facility-edit', {}, FIND));
  return screen.findByTestId('floor-editor', {}, FIND);
}

/** Selects A-01 (at 1, 1) from the keyboard. */
function selectA01(plan: Element): void {
  press(plan, 'ArrowRight');
  press(plan, 'ArrowDown');
  press(plan, 'Enter');
}

function savedRoom(version: number) {
  return envelope({
    counts: { created: 0, updated: 1, deleted: 0 },
    created: [],
    dry_run: false,
    room: roomAnswer({ version }),
  });
}

function unplaced(
  id: string,
  kind: 'host' | 'database' | 'network_device',
  name: string,
): FacilityUnplacedEntity {
  return {
    entity: {
      id,
      kind,
      name: untrusted(name),
      address: kind === 'network_device' ? '10.0.0.9' : null,
      device_type: null,
      state: null,
    },
    status: 'ok',
  };
}

function dropOn(elevation: Element, payload: unknown): void {
  const svg = elevation.querySelector('svg');
  if (svg === null) throw new Error('no elevation drawing');
  const text = JSON.stringify(payload);
  fireEvent.drop(svg, {
    dataTransfer: {
      getData: (type: string) => (type === DRAG_TYPE ? text : ''),
      types: [DRAG_TYPE],
    },
  });
}

describe('T-UI-541 the floor plan editor from the keyboard', () => {
  it('T-UI-541a select, move by 1 and 5 cells, turn, undo and redo, duplicate with the next name, delete, clear and tool keys', async () => {
    signedIn(stub, { roles: ['operator'] });
    renderApp(`/network/facility/rooms/${ROOM_ID}`);
    const plan = await openRoomEditor();
    expect(plan).toHaveAttribute('role', 'grid');
    selectA01(plan);
    expect(plan).toHaveAttribute('data-cursor', '1,1');
    expect(editorRack(RACK_ID)).toHaveAttribute('data-selected', 'true');
    expect(screen.getByTestId('facility-prop-name')).toHaveValue('A-01');

    press(plan, 'ArrowRight', { shiftKey: true });
    expect(editorRack(RACK_ID)).toHaveAttribute('data-place', '6,1,1,2');
    press(plan, 'r');
    expect(editorRack(RACK_ID)).toHaveAttribute('data-facing', 'W');
    expect(editorRack(RACK_ID)).toHaveAttribute('data-place', '6,1,2,1');

    press(plan, 'z', { ctrlKey: true });
    expect(editorRack(RACK_ID)).toHaveAttribute('data-facing', 'S');
    expect(editorRack(RACK_ID)).toHaveAttribute('data-place', '6,1,1,2');
    press(plan, 'y', { ctrlKey: true });
    expect(editorRack(RACK_ID)).toHaveAttribute('data-facing', 'W');
    press(plan, 'z', { ctrlKey: true });
    press(plan, 'Z', { ctrlKey: true, shiftKey: true });
    expect(editorRack(RACK_ID)).toHaveAttribute('data-facing', 'W');

    // Ctrl+D: a copy beside it with the next free name of the same stem.
    press(plan, 'd', { ctrlKey: true });
    expect(document.querySelectorAll('[data-testid="editor-rack"]')).toHaveLength(3);
    expect(editorRack('n1')).toHaveAttribute('data-selected', 'true');
    expect(screen.getByTestId('facility-prop-name')).toHaveValue('A-03');
    press(plan, 'Delete');
    expect(document.querySelectorAll('[data-testid="editor-rack"]')).toHaveLength(2);

    // Esc clears the selection: the panel shows the room's own settings.
    press(plan, 'Escape');
    expect(screen.getByTestId('facility-prop-room-name')).toHaveValue('Room A');

    press(plan, 'k');
    expect(screen.getByTestId('facility-tool-rack')).toHaveAttribute('aria-pressed', 'true');
    press(plan, 'w');
    expect(screen.getByTestId('facility-row-tool')).toBeInTheDocument();
    press(plan, 'v');
    expect(screen.getByTestId('facility-tool-select')).toHaveAttribute('aria-pressed', 'true');
    // Moved and turned: one change; nothing was sent.
    expect(screen.getByTestId('facility-changes')).toHaveTextContent('1 unsaved change');
    expect(stub.calls(ROOM_BATCH)).toHaveLength(0);
  });

  it('T-UI-541b a 10-cell aisle drawn from the keyboard is one create in one batch; a 3-cell rack is refused', async () => {
    signedIn(stub, { roles: ['operator'] });
    stub.on(ROOM_BATCH, () =>
      envelope({
        counts: { created: 1, updated: 0, deleted: 0 },
        created: [
          { id: '7e0a0000-0000-4000-8000-0000000000bb', op: 0, ref: 'n1', target: 'structure' },
        ],
        dry_run: false,
        room: roomAnswer({ version: 5 }),
      }),
    );
    renderApp(`/network/facility/rooms/${ROOM_ID}`);
    const plan = await openRoomEditor();
    fireEvent.click(screen.getByTestId('facility-tool-aisle'));
    expect(screen.getByTestId('facility-tool-hint')).toHaveTextContent('Drag over the cells');
    times(plan, 'ArrowDown', 6);
    press(plan, 'Enter');
    times(plan, 'ArrowRight', 9);
    press(plan, 'Enter');
    const aisle = document.querySelector('[data-testid="editor-structure"][data-key="n1"]');
    expect(aisle).toHaveAttribute('data-kind', 'aisle');
    expect(aisle).toHaveAttribute('data-place', '0,6,10,1');

    // A rack is one or two cells: three are refused with the reason.
    press(plan, 'k');
    press(plan, 'ArrowDown');
    press(plan, 'Enter');
    times(plan, 'ArrowRight', 2);
    press(plan, 'Enter');
    expect(await screen.findByTestId('facility-refused', {}, FIND)).toHaveTextContent(
      'Not placed. The size is out of range.',
    );
    expect(document.querySelectorAll('[data-testid="editor-rack"]')).toHaveLength(2);

    fireEvent.click(screen.getByTestId('facility-save'));
    await waitFor(() => {
      expect(stub.calls(ROOM_BATCH)).toHaveLength(1);
    });
    expect(stub.calls(ROOM_BATCH)[0]?.body).toEqual({
      ops: [
        { op: 'create', target: 'structure', ref: 'n1', kind: 'aisle', x: 0, y: 6, w: 10, h: 1 },
      ],
    });
  });
});

describe('T-UI-542 leaving, conflicts and refusals', () => {
  it('T-UI-542a leaving with unsaved changes asks in the screen: stay, save and leave, discard and leave', async () => {
    signedIn(stub, { roles: ['operator'] });
    stub.on(ROOM_BATCH, () => savedRoom(5));
    const view = renderApp(`/network/facility/rooms/${ROOM_ID}`);
    let plan = await openRoomEditor();
    selectA01(plan);
    press(plan, 'ArrowLeft');

    act(() => {
      void view.router.navigate('/network/facility');
    });
    const leave = await screen.findByTestId('facility-leave', {}, FIND);
    expect(leave).toHaveTextContent('There is 1 unsaved change.');
    fireEvent.click(within(leave).getByTestId('facility-leave-stay'));
    expect(screen.queryByTestId('facility-leave')).toBeNull();
    expect(view.url()).toBe(`/network/facility/rooms/${ROOM_ID}`);
    expect(editorRack(RACK_ID)).toHaveAttribute('data-place', '0,1,1,2');

    // Done asks too; "Save and leave" sends one batch and closes the session.
    fireEvent.click(screen.getByTestId('facility-edit-done'));
    fireEvent.click(
      within(await screen.findByTestId('facility-leave', {}, FIND)).getByTestId(
        'facility-leave-save',
      ),
    );
    await waitFor(() => {
      expect(screen.queryByTestId('facility-editor')).toBeNull();
    });
    expect(stub.calls(ROOM_BATCH)).toHaveLength(1);

    // A new session: "Discard and leave" goes where the link pointed and sends nothing.
    plan = await openRoomEditor();
    selectA01(plan);
    press(plan, 'ArrowLeft');
    act(() => {
      void view.router.navigate('/network/facility');
    });
    fireEvent.click(
      within(await screen.findByTestId('facility-leave', {}, FIND)).getByTestId(
        'facility-leave-discard',
      ),
    );
    await waitFor(() => {
      expect(view.url()).toBe('/network/facility');
    });
    expect(stub.calls(ROOM_BATCH)).toHaveLength(1);
  });

  it('T-UI-542b a stale save shows mine against the saved state; "reapply mine" saves on top of their version', async () => {
    signedIn(stub, { roles: ['operator'] });
    let answer = (): Response =>
      errorBody(409, 'version_conflict', {
        details: [{ field: 'ops[0].version', reason: 'stale' }],
      });
    stub.on(ROOM_BATCH, () => answer());
    renderApp(`/network/facility/rooms/${ROOM_ID}`);
    const plan = await openRoomEditor();
    selectA01(plan);
    press(plan, 'ArrowLeft');
    // Meanwhile someone moved A-01 down to (1, 4) and renamed the aisle.
    stub.on(ROOM, () =>
      envelope(
        roomAnswer({
          version: 5,
          racks: roomAnswer().racks.map((r) => (r.id === RACK_ID ? { ...r, y: 4, version: 7 } : r)),
          structures: roomAnswer().structures.map((s) =>
            s.id === STRUCTURE_ID ? { ...s, label: untrusted('Cold aisle 1'), version: 3 } : s,
          ),
        }),
      ),
    );
    fireEvent.click(screen.getByTestId('facility-save'));
    const dialog = await screen.findByTestId('facility-conflict-dialog', {}, FIND);
    const rows = within(dialog).getAllByTestId('facility-conflict-row');
    const rack = rows.find((r) => r.getAttribute('data-key') === RACK_ID);
    const aisle = rows.find((r) => r.getAttribute('data-key') === STRUCTURE_ID);
    expect(rack).toHaveAttribute('data-clash', 'true');
    expect(rack).toHaveTextContent('Place');
    expect(aisle).toHaveAttribute('data-clash', 'false');
    expect(aisle).toHaveTextContent('Cold aisle 1');

    answer = () => savedRoom(6);
    fireEvent.click(within(dialog).getByTestId('facility-conflict-reapply'));
    expect(await screen.findByTestId('facility-conflict-reapplied', {}, FIND)).toBeInTheDocument();
    // Mine (one cell left) on top of theirs (moved down): (0, 4), and their label is kept.
    expect(editorRack(RACK_ID)).toHaveAttribute('data-place', '0,4,1,2');
    fireEvent.click(screen.getByTestId('facility-save'));
    await waitFor(() => {
      expect(stub.calls(ROOM_BATCH)).toHaveLength(2);
    });
    expect(stub.calls(ROOM_BATCH)[1]?.body).toEqual({
      ops: [{ op: 'update', target: 'rack', id: RACK_ID, version: 7, x: 0 }],
    });
  });

  it('T-UI-542c the server refusal of one operation is marked on its object with the reason', async () => {
    signedIn(stub, { roles: ['operator'] });
    stub.on(ROOM_BATCH, () =>
      errorBody(409, 'name_taken', { details: [{ field: 'ops[0].name', reason: 'taken' }] }),
    );
    renderApp(`/network/facility/rooms/${ROOM_ID}`);
    const plan = await openRoomEditor();
    selectA01(plan);
    const name = screen.getByTestId('facility-prop-name');
    fireEvent.change(name, { target: { value: 'A-09' } });
    press(name, 'Enter');
    expect(screen.getByTestId('facility-changes')).toHaveTextContent('1 unsaved change');
    fireEvent.click(screen.getByTestId('facility-save'));
    expect(await screen.findByTestId('facility-save-problem', {}, FIND)).toHaveTextContent(
      'Not saved: the server refused 1 object.',
    );
    expect(editorRack(RACK_ID)).toHaveAttribute('data-problem', 'taken');
    const problem = within(screen.getByTestId('facility-problems')).getByTestId('facility-problem');
    expect(problem).toHaveTextContent('A-09: The name is already used.');
    expect(problem).toHaveAttribute('data-key', RACK_ID);
  });
});

describe('T-UI-543 the rack session and find', () => {
  it('T-UI-543a unplaced equipment: pages, kind filter, placement from the keyboard, one rack batch', async () => {
    signedIn(stub, { roles: ['operator'] });
    stub.on(UNPLACED, (request) =>
      request.query.get('cursor') === 'c2'
        ? envelope([unplaced('d-7', 'database', 'orders-db')], { next_cursor: null })
        : envelope([unplaced('h-9', 'host', 'app-09')], { next_cursor: 'c2' }),
    );
    stub.on(RACK_BATCH, () =>
      envelope({
        counts: { created: 1, updated: 0, deleted: 0 },
        created: [
          { id: '7f0a0000-0000-4000-8000-0000000000cc', op: 0, ref: 'new-1', target: 'item' },
        ],
        dry_run: false,
        rack: rackAnswer({ version: 6 }),
      }),
    );
    renderApp(`/network/facility/racks/${RACK_ID}`);
    fireEvent.click(await screen.findByTestId('facility-edit', {}, FIND));
    const panel = await screen.findByTestId('facility-unplaced', {}, FIND);
    await within(panel).findByText('app-09', {}, FIND);
    fireEvent.click(within(panel).getByTestId('facility-unplaced-more'));
    await within(panel).findByText('orders-db', {}, FIND);
    expect(stub.calls(UNPLACED).at(-1)?.query.get('cursor')).toBe('c2');

    fireEvent.change(within(panel).getByTestId('facility-unplaced-kind'), {
      target: { value: 'host' },
    });
    await waitFor(() => {
      expect(stub.calls(UNPLACED).at(-1)?.query.get('kind')).toBe('host');
    });
    const entry = await within(panel).findByText('app-09', {}, FIND);
    const row = entry.closest('[data-testid="facility-unplaced-entry"]');
    if (!(row instanceof HTMLElement)) throw new Error('no entry');
    fireEvent.click(within(row).getByTestId('facility-unplaced-place'));
    fireEvent.change(within(row).getByTestId('facility-unplaced-size'), { target: { value: '2' } });
    // Only units where 2U fit at the front are offered (U5, U10, U20, U30 and U40-41 are taken).
    const units = within(row).getByTestId('facility-unplaced-unit');
    const offered = [...units.querySelectorAll('option')].map((o) => o.value);
    expect(offered).toContain('1');
    expect(offered).not.toContain('4');
    expect(offered).not.toContain('40');
    fireEvent.change(units, { target: { value: '2' } });
    fireEvent.click(within(row).getByTestId('facility-unplaced-confirm'));

    expect(rackItem('new-1')).toHaveAttribute('data-u-start', '2');
    expect(rackItem('new-1')).toHaveAttribute('data-u-size', '2');
    // A placed entity leaves the list.
    await waitFor(() => {
      expect(within(panel).queryByText('app-09')).toBeNull();
    });
    fireEvent.click(screen.getByTestId('facility-save'));
    await waitFor(() => {
      expect(stub.calls(RACK_BATCH)).toHaveLength(1);
    });
    expect(stub.calls(RACK_BATCH)[0]?.body).toEqual({
      ops: [
        {
          op: 'create',
          ref: 'new-1',
          u_start: 2,
          u_size: 2,
          face: 'front',
          kind: 'device',
          entity_id: 'h-9',
        },
      ],
    });
  });

  it('T-UI-543b device types and drops: added at the first free unit, dropped on a unit, a refused drop says why, R and Delete', async () => {
    signedIn(stub, { roles: ['operator'] });
    stub.on(UNPLACED, () => envelope([unplaced('h-9', 'host', 'app-09')], { next_cursor: null }));
    renderApp(`/network/facility/racks/${RACK_ID}`);
    fireEvent.click(await screen.findByTestId('facility-edit', {}, FIND));
    const editor = await screen.findByTestId('facility-rack-editor', {}, FIND);
    expect(editor).toHaveTextContent('Vertical (0U) PDUs cannot be drawn');
    await within(editor).findByText('app-09', {}, FIND);

    const server = within(editor)
      .getAllByTestId('facility-device-type')
      .find((b) => b.getAttribute('data-type') === 'server1');
    if (server === undefined) throw new Error('no 1U server type');
    expect(server).toHaveTextContent('1U Server');
    fireEvent.click(server);
    expect(rackItem('new-1')).toHaveAttribute('data-u-start', '1');
    expect(rackItem('new-1')).toHaveTextContent('Server');
    // The built-in types are full depth (drawn on both faces); R turns the selected item to the
    // front only, then to the rear only; Delete removes it.
    expect(sidesOf('new-1')).toEqual(['front', 'rear']);
    press(editor, 'r');
    expect(sidesOf('new-1')).toEqual(['front']);
    press(editor, 'r');
    expect(sidesOf('new-1')).toEqual(['rear']);
    press(editor, 'Delete');
    expect(document.querySelector('[data-testid="rack-item"][data-id="new-1"]')).toBeNull();

    // Dropped on the top row: U42 is free; a 2U type there would reach U41 (the router).
    const elevation = screen.getByTestId('facility-rack-editor-elevation');
    dropOn(elevation, { type: 'entity', id: 'h-9' });
    expect(rackItem('new-2')).toHaveAttribute('data-u-start', '42');
    dropOn(elevation, { type: 'device', id: 'server2' });
    expect(await screen.findByTestId('facility-refused', {}, FIND)).toHaveTextContent(
      'Not mounted. The place is taken.',
    );
    expect(screen.getByTestId('facility-changes')).toHaveTextContent('1 unsaved change');
    expect(rackItem(ITEM_ROUTER)).toHaveAttribute('data-u-start', '40');
  });

  it('T-UI-543c find: a hit names where it is and opens the room with the rack and the item pointed out', async () => {
    signedIn(stub, { roles: ['viewer'] });
    const hit: FacilitySearchHit = {
      match: 'entity',
      entity: {
        id: '501',
        kind: 'network_device',
        name: untrusted('core-1'),
        address: '10.0.0.1',
        device_type: 'router',
        state: 'down',
      },
      item_id: ITEM_ROUTER,
      label: null,
      face: 'front',
      u_start: 40,
      u_size: 2,
      rack: untrusted('A-01'),
      rack_id: RACK_ID,
      room: untrusted('Room A'),
      room_id: ROOM_ID,
      site: untrusted('Seoul'),
      site_id: SITE_ID,
    };
    stub.on(SEARCH, () => envelope([hit]));
    const view = renderApp('/network/facility');
    const find = await screen.findByTestId('facility-find', {}, FIND);
    fireEvent.change(within(find).getByTestId('facility-find-input'), {
      target: { value: 'core' },
    });
    const found = await within(find).findByTestId('facility-find-hit', {}, FIND);
    expect(stub.calls(SEARCH).at(-1)?.query.get('q')).toBe('core');
    expect(found).toHaveTextContent('core-1');
    expect(found).toHaveTextContent('Seoul / Room A / A-01 · U40 to U41');
    fireEvent.click(found);
    await waitFor(() => {
      expect(view.url()).toBe(`/network/facility/rooms/${ROOM_ID}?rack=${RACK_ID}`);
    });
    const rack = await screen.findByTestId('facility-room', {}, FIND);
    expect(rack.querySelector(`[data-testid="floor-rack"][data-id="${RACK_ID}"]`)).toHaveAttribute(
      'data-found',
      'true',
    );
    expect(screen.getByTestId('facility-found')).toHaveTextContent('marked on the plan');
    const side = await screen.findByTestId('facility-rack-side-elevation', {}, FIND);
    await waitFor(() => {
      expect(
        side.querySelector(`[data-testid="rack-item"][data-id="${ITEM_ROUTER}"]`),
      ).toHaveAttribute('data-found', 'true');
    });
    expect(
      within(await screen.findByTestId('facility-rack-side', {}, FIND)).getByTestId(
        'facility-open-rack',
      ),
    ).toHaveAttribute('href', `/network/facility/racks/${RACK_ID}?item=${ITEM_ROUTER}`);
  });
});

describe('T-SEC-136g operator and collected text in the editors', () => {
  it('T-SEC-136g markup in names, notes, labels, a pasted layout, unplaced equipment and find hits renders as text', async () => {
    signedIn(stub, { roles: ['operator'] });
    const payload = XSS_PAYLOADS[0] ?? '<img src=x onerror=alert(1)>';
    const room = roomAnswer();
    stub.on(ROOM, () =>
      envelope({
        ...room,
        name: untrusted(payload),
        notes: untrusted(payload),
        racks: room.racks.map((r) => ({
          ...r,
          name: untrusted(`${payload}${r.id.slice(-1)}`),
          notes: untrusted(payload),
        })),
        structures: room.structures.map((s) => ({ ...s, label: untrusted(payload) })),
      }),
    );
    stub.on(UNPLACED, () => envelope([unplaced('h-9', 'host', payload)], { next_cursor: null }));
    stub.on(SEARCH, () =>
      envelope([
        {
          match: 'label',
          entity: null,
          item_id: ITEM_ROUTER,
          label: untrusted(payload),
          face: 'front',
          u_start: 40,
          u_size: 2,
          rack: untrusted(payload),
          rack_id: RACK_ID,
          room: untrusted(payload),
          room_id: ROOM_ID,
          site: untrusted(payload),
          site_id: SITE_ID,
        } satisfies FacilitySearchHit,
      ]),
    );

    // The room's edit session: the plan, the properties panel and the layout CSV check.
    const first = renderApp(`/network/facility/rooms/${ROOM_ID}`);
    const plan = await openRoomEditor();
    selectA01(plan);
    fireEvent.click(screen.getByTestId('facility-layout-csv-open'));
    const csv = await screen.findByTestId('facility-layout-csv', {}, FIND);
    fireEvent.change(within(csv).getByTestId('facility-layout-csv-text'), {
      target: {
        value: `type,name,x,y,w,h\nrack,"${payload.replaceAll('"', '""')}",9,6,1,1\nzzz,${payload},0,0,1,1`,
      },
    });
    fireEvent.click(within(csv).getByTestId('facility-layout-csv-check'));
    await within(csv).findAllByTestId('facility-layout-csv-row', {}, FIND);
    expect(findInjectedMarkup(screen.getByTestId('facility-editor'))).toEqual([]);
    first.unmount();

    // The rack session's unplaced equipment.
    const second = renderApp(`/network/facility/racks/${RACK_ID}`);
    fireEvent.click(await screen.findByTestId('facility-edit', {}, FIND));
    await screen.findByTestId('facility-unplaced-entry', {}, FIND);
    expect(findInjectedMarkup(screen.getByTestId('facility-unplaced'))).toEqual([]);
    second.unmount();

    // Find hits.
    renderApp('/network/facility');
    const find = await screen.findByTestId('facility-find', {}, FIND);
    fireEvent.change(within(find).getByTestId('facility-find-input'), { target: { value: 'x' } });
    await within(find).findByTestId('facility-find-hit', {}, FIND);
    expect(findInjectedMarkup(find)).toEqual([]);
    expect(xssFired()).toBe(false);
  });
});
