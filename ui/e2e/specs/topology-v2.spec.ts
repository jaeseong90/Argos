// SPDX-License-Identifier: Apache-2.0
//
// The topology map tools on the real stack (ADR-0011 C-327, docs/26 §3.3 and §3.4). The checklist
// items 2.13-8 and 2.13-9 run from required/topology.yaml (required/topologyV2Checks.ts); these
// tests cover the flows end to end:
// - T-E2E-topo-v2-1: the impact range of the router and of the firewall: the nodes and links the
//   map marks and the panel's list = the impact answer the page received, and = the API asked the
//   same question.
// - T-E2E-topo-v2-2: an operator draws a manual link between the router and the XSS device (picked
//   on the map, a description), the map draws it dash-dotted with its "manual" note as the
//   topology answer says, the panel lists it as GET /network/topology/manual-links does, and it is
//   deleted from the panel after asking (the next answer no longer has it).
// - T-E2E-topo-v2-3: an operator adds an area, a note and a sub-map node to a saved map, turns the
//   utilisation labels on and saves once; after a reload the drawing = the map's annotations in
//   GET /network/topology?map= and GET /network/topology/maps/{id}, the sub-map shows its map's
//   state and opens it; once that map is deleted the node says so.
// Run: pnpm -C ui e2e:stack --grep "T-E2E-topo-v2"
import type {
  NetworkTopology,
  TopologyMapDetail,
  TopologyMapRefWire,
} from '../../src/api/topology';
import { expect, test } from '../fixtures/stack';
import { expectShell } from '../fixtures/ui';
import { expectNoInjection, trackAnswers } from '../required/ndmChecks';
import {
  deleteManualLinksBetween,
  drawManualLink,
  expectImpactEqualsAnswer,
  manualLinksBetween,
  seededDevices,
  showImpact,
  topoBundle,
  watchBrowserDialogs,
} from '../required/topologyV2Checks';
import { asOperator, openTopology, uniqueName, withSavedMap } from '../required/viewsChecks';

const REQ = { type: 'req', description: 'C-327' };
const SEC136 = { type: 'req', description: 'SEC-136' };
const WAIT = 60_000;
const API = '/api/v1';

test.describe('topology map tools (ADR-0011 C-327)', () => {
  test(
    'T-E2E-topo-v2-1 the impact on the map and in the panel = the impact answer = the API',
    { annotation: [REQ] },
    async ({ page, seed, apiAs }) => {
      const { router, firewall } = seededDevices(seed);
      const graphs = await openTopology(page);
      const graph = graphs.latest();
      if (graph === undefined) throw new Error('no topology answer');
      for (const device of [router, firewall]) {
        const answers = await showImpact(page, device);
        const shown = await expectImpactEqualsAnswer(page, answers, graph);
        const asked = await asOperator({ apiAs }, (api) =>
          api.data<typeof shown>('/network/topology/impact', { device }),
        );
        expect(asked.device).toBe(device);
        expect(asked.affected.map((a) => a.id).sort()).toEqual(
          shown.affected.map((a) => a.id).sort(),
        );
        expect([...asked.links].sort()).toEqual([...shown.links].sort());
        expect(asked.hidden_affected).toBe(shown.hidden_affected);
        // Hiding it clears the map.
        await page.getByTestId('topo-impact-toggle').click();
        await expect(page.locator('[data-testid="topo-node"][data-impact]')).toHaveCount(0);
      }
    },
  );

  test.describe('as an operator', () => {
    test.use({ role: 'operator' });

    test(
      'T-E2E-topo-v2-2 a manual link drawn on the map = the topology and manual-link answers, and is deleted after asking',
      { annotation: [REQ, SEC136] },
      async ({ page, seed, apiAs }) => {
        const { router, xss } = seededDevices(seed);
        const description = `e2e manual ${seed.run_id.slice(-6)} <b>not bold</b>`;
        await deleteManualLinksBetween({ apiAs }, router, xss);
        try {
          const graphs = await openTopology(page);
          const link = await drawManualLink(page, router, xss, description);
          expect(String(link.description)).toBe(description);
          // The next topology answer has the pair as a manual link; the map draws it so.
          await expect
            .poll(
              () => {
                const latest = graphs.latest();
                const drawn = latest?.links.find((l) => l.id === link.link_id);
                return drawn === undefined
                  ? 'absent'
                  : `${drawn.observed}:${String(drawn.manual_links)}`;
              },
              { message: 'the topology answer has the manual link', timeout: WAIT },
            )
            .toBe('manual:1');
          const bundle = topoBundle(page, router, xss);
          await expect(bundle).toHaveAttribute('data-observed', 'manual');
          await expect(bundle.locator('.topo-link--manual')).toHaveAttribute(
            'stroke-dasharray',
            /\d/,
          );
          await expect(page.getByTestId('topo-legend-manual')).toBeVisible();
          // The panel lists it as the manual-links API does.
          await bundle.focus();
          await page.keyboard.press('Enter');
          await expect(page.getByTestId('topo-panel-manual')).toBeVisible();
          const item = page.locator(`[data-testid="topo-manual-link"][data-id="${link.id}"]`);
          await expect(item).toBeVisible({ timeout: WAIT });
          const listed = await asOperator({ apiAs }, (api) => manualLinksBetween(api, router, xss));
          expect(listed.map((l) => l.id)).toEqual([link.id]);
          await expect(item).toHaveAttribute('data-state', listed[0]?.status ?? '');
          await expect(item.getByTestId('topo-manual-link-description')).toHaveText(description);
          await expectNoInjection(page, 'manual link panel');
          // Deleted from the panel after asking.
          await item.getByTestId('topo-manual-edit').click();
          const dialog = page.getByTestId('topo-manual-dialog');
          await dialog.getByTestId('topo-manual-delete').click();
          await expect(dialog.getByTestId('topo-manual-confirm')).toBeVisible();
          const del = page.waitForResponse(
            (r) =>
              r.request().method() === 'DELETE' &&
              new URL(r.url()).pathname === `${API}/network/topology/manual-links/${link.id}`,
            { timeout: WAIT },
          );
          await dialog.getByTestId('topo-manual-delete-confirm').click();
          const deleted = await del;
          expect(deleted.status()).toBe(204);
          expect(new URL(deleted.url()).searchParams.get('version')).toBe(String(link.version));
          await expect
            .poll(() => graphs.latest()?.links.some((l) => l.id === link.link_id) ?? true, {
              message: 'the next topology answer no longer has the link',
              timeout: WAIT,
            })
            .toBe(false);
          await expect(bundle).toHaveCount(0);
        } finally {
          await deleteManualLinksBetween({ apiAs }, router, xss);
        }
      },
    );

    test(
      'T-E2E-topo-v2-3 areas, notes and a sub-map saved once and reloaded = the map API; the sub-map shows and opens its map',
      { annotation: [REQ, SEC136] },
      async ({ page, seed, apiAs }) => {
        const dialogs = watchBrowserDialogs(page);
        const target = await asOperator({ apiAs }, async (api) => {
          const response = await api.request<{ data: TopologyMapDetail }>(
            'POST',
            '/network/topology/maps',
            {
              body: {
                name: uniqueName(seed, 'sub-map target'),
                scope: { devices: [seededDevices(seed).firewall], include_unmanaged: false },
                layout_mode: 'auto',
                layout: {},
              },
            },
          );
          if (response.body === null) throw new Error('POST map: empty body');
          return response.body.data;
        });
        // An object, so that the assignment inside the callback is seen by the finally block.
        const cleanup = { targetGone: false };
        try {
          await withSavedMap({ apiAs, seed }, async (map) => {
            const areaName = `Core <i>room</i> ${seed.run_id.slice(-4)}`;
            const noteText = 'Carrier A\nCircuit <script>42</script>';
            const graphs = trackAnswers<NetworkTopology>(
              page,
              `${API}/network/topology`,
              (q) => q.get('map') === map.id,
            );
            await openTopology(page, `/network/topology/${map.id}`);
            await page.getByTestId('topo-edit').click();
            await page.getByTestId('topo-add-area').click();
            await page.getByTestId('topo-area-name-input').fill(areaName);
            await page.locator('[data-testid="topo-area-color"][value="orange"]').check();
            await page.getByTestId('topo-add-note').click();
            await page.getByTestId('topo-note-text-input').fill(noteText);
            await page.getByTestId('topo-add-submap').click();
            const panel = page.getByTestId('topo-editor-panel');
            await panel.getByTestId('topo-submap-map').click();
            await page
              .getByTestId(`topo-submap-option-${target.id}`)
              .filter({ visible: true })
              .click();
            await page.getByTestId('topo-util-labels').check();
            const put = page.waitForResponse(
              (r) =>
                r.request().method() === 'PUT' &&
                new URL(r.url()).pathname === `${API}/network/topology/maps/${map.id}`,
              { timeout: WAIT },
            );
            await page.getByTestId('topo-edit-save').click();
            const saved = await put;
            expect(saved.status()).toBe(200);
            await expect(page.getByTestId('topo-edit-saved')).toBeVisible();
            // Reload: the drawing = the map's annotations in both answers.
            await page.reload();
            await expectShell(page);
            await graphs.first;
            const stored = await asOperator({ apiAs }, (api) =>
              api.data<TopologyMapDetail>(`/network/topology/maps/${map.id}`),
            );
            expect(stored.annotations.areas.map((a) => [String(a.name), a.color])).toEqual([
              [areaName, 'orange'],
            ]);
            expect(stored.annotations.notes.map((n) => String(n.text))).toEqual([noteText]);
            expect(stored.annotations.submaps.map((s) => s.map_id)).toEqual([target.id]);
            expect(stored.annotations.utilization_labels).toBe(true);
            await expect
              .poll(
                () => {
                  const latest = graphs.latest()?.map ?? null;
                  return latest === null ? 'no map' : JSON.stringify(latest.annotations);
                },
                { message: 'the graph answer carries the saved annotations', timeout: WAIT },
              )
              .toBe(JSON.stringify(stored.annotations));
            const area = page.getByTestId('topo-area');
            await expect(area).toHaveCount(1);
            await expect(area).toHaveAttribute('data-color', 'orange');
            await expect(area.getByTestId('topo-area-name')).toHaveText(areaName);
            await expect(page.getByTestId('topo-note-line')).toHaveText([
              'Carrier A',
              'Circuit <script>42</script>',
            ]);
            const submap = page.getByTestId('topo-submap');
            await expect(submap).toHaveAttribute('data-map-id', target.id);
            const ref: TopologyMapRefWire | null = graphs.latest()?.map ?? null;
            const state = ref?.submaps.find((s) => s.map_id === target.id);
            expect(state, 'the graph answer has the sub-map state').toBeDefined();
            await expect(submap).toHaveAttribute('data-status', state?.status ?? '');
            await expect(page.locator('[data-testid="topo-link-util"]').first()).toBeAttached();
            await expectNoInjection(page, 'map annotations');
            // The sub-map opens its map.
            await submap.focus();
            await page.keyboard.press('Enter');
            await expect
              .poll(() => new URL(page.url()).pathname)
              .toBe(`/network/topology/${target.id}`);
            // Its map deleted: the node says so and no longer opens anything.
            await asOperator({ apiAs }, (api) =>
              api.request('DELETE', `/network/topology/maps/${target.id}`, {
                query: { version: String(target.version) },
              }),
            );
            cleanup.targetGone = true;
            await page.goto(`/network/topology/${map.id}`);
            await expectShell(page);
            await expect(page.getByTestId('topo-submap')).toHaveAttribute(
              'data-status',
              'deleted',
              {
                timeout: WAIT,
              },
            );
            await expect(page.getByTestId('topo-submap')).not.toHaveAttribute('role', 'link');
          });
        } finally {
          if (!cleanup.targetGone) {
            await asOperator({ apiAs }, (api) =>
              api.request('DELETE', `/network/topology/maps/${target.id}`, {
                query: { version: String(target.version) },
                expect: [204, 404, 409],
              }),
            );
          }
        }
        expect(dialogs, 'no browser dialog').toEqual([]);
      },
    );
  });
});
