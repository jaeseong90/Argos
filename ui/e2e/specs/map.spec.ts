// SPDX-License-Identifier: Apache-2.0
//
// The application map on the real stack (C-266, F-U11, docs/15 §9.15):
//
//   - T-E2E-map-1: the map of the seeded two-application trace's root application around the
//     trace time draws exactly the nodes and edges of GET /apps/{appId}/map for the same question,
//     and the trace's other application is one of them (the trace relation becomes an edge).
//   - T-E2E-map-2: a node opens the side panel with the API's numbers and links that keep the range;
//     the keyboard reaches nodes (Tab), opens the panel (Enter) and closes it (Escape).
//   - T-E2E-map-3: the map of the environment draws GET /map?env= for the same question.
//   - T-E2E-map-4: 1366x768 without a horizontal page scroll and axe Critical 0.
//
// Every expected value comes from the API asked inside the test; the page hooks of
// fixtures/stack.ts (XSS, console, CSP, origins) run after every test. The XSS sweep
// (xss-seed.spec.ts) visits /apps/:appId/map with the seeded payloads.
import type { Page } from '@playwright/test';

import { expectNoCriticalA11y } from '../fixtures/a11y';
import { expect, test } from '../fixtures/stack';
import { expectShell, horizontalOverflow } from '../fixtures/ui';
import type { SeedManifest } from '../stack/manifest';

const MAP = { type: 'req', description: 'F-U11' };

interface ApiMapNode {
  readonly id: string;
  readonly type: 'app' | 'db' | 'external';
  readonly app_id: number | null;
  readonly name: string;
  readonly calls: number;
}

interface ApiMapEdge {
  readonly from: string;
  readonly to: string;
}

interface ApiMap {
  readonly center_app_id: number | null;
  readonly nodes: readonly ApiMapNode[];
  readonly edges: readonly ApiMapEdge[];
}

/** The question of the test: one hour around the seeded trace (absolute, so it never moves). */
function question(seed: SeedManifest): {
  appId: number;
  env: string;
  query: Record<string, string>;
} {
  const root = seed.tx.trace_root_two_apps;
  const ts = Date.parse(root.ts);
  const app = seed.apps.find((a) => a.app_id === root.app_id);
  const query: Record<string, string> = {
    from: new Date(ts - 30 * 60_000).toISOString(),
    to: new Date(ts + 30 * 60_000).toISOString(),
  };
  if (root.kind !== 'HTTP') {
    query.kind = root.kind;
  }
  return { appId: root.app_id, env: app?.env ?? 'prod', query };
}

function search(query: Record<string, string>): string {
  return new URLSearchParams(query).toString();
}

async function drawn(page: Page): Promise<{ nodes: string[]; edges: string[] }> {
  const nodes = await page
    .getByTestId('map-node')
    .evaluateAll((list) => list.map((n) => n.getAttribute('data-node') ?? ''));
  const edges = await page
    .getByTestId('map-edge')
    .evaluateAll((list) => list.map((e) => e.getAttribute('data-edge') ?? ''));
  return { nodes: nodes.sort(), edges: edges.sort() };
}

async function openMap(page: Page, path: string, testId: string): Promise<void> {
  await page.goto(path);
  await expectShell(page);
  await expect(page.getByTestId(testId)).toHaveAttribute('data-state', /^(ready|empty)$/);
}

test(
  'T-E2E-map-1 the application map draws the nodes and edges of the API, the trace becomes an edge',
  { annotation: MAP },
  async ({ page, seed, apiAs }) => {
    const { appId, query } = question(seed);
    await openMap(page, `/apps/${String(appId)}/map?${search(query)}`, 'map-page');
    const api = await apiAs('viewer');
    const answer = await api.data<ApiMap>(`/apps/${String(appId)}/map`, query);
    const shown = await drawn(page);
    expect(shown.nodes).toEqual(answer.nodes.map((n) => n.id).sort());
    expect(shown.edges).toEqual(answer.edges.map((e) => `${e.from}>${e.to}`).sort());
    expect(answer.center_app_id).toBe(appId);
    await expect(page.locator(`[data-node="app:${String(appId)}"]`)).toHaveAttribute(
      'data-center',
      'true',
    );
    const others = seed.tx.trace_root_two_apps.apps.filter((a) => a !== appId);
    for (const other of others) {
      expect(
        answer.nodes.map((n) => n.id),
        `app ${String(other)} of the seeded trace`,
      ).toContain(`app:${String(other)}`);
    }
  },
);

test(
  'T-E2E-map-2 a node opens the panel with the API numbers and range-keeping links; keyboard',
  { annotation: MAP },
  async ({ page, seed, apiAs }) => {
    const { appId, query } = question(seed);
    await openMap(page, `/apps/${String(appId)}/map?${search(query)}`, 'map-page');
    const api = await apiAs('viewer');
    const answer = await api.data<ApiMap>(`/apps/${String(appId)}/map`, query);
    const centre = answer.nodes.find((n) => n.id === `app:${String(appId)}`);
    expect(centre).toBeDefined();

    await page.locator(`[data-node="app:${String(appId)}"]`).click();
    const panel = page.getByTestId('map-panel');
    await expect(panel).toBeVisible();
    await expect(panel.getByTestId('map-panel-calls')).toContainText(
      new Intl.NumberFormat('en').format(centre?.calls ?? 0),
    );
    const dashboard = await panel.getByTestId('map-link-dashboard').getAttribute('href');
    expect(dashboard).toContain(`/apps/${String(appId)}/dashboard?`);
    expect(dashboard).toContain('from=');
    await page.keyboard.press('Escape');
    await expect(panel).toBeHidden();

    await page.getByTestId('map-depth-2').focus();
    await page.keyboard.press('Tab');
    await expect(page.locator('[data-testid="map-node"]:focus')).toHaveCount(1);
    await page.keyboard.press('Enter');
    await expect(page.getByTestId('map-panel')).toBeVisible();
  },
);

test(
  'T-E2E-map-3 the environment map draws GET /map for the environment of the URL',
  { annotation: MAP },
  async ({ page, seed, apiAs }) => {
    const { env, query } = question(seed);
    await openMap(page, `/map?${search({ ...query, env })}`, 'global-map-page');
    const api = await apiAs('viewer');
    const answer = await api.data<ApiMap>('/map', { ...query, env });
    const shown = await drawn(page);
    expect(shown.nodes).toEqual(answer.nodes.map((n) => n.id).sort());
    expect(shown.edges).toEqual(answer.edges.map((e) => `${e.from}>${e.to}`).sort());
    expect(answer.center_app_id).toBeNull();
  },
);

test(
  'T-E2E-map-4 the map fits 1366x768 without a horizontal scroll and has no critical a11y issue',
  { annotation: MAP },
  async ({ page, seed }, testInfo) => {
    await page.setViewportSize({ width: 1366, height: 768 });
    const { appId, query } = question(seed);
    await openMap(page, `/apps/${String(appId)}/map?${search(query)}`, 'map-page');
    const overflow = await horizontalOverflow(page);
    expect(overflow.scrollWidth).toBeLessThanOrEqual(overflow.clientWidth);
    await expectNoCriticalA11y(page, testInfo, 'application map');
  },
);
