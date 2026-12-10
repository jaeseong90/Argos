// SPDX-License-Identifier: Apache-2.0
//
// The facility edit sessions on the real stack (ADR-0011 C-328, docs/26 4). The checklist items
// 2.14-9 and 2.14-10 run from required/facility.yaml (required/facilityV2Checks.ts); these tests
// cover the flows end to end:
// - T-E2E-facility-v2-1: a 4 × 10 room template with hot and cold aisles is saved with exactly one
//   batch call; after saving, the plan = the save's answer = GET /facility/rooms/{id}.
// - T-E2E-facility-v2-2: two operators edit the same room in two browser sessions and both move
//   the same rack; the later save is refused, the comparison marks that rack as changed on both
//   sides and the other rack as changed by the other session, "reapply mine" saves on top and the
//   API holds both sessions' changes. No browser dialog appears.
// - T-E2E-facility-v2-3: an aisle drawn by dragging over 10 cells (undone and redone with the
//   keyboard) is one create in one batch; the API and the plan have it where it was drawn.
// - T-E2E-facility-v2-4: a room's layout exported as CSV and imported (as a file) into an empty room
//   of the same size is checked row by row, loaded into the draft and saved once; the second room's
//   layout = the first's.
// Every test prints `[c328-editor-actions] template=<n> conflict=<n> aisle=<n> csv=<n>` (what has
// run so far: racks of the template, rows of the comparison, cells of the aisle, CSV rows; "n/a"
// for a flow not run yet) on the console and as a test annotation.
// Run: pnpm -C ui e2e:stack --grep "T-E2E-facility-v2"
import { readFileSync } from 'node:fs';

import type { TestInfo } from '@playwright/test';

import type { FacilityRoom } from '../../src/api/facility';
import { expect, storageStateOf, test } from '../fixtures/stack';
import {
  applyTemplate,
  conflictRow,
  dragCells,
  editorRack,
  expectPlanEqualsRoom,
  layoutOf,
  openRoomEditor,
  roomNow,
  saveOnce,
  selectInEditor,
  watchBrowserDialogs,
  withEmptyRooms,
} from '../required/facilityV2Checks';
import { asOperator, withFacility } from '../required/viewsChecks';

const REQ = { type: 'req', description: 'C-328' };
const WAIT = 60_000;
const VIEWPORT = { width: 1366, height: 768 };

/** What each flow measured (one worker runs the file in order: docs/18 §13). */
const actions: Record<'template' | 'conflict' | 'aisle' | 'csv', number | null> = {
  template: null,
  conflict: null,
  aisle: null,
  csv: null,
};

function report(testInfo: TestInfo): void {
  const value = (n: number | null): string => (n === null ? 'n/a' : String(n));
  const line = `[c328-editor-actions] template=${value(actions.template)} conflict=${value(actions.conflict)} aisle=${value(actions.aisle)} csv=${value(actions.csv)}`;
  console.log(line);
  testInfo.annotations.push({ type: 'c328-editor-actions', description: line });
}

test.describe('facility edit sessions (ADR-0011 C-328)', () => {
  test.use({ role: 'operator' });

  test(
    'T-E2E-facility-v2-1 a 4 × 10 room template is saved with one batch call; the plan = the answer = the API',
    { annotation: [REQ] },
    async ({ page, seed, apiAs }, testInfo) => {
      await withEmptyRooms({ apiAs, seed }, 1, async ([room]) => {
        if (room === undefined) throw new Error('no room');
        await openRoomEditor(page, room.id);
        const racks = await applyTemplate(page, 4, 10);
        expect(racks).toBe(40);
        // Hot and cold aisles alternate between the rows: the template drew aisles too.
        expect(
          await page.locator('[data-testid="editor-structure"][data-kind="aisle"]').count(),
        ).toBeGreaterThan(0);
        const answer = await saveOnce(page, room.id);
        expect(answer.counts.created).toBe(answer.created.length);
        await page.getByTestId('facility-edit-done').click();
        const now = await roomNow({ apiAs }, room.id);
        expect(now.racks).toHaveLength(40);
        expect(now.racks.map((r) => r.id).sort()).toEqual(
          (answer.room?.racks ?? []).map((r) => r.id).sort(),
        );
        expect(now.grid_cols).toBe(answer.room?.grid_cols);
        expect(now.grid_rows).toBe(answer.room?.grid_rows);
        await expectPlanEqualsRoom(page, now);
        actions.template = now.racks.length;
      });
      report(testInfo);
    },
  );

  test(
    'T-E2E-facility-v2-2 two sessions edit one room: the later save shows the comparison, reapplying keeps both changes',
    { annotation: [REQ] },
    async ({ page, seed, apiAs, browser, session }, testInfo) => {
      await withFacility({ apiAs, seed }, async (fixture) => {
        const dialogs = watchBrowserDialogs(page);
        const other = await apiAs('operator');
        const context = await browser.newContext({
          baseURL: session.stack_url,
          storageState: storageStateOf(other),
          viewport: VIEWPORT,
        });
        try {
          const second = await context.newPage();
          const otherDialogs = watchBrowserDialogs(second);

          // Session A moves R01 one cell right. Session B moves R01 three rows down and "R01 B"
          // two cells right, and saves first.
          const editor = await openRoomEditor(page, fixture.room.id);
          await selectInEditor(page, editor, fixture.rack.id);
          await page.keyboard.press('ArrowRight');
          await expect(editorRack(page, fixture.rack.id)).toHaveAttribute('data-place', '2,1,1,2');
          const otherEditor = await openRoomEditor(second, fixture.room.id);
          await selectInEditor(second, otherEditor, fixture.rack.id);
          for (let i = 0; i < 3; i += 1) await second.keyboard.press('ArrowDown');
          await selectInEditor(second, otherEditor, fixture.emptyRack.id);
          for (let i = 0; i < 2; i += 1) await second.keyboard.press('ArrowRight');
          await expect(editorRack(second, fixture.rack.id)).toHaveAttribute(
            'data-place',
            '1,4,1,2',
          );
          await expect(editorRack(second, fixture.emptyRack.id)).toHaveAttribute(
            'data-place',
            '5,1,1,2',
          );
          await saveOnce(second, fixture.room.id);

          // Session A's save is refused (R01's version is stale): nothing is overwritten.
          await page.getByTestId('facility-save').click();
          await expect(page.getByTestId('facility-conflict')).toContainText(
            'Nothing was overwritten',
            { timeout: WAIT },
          );
          const conflict = page.getByTestId('facility-conflict-dialog');
          await expect(conflictRow(page, fixture.rack.id)).toHaveAttribute('data-clash', 'true');
          await expect(conflictRow(page, fixture.emptyRack.id)).toHaveAttribute(
            'data-clash',
            'false',
          );
          await expect(conflictRow(page, fixture.emptyRack.id)).toContainText('Changed');
          const shown = await conflict.getByTestId('facility-conflict-row').count();
          expect(shown).toBe(2);
          await conflict.getByTestId('facility-conflict-reapply').click();
          await expect(page.getByTestId('facility-conflict-reapplied')).toBeVisible();
          // Mine on top of theirs, field by field: R01 right (mine) and down (theirs).
          await expect(editorRack(page, fixture.rack.id)).toHaveAttribute('data-place', '2,4,1,2');
          await expect(editorRack(page, fixture.emptyRack.id)).toHaveAttribute(
            'data-place',
            '5,1,1,2',
          );
          await saveOnce(page, fixture.room.id);

          const now = await roomNow({ apiAs }, fixture.room.id);
          const r01 = now.racks.find((r) => r.id === fixture.rack.id);
          const r01b = now.racks.find((r) => r.id === fixture.emptyRack.id);
          expect([r01?.x, r01?.y], 'R01: session A right, session B down').toEqual([2, 4]);
          expect([r01b?.x, r01b?.y], 'R01 B: session B').toEqual([5, 1]);
          expect([...dialogs, ...otherDialogs], 'no browser dialog').toEqual([]);
          actions.conflict = shown;
        } finally {
          await context.close();
          await other.logout().catch(() => undefined);
        }
      });
      report(testInfo);
    },
  );

  test(
    'T-E2E-facility-v2-3 an aisle dragged over 10 cells is one create in one batch, where it was drawn',
    { annotation: [REQ] },
    async ({ page, seed, apiAs }, testInfo) => {
      await withEmptyRooms({ apiAs, seed }, 1, async ([room]) => {
        if (room === undefined) throw new Error('no room');
        const editor = await openRoomEditor(page, room.id);
        await page.getByTestId('facility-tool-aisle').click();
        await dragCells(page, editor, [1, 5], [10, 5]);
        const aisle = page.locator('[data-testid="editor-structure"][data-kind="aisle"]');
        await expect(aisle).toHaveCount(1);
        await expect(aisle).toHaveAttribute('data-place', '1,5,10,1');
        // Undo and redo from the keyboard.
        await editor.focus();
        await page.keyboard.press('Control+z');
        await expect(aisle).toHaveCount(0);
        await page.keyboard.press('Control+y');
        await expect(aisle).toHaveCount(1);
        const answer = await saveOnce(page, room.id);
        expect(answer.counts).toEqual({ created: 1, updated: 0, deleted: 0 });
        await page.getByTestId('facility-edit-done').click();
        const now = await roomNow({ apiAs }, room.id);
        expect(now.structures.map((s) => [s.kind, s.x, s.y, s.w, s.h])).toEqual([
          ['aisle', 1, 5, 10, 1],
        ]);
        await expectPlanEqualsRoom(page, now);
        const drawn = now.structures[0];
        actions.aisle = drawn === undefined ? 0 : drawn.w * drawn.h;
      });
      report(testInfo);
    },
  );

  test(
    'T-E2E-facility-v2-4 a layout exported as CSV and imported into an empty room is checked, loaded and saved once; the layouts are equal',
    { annotation: [REQ] },
    async ({ page, seed, apiAs }, testInfo) => {
      await withFacility({ apiAs, seed }, async (fixture) => {
        // An aisle besides the two racks, and an empty room of the same size in the same site.
        const target = await asOperator({ apiAs }, async (api) => {
          await api.request('POST', '/facility/structures', {
            body: {
              room_id: fixture.room.id,
              kind: 'aisle',
              label: 'Cold',
              x: 0,
              y: 4,
              w: 12,
              h: 1,
            },
          });
          const response = await api.request<{ data: FacilityRoom }>('POST', '/facility/rooms', {
            body: { site_id: fixture.site.id, name: 'Room 2', grid_cols: 12, grid_rows: 8 },
          });
          if (response.body === null) throw new Error('no room');
          return response.body.data;
        });
        const source = await roomNow({ apiAs }, fixture.room.id);

        await openRoomEditor(page, fixture.room.id);
        await page.getByTestId('facility-layout-csv-open').click();
        const dialog = page.getByTestId('facility-layout-csv');
        const download = page.waitForEvent('download');
        await dialog.getByTestId('facility-layout-csv-export').click();
        const file = await (await download).path();
        const text = readFileSync(file, 'utf8');
        const lines = text
          .replace(/^\uFEFF/, '')
          .split(/\r?\n/)
          .filter((l) => l.trim() !== '');
        expect(lines[0]).toBe('type,name,x,y,w,h,facing,u_height,kind,label');
        const rows = lines.length - 1;
        expect(rows).toBe(source.racks.length + source.structures.length);
        await dialog.getByTestId('facility-layout-csv-cancel').click();
        await page.getByTestId('facility-edit-done').click();

        await openRoomEditor(page, target.id);
        await page.getByTestId('facility-layout-csv-open').click();
        await dialog.getByTestId('facility-layout-csv-file').setInputFiles(file);
        await dialog.getByTestId('facility-layout-csv-check').click();
        const checked = dialog.getByTestId('facility-layout-csv-row');
        await expect(checked).toHaveCount(rows);
        await expect(
          dialog.locator('[data-testid="facility-layout-csv-row"][data-action="create"]'),
        ).toHaveCount(rows);
        await dialog.getByTestId('facility-layout-csv-load').click();
        await expect(page.getByTestId('facility-layout-csv-loaded')).toBeVisible();
        await saveOnce(page, target.id);
        await page.getByTestId('facility-edit-done').click();

        const copy = await roomNow({ apiAs }, target.id);
        expect(layoutOf(copy)).toEqual(layoutOf(source));
        await expectPlanEqualsRoom(page, copy);
        actions.csv = rows;
      });
      report(testInfo);
    },
  );
});
