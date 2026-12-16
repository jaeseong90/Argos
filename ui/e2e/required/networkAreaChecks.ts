// SPDX-License-Identifier: Apache-2.0
//
// Checks of the network area screens (docs/26 chapter 3, ADR-0011 C-327): the named checks of
// required/network-area.yaml (T-E2E-network-area-1 ..) and of specs/network-area.spec.ts
// (T-E2E-netarea-1 ..). The devices are the snmpsim containers of the stack seed
// (e2e/stack/seed/ndmDevices.ts, manifest `ndm`): a router over SNMPv3, a firewall over SNMPv2c
// that sent the seed's traps and a device whose recording carries the XSS seed strings.
//
// Every value on a screen is compared with what the real server said in the same test: the answer
// the page itself received (armed before the navigation; the latest one for screens that refresh)
// and, for what does not move between two reads, the API asked the same question again as the
// page's role. Values that move between two polls (rates, response times) are compared with the
// page's own answer only.
import { expect, type Page } from '@playwright/test';

import type {
  NetworkDeviceContext,
  NetworkEventStats,
  NetworkFleetEvent,
  NetworkFleetInterface,
  NetworkOverview,
  NetworkTop,
} from '../../src/api/networkFleet';
import { expectShell } from '../fixtures/ui';
import type { ApiSession } from '../stack/api';
import { manifestDevice, manifestNdm, type Role, type SeedManifest } from '../stack/manifest';

import {
  answerOf,
  dataOf,
  deviceRange,
  expectNoHorizontalScroll,
  expectNoInjection,
  rowKeys,
  sameQuestion,
  trackAnswers,
} from './ndmChecks';

/** The check context of checks.ts (structurally; this file does not import it). */
export interface NetworkAreaCheckContext {
  readonly page: Page;
  readonly seed: SeedManifest;
  readonly apiAs: (role: Role) => Promise<ApiSession>;
  readonly role: Role | null;
}

type NetworkAreaCheck = (ctx: NetworkAreaCheckContext) => Promise<void>;

const API = '/api/v1';
const WAIT = 60_000;

/** The overview tiles in their order and the field each shows (OverviewPage tilesOf). */
export const OVERVIEW_TILES = [
  ['devices', 'devices'],
  ['down', 'down'],
  ['unresponsive', 'unresponsive'],
  ['warning', 'warning'],
  ['critical-links', 'critical_links_down'],
  ['traps', 'traps_1h'],
  ['alerts', 'open_alerts'],
  ['collection-errors', 'collection_errors'],
] as const;

/** The seven screens of the network area in the side menu, in their order (docs/26 §3). */
export const AREA_MENU = [
  'network',
  'network-devices',
  'network-interfaces',
  'network-topology',
  'network-events',
  'network-facility',
  'network-performance',
] as const;

/**
 * Every menu screen of the infrastructure area, in their order: the network area's seven, then
 * the host and Kafka lists (docs/27 §4, ADR-0011 C-336, C-335) and AWS resources (C-347).
 */
export const INFRA_AREA_MENU = [...AREA_MENU, 'hosts', 'kafka', 'aws-resources'] as const;

/**
 * Menu screens listed only while a condition holds (screens.ts `menuWhen`): AWS resources shows
 * to a user who sees one, and the stack seeds no AWS account.
 */
export const INFRA_AREA_CONDITIONAL: ReadonlySet<string> = new Set(['aws-resources']);

function roleOf(ctx: Pick<NetworkAreaCheckContext, 'role'>): Role {
  return ctx.role ?? 'viewer';
}

async function tileMismatches(page: Page, overview: NetworkOverview): Promise<string[]> {
  const out: string[] = [];
  for (const [id, field] of OVERVIEW_TILES) {
    const value = overview.tiles[field];
    const shown = await page.getByTestId(`netarea-tile-${id}`).getAttribute('data-value');
    const want = value === null ? 'null' : String(value);
    if (shown !== want) {
      out.push(`tile ${id}: shown ${String(shown)}, answered ${want}`);
    }
  }
  return out;
}

// ---------------------------------------------------------------------------------------------
// Overview /network (docs/26 §3.1.1)
// ---------------------------------------------------------------------------------------------

/**
 * The overview's tiles are the overview answer the page received last (it refreshes every 15
 * seconds); the device count is the summary's question asked again; every device down or not
 * answering is a problem row; collected strings render as text.
 */
export const netAreaOverviewTiles: NetworkAreaCheck = async (ctx) => {
  const { page } = ctx;
  const answers = trackAnswers<NetworkOverview>(page, `${API}/network/overview`);
  try {
    await page.goto('/network');
    await expectShell(page);
    const first = await answers.first;
    await expect(page.getByTestId('netarea-overview')).toHaveAttribute('data-state', 'ready', {
      timeout: WAIT,
    });
    await expect
      .poll(() => tileMismatches(page, answers.latest() ?? first), { timeout: 30_000 })
      .toEqual([]);
    const api = await ctx.apiAs(roleOf(ctx));
    const summary = await api.data<{ devices_total: number }>(`${API}/network/summary`);
    expect(first.tiles.devices, 'overview devices = summary devices_total').toBe(
      summary.devices_total,
    );
    expect(first.tiles.devices).toBeGreaterThanOrEqual(manifestNdm(ctx.seed).devices.length);
    const latest = answers.latest() ?? first;
    if (latest.problem_devices.length > 0) {
      const table = page.getByTestId('netarea-ov-devices');
      await expect(table).toBeVisible();
      await expect
        .poll(async () => (await rowKeys(table)).length, { timeout: 30_000 })
        .toBe((answers.latest() ?? first).problem_devices.length);
    }
    await expectNoInjection(page, '/network');
  } finally {
    answers.stop();
  }
};

// ---------------------------------------------------------------------------------------------
// Devices /network/devices (docs/26 §3.1.2)
// ---------------------------------------------------------------------------------------------

/** Grouped by type: the sections hold every row of the device answer, counted per state. */
export const netAreaDeviceGroups: NetworkAreaCheck = async ({ page }) => {
  const wait = answerOf(page, `${API}/network/devices`);
  await page.goto('/network/devices?group=type');
  await expectShell(page);
  const rows = await dataOf<{ entity_id: string; type: string | null; state: string }[]>(
    await wait,
  );
  const sections = page.getByTestId('netarea-group-section');
  await expect(sections.first()).toBeVisible({ timeout: WAIT });
  const totals = await sections.evaluateAll((els) =>
    els.map((el) => Number(el.getAttribute('data-total') ?? '0')),
  );
  expect(
    totals.reduce((a, b) => a + b, 0),
    'grouped rows = the device answer',
  ).toBe(rows.length);
  const types = new Set(rows.map((r) => r.type ?? '\u0000none'));
  expect(totals.length, 'one section per type').toBe(types.size);
  await expectNoInjection(page, '/network/devices?group=type');
};

// ---------------------------------------------------------------------------------------------
// Interfaces /network/interfaces (docs/26 §3.1.3)
// ---------------------------------------------------------------------------------------------

/**
 * The interfaces of every device are the interfaces answer the page received, in its order; the
 * interfaces of each seeded device that has one are among them; the device filter narrows the
 * request and the rows.
 */
export const netAreaInterfaces: NetworkAreaCheck = async (ctx) => {
  const { page } = ctx;
  const wait = answerOf(page, `${API}/network/interfaces`, (q) => !q.has('device'));
  await page.goto('/network/interfaces');
  await expectShell(page);
  const answer = await wait;
  const rows = await dataOf<NetworkFleetInterface[]>(answer);
  const card = page.getByTestId('netarea-if-card');
  const keyOf = (r: NetworkFleetInterface): string =>
    r.entity_id ?? `${r.device.entity_id}:${String(r.if_index)}`;
  await expect.poll(() => rowKeys(card), { timeout: WAIT }).toEqual(rows.map(keyOf));
  const api = await ctx.apiAs(roleOf(ctx));
  const again = await sameQuestion<NetworkFleetInterface[]>(api, answer);
  expect(new Set(again.map(keyOf)), 'the same question').toEqual(new Set(rows.map(keyOf)));
  for (const device of manifestNdm(ctx.seed).devices) {
    if (device.interface_entity_id !== null) {
      expect(rows.map(keyOf), `${device.key}'s first interface`).toContain(
        device.interface_entity_id,
      );
    }
  }
  const router = manifestDevice(ctx.seed, 'router');
  const narrowed = answerOf(
    page,
    `${API}/network/interfaces`,
    (q) => q.get('device') === router.entity_id,
  );
  await page.goto(`/network/interfaces?device=${router.entity_id}`);
  const one = await dataOf<NetworkFleetInterface[]>(await narrowed);
  for (const r of one) {
    expect(r.device.entity_id).toBe(router.entity_id);
  }
  await expect.poll(() => rowKeys(card), { timeout: WAIT }).toEqual(one.map(keyOf));
  await expectNoInjection(page, '/network/interfaces');
};

// ---------------------------------------------------------------------------------------------
// Events /network/events (docs/26 §3.1.5)
// ---------------------------------------------------------------------------------------------

/**
 * The merged stream is the events answer of the page in its order; the counts above it are the
 * stats answer of the same filter; with traps seeded the trap view of the source filter lists the
 * firewall's traps.
 */
export const netAreaEvents: NetworkAreaCheck = async (ctx) => {
  const { page } = ctx;
  const range = deviceRange(ctx.seed);
  const search = `from=${encodeURIComponent(range.from)}&to=${encodeURIComponent(range.to)}`;
  const listWait = answerOf(page, `${API}/network/events`, (q) => !q.has('cursor'));
  const statsWait = answerOf(page, `${API}/network/events/stats`);
  await page.goto(`/network/events?${search}`);
  await expectShell(page);
  const [listAnswer, statsAnswer] = await Promise.all([listWait, statsWait]);
  const lines = await dataOf<NetworkFleetEvent[]>(listAnswer);
  const stats = await dataOf<NetworkEventStats>(statsAnswer);
  const list = page.getByTestId('netarea-events-list');
  await expect.poll(() => rowKeys(list), { timeout: WAIT }).toEqual(lines.map((l) => l.key));
  const bars = page.getByTestId('netarea-events-bars');
  await expect(bars).toHaveAttribute('data-step', String(stats.step_seconds));
  const buckets = stats.buckets.reduce((sum, b) => sum + b.state + b.trap + b.alert, 0);
  expect(buckets, 'buckets = the totals').toBe(stats.state + stats.trap + stats.alert);
  if (stats.state + stats.trap + stats.alert <= lines.length) {
    expect(lines.length, 'every counted line is listed').toBe(
      stats.state + stats.trap + stats.alert,
    );
  }
  // The same question again: the same events (the window ends in the past).
  const api = await ctx.apiAs(roleOf(ctx));
  const again = await sameQuestion<NetworkFleetEvent[]>(api, listAnswer);
  expect(new Set(again.map((l) => l.key))).toEqual(new Set(lines.map((l) => l.key)));
  if (manifestNdm(ctx.seed).traps !== null) {
    const trapWait = answerOf(page, `${API}/network/events`, (q) =>
      q.getAll('kind').includes('trap'),
    );
    await page.goto(`/network/events?${search}&source=trap`);
    const traps = await dataOf<NetworkFleetEvent[]>(await trapWait);
    expect(traps.length, 'the seed traps').toBeGreaterThan(0);
    for (const line of traps) {
      expect(line.kind).toBe('trap');
    }
    await expect.poll(() => rowKeys(list), { timeout: WAIT }).toEqual(traps.map((l) => l.key));
  }
  await expectNoInjection(page, '/network/events');
};

// ---------------------------------------------------------------------------------------------
// Performance /network/performance (docs/26 §3.1.7)
// ---------------------------------------------------------------------------------------------

/** The response time ranking shows the rows of its answer in their order. */
export const netAreaRankings: NetworkAreaCheck = async ({ page }) => {
  const wait = answerOf(
    page,
    `${API}/network/performance/top`,
    (q) => q.get('metric') === 'dev_response',
  );
  await page.goto('/network/performance?from=now-1h');
  await expectShell(page);
  const top = await dataOf<NetworkTop>(await wait);
  const card = page.getByTestId('netarea-top-dev_response');
  await expect
    .poll(() => rowKeys(card), { timeout: WAIT })
    .toEqual(top.rows.map((r) => `${r.device.entity_id}:${r.interface_entity_id ?? ''}`));
  await expectNoInjection(page, '/network/performance');
};

// ---------------------------------------------------------------------------------------------
// One device (docs/26 §3.2)
// ---------------------------------------------------------------------------------------------

/**
 * The device overview's context band is the context answer: the open alerts, the recent changes
 * and the neighbour total; the connection tab asks the impact of the same device.
 */
export const netAreaDeviceContext: NetworkAreaCheck = async (ctx) => {
  const { page } = ctx;
  const router = manifestDevice(ctx.seed, 'router');
  const path = `${API}/network/devices/${router.entity_id}/context`;
  const wait = answerOf(page, path);
  await page.goto(`/network/devices/${router.entity_id}`);
  await expectShell(page);
  const context = await dataOf<NetworkDeviceContext>(await wait);
  const band = page.getByTestId('netarea-device-context');
  await expect(band).toBeVisible({ timeout: WAIT });
  await expect(band.getByTestId('netarea-device-changes').locator('li')).toHaveCount(
    context.recent_changes.length,
  );
  if (context.neighbors.total > 0) {
    await expect(
      band.getByTestId('netarea-device-neighbors').locator('[data-total]'),
    ).toHaveAttribute('data-total', String(context.neighbors.total));
  }
  const impactWait = answerOf(
    page,
    `${API}/network/topology/impact`,
    (q) => q.get('device') === router.entity_id,
  );
  await page.getByTestId('netarea-device-connection').click();
  await expect(page).toHaveURL(/tab=connection/);
  const impact = await impactWait;
  expect(impact.status()).toBe(200);
  await expect(page.getByTestId('netarea-impact')).toBeVisible({ timeout: WAIT });
  await expectNoInjection(page, `/network/devices/${router.entity_id}`);
};

// ---------------------------------------------------------------------------------------------
// Earlier addresses and the menu (docs/26 §1, §3.1)
// ---------------------------------------------------------------------------------------------

/** The earlier list, trap and neighbour addresses open the screens that replaced them. */
export const netAreaRedirects: NetworkAreaCheck = async ({ page, seed }) => {
  const router = manifestDevice(seed, 'router');
  await page.goto('/network?state=down');
  await expect(page).toHaveURL(/\/network\/devices\?state=down$/);
  await expect(page.getByTestId('ndm-list-page')).toBeVisible({ timeout: WAIT });
  await page.goto(`/network/traps?device=${router.entity_id}`);
  await expect(page).toHaveURL(
    new RegExp(`/network/events\\?view=traps&device=${router.entity_id}$`),
  );
  await expect(page.getByTestId('netarea-events')).toBeVisible({ timeout: WAIT });
  await page.goto(`/network/devices/${router.entity_id}?tab=neighbors`);
  await expect(page).toHaveURL(/tab=connection/);
  await expect(page.getByTestId('netarea-connection')).toBeVisible({ timeout: WAIT });
};

/**
 * 1366×768: the side menu shows the seven screens of the network area and the host and Kafka lists
 * without scrolling, the current one marked; the area screens do not scroll sideways.
 */
export const netAreaMenuFits: NetworkAreaCheck = async ({ page }) => {
  await page.setViewportSize({ width: 1366, height: 768 });
  await page.goto('/network');
  await expectShell(page);
  const menu = page.getByTestId('side-menu');
  for (const id of INFRA_AREA_MENU) {
    if (INFRA_AREA_CONDITIONAL.has(id)) {
      continue;
    }
    await expect(menu.getByTestId(`side-menu-${id}`)).toBeVisible();
  }
  await expect(menu.getByTestId('side-menu-network')).toHaveAttribute('aria-current', 'page');
  const { scrollHeight, clientHeight } = await menu.evaluate((el) => ({
    scrollHeight: el.scrollHeight,
    clientHeight: el.clientHeight,
  }));
  expect(
    scrollHeight,
    `menu scrollHeight <= clientHeight (${String(clientHeight)})`,
  ).toBeLessThanOrEqual(clientHeight);
  for (const path of [
    '/network',
    '/network/devices',
    '/network/interfaces',
    '/network/events',
    '/network/performance',
  ]) {
    await page.goto(path);
    await expectShell(page);
    await expect(page.locator('[data-state="ready"], [data-state="empty"]').first()).toBeVisible({
      timeout: WAIT,
    });
    await expectNoHorizontalScroll(page, path);
  }
};

export const NETWORK_AREA_CHECKS: Readonly<Record<string, NetworkAreaCheck>> = {
  netAreaOverviewTiles,
  netAreaDeviceGroups,
  netAreaInterfaces,
  netAreaEvents,
  netAreaRankings,
  netAreaDeviceContext,
  netAreaRedirects,
  netAreaMenuFits,
};
