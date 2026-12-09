// SPDX-License-Identifier: Apache-2.0
//
// Facilities on the real stack (ADR-0011 C-322, docs/25 §3, §4, §5). The checklist items of
// docs/05 §2.14 run from required/facility.yaml (T-E2E-facility-40 .. 47, specs/required.spec.ts);
// these tests cover what the checklist does not:
// - T-E2E-facility-1 (SEC-133, UI part): a viewer has no add, import, edit or settings on the
//   overview, a room and a rack, and the server refuses the viewer's write.
// - T-E2E-facility-2 (SEC-131, UI part): site, room, rack and item names, labels and notes that are
//   the XSS payloads render as text on the overview, the room, the rack and a rack widget.
// - T-E2E-facility-3: axe-core on the room with its rack beside it and on the rack, light and dark.
// - T-E2E-facility-4: an operator deletes a rack and then the site through their settings, each
//   only after being asked; the API no longer has them.
import type { FacilitySite } from '../../src/api/facility';
import { expectNoCriticalA11y } from '../fixtures/a11y';
import { expect, test } from '../fixtures/stack';
import { expectShell } from '../fixtures/ui';
import { expectNoInjection } from '../required/ndmChecks';
import {
  asOperator,
  usePreferences,
  withFacility,
  withViewsDashboard,
} from '../required/viewsChecks';

const REQ = { type: 'req', description: 'C-322' };
const SEC133 = { type: 'req', description: 'SEC-133' };
const SEC131 = { type: 'req', description: 'SEC-131' };
const WAIT = 60_000;

/** Payloads short enough for every name field (rack and structure names ≤ 32 characters). */
const SHORT = '<svg onload=__xss=1>ARGOS_SEED';
const LONG = '<img src=x onerror="window.__xss=1">ARGOS_SEED';

test.describe('facilities (ADR-0011 C-322)', () => {
  test(
    'T-E2E-facility-1 SEC-133 a viewer has no add, import, edit or settings anywhere; the server refuses the write',
    { annotation: [REQ, SEC133] },
    async ({ page, seed, apiAs }) => {
      await withFacility({ apiAs, seed }, async (fixture) => {
        await page.goto(`/network/facility?room=${fixture.room.id}`);
        await expectShell(page);
        await expect(page.getByTestId('facility-tree')).toBeVisible({ timeout: WAIT });
        for (const id of [
          'facility-add-site',
          'facility-import-open',
          'facility-add-room',
          'facility-site-settings',
        ]) {
          await expect(page.getByTestId(id), id).toHaveCount(0);
        }
        await page.goto(`/network/facility/rooms/${fixture.room.id}?rack=${fixture.rack.id}`);
        await expect(page.getByTestId('facility-room')).toBeVisible({ timeout: WAIT });
        for (const id of ['facility-edit', 'facility-room-settings', 'facility-add-rack']) {
          await expect(page.getByTestId(id), id).toHaveCount(0);
        }
        await page.goto(`/network/facility/racks/${fixture.rack.id}?item=${fixture.routerItem}`);
        await expect(page.getByTestId('facility-item')).toBeVisible({ timeout: WAIT });
        for (const id of [
          'facility-edit',
          'facility-rack-settings',
          'facility-add-item',
          'facility-item-settings',
        ]) {
          await expect(page.getByTestId(id), id).toHaveCount(0);
        }
        // Keyboard on a rack item does not move it for a viewer: the item stays where it was.
        const block = page
          .locator(`[data-testid="rack-item"][data-id="${fixture.routerItem}"]`)
          .first();
        await block.focus();
        await page.keyboard.press('Shift+ArrowUp');
        await expect(block).toHaveAttribute('data-u-start', '30');
        const viewer = await apiAs('viewer');
        try {
          const refused = await viewer.request('POST', '/facility/sites', {
            body: { name: 'viewer write' },
            expect: [403],
          });
          expect(refused.status).toBe(403);
        } finally {
          await viewer.logout().catch(() => undefined);
        }
      });
    },
  );

  test(
    'T-E2E-facility-2 SEC-131 site, room, rack and item names, labels and notes render as text on every view',
    { annotation: [REQ, SEC131] },
    async ({ page, seed, apiAs }) => {
      await withFacility(
        { apiAs, seed },
        async (fixture) => {
          await page.goto(`/network/facility?room=${fixture.room.id}`);
          await expectShell(page);
          await expect(page.getByTestId('facility-tree')).toContainText('ARGOS_SEED', {
            timeout: WAIT,
          });
          await expectNoInjection(page, 'facilities');
          await page.goto(`/network/facility/rooms/${fixture.room.id}?rack=${fixture.rack.id}`);
          await expect(page.getByTestId('facility-rack-side')).toBeVisible({ timeout: WAIT });
          await expect(page.getByTestId('facility-room-name')).toHaveText(SHORT);
          await expectNoInjection(page, 'room');
          await page.goto(`/network/facility/racks/${fixture.rack.id}?item=${fixture.labelItem}`);
          await expect(page.getByTestId('facility-item')).toContainText(SHORT, { timeout: WAIT });
          await expect(page.getByTestId('facility-rack-name')).toHaveText(SHORT);
          await expectNoInjection(page, 'rack');
          await withViewsDashboard({ apiAs, seed }, fixture, async (dashboardId) => {
            await page.goto(`/dashboards/${dashboardId}`);
            await expect(
              page.getByTestId('cdash-racks').getByTestId('rack-item').first(),
            ).toBeVisible({
              timeout: WAIT,
            });
            await expectNoInjection(page, 'rack widget');
          });
        },
        {
          site: `${LONG} ${seed.run_id.slice(-6)}-${Date.now().toString(36)}`,
          room: SHORT,
          rack: SHORT,
          label: SHORT,
          notes: LONG,
        },
      );
    },
  );

  test(
    'T-E2E-facility-3 accessibility: the room with its rack and the rack have no critical axe violation, light and dark',
    { annotation: [REQ] },
    async ({ page, seed, apiAs }, testInfo) => {
      await withFacility({ apiAs, seed }, async (fixture) => {
        for (const theme of ['light', 'dark'] as const) {
          await usePreferences(page, { theme });
          await page.goto(`/network/facility/rooms/${fixture.room.id}?rack=${fixture.rack.id}`);
          await expect(page.getByTestId('facility-rack-side')).toBeVisible({ timeout: WAIT });
          await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
          await expectNoCriticalA11y(page, testInfo, `facility-room-${theme}`);
          await page.goto(`/network/facility/racks/${fixture.rack.id}?item=${fixture.routerItem}`);
          await expect(page.getByTestId('facility-item')).toBeVisible({ timeout: WAIT });
          await expectNoCriticalA11y(page, testInfo, `facility-rack-${theme}`);
        }
      });
    },
  );

  test.describe('as an operator', () => {
    test.use({ role: 'operator' });

    test(
      'T-E2E-facility-4 a rack and then the site are deleted through their settings only after asking',
      { annotation: [REQ] },
      async ({ page, seed, apiAs }) => {
        await withFacility({ apiAs, seed }, async (fixture) => {
          await page.goto(`/network/facility/racks/${fixture.emptyRack.id}`);
          await expectShell(page);
          await page.getByTestId('facility-edit').click();
          await page.getByTestId('facility-rack-settings').click();
          const rackForm = page.getByTestId('facility-rack-form');
          await rackForm.getByTestId('facility-rack-form-delete').click();
          await expect(rackForm.getByTestId('facility-rack-form-delete-warning')).toContainText(
            String(fixture.emptyRack.name),
          );
          const gone = await asOperator({ apiAs }, (api) =>
            api.request('GET', `/facility/racks/${fixture.emptyRack.id}`),
          );
          expect(gone.status, 'asking deleted nothing').toBe(200);
          await rackForm.getByTestId('facility-rack-form-delete-confirm').click();
          await expect
            .poll(() => new URL(page.url()).pathname)
            .toBe(`/network/facility/rooms/${fixture.room.id}`);
          const after = await asOperator({ apiAs }, (api) =>
            api.request('GET', `/facility/racks/${fixture.emptyRack.id}`, { expect: [404] }),
          );
          expect(after.status).toBe(404);

          await page.goto('/network/facility');
          await page
            .locator(`[data-testid="facility-site"][data-id="${fixture.site.id}"]`)
            .getByTestId('facility-site-settings')
            .click();
          const siteForm = page.getByTestId('facility-site-form');
          await siteForm.getByTestId('facility-site-form-delete').click();
          await siteForm.getByTestId('facility-site-form-delete-confirm').click();
          await expect(
            page.locator(`[data-testid="facility-site"][data-id="${fixture.site.id}"]`),
          ).toHaveCount(0);
          const sites = await asOperator({ apiAs }, (api) =>
            api.data<FacilitySite[]>('/facility/sites'),
          );
          expect(sites.some((s) => s.id === fixture.site.id)).toBe(false);
        });
      },
    );
  });
});
