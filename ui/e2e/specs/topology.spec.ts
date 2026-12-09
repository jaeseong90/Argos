// SPDX-License-Identifier: Apache-2.0
//
// The network topology on the real stack (ADR-0011 C-322, docs/25 §2, §5). The checklist items of
// docs/05 §2.13 run from required/topology.yaml (T-E2E-topology-40 .. 46, specs/required.spec.ts);
// these tests cover what the checklist does not:
// - T-E2E-topo-1: an operator makes a saved map through the form (two devices found by name, no
//   neighbours), lands on it, sees exactly what the API answers for it, and deletes it after
//   being asked.
// - T-E2E-topo-2 (SEC-133, UI part): a viewer has no edit, no new map and no map settings, on the
//   map of all devices and on a saved map.
// - T-E2E-topo-3 (SEC-131, UI part): the strings of the XSS device and of its LLDP neighbours are
//   text only on the map, in the side panel and in the search.
// - T-E2E-topo-4: axe-core on the map with the side panel open, light and dark (no critical
//   violation, contrast).
import type { NetworkTopology, TopologyMapDetail } from '../../src/api/topology';
import { expectNoCriticalA11y } from '../fixtures/a11y';
import { expect, test } from '../fixtures/stack';
import { expectShell } from '../fixtures/ui';
import { expectNoInjection, trackAnswers } from '../required/ndmChecks';
import {
  asOperator,
  expectDrawingEqualsAnswer,
  openTopology,
  usePreferences,
  uniqueName,
  withSavedMap,
} from '../required/viewsChecks';
import { manifestDevice } from '../stack/manifest';

const REQ = { type: 'req', description: 'C-322' };
const SEC133 = { type: 'req', description: 'SEC-133' };
const SEC131 = { type: 'req', description: 'SEC-131' };
const WAIT = 60_000;

test.describe('network topology (ADR-0011 C-322)', () => {
  test.describe('as an operator', () => {
    test.use({ role: 'operator' });

    test(
      'T-E2E-topo-1 a saved map made through the form shows exactly its scope = the API, and is deleted after asking',
      { annotation: [REQ] },
      async ({ page, seed, apiAs }) => {
        const router = manifestDevice(seed, 'router');
        const firewall = manifestDevice(seed, 'firewall');
        const name = uniqueName(seed, 'map');
        let mapId: string | null = null;
        try {
          await openTopology(page);
          await page.getByTestId('topo-map-new').click();
          const form = page.getByTestId('topo-map-form');
          await form.getByTestId('topo-map-name').fill(name);
          for (const device of [router, firewall]) {
            await form.getByTestId('topo-map-device-search').fill(device.name);
            await form
              .locator(`[data-testid="topo-map-device-choice"][data-id="${device.entity_id}"]`)
              .click();
          }
          await form.getByTestId('topo-map-unmanaged').uncheck();
          const post = page.waitForResponse(
            (r) =>
              r.request().method() === 'POST' &&
              new URL(r.url()).pathname === '/api/v1/network/topology/maps',
            { timeout: WAIT },
          );
          const answers = trackAnswers<NetworkTopology>(page, '/api/v1/network/topology', (q) =>
            q.has('map'),
          );
          await form.getByTestId('topo-map-save').click();
          const createdMap = ((await (await post).json()) as { data: TopologyMapDetail }).data;
          mapId = createdMap.id;
          await expect.poll(() => new URL(page.url()).pathname).toBe(`/network/topology/${mapId}`);
          await answers.first;
          const answer = await expectDrawingEqualsAnswer(page, answers);
          expect(answer.nodes.map((n) => n.id).sort()).toEqual(
            [router.entity_id, firewall.entity_id].sort(),
          );
          const stored = await asOperator({ apiAs }, (api) =>
            api.data<TopologyMapDetail>(`/network/topology/maps/${createdMap.id}`),
          );
          expect(String(stored.name)).toBe(name);
          expect(stored.scope.devices.slice().sort()).toEqual(
            [router.entity_id, firewall.entity_id].sort(),
          );
          expect(stored.scope.include_unmanaged).toBe(false);
          await expect(page.getByTestId('topo-map-select')).toContainText(name);

          await page.getByTestId('topo-map-settings').click();
          const settings = page.getByTestId('topo-map-form');
          await expect(settings.getByTestId('topo-map-name')).toHaveValue(name);
          await settings.getByTestId('topo-map-delete').click();
          await expect(settings.getByTestId('topo-map-delete-warning')).toBeVisible();
          await settings.getByTestId('topo-map-delete-confirm').click();
          await expect.poll(() => new URL(page.url()).pathname).toBe('/network/topology');
          const left = await asOperator({ apiAs }, (api) =>
            api.request('GET', `/network/topology/maps/${createdMap.id}`, { expect: [404] }),
          );
          expect(left.status).toBe(404);
          mapId = null;
        } finally {
          if (mapId !== null) {
            const id = mapId;
            await asOperator({ apiAs }, async (api) => {
              const map = await api.data<TopologyMapDetail>(`/network/topology/maps/${id}`);
              await api.request('DELETE', `/network/topology/maps/${id}`, {
                query: { version: String(map.version) },
              });
            });
          }
        }
      },
    );
  });

  test(
    'T-E2E-topo-2 SEC-133 a viewer has no edit, no new map and no map settings on any map',
    { annotation: [REQ, SEC133] },
    async ({ page, seed, apiAs }) => {
      await openTopology(page);
      await expect(page.getByTestId('topo-canvas')).toBeVisible();
      await expect(page.getByTestId('topo-edit')).toHaveCount(0);
      await expect(page.getByTestId('topo-map-new')).toHaveCount(0);
      await expect(page.getByTestId('topo-map-settings')).toHaveCount(0);
      await withSavedMap({ apiAs, seed }, async (map) => {
        await page.goto(`/network/topology/${map.id}`);
        await expectShell(page);
        await expect(page.getByTestId('topo-map-select')).toContainText(String(map.name));
        await expect(page.getByTestId('topo-edit')).toHaveCount(0);
        await expect(page.getByTestId('topo-map-settings')).toHaveCount(0);
        // The server agrees (docs/25 SEC-133): a viewer's write is refused.
        const viewer = await apiAs('viewer');
        try {
          const refused = await viewer.request('DELETE', `/network/topology/maps/${map.id}`, {
            query: { version: String(map.version) },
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
    'T-E2E-topo-3 SEC-131 the XSS device and its neighbours are text only on the map, in the panel and in the search',
    { annotation: [REQ, SEC131] },
    async ({ page, seed }) => {
      const xss = manifestDevice(seed, 'xss');
      const answers = await openTopology(page);
      const answer = await expectDrawingEqualsAnswer(page, answers);
      const node = answer.nodes.find((n) => n.id === xss.entity_id);
      expect(node, 'the XSS device is on the map').toBeDefined();
      const drawn = page.locator(`[data-testid="topo-node"][data-id="${xss.entity_id}"]`);
      await expectNoInjection(page, 'topology map');
      await drawn.focus();
      await page.keyboard.press('Enter');
      // The panel names it exactly as received: the payload is text.
      await expect(page.getByTestId('topo-panel-title')).toHaveText(String(node?.name ?? ''));
      await expectNoInjection(page, 'side panel of the XSS device');
      // Its neighbours (LLDP remote names of the recording) are on the map too.
      const neighbours = answer.links.filter(
        (l) => l.a.node === xss.entity_id || l.b.node === xss.entity_id,
      );
      for (const link of neighbours.slice(0, 3)) {
        const other = link.a.node === xss.entity_id ? link.b.node : link.a.node;
        await page.locator(`[data-testid="topo-node"][data-id="${other}"]`).focus();
        await page.keyboard.press('Enter');
        await expect(page.getByTestId('topo-panel')).toBeVisible();
        await expectNoInjection(page, `side panel of neighbour ${other}`);
      }
      await page.getByTestId('topo-search').fill(String(node?.name ?? '').slice(0, 6));
      await expectNoInjection(page, 'search');
    },
  );

  test(
    'T-E2E-topo-4 accessibility: the map with the side panel open has no critical axe violation, light and dark',
    { annotation: [REQ] },
    async ({ page, seed }, testInfo) => {
      const router = manifestDevice(seed, 'router');
      for (const theme of ['light', 'dark'] as const) {
        await usePreferences(page, { theme });
        await openTopology(page, `/network/topology?node=${router.entity_id}`);
        await expect(page.getByTestId('topo-panel')).toBeVisible({ timeout: WAIT });
        await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
        await expectNoCriticalA11y(page, testInfo, `topology-${theme}`);
      }
    },
  );
});
