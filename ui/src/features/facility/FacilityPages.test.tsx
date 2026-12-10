// SPDX-License-Identifier: Apache-2.0
//
// T-UI-426 (ADR-0011 C-322, C-328): the facility screens over the API (the shell, the routes and the
// generated client): the site tree with the worst room shown first, a new site, a site deleted
// after asking, a room with its rack side panel, a rack moved in the edit session and saved as one
// batch (only the changed place, the rack's numbering and notes untouched), a stale save opening
// the comparison, a room deleted after asking, a rack with its items, equipment mounted and removed
// in one rack batch, a missing room, and collected names as text.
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
} from './testing/wireFixtures';

await vi.hoisted(async () => {
  (await import('../../charts/testing/uplotDom')).installUplotDom();
});

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'docs/25 §3' };

const FIND = { timeout: 5000 };
const SITES = 'GET /api/v1/facility/sites';
const ROOM = `GET /api/v1/facility/rooms/${ROOM_ID}`;
const RACK = `GET /api/v1/facility/racks/${RACK_ID}`;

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

function editorRack(key: string): Element {
  const node = document.querySelector(`[data-testid="editor-rack"][data-key="${key}"]`);
  if (node === null) throw new Error(`rack ${key} not drawn in the editor`);
  return node;
}

describe('T-UI-426 facility screens', () => {
  it('T-UI-426 the overview lists sites and rooms and shows the worst room first, read-only for a viewer', async () => {
    signedIn(stub, { roles: ['viewer'] });
    renderApp('/network/facility');
    const tree = await screen.findByTestId('facility-tree', {}, FIND);
    expect(within(tree).getByTestId('facility-site')).toHaveTextContent('Seoul');
    expect(
      within(tree)
        .getAllByTestId('facility-room-link')
        .map((l) => l.textContent),
    ).toEqual([expect.stringContaining('Room B'), expect.stringContaining('Room A')]);
    // Room A is down: it is the room shown when none is chosen.
    const preview = await screen.findByTestId('facility-preview', {}, FIND);
    expect(within(preview).getByTestId('facility-open-room')).toHaveAttribute(
      'href',
      `/network/facility/rooms/${ROOM_ID}`,
    );
    expect(stub.calls(ROOM)).not.toHaveLength(0);
    expect(screen.queryByTestId('facility-add-site')).toBeNull();
    expect(screen.queryByTestId('facility-import-open')).toBeNull();
    expect(screen.queryByTestId('facility-site-settings')).toBeNull();
  });

  it('T-UI-426 an operator adds a site; the body has no empty description or version', async () => {
    signedIn(stub, { roles: ['operator'] });
    stub.on('POST /api/v1/facility/sites', () =>
      envelope({ ...sitesAnswer()[0], id: SITE_ID }, {}, 201),
    );
    renderApp('/network/facility');
    fireEvent.click(await screen.findByTestId('facility-add-site', {}, FIND));
    const form = await screen.findByTestId('facility-site-form', {}, FIND);
    fireEvent.change(within(form).getByTestId('facility-site-form-name'), {
      target: { value: 'Busan' },
    });
    fireEvent.click(within(form).getByTestId('facility-site-form-save'));
    await waitFor(() => {
      expect(screen.queryByTestId('facility-site-form')).toBeNull();
    });
    expect(stub.calls('POST /api/v1/facility/sites')[0]?.body).toEqual({ name: 'Busan' });
  });

  it('T-UI-426 a site is deleted only after asking, with the version read', async () => {
    signedIn(stub, { roles: ['operator'] });
    stub.on(`DELETE /api/v1/facility/sites/${SITE_ID}`, () => noContent());
    renderApp('/network/facility');
    fireEvent.click(await screen.findByTestId('facility-site-settings', {}, FIND));
    const form = await screen.findByTestId('facility-site-form', {}, FIND);
    expect(within(form).getByTestId('facility-site-form-description')).toHaveValue('Head office');
    fireEvent.click(within(form).getByTestId('facility-site-form-delete'));
    expect(within(form).getByTestId('facility-site-form-delete-warning')).toHaveTextContent(
      'Seoul: Delete this site? Its rooms, racks and mounted items are deleted too.',
    );
    expect(stub.calls(`DELETE /api/v1/facility/sites/${SITE_ID}`)).toHaveLength(0);
    fireEvent.click(within(form).getByTestId('facility-site-form-delete-confirm'));
    await waitFor(() => {
      expect(screen.queryByTestId('facility-site-form')).toBeNull();
    });
    expect(stub.calls(`DELETE /api/v1/facility/sites/${SITE_ID}`)[0]?.query.get('version')).toBe(
      '2',
    );
  });

  it('T-UI-426 a room: names, counts, hidden items and the rack side panel from the address', async () => {
    signedIn(stub, { roles: ['viewer'] });
    renderApp(`/network/facility/rooms/${ROOM_ID}?rack=${RACK_ID}`);
    const room = await screen.findByTestId('facility-room', {}, FIND);
    expect(within(room).getByTestId('facility-room-name')).toHaveTextContent('Room A');
    expect(within(room).getByTestId('facility-room-counts')).toHaveTextContent(
      '1 down, 0 warning, 2 OK',
    );
    expect(within(room).getByTestId('facility-room-state')).toHaveTextContent('Down');
    const side = await screen.findByTestId('facility-rack-side', {}, FIND);
    expect(within(side).getByTestId('facility-open-rack')).toHaveAttribute(
      'href',
      `/network/facility/racks/${RACK_ID}`,
    );
    expect(screen.queryByTestId('facility-edit')).toBeNull();
  });

  it('T-UI-426 moving a rack in the edit session saves one batch with only the place and the rack version', async () => {
    signedIn(stub, { roles: ['operator'] });
    const BATCH = `POST /api/v1/facility/rooms/${ROOM_ID}/batch`;
    stub.on(BATCH, () =>
      envelope({
        counts: { created: 0, updated: 1, deleted: 0 },
        created: [],
        dry_run: false,
        room: roomAnswer({ version: 5 }),
      }),
    );
    renderApp(`/network/facility/rooms/${ROOM_ID}`);
    fireEvent.click(await screen.findByTestId('facility-edit', {}, FIND));
    const plan = await screen.findByTestId('floor-editor', {}, FIND);
    // The cursor starts at (0, 0); A-01 is at (1, 1) 1×2. Select it and move it one cell left.
    fireEvent.keyDown(plan, { key: 'ArrowRight' });
    fireEvent.keyDown(plan, { key: 'ArrowDown' });
    fireEvent.keyDown(plan, { key: 'Enter' });
    fireEvent.keyDown(plan, { key: 'ArrowLeft' });
    expect(editorRack(RACK_ID)).toHaveAttribute('data-place', '0,1,1,2');
    // Nothing is sent before Save.
    expect(stub.calls(`PUT /api/v1/facility/racks/${RACK_ID}`)).toHaveLength(0);
    expect(stub.calls(BATCH)).toHaveLength(0);
    expect(screen.getByTestId('facility-changes')).toHaveTextContent('1 unsaved change');
    fireEvent.click(screen.getByTestId('facility-save'));
    await waitFor(() => {
      expect(stub.calls(BATCH)).toHaveLength(1);
    });
    // Only the changed field with the version read: the rack's numbering and notes are untouched.
    expect(stub.calls(BATCH)[0]?.body).toEqual({
      ops: [{ op: 'update', target: 'rack', id: RACK_ID, version: 6, x: 0 }],
    });
    expect(await screen.findByTestId('facility-saved', {}, FIND)).toHaveTextContent(
      'Saved: 0 added, 1 changed, 0 deleted.',
    );
  });

  it('T-UI-426 a save refused as stale opens the comparison; a room is deleted only after asking', async () => {
    signedIn(stub, { roles: ['operator'] });
    const BATCH = `POST /api/v1/facility/rooms/${ROOM_ID}/batch`;
    stub.on(BATCH, () =>
      errorBody(409, 'version_conflict', {
        details: [{ field: 'ops[0].version', reason: 'stale' }],
      }),
    );
    stub.on(`DELETE /api/v1/facility/rooms/${ROOM_ID}`, () => noContent());
    const view = renderApp(`/network/facility/rooms/${ROOM_ID}`);
    fireEvent.click(await screen.findByTestId('facility-edit', {}, FIND));
    const plan = await screen.findByTestId('floor-editor', {}, FIND);
    fireEvent.keyDown(plan, { key: 'ArrowRight' });
    fireEvent.keyDown(plan, { key: 'ArrowDown' });
    fireEvent.keyDown(plan, { key: 'Enter' });
    fireEvent.keyDown(plan, { key: 'ArrowLeft' });
    // The room as saved now: someone moved A-01 down meanwhile.
    stub.on(ROOM, () =>
      envelope(
        roomAnswer({
          version: 5,
          racks: roomAnswer().racks.map((r) => (r.id === RACK_ID ? { ...r, y: 4, version: 7 } : r)),
        }),
      ),
    );
    fireEvent.click(screen.getByTestId('facility-save'));
    const dialog = await screen.findByTestId('facility-conflict-dialog', {}, FIND);
    expect(screen.getByTestId('facility-conflict')).toHaveTextContent('Nothing was overwritten');
    const row = within(dialog).getByTestId('facility-conflict-row');
    expect(row).toHaveAttribute('data-key', RACK_ID);
    expect(row).toHaveAttribute('data-clash', 'true');
    fireEvent.click(within(dialog).getByTestId('facility-conflict-discard'));
    expect(await screen.findByTestId('facility-conflict-discarded', {}, FIND)).toBeInTheDocument();

    fireEvent.click(screen.getByTestId('facility-room-delete'));
    const ask = await screen.findByTestId('facility-room-delete-dialog', {}, FIND);
    expect(ask).toHaveTextContent('Delete this room?');
    expect(stub.calls(`DELETE /api/v1/facility/rooms/${ROOM_ID}`)).toHaveLength(0);
    fireEvent.click(within(ask).getByTestId('facility-room-delete-confirm'));
    await waitFor(() => {
      expect(view.url()).toBe('/network/facility');
    });
    // The version of the room as it is now (after discarding, the session holds version 5).
    expect(stub.calls(`DELETE /api/v1/facility/rooms/${ROOM_ID}`)[0]?.query.get('version')).toBe(
      '5',
    );
  });

  it('T-UI-426 a rack: crumbs, the selected item, mounting and removing equipment in one batch', async () => {
    signedIn(stub, { roles: ['operator'] });
    const BATCH = `POST /api/v1/facility/racks/${RACK_ID}/batch`;
    const NEW_ITEM = '7f0a0000-0000-4000-8000-0000000000aa';
    stub.on(BATCH, () =>
      envelope({
        counts: { created: 1, updated: 0, deleted: 1 },
        created: [{ id: NEW_ITEM, op: 1, ref: 'new-1', target: 'item' }],
        dry_run: false,
        rack: rackAnswer({ version: 6 }),
      }),
    );
    stub.on('GET /api/v1/facility/unplaced', () => envelope([], { next_cursor: null }));
    const view = renderApp(`/network/facility/racks/${RACK_ID}?item=${ITEM_ROUTER}`);
    const rack = await screen.findByTestId('facility-rack', {}, FIND);
    expect(within(rack).getByTestId('facility-rack-name')).toHaveTextContent('A-01');
    expect(within(rack).getByTestId('facility-rack-room')).toHaveAttribute(
      'href',
      `/network/facility/rooms/${ROOM_ID}`,
    );
    const item = within(rack).getByTestId('facility-item');
    expect(item).toHaveTextContent('core-1');
    expect(within(item).getByTestId('facility-item-open')).toHaveAttribute(
      'href',
      '/network/devices/501',
    );

    fireEvent.click(within(rack).getByTestId('facility-edit'));
    // Remove the selected router (a draft change: nothing is sent yet).
    fireEvent.click(await screen.findByTestId('facility-item-remove', {}, FIND));
    await waitFor(() => {
      expect(view.url()).toBe(`/network/facility/racks/${RACK_ID}`);
    });
    fireEvent.click(within(rack).getByTestId('facility-add-item'));
    const mount = await screen.findByTestId('facility-item-form', {}, FIND);
    fireEvent.change(within(mount).getByTestId('facility-item-form-kind'), {
      target: { value: 'patch_panel' },
    });
    fireEvent.change(within(mount).getByTestId('facility-item-form-label'), {
      target: { value: 'Patch 2' },
    });
    fireEvent.change(within(mount).getByTestId('facility-item-form-u_start'), {
      target: { value: '12' },
    });
    fireEvent.click(within(mount).getByTestId('facility-item-form-save'));
    await waitFor(() => {
      expect(screen.queryByTestId('facility-item-form')).toBeNull();
    });
    expect(stub.calls('POST /api/v1/facility/items')).toHaveLength(0);
    expect(stub.calls(`DELETE /api/v1/facility/items/${ITEM_ROUTER}`)).toHaveLength(0);
    expect(screen.getByTestId('facility-changes')).toHaveTextContent('2 unsaved changes');

    fireEvent.click(screen.getByTestId('facility-save'));
    await waitFor(() => {
      expect(stub.calls(BATCH)).toHaveLength(1);
    });
    expect(stub.calls(BATCH)[0]?.body).toEqual({
      ops: [
        { op: 'delete', id: ITEM_ROUTER, version: 3 },
        {
          op: 'create',
          ref: 'new-1',
          u_start: 12,
          u_size: 1,
          face: 'front',
          kind: 'patch_panel',
          label: 'Patch 2',
        },
      ],
    });
    // The new item keeps its selection under the id the server gave it.
    await waitFor(() => {
      expect(view.url()).toBe(`/network/facility/racks/${RACK_ID}?item=${NEW_ITEM}`);
    });
  });

  it('T-UI-426 a missing room and a malformed rack id show "not found"', async () => {
    signedIn(stub, { roles: ['viewer'] });
    stub.on(ROOM, () => errorBody(404, 'not_found'));
    const first = renderApp(`/network/facility/rooms/${ROOM_ID}`);
    expect(await screen.findByTestId('facility-not-found', {}, FIND)).toBeInTheDocument();
    first.unmount();
    const calls = stub.calls(RACK).length;
    renderApp('/network/facility/racks/nope');
    expect(await screen.findByTestId('facility-not-found', {}, FIND)).toBeInTheDocument();
    expect(stub.calls(RACK)).toHaveLength(calls);
  });

  it('T-UI-426 SEC-131: site, room, rack and item names render as text', async () => {
    signedIn(stub, { roles: ['operator'] });
    const payload = XSS_PAYLOADS[0] ?? '<img src=x onerror=alert(1)>';
    const answer = rackAnswer();
    stub.on(RACK, () =>
      envelope({
        ...answer,
        name: untrusted(payload),
        room_name: untrusted(payload),
        site_name: untrusted(payload),
        notes: untrusted(payload),
        items: answer.items.map((i) => ({
          ...i,
          label: untrusted(payload),
          notes: untrusted(payload),
        })),
      }),
    );
    renderApp(`/network/facility/racks/${RACK_ID}?item=${ITEM_ROUTER}`);
    await screen.findByTestId('facility-item', {}, FIND);
    // The page (the shell around it has its own search form).
    expect(findInjectedMarkup(screen.getByTestId('facility-rack-page'))).toEqual([]);
    expect(xssFired()).toBe(false);
  });
});
