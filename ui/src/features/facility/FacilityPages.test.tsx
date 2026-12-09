// SPDX-License-Identifier: Apache-2.0
//
// T-UI-426 (ADR-0011 C-322): the facility screens over the API (the shell, the routes and the
// generated client): the site tree with the worst room shown first, a new site, a site deleted
// after asking, a room with its rack side panel, a rack moved on the floor plan (the rack's own
// numbering and notes kept), a room deleted after asking, a rack with its items, equipment mounted
// and removed after asking, a missing room, and collected names as text.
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

function rackNode(container: HTMLElement, id: string): Element {
  const node = container.querySelector(`[data-testid="floor-rack"][data-id="${id}"]`);
  if (node === null) throw new Error(`rack ${id} not drawn`);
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

  it('T-UI-426 moving a rack keeps its numbering and notes and sends the rack version', async () => {
    signedIn(stub, { roles: ['operator'] });
    stub.on(`PUT /api/v1/facility/racks/${RACK_ID}`, () => envelope(rackAnswer({ version: 7 })));
    const view = renderApp(`/network/facility/rooms/${ROOM_ID}`);
    fireEvent.click(await screen.findByTestId('facility-edit', {}, FIND));
    // A-01 at (1, 1) 1×2 moves one cell left (A-02 is to its right).
    fireEvent.keyDown(rackNode(view.container, RACK_ID), { key: 'ArrowLeft' });
    await waitFor(() => {
      expect(stub.calls(`PUT /api/v1/facility/racks/${RACK_ID}`)).toHaveLength(1);
    });
    expect(stub.calls(`PUT /api/v1/facility/racks/${RACK_ID}`)[0]?.body).toEqual({
      room_id: ROOM_ID,
      name: 'A-01',
      u_height: 42,
      numbering: 'bottom_up',
      notes: 'Top of row',
      x: 0,
      y: 1,
      w: 1,
      h: 2,
      facing: 'S',
      version: 6,
    });
  });

  it('T-UI-426 a refused move says why; a room is deleted only after asking', async () => {
    signedIn(stub, { roles: ['operator'] });
    stub.on(`PUT /api/v1/facility/racks/${RACK_ID}`, () =>
      errorBody(409, 'version_conflict', { details: [{ field: 'version', reason: 'stale' }] }),
    );
    stub.on(`DELETE /api/v1/facility/rooms/${ROOM_ID}`, () => noContent());
    const view = renderApp(`/network/facility/rooms/${ROOM_ID}`);
    fireEvent.click(await screen.findByTestId('facility-edit', {}, FIND));
    fireEvent.keyDown(rackNode(view.container, RACK_ID), { key: 'ArrowLeft' });
    expect(await screen.findByTestId('facility-notice', {}, FIND)).toHaveTextContent(
      'Someone else changed this',
    );
    fireEvent.click(screen.getByTestId('facility-room-settings'));
    const form = await screen.findByTestId('facility-room-form', {}, FIND);
    fireEvent.click(within(form).getByTestId('facility-room-form-delete'));
    expect(within(form).getByTestId('facility-room-form-delete-warning')).toHaveTextContent(
      'Room A: Delete this room?',
    );
    fireEvent.click(within(form).getByTestId('facility-room-form-delete-confirm'));
    await waitFor(() => {
      expect(view.url()).toBe('/network/facility');
    });
    expect(stub.calls(`DELETE /api/v1/facility/rooms/${ROOM_ID}`)[0]?.query.get('version')).toBe(
      '4',
    );
  });

  it('T-UI-426 a rack: crumbs, the selected item, mounting and removing equipment', async () => {
    signedIn(stub, { roles: ['operator'] });
    stub.on('POST /api/v1/facility/items', () => envelope({}, {}, 201));
    stub.on(`DELETE /api/v1/facility/items/${ITEM_ROUTER}`, () => noContent());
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
      expect(stub.calls('POST /api/v1/facility/items')).toHaveLength(1);
    });
    expect(stub.calls('POST /api/v1/facility/items')[0]?.body).toEqual({
      rack_id: RACK_ID,
      u_start: 12,
      u_size: 1,
      face: 'front',
      kind: 'patch_panel',
      label: 'Patch 2',
    });

    fireEvent.click(await screen.findByTestId('facility-item-settings', {}, FIND));
    const settings = await screen.findByTestId('facility-item-form', {}, FIND);
    fireEvent.click(within(settings).getByTestId('facility-item-form-delete'));
    expect(within(settings).getByTestId('facility-item-form-delete-warning')).toHaveTextContent(
      'Remove this item from the rack?',
    );
    fireEvent.click(within(settings).getByTestId('facility-item-form-delete-confirm'));
    await waitFor(() => {
      expect(stub.calls(`DELETE /api/v1/facility/items/${ITEM_ROUTER}`)).toHaveLength(1);
    });
    expect(
      stub.calls(`DELETE /api/v1/facility/items/${ITEM_ROUTER}`)[0]?.query.get('version'),
    ).toBe('3');
    await waitFor(() => {
      expect(view.url()).toBe(`/network/facility/racks/${RACK_ID}`);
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
