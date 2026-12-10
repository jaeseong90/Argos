// SPDX-License-Identifier: Apache-2.0
//
// Named checks and helpers of the facility edit sessions (ADR-0011 C-328, docs/26 4): the floor
// plan editor's draft saved as one batch, the room template, drawing, the layout CSV, leaving with
// unsaved changes and two sessions in conflict. Items 2.14-9 and 2.14-10 of required/facility.yaml
// name the checks of FACILITY_V2_CHECKS; the end-to-end spec specs/facility-v2.spec.ts
// (T-E2E-facility-v2-1 .. 4) uses the helpers. Each check builds its own site through the API as an
// operator, compares the screen after saving with the save's answer and with the API asked the same
// question, and deletes the site at the end.
import { expect, type Locator, type Page, type Request } from '@playwright/test';

import type { FacilityRoom, FacilityRoomBatchResult, FacilitySite } from '../../src/api/facility';
import { expectShell } from '../fixtures/ui';
import type { ApiSession } from '../stack/api';

import {
  asOperator,
  deleteSite,
  uniqueName,
  withFacility,
  type ViewsCheckContext,
} from './viewsChecks';

type ViewsCheck = (ctx: ViewsCheckContext) => Promise<void>;

const API = '/api/v1';
const WAIT = 60_000;

async function created<T>(api: ApiSession, path: string, body: unknown): Promise<T> {
  const response = await api.request<{ data: T }>('POST', path, { body });
  if (response.body === null) throw new Error(`POST ${path}: empty body`);
  return response.body.data;
}

/** Runs `body` with a new site holding `count` empty rooms of 12 × 8 cells; deletes the site after. */
export async function withEmptyRooms(
  ctx: Pick<ViewsCheckContext, 'apiAs' | 'seed'>,
  count: number,
  body: (rooms: readonly FacilityRoom[]) => Promise<void>,
): Promise<void> {
  const { site, rooms } = await asOperator(ctx, async (api) => {
    const s = await created<FacilitySite>(api, '/facility/sites', {
      name: uniqueName(ctx.seed, 'site'),
    });
    const list: FacilityRoom[] = [];
    for (let i = 1; i <= count; i += 1) {
      list.push(
        await created<FacilityRoom>(api, '/facility/rooms', {
          site_id: s.id,
          name: `Room ${String(i)}`,
          grid_cols: 12,
          grid_rows: 8,
        }),
      );
    }
    return { site: s, rooms: list };
  });
  try {
    await body(rooms);
  } finally {
    await asOperator(ctx, (api) => deleteSite(api, site.id));
  }
}

/** The room as the API answers it now. */
export function roomNow(
  ctx: Pick<ViewsCheckContext, 'apiAs'>,
  roomId: string,
): Promise<FacilityRoom> {
  return asOperator(ctx, (api) => api.data<FacilityRoom>(`/facility/rooms/${roomId}`));
}

/** Opens a room and its edit session; returns the floor plan editor. */
export async function openRoomEditor(page: Page, roomId: string): Promise<Locator> {
  await page.goto(`/network/facility/rooms/${roomId}`);
  await expectShell(page);
  await page.getByTestId('facility-edit').click();
  const editor = page.getByTestId('floor-editor');
  await expect(editor).toBeVisible({ timeout: WAIT });
  return editor;
}

/** The page point in the middle of cell (x, y) of the floor plan editor. */
export async function cellPoint(
  editor: Locator,
  x: number,
  y: number,
): Promise<{ x: number; y: number }> {
  const box = await editor.locator('svg.floor-editor__svg').boundingBox();
  if (box === null) throw new Error('the floor plan editor is not drawn');
  const cell = Number(await editor.getAttribute('data-cell'));
  const pad = Number(await editor.getAttribute('data-pad'));
  return { x: box.x + pad + (x + 0.5) * cell, y: box.y + pad + (y + 0.5) * cell };
}

/** Drags with the mouse from the middle of one cell to the middle of another. */
export async function dragCells(
  page: Page,
  editor: Locator,
  from: readonly [number, number],
  to: readonly [number, number],
): Promise<void> {
  const a = await cellPoint(editor, from[0], from[1]);
  const b = await cellPoint(editor, to[0], to[1]);
  await page.mouse.move(a.x, a.y);
  await page.mouse.down();
  await page.mouse.move((a.x + b.x) / 2, (a.y + b.y) / 2, { steps: 4 });
  await page.mouse.move(b.x, b.y, { steps: 4 });
  await page.mouse.up();
}

/** A rack of the editor's draft by its key (the rack id for a saved rack). */
export function editorRack(page: Page, key: string): Locator {
  return page.locator(`[data-testid="editor-rack"][data-key="${key}"]`);
}

/** Clicks a rack in the editor (select tool) and gives the plan the keyboard. */
export async function selectInEditor(page: Page, editor: Locator, key: string): Promise<void> {
  await editorRack(page, key).click();
  await editor.focus();
  await expect(editorRack(page, key)).toHaveAttribute('data-selected', 'true');
}

/**
 * Saves the edit session: exactly one `POST /facility/rooms/{id}/batch`, answered 200; returns the
 * answer the page received.
 */
export async function saveOnce(page: Page, roomId: string): Promise<FacilityRoomBatchResult> {
  const path = `${API}/facility/rooms/${roomId}/batch`;
  const isBatch = (request: Request): boolean =>
    request.method() === 'POST' && new URL(request.url()).pathname === path;
  let posts = 0;
  const count = (request: Request): void => {
    if (isBatch(request)) posts += 1;
  };
  page.on('request', count);
  let answer: FacilityRoomBatchResult;
  try {
    const response = page.waitForResponse((r) => isBatch(r.request()), { timeout: WAIT });
    await page.getByTestId('facility-save').click();
    const saved = await response;
    expect(saved.status(), 'the batch is accepted').toBe(200);
    await expect(page.getByTestId('facility-saved')).toBeVisible({ timeout: WAIT });
    await expect(page.getByTestId('facility-changes')).toContainText('No unsaved changes');
    answer = ((await saved.json()) as { data: FacilityRoomBatchResult }).data;
  } finally {
    page.off('request', count);
  }
  expect(posts, 'one save = one batch call').toBe(1);
  return answer;
}

/**
 * Moves a rack of a room through the API as another operator would (one batch, the rack's version
 * read now).
 */
export async function moveRackElsewhere(
  ctx: Pick<ViewsCheckContext, 'apiAs'>,
  roomId: string,
  rackId: string,
  place: { readonly x?: number; readonly y?: number },
): Promise<void> {
  await asOperator(ctx, async (api) => {
    const room = await api.data<FacilityRoom>(`/facility/rooms/${roomId}`);
    const rack = room.racks.find((r) => r.id === rackId);
    if (rack === undefined) throw new Error(`rack ${rackId} is not in room ${roomId}`);
    await api.request('POST', `/facility/rooms/${roomId}/batch`, {
      body: {
        ops: [{ op: 'update', target: 'rack', id: rack.id, version: rack.version, ...place }],
      },
    });
  });
}

function racksOf(room: Pick<FacilityRoom, 'racks'>): string[] {
  return room.racks
    .map((r) => `${r.id}@${String(r.x)},${String(r.y)},${String(r.w)},${String(r.h)}/${r.facing}`)
    .sort();
}

function structuresOf(room: Pick<FacilityRoom, 'structures'>): string[] {
  return room.structures
    .map((s) => `${s.kind}@${String(s.x)},${String(s.y)},${String(s.w)},${String(s.h)}`)
    .sort();
}

/** The room's floor plan (view mode) draws exactly the racks and structures of `room`. */
export async function expectPlanEqualsRoom(page: Page, room: FacilityRoom): Promise<void> {
  await expect(page.locator('[data-testid="floor-rack"]')).toHaveCount(room.racks.length, {
    timeout: WAIT,
  });
  const racks = await page
    .locator('[data-testid="floor-rack"]')
    .evaluateAll((nodes) =>
      nodes.map(
        (n) =>
          `${n.getAttribute('data-id') ?? ''}@${n.getAttribute('data-place') ?? ''}/${n.getAttribute('data-facing') ?? ''}`,
      ),
    );
  expect(racks.sort(), 'racks drawn = the room answer').toEqual(racksOf(room));
  const structures = await page
    .locator('[data-testid="floor-structure"]')
    .evaluateAll((nodes) =>
      nodes.map(
        (n) => `${n.getAttribute('data-kind') ?? ''}@${n.getAttribute('data-place') ?? ''}`,
      ),
    );
  expect(structures.sort(), 'structures drawn = the room answer').toEqual(structuresOf(room));
}

/** A layout without ids (what a CSV round trip keeps): racks and structures by name and place. */
export function layoutOf(room: FacilityRoom): { racks: string[]; structures: string[] } {
  return {
    racks: room.racks
      .map(
        (r) =>
          `${String(r.name)}@${String(r.x)},${String(r.y)},${String(r.w)},${String(r.h)}/${r.facing}/${String(r.u_height)}`,
      )
      .sort(),
    structures: room.structures
      .map(
        (s) =>
          `${s.kind}@${String(s.x)},${String(s.y)},${String(s.w)},${String(s.h)}/${String(s.label ?? '')}`,
      )
      .sort(),
  };
}

/** Records every browser dialog (dismissed at once): the editors ask in the screen, never the browser. */
export function watchBrowserDialogs(page: Page): string[] {
  const seen: string[] = [];
  page.on('dialog', (dialog) => {
    seen.push(dialog.type());
    void dialog.dismiss();
  });
  return seen;
}

/**
 * Applies the room template of `rackRows` × `racksPerRow` with hot and cold aisles to the open edit
 * session and returns the number of racks drawn.
 */
export async function applyTemplate(
  page: Page,
  rackRows: number,
  racksPerRow: number,
): Promise<number> {
  await page.getByTestId('facility-template-open').click();
  const dialog = page.getByTestId('facility-template');
  await expect(dialog).toBeVisible();
  await dialog.getByTestId('facility-template-rackRows').fill(String(rackRows));
  await dialog.getByTestId('facility-template-racksPerRow').fill(String(racksPerRow));
  await dialog.getByTestId('facility-template-aisle').selectOption('hotCold');
  await expect(dialog.getByTestId('facility-template-summary')).toContainText(
    `${String(rackRows * racksPerRow)} racks`,
  );
  await dialog.getByTestId('facility-template-apply').click();
  await expect(dialog).toBeHidden();
  const racks = page.locator('[data-testid="editor-rack"]');
  await expect(racks).toHaveCount(rackRows * racksPerRow);
  return racks.count();
}

// ---------------------------------------------------------------------------------------------
// Checks
// ---------------------------------------------------------------------------------------------

/** 2.14-9: a 4 × 10 room template saved with one batch call; the plan = the answer = the API. */
const facilityEditorTemplateEqualsApi: ViewsCheck = async (ctx) => {
  const { page } = ctx;
  await withEmptyRooms(ctx, 1, async ([room]) => {
    if (room === undefined) throw new Error('no room');
    await openRoomEditor(page, room.id);
    expect(await applyTemplate(page, 4, 10)).toBe(40);
    const answer = await saveOnce(page, room.id);
    expect(answer.dry_run).toBe(false);
    expect(answer.room?.racks).toHaveLength(40);
    await page.getByTestId('facility-edit-done').click();
    const now = await roomNow(ctx, room.id);
    expect(racksOf(now), 'the API = the save answer').toEqual(racksOf(answer.room ?? now));
    expect(new Set(now.racks.map((r) => String(r.name))).size, 'rack names are unique').toBe(40);
    await expectPlanEqualsRoom(page, now);
  });
};

/** A row of the conflict comparison by the object's key. */
export function conflictRow(page: Page, key: string): Locator {
  return page.locator(`[data-testid="facility-conflict-row"][data-key="${key}"]`);
}

/**
 * 2.14-10: leaving with unsaved changes asks in the screen (no browser dialog) and staying keeps
 * them; when someone else moved the same rack meanwhile the save is refused, the comparison marks
 * the rack as changed on both sides and "reapply mine" saves on top: the API holds both moves.
 */
const facilityEditorLeaveAndConflict: ViewsCheck = async (ctx) => {
  const { page } = ctx;
  await withFacility(ctx, async (fixture) => {
    const dialogs = watchBrowserDialogs(page);
    const editor = await openRoomEditor(page, fixture.room.id);
    await selectInEditor(page, editor, fixture.rack.id);
    await page.keyboard.press('ArrowRight');
    await expect(editorRack(page, fixture.rack.id)).toHaveAttribute('data-place', '2,1,1,2');
    await page.getByTestId('side-menu-network-facility').click();
    const leave = page.getByTestId('facility-leave');
    await expect(leave).toBeVisible();
    await leave.getByTestId('facility-leave-stay').click();
    await expect(leave).toBeHidden();
    expect(new URL(page.url()).pathname).toBe(`/network/facility/rooms/${fixture.room.id}`);
    await expect(editorRack(page, fixture.rack.id)).toHaveAttribute('data-place', '2,1,1,2');

    // Someone else moves the same rack three rows down meanwhile.
    await moveRackElsewhere(ctx, fixture.room.id, fixture.rack.id, { y: 4 });
    await page.getByTestId('facility-save').click();
    await expect(page.getByTestId('facility-conflict')).toContainText('Nothing was overwritten', {
      timeout: WAIT,
    });
    const conflict = page.getByTestId('facility-conflict-dialog');
    await expect(conflict).toBeVisible();
    await expect(conflictRow(page, fixture.rack.id)).toHaveAttribute('data-clash', 'true');
    await conflict.getByTestId('facility-conflict-reapply').click();
    await expect(page.getByTestId('facility-conflict-reapplied')).toBeVisible();
    await expect(editorRack(page, fixture.rack.id)).toHaveAttribute('data-place', '2,4,1,2');
    await saveOnce(page, fixture.room.id);
    const now = await roomNow(ctx, fixture.room.id);
    const rack = now.racks.find((r) => r.id === fixture.rack.id);
    expect([rack?.x, rack?.y], 'my move and theirs').toEqual([2, 4]);
    expect(dialogs, 'no browser dialog').toEqual([]);
  });
};

export const FACILITY_V2_CHECKS: Readonly<Record<string, ViewsCheck>> = {
  facilityEditorTemplateEqualsApi,
  facilityEditorLeaveAndConflict,
};
