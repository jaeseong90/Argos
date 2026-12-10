// SPDX-License-Identifier: Apache-2.0
//
// Named checks and helpers of the topology map tools (ADR-0011 C-327, docs/26 §3.3 and §3.4): the
// impact range, manual links and the map editor (areas, notes, sub-maps, undo, the leave dialog).
// Items 2.13-8 and 2.13-9 of required/topology.yaml name the two checks below (registered in
// TOPOLOGY_CHECKS of viewsChecks.ts); the end-to-end spec specs/topology-v2.spec.ts (T-E2E-topo-v2-1 .. 3) uses the helpers. Everything
// runs on the real stack's SNMP devices (a router and a firewall that see each other over LLDP and
// the XSS device, e2e/stack/seed/ndmDevices.ts); the screen is compared with the answer the page
// received and with the API asked the same question. What a check creates (saved maps, manual
// links) it deletes at the end.
import { expect, type Locator, type Page } from '@playwright/test';

import type {
  NetworkTopology,
  TopologyImpact,
  TopologyManualLink,
  TopologyManualLinks,
} from '../../src/api/topology';
import { pairKey } from '../../src/features/topology/model/graph';
import { affectedInOrder, toImpactModel } from '../../src/features/topology/model/impact';
import { expectShell } from '../fixtures/ui';
import type { ApiSession } from '../stack/api';
import { manifestDevice, type SeedManifest } from '../stack/manifest';

import { trackAnswers, type Answers } from './ndmChecks';
import {
  asOperator,
  asRole,
  openTopology,
  withSavedMap,
  type ViewsCheckContext,
} from './viewsChecks';

type ViewsCheck = (ctx: ViewsCheckContext) => Promise<void>;

const API = '/api/v1';
const WAIT = 60_000;
/** The rows the impact panel lists before "show all". */
const IMPACT_LIST_ROWS = 50;

/** A node of the map. */
export function topoNode(page: Page, id: string): Locator {
  return page.locator(`[data-testid="topo-node"][data-id="${id}"]`);
}

/** The bundle of two nodes. */
export function topoBundle(page: Page, a: string, b: string): Locator {
  return page.locator(`[data-testid="topo-link"][data-key="${pairKey(a, b)}"]`);
}

/** Selects a node with the keyboard (focus + Enter). */
export async function selectNode(page: Page, id: string): Promise<void> {
  await topoNode(page, id).focus();
  await page.keyboard.press('Enter');
}

/**
 * Records every browser dialog (dismissed at once): the editor asks in the screen, never with the
 * browser's confirm (C-327). The caller expects the list to stay empty.
 */
export function watchBrowserDialogs(page: Page): string[] {
  const seen: string[] = [];
  page.on('dialog', (dialog) => {
    seen.push(dialog.type());
    void dialog.dismiss();
  });
  return seen;
}

/** The seeded router and firewall (linked over LLDP) and the XSS device (linked to neither). */
export function seededDevices(seed: SeedManifest): {
  router: string;
  firewall: string;
  xss: string;
} {
  return {
    router: manifestDevice(seed, 'router').entity_id,
    firewall: manifestDevice(seed, 'firewall').entity_id,
    xss: manifestDevice(seed, 'xss').entity_id,
  };
}

/**
 * Selects `device` and shows its impact (the toggle when the map does not offer it by itself);
 * returns the impact answers the page receives for it.
 */
export async function showImpact(page: Page, device: string): Promise<Answers<TopologyImpact>> {
  const answers = trackAnswers<TopologyImpact>(
    page,
    `${API}/network/topology/impact`,
    (q) => q.get('device') === device,
  );
  await selectNode(page, device);
  const section = page.getByTestId('topo-impact');
  await expect(section).toBeVisible({ timeout: WAIT });
  if ((await section.getAttribute('data-shown')) !== 'true') {
    await section.getByTestId('topo-impact-toggle').click();
  }
  await answers.first;
  return answers;
}

/** The ids of the drawn elements of `testId` whose data-impact is `value`. */
async function marked(page: Page, testId: string, value: string, attr: string): Promise<string[]> {
  const ids = await page
    .locator(`[data-testid="${testId}"][data-impact="${value}"]`)
    .evaluateAll((els, a) => els.map((e) => e.getAttribute(a) ?? ''), attr);
  return ids.sort();
}

/**
 * The map and the panel show the latest impact answer: the device marked as the origin, exactly
 * the affected nodes and the answer's links on the map marked, the panel's list in the UI's order
 * (worst first), the summary counts and the hidden note.
 */
export async function expectImpactEqualsAnswer(
  page: Page,
  answers: Answers<TopologyImpact>,
  graph: NetworkTopology,
): Promise<TopologyImpact> {
  const drawn = new Set(graph.nodes.map((n) => n.id));
  const linkKeys = new Map(graph.links.map((l) => [l.id, pairKey(l.a.node, l.b.node)]));
  await expect
    .poll(
      async () => {
        const impact = answers.latest();
        if (impact === undefined) return 'no answer';
        const expectedNodes = impact.affected
          .map((a) => a.id)
          .filter((id) => drawn.has(id))
          .sort();
        const expectedBundles = [
          ...new Set(
            impact.links.flatMap((id) => {
              const key = linkKeys.get(id);
              return key === undefined ? [] : [key];
            }),
          ),
        ].sort();
        const shown = {
          origin: await marked(page, 'topo-node', 'origin', 'data-id'),
          nodes: await marked(page, 'topo-node', 'affected', 'data-id'),
          bundles: await marked(page, 'topo-link', 'affected', 'data-key'),
          list: await page
            .getByTestId('topo-impact-node')
            .evaluateAll((els) => els.map((e) => e.getAttribute('data-id') ?? '')),
        };
        const expected = {
          origin: [impact.device],
          nodes: expectedNodes,
          bundles: expectedBundles,
          list: affectedInOrder(toImpactModel(impact))
            .slice(0, IMPACT_LIST_ROWS)
            .map((a) => a.id),
        };
        return JSON.stringify(shown) === JSON.stringify(expected)
          ? 'same'
          : JSON.stringify({ shown, expected });
      },
      {
        message: 'the impact on the map and in the panel = the latest impact answer',
        timeout: WAIT,
      },
    )
    .toBe('same');
  const impact = answers.latest();
  if (impact === undefined) throw new Error('no impact answer');
  const summary = page.getByTestId('topo-impact-summary');
  if (impact.affected.length === 0) {
    await expect(page.getByTestId('topo-impact-list')).toHaveCount(0);
  } else {
    await expect(summary).toHaveAttribute(
      'data-count',
      String(impact.affected_devices + impact.affected_unmanaged),
    );
  }
  await expect(page.getByTestId('topo-impact-hidden')).toHaveCount(
    impact.hidden_affected > 0 ? 1 : 0,
  );
  if (impact.affected.length > 0) {
    // Marked by pattern, not colour alone: a ring on each affected node and a legend entry.
    await expect(
      page.locator(
        '[data-testid="topo-node"][data-impact="affected"] [data-testid="topo-node-impact"]',
      ),
    ).not.toHaveCount(0);
    await expect(page.getByTestId('topo-legend-impact')).toBeVisible();
  }
  return impact;
}

/** The manual links between two devices (asked as `api`). */
export async function manualLinksBetween(
  api: ApiSession,
  a: string,
  b: string,
): Promise<TopologyManualLink[]> {
  const list = await api.data<TopologyManualLinks>('/network/topology/manual-links', { device: a });
  return list.links.filter((l) => pairKey(l.a.device, l.b.device) === pairKey(a, b));
}

/** Deletes every manual link between two devices (cleanup; as an operator). */
export async function deleteManualLinksBetween(
  ctx: Pick<ViewsCheckContext, 'apiAs'>,
  a: string,
  b: string,
): Promise<void> {
  await asOperator(ctx, async (api) => {
    for (const link of await manualLinksBetween(api, a, b)) {
      await api.request('DELETE', `/network/topology/manual-links/${link.id}`, {
        query: { version: String(link.version) },
        expect: [204, 404, 409],
      });
    }
  });
}

/**
 * Draws a manual link on the map: "Draw link", the two devices picked with the keyboard, the
 * description, save; returns the link the server answered.
 */
export async function drawManualLink(
  page: Page,
  a: string,
  b: string,
  description: string,
): Promise<TopologyManualLink> {
  await page.getByTestId('topo-link-draw').click();
  await expect(page.getByTestId('topo-draw-hint')).toHaveAttribute('data-step', '1');
  await topoNode(page, a).focus();
  await page.keyboard.press('Enter');
  await expect(page.getByTestId('topo-draw-hint')).toHaveAttribute('data-step', '2');
  await topoNode(page, b).focus();
  await page.keyboard.press('Enter');
  const dialog = page.getByTestId('topo-manual-dialog');
  await expect(dialog).toBeVisible();
  await dialog.getByTestId('topo-manual-description').fill(description);
  const post = page.waitForResponse(
    (r) =>
      r.request().method() === 'POST' &&
      new URL(r.url()).pathname === `${API}/network/topology/manual-links`,
    { timeout: WAIT },
  );
  await dialog.getByTestId('topo-manual-save').click();
  const response = await post;
  expect(response.status(), 'POST manual link').toBe(201);
  await expect(page.getByTestId('topo-manual-done')).toBeVisible();
  return ((await response.json()) as { data: TopologyManualLink }).data;
}

// ---------------------------------------------------------------------------------------------
// 2.13-8 and 2.13-9
// ---------------------------------------------------------------------------------------------

/**
 * 2.13-8: a viewer shows the router's impact: the map and the panel = the answer the page received,
 * and that answer = the API asked the same question; a viewer has no way to draw a link.
 */
export const topologyImpactEqualsApi: ViewsCheck = async (ctx) => {
  const { page, seed } = ctx;
  const { router } = seededDevices(seed);
  const graphs = await openTopology(page);
  const graph = graphs.latest();
  if (graph === undefined) throw new Error('no topology answer');
  await expect(page.getByTestId('topo-link-draw')).toHaveCount(0);
  const answers = await showImpact(page, router);
  const shown = await expectImpactEqualsAnswer(page, answers, graph);
  const asked = await asRole(ctx, ctx.role ?? 'viewer', (api) =>
    api.data<TopologyImpact>('/network/topology/impact', { device: router }),
  );
  expect(asked.affected.map((a) => a.id).sort()).toEqual(shown.affected.map((a) => a.id).sort());
  expect(asked.hidden_affected).toBe(shown.hidden_affected);
  expect(asked.root?.id ?? null).toBe(shown.root?.id ?? null);
  await expect(page.getByTestId('topo-panel-draw-link')).toHaveCount(0);
};

/**
 * 2.13-9: an operator edits a saved map with the keyboard: a new note, Ctrl + Z removes it and
 * Ctrl + Y brings it back; leaving with the unsaved note asks in the screen (no browser dialog),
 * staying keeps the note; cancelling saves nothing.
 */
export const topologyEditorUndoLeave: ViewsCheck = async (ctx) => {
  await withSavedMap(ctx, async (map) => {
    const { page, seed } = ctx;
    const dialogs = watchBrowserDialogs(page);
    const { router } = seededDevices(seed);
    let puts = 0;
    page.on('request', (r) => {
      if (r.method() === 'PUT' && new URL(r.url()).pathname.endsWith(`/maps/${map.id}`)) puts += 1;
    });
    await openTopology(page, `/network/topology/${map.id}`);
    await page.getByTestId('topo-edit').click();
    await expect(page.getByTestId('topo-editor-tools')).toBeVisible();
    await page.getByTestId('topo-add-note').click();
    await expect(page.getByTestId('topo-note')).toHaveCount(1);
    await expect(page.getByTestId('topo-undo')).toHaveAttribute('data-steps', '1');
    await topoNode(page, router).focus();
    await page.keyboard.press('Control+z');
    await expect(page.getByTestId('topo-note')).toHaveCount(0);
    await page.keyboard.press('Control+y');
    await expect(page.getByTestId('topo-note')).toHaveCount(1);
    // Leave through the device panel's link: the screen asks.
    await selectNode(page, router);
    const from = page.url();
    await page.getByTestId('topo-panel-open').click();
    const leave = page.getByTestId('topo-leave-dialog');
    await expect(leave).toBeVisible();
    expect(page.url()).toBe(from);
    await leave.getByTestId('topo-leave-stay').click();
    await expect(leave).toBeHidden();
    await expect(page.getByTestId('topo-note')).toHaveCount(1);
    await page.getByTestId('topo-edit-cancel').click();
    await expect(page.getByTestId('topo-note')).toHaveCount(0);
    expect(puts, 'nothing was saved').toBe(0);
    expect(dialogs, 'no browser dialog').toEqual([]);
    await expectShell(page);
  });
};
