// SPDX-License-Identifier: Apache-2.0
//
// Named checks of the topology and facility views (ADR-0011 C-322, docs/25): the proposed docs/05
// §2.13 checklist of ui/e2e/required/topology.yaml and §2.14 of ui/e2e/required/facility.yaml, and
// the helpers the end-to-end specs specs/topology.spec.ts and specs/facility.spec.ts share. Each
// runs on the real stack (server, ClickHouse, PostgreSQL, the SNMP devices of the seed: a router
// and a firewall that see each other over LLDP and a device whose strings are the XSS payloads,
// e2e/stack/seed/ndmDevices.ts). The screen is compared with the answer the page received and with
// the API asked the same question; what a check creates (sites, maps, dashboards) it creates
// through the API as an operator under a name of its own and deletes at the end.
import { expect, type Locator, type Page, type TestInfo } from '@playwright/test';

import type {
  FacilityImportResult,
  FacilityRack,
  FacilityRoom,
  FacilitySite,
} from '../../src/api/facility';
import type { StatusGrid } from '../../src/api/statusGrid';
import type {
  NetworkTopology,
  TopologyLinkDetailWire,
  TopologyMapDetail,
} from '../../src/api/topology';
import { healthOf } from '../../src/features/facility/model/floor';
import { bundleLinks, pairKey } from '../../src/features/topology/model/graph';
import { toTopoLink, toTopoNode } from '../../src/features/topology/model/wire';
import { t } from '../fixtures/i18n';
import { expectShell } from '../fixtures/ui';
import type { ApiSession } from '../stack/api';
import { manifestDevice, type Role, type SeedManifest } from '../stack/manifest';

// The editor helpers of the facility edit sessions (ADR-0011 C-328). That file uses the helpers
// below too; both only call each other's functions (never read while the modules load).
import { dragCells, openRoomEditor, saveOnce } from './facilityV2Checks';
import {
  expectNoHorizontalScroll,
  expectNoInjection,
  oracleRole,
  trackAnswers,
  type Answers,
} from './ndmChecks';
// The map tools' checks (ADR-0011 C-327). That file uses the helpers below; its checks are called
// through (never read while this module loads), so the two may import each other.
import { topologyEditorUndoLeave, topologyImpactEqualsApi } from './topologyV2Checks';

/** The check context of checks.ts (structurally; this file does not import it). */
export interface ViewsCheckContext {
  readonly page: Page;
  readonly seed: SeedManifest;
  readonly testInfo: TestInfo;
  readonly apiAs: (role: Role) => Promise<ApiSession>;
  readonly role: Role | null;
}

type ViewsCheck = (ctx: ViewsCheckContext) => Promise<void>;

const API = '/api/v1';
const WAIT = 60_000;
/** The seed's LLDP link between the router and the firewall can need a neighbour poll. */
const LINK_WAIT = 180_000;

// ---------------------------------------------------------------------------------------------
// Shared helpers
// ---------------------------------------------------------------------------------------------

/** A name no other test or run uses (names are unique per site, room, rack and map). */
export function uniqueName(seed: SeedManifest, what: string): string {
  return `e2e ${what} ${seed.run_id.slice(-6)}-${Date.now().toString(36)}`;
}

/** Runs `body` with an operator API session and logs it out afterwards. */
export async function asOperator<T>(
  ctx: Pick<ViewsCheckContext, 'apiAs'>,
  body: (api: ApiSession) => Promise<T>,
): Promise<T> {
  const api = await ctx.apiAs('operator');
  try {
    return await body(api);
  } finally {
    await api.logout().catch(() => undefined);
  }
}

/** Runs `body` with an API session of `role` (the page's role) and logs it out afterwards. */
export async function asRole<T>(
  ctx: Pick<ViewsCheckContext, 'apiAs'>,
  role: Role,
  body: (api: ApiSession) => Promise<T>,
): Promise<T> {
  const api = await ctx.apiAs(role);
  try {
    return await body(api);
  } finally {
    await api.logout().catch(() => undefined);
  }
}

async function created<T>(api: ApiSession, path: string, body: unknown): Promise<T> {
  const response = await api.request<{ data: T }>('POST', path, { body });
  if (response.body === null) throw new Error(`POST ${path}: empty body`);
  return response.body.data;
}

/** Uses the theme and the language from the first page load on (preferences, not user data). */
export async function usePreferences(
  page: Page,
  preferences: { readonly lang?: 'en' | 'ko'; readonly theme?: 'light' | 'dark' },
): Promise<void> {
  await page.addInitScript((p) => {
    if (p.lang !== undefined) window.localStorage.setItem('argos.ui.lang', p.lang);
    if (p.theme !== undefined) window.localStorage.setItem('argos.ui.theme', p.theme);
  }, preferences);
}

/** The visible texts of a page carry no raw i18n key of the views. */
export async function expectNoRawKeys(page: Page, where: string): Promise<void> {
  const text = await page.locator('main, [role="dialog"]').allInnerTexts();
  expect(text.join('\n'), `${where}: untranslated keys`).not.toMatch(
    /\b(topology|dashboards|network):[a-zA-Z]/,
  );
}

// ---------------------------------------------------------------------------------------------
// Facility fixtures: one site, one room, two racks, the router mounted and a labelled panel
// ---------------------------------------------------------------------------------------------

export interface FacilityFixture {
  readonly site: FacilitySite;
  readonly room: FacilityRoom;
  readonly rack: FacilityRack;
  readonly emptyRack: FacilityRack;
  readonly routerItem: string;
  readonly labelItem: string;
}

/** Names of a fixture (`names` overrides them, e.g. with the XSS payloads). */
export interface FixtureNames {
  readonly site: string;
  readonly room: string;
  readonly rack: string;
  readonly label: string;
  readonly notes?: string;
}

export async function createFacility(
  api: ApiSession,
  seed: SeedManifest,
  names: FixtureNames,
): Promise<FacilityFixture> {
  const router = manifestDevice(seed, 'router');
  const site = await created<FacilitySite>(api, '/facility/sites', { name: names.site });
  const room = await created<FacilityRoom>(api, '/facility/rooms', {
    site_id: site.id,
    name: names.room,
    grid_cols: 12,
    grid_rows: 8,
    ...(names.notes === undefined ? {} : { notes: names.notes }),
  });
  const rack = await created<FacilityRack>(api, '/facility/racks', {
    room_id: room.id,
    name: names.rack,
    u_height: 42,
    x: 1,
    y: 1,
    w: 1,
    h: 2,
    facing: 'S',
    ...(names.notes === undefined ? {} : { notes: names.notes }),
  });
  const emptyRack = await created<FacilityRack>(api, '/facility/racks', {
    room_id: room.id,
    name: `${names.rack} B`,
    u_height: 42,
    x: 3,
    y: 1,
    w: 1,
    h: 2,
    facing: 'S',
  });
  const routerItem = await created<{ id: string }>(api, '/facility/items', {
    rack_id: rack.id,
    u_start: 30,
    u_size: 2,
    face: 'front',
    kind: 'device',
    entity_id: router.entity_id,
  });
  const labelItem = await created<{ id: string }>(api, '/facility/items', {
    rack_id: rack.id,
    u_start: 10,
    u_size: 1,
    face: 'front',
    kind: 'patch_panel',
    label: names.label,
    ...(names.notes === undefined ? {} : { notes: names.notes }),
  });
  return { site, room, rack, emptyRack, routerItem: routerItem.id, labelItem: labelItem.id };
}

/** Deletes a site and everything in it (the site's current version). */
export async function deleteSite(api: ApiSession, siteId: string): Promise<void> {
  const sites = await api.data<FacilitySite[]>('/facility/sites');
  const site = sites.find((s) => s.id === siteId);
  if (site === undefined) return;
  await api.request('DELETE', `/facility/sites/${siteId}`, {
    query: { version: String(site.version) },
  });
}

/** Runs `body` with a fresh facility fixture and deletes it afterwards. */
export async function withFacility(
  ctx: Pick<ViewsCheckContext, 'apiAs' | 'seed'>,
  body: (fixture: FacilityFixture) => Promise<void>,
  names?: Partial<FixtureNames>,
): Promise<void> {
  const fixture = await asOperator(ctx, (api) =>
    createFacility(api, ctx.seed, {
      site: uniqueName(ctx.seed, 'site'),
      room: 'Room 1',
      rack: 'R01',
      label: 'Patch 1',
      ...names,
    }),
  );
  try {
    await body(fixture);
  } finally {
    await asOperator(ctx, (api) => deleteSite(api, fixture.site.id));
  }
}

// ---------------------------------------------------------------------------------------------
// Topology helpers
// ---------------------------------------------------------------------------------------------

interface ShownNode {
  readonly id: string;
  readonly state: string;
}

interface ShownBundle {
  readonly key: string;
  readonly state: string;
  readonly members: number;
}

async function shownNodes(scope: Page | Locator): Promise<ShownNode[]> {
  const nodes = await scope.locator('[data-testid="topo-node"]').evaluateAll((els) =>
    els.map((e) => ({
      id: e.getAttribute('data-id') ?? '',
      state: e.getAttribute('data-state') ?? '',
    })),
  );
  return nodes.sort((a, b) => a.id.localeCompare(b.id));
}

async function shownBundles(scope: Page | Locator): Promise<ShownBundle[]> {
  const bundles = await scope.locator('[data-testid="topo-link"]').evaluateAll((els) =>
    els.map((e) => ({
      key: e.getAttribute('data-key') ?? '',
      state: e.getAttribute('data-state') ?? '',
      members: Number(e.getAttribute('data-members') ?? '0'),
    })),
  );
  return bundles.sort((a, b) => a.key.localeCompare(b.key));
}

/** The nodes and link bundles the screen should draw for an answer (the UI's own model). */
export function expectedDrawing(answer: NetworkTopology): {
  nodes: ShownNode[];
  bundles: ShownBundle[];
} {
  const nodes = answer.nodes
    .map(toTopoNode)
    .map((n) => ({ id: n.id, state: n.state }))
    .sort((a, b) => a.id.localeCompare(b.id));
  const bundles = bundleLinks(answer.links.map(toTopoLink))
    .map((b) => ({ key: b.key, state: b.state, members: b.count }))
    .sort((a, b) => a.key.localeCompare(b.key));
  return { nodes, bundles };
}

/** Opens a topology screen and waits for its first answer and its drawing. */
export async function openTopology(
  page: Page,
  path = '/network/topology',
): Promise<Answers<NetworkTopology>> {
  const answers = trackAnswers<NetworkTopology>(page, `${API}/network/topology`);
  await page.goto(path);
  await expectShell(page);
  await answers.first;
  await expect(page.getByTestId('topo-canvas')).toBeVisible({ timeout: WAIT });
  return answers;
}

/** The drawing equals the latest answer the page received (retried across refreshes). */
export async function expectDrawingEqualsAnswer(
  page: Page,
  answers: Answers<NetworkTopology>,
  scope: Page | Locator = page,
): Promise<NetworkTopology> {
  await expect
    .poll(
      async () => {
        const latest = answers.latest();
        if (latest === undefined) return 'no answer';
        const expected = expectedDrawing(latest);
        const nodes = await shownNodes(scope);
        const bundles = await shownBundles(scope);
        return JSON.stringify({ nodes, bundles }) === JSON.stringify(expected)
          ? 'same'
          : JSON.stringify({ shown: { nodes, bundles }, expected });
      },
      { message: 'the drawn nodes and links = the latest topology answer', timeout: WAIT },
    )
    .toBe('same');
  const latest = answers.latest();
  if (latest === undefined) throw new Error('no topology answer');
  return latest;
}

function nodeLocator(page: Page, id: string): Locator {
  return page.locator(`[data-testid="topo-node"][data-id="${id}"]`);
}

/** The router and the firewall of the seed and their bundle (they see each other over LLDP). */
function seededPair(seed: SeedManifest): { router: string; firewall: string; key: string } {
  const router = manifestDevice(seed, 'router').entity_id;
  const firewall = manifestDevice(seed, 'firewall').entity_id;
  return { router, firewall, key: pairKey(router, firewall) };
}

/** Waits until an answer of `answers` has the seeded router–firewall link. */
async function seededLinkAnswer(
  answers: Answers<NetworkTopology>,
  seed: SeedManifest,
): Promise<NetworkTopology> {
  const pair = seededPair(seed);
  await expect
    .poll(
      () => {
        const latest = answers.latest();
        if (latest === undefined) return false;
        return latest.links.some((l) => pairKey(l.a.node, l.b.node) === pair.key);
      },
      {
        message: 'the router and the firewall of the seed are linked (their LLDP tables)',
        timeout: LINK_WAIT,
      },
    )
    .toBe(true);
  const latest = answers.latest();
  if (latest === undefined) throw new Error('no topology answer');
  return latest;
}

// ---------------------------------------------------------------------------------------------
// 2.13 topology checks
// ---------------------------------------------------------------------------------------------

/** 2.13-1: the map draws every device and link of the answer; the API answers the same. */
const topologyMapEqualsAnswer: ViewsCheck = async (ctx) => {
  const { page, seed } = ctx;
  const answers = await openTopology(page);
  await seededLinkAnswer(answers, seed);
  const answer = await expectDrawingEqualsAnswer(page, answers);
  const pair = seededPair(seed);
  for (const device of ['router', 'firewall', 'xss'] as const) {
    await expect(nodeLocator(page, manifestDevice(seed, device).entity_id)).toHaveCount(1);
  }
  const bundle = page.locator(`[data-testid="topo-link"][data-key="${pair.key}"]`);
  await expect(bundle, 'one bundle between the router and the firewall').toHaveCount(1);
  await expect(bundle).toHaveAttribute('data-members', '2');
  // The API asked the same question (as the page's role) knows the same devices and links.
  const again = await asRole(ctx, oracleRole(ctx), (api) =>
    api.data<NetworkTopology>('/network/topology'),
  );
  expect(again.nodes.map((n) => n.id).sort()).toEqual(answer.nodes.map((n) => n.id).sort());
  expect(again.links.map((l) => l.id).sort()).toEqual(answer.links.map((l) => l.id).sort());
  await expect(page.getByTestId('topo-counts')).toContainText(String(answer.nodes.length));
  await expect(page.getByTestId('topo-updated')).toBeVisible();
  await expect(page.getByTestId('topo-legend')).toBeVisible();
};

/** 2.13-2: keyboard opens a device and a link in the side panel; the link detail = the API. */
const topologyPanelKeyboard: ViewsCheck = async (ctx) => {
  const { page, seed } = ctx;
  const answers = await openTopology(page);
  const answer = await seededLinkAnswer(answers, seed);
  const pair = seededPair(seed);
  const router = manifestDevice(seed, 'router');
  const node = answer.nodes.find((n) => n.id === router.entity_id);
  if (node === undefined) throw new Error('the router is not on the map');

  await nodeLocator(page, router.entity_id).focus();
  await page.keyboard.press('Enter');
  await expect.poll(() => new URL(page.url()).searchParams.get('node')).toBe(router.entity_id);
  const panel = page.getByTestId('topo-panel');
  await expect(panel.getByTestId('topo-panel-title')).toHaveText(String(node.name));
  await expect
    .poll(async () => {
      const latest = answers.latest()?.nodes.find((n) => n.id === router.entity_id) ?? node;
      const shown = await panel.getByTestId('topo-panel-state').getAttribute('data-state');
      return shown === toTopoNode(latest).state;
    })
    .toBe(true);
  await expect(panel.getByTestId('topo-panel-open')).toHaveAttribute(
    'href',
    `/network/devices/${router.entity_id}`,
  );
  await panel.getByTestId('topo-panel-close').click();
  await expect.poll(() => new URL(page.url()).searchParams.get('node')).toBeNull();

  const detailResponse = page.waitForResponse(
    (r) =>
      r.request().method() === 'GET' &&
      new URL(r.url()).pathname.startsWith(`${API}/network/topology/links/`),
    { timeout: WAIT },
  );
  await page.locator(`[data-testid="topo-link"][data-key="${pair.key}"]`).focus();
  await page.keyboard.press('Enter');
  const response = await detailResponse;
  const linkId = new URL(response.url()).pathname.split('/').pop() ?? '';
  expect(new URL(page.url()).searchParams.get('link')).toBe(linkId);
  const detail = ((await response.json()) as { data: TopologyLinkDetailWire }).data;
  const same = await asRole(ctx, oracleRole(ctx), (api) =>
    api.data<TopologyLinkDetailWire>(`/network/topology/links/${linkId}`),
  );
  expect(same.members.map((m) => m.id).sort()).toEqual(detail.members.map((m) => m.id).sort());
  await expect(panel.getByTestId('topo-link-member')).toHaveCount(detail.members.length);
  expect(detail.members.length, 'two LLDP port pairs').toBe(2);
};

/** 2.13-3: search moves to the device (Enter opens it), problems only; both stay in the URL. */
const topologySearchProblems: ViewsCheck = async (ctx) => {
  const { page, seed } = ctx;
  const router = manifestDevice(seed, 'router');
  const answers = await openTopology(page);
  const search = page.getByTestId('topo-search');
  await search.fill(router.name);
  await expect.poll(() => new URL(page.url()).searchParams.get('q')).toBe(router.name);
  await search.press('Enter');
  await expect.poll(() => new URL(page.url()).searchParams.get('node')).toBe(router.entity_id);
  await expect(page.getByTestId('topo-panel')).toBeVisible();
  await search.fill('no-such-device-e2e');
  await expect(page.getByTestId('topo-search-none')).toBeVisible();
  await search.fill('');

  await page.getByTestId('topo-problems').check();
  await expect.poll(() => new URL(page.url()).searchParams.get('problems')).toBe('1');
  const latest = answers.latest();
  if (latest === undefined) throw new Error('no topology answer');
  const shown = new Set((await shownNodes(page)).map((n) => n.id));
  for (const n of latest.nodes.map(toTopoNode)) {
    if (n.state === 'down') {
      expect(shown.has(n.id), `down device ${n.id} stays with problems only`).toBe(true);
    }
  }
  expect(shown.size).toBeLessThanOrEqual(latest.nodes.length);
  await page.reload();
  await expect(page.getByTestId('topo-problems')).toBeChecked();
};

/** A saved map of the router and the firewall (created as an operator, deleted afterwards). */
export async function withSavedMap(
  ctx: Pick<ViewsCheckContext, 'apiAs' | 'seed'>,
  body: (map: TopologyMapDetail) => Promise<void>,
): Promise<void> {
  const pair = seededPair(ctx.seed);
  const map = await asOperator(ctx, (api) =>
    created<TopologyMapDetail>(api, '/network/topology/maps', {
      name: uniqueName(ctx.seed, 'map'),
      description: 'The router and the firewall of the seed',
      scope: { devices: [pair.router, pair.firewall], include_unmanaged: false },
      layout_mode: 'auto',
      layout: {},
    }),
  );
  try {
    await body(map);
  } finally {
    await asOperator(ctx, async (api) => {
      const now = await api
        .data<TopologyMapDetail>(`/network/topology/maps/${map.id}`)
        .catch(() => null);
      if (now !== null) {
        await api.request('DELETE', `/network/topology/maps/${map.id}`, {
          query: { version: String(now.version) },
        });
      }
    });
  }
}

/** 2.13-4: a saved map draws only its scope, asked by map id; the map choice names it. */
const topologySavedMapScope: ViewsCheck = async (ctx) => {
  await withSavedMap(ctx, async (map) => {
    const { page } = ctx;
    const answers = trackAnswers<NetworkTopology>(
      page,
      `${API}/network/topology`,
      (q) => q.get('map') === map.id,
    );
    await page.goto(`/network/topology/${map.id}`);
    await expectShell(page);
    await answers.first;
    const answer = await expectDrawingEqualsAnswer(page, answers);
    const pair = seededPair(ctx.seed);
    expect(answer.nodes.map((n) => n.id).sort()).toEqual([pair.router, pair.firewall].sort());
    await expect(page.getByTestId('topo-map-select')).toContainText(String(map.name));
    await expect(page.getByTestId('topo-legend')).toBeVisible();
  });
};

/** 2.13-5: an operator moves a device by keyboard and saves with the version; a newer version is
 * not overwritten. */
const topologyEditLayout: ViewsCheck = async (ctx) => {
  await withSavedMap(ctx, async (map) => {
    const { page } = ctx;
    const pair = seededPair(ctx.seed);
    await openTopology(page, `/network/topology/${map.id}`);
    await page.getByTestId('topo-edit').click();
    await nodeLocator(page, pair.router).focus();
    await page.keyboard.press('Shift+ArrowRight');
    const put = page.waitForResponse(
      (r) => r.request().method() === 'PUT' && new URL(r.url()).pathname.endsWith(map.id),
      { timeout: WAIT },
    );
    await page.getByTestId('topo-edit-save').click();
    expect((await put).status()).toBe(200);
    await expect(page.getByTestId('topo-edit-saved')).toBeVisible();
    const saved = await asOperator(ctx, (api) =>
      api.data<TopologyMapDetail>(`/network/topology/maps/${map.id}`),
    );
    expect(saved.version).toBe(map.version + 1);
    expect(saved.layout_mode).toBe('manual');
    expect(Object.keys(saved.layout)).toContain(pair.router);
    expect(saved.scope.devices.slice().sort()).toEqual([pair.router, pair.firewall].sort());

    // Someone else saves first: the screen says so and keeps the other version.
    await page.getByTestId('topo-edit').click();
    await nodeLocator(page, pair.firewall).focus();
    await page.keyboard.press('Shift+ArrowDown');
    await asOperator(ctx, (api) =>
      api.request('PUT', `/network/topology/maps/${map.id}`, {
        body: {
          name: String(saved.name),
          description: 'changed elsewhere',
          scope: saved.scope,
          layout_mode: saved.layout_mode,
          layout: saved.layout,
          version: saved.version,
        },
      }),
    );
    await page.getByTestId('topo-edit-save').click();
    await expect(page.getByTestId('topo-edit-conflict')).toBeVisible();
    const after = await asOperator(ctx, (api) =>
      api.data<TopologyMapDetail>(`/network/topology/maps/${map.id}`),
    );
    expect(after.version).toBe(saved.version + 1);
    expect(String(after.description)).toBe('changed elsewhere');
  });
};

/** 2.13-6: the device header links to its node on the map and says where it is mounted. */
const deviceLocationAndMap: ViewsCheck = async (ctx) => {
  await withFacility(ctx, async (fixture) => {
    const { page, seed } = ctx;
    const router = manifestDevice(seed, 'router');
    await page.goto(`/network/devices/${router.entity_id}`);
    await expectShell(page);
    const rack = page.getByTestId('ndm-device-rack');
    // Other tests may mount the router too: this test's place is the one in its own site.
    const place = rack
      .getByTestId('ndm-device-rack-link')
      .filter({ hasText: String(fixture.site.name) });
    await expect(place).toHaveAttribute(
      'href',
      `/network/facility/racks/${fixture.rack.id}?item=${fixture.routerItem}`,
    );
    await expect(rack).toContainText(String(fixture.site.name));
    await expect(rack).toContainText('U30');
    const locations = await asRole(ctx, oracleRole(ctx), (api) =>
      api.data<{ item_id: string }[]>('/facility/locate', { entity: router.entity_id }),
    );
    expect(locations.map((l) => l.item_id)).toContain(fixture.routerItem);

    const link = page.getByTestId('ndm-device-map-link');
    await expect(link).toHaveAttribute('href', `/network/topology?node=${router.entity_id}`);
    await link.click();
    await expect(page.getByTestId('topo-panel-title')).toHaveText(router.name);
    // The node's location is its first place (another test may have mounted it first).
    await expect(page.getByTestId('topo-panel-location')).toContainText('U');
  });
};

/** 2.13-7: 1366×768 in Korean on the dark theme: fits without a horizontal scroll, every text
 * translated, device strings (the XSS device) as text only. */
const topologyLayoutAndText: ViewsCheck = async (ctx) => {
  const { page, seed } = ctx;
  await page.setViewportSize({ width: 1366, height: 768 });
  await usePreferences(page, { lang: 'ko', theme: 'dark' });
  const answers = await openTopology(page);
  await expectDrawingEqualsAnswer(page, answers);
  await expect(page.getByRole('heading', { level: 1 })).toHaveText(t('topology:page.title', 'ko'));
  await expectNoRawKeys(page, 'topology map (ko)');
  await expectNoHorizontalScroll(page, 'topology map 1366×768');
  const canvas = await page.getByTestId('topo-canvas').boundingBox();
  expect(canvas, 'the map is drawn').not.toBeNull();
  expect((canvas?.x ?? 0) + (canvas?.width ?? 0)).toBeLessThanOrEqual(1366);
  const xss = manifestDevice(seed, 'xss');
  await nodeLocator(page, xss.entity_id).focus();
  await page.keyboard.press('Enter');
  await expect(page.getByTestId('topo-panel')).toBeVisible();
  await expectNoInjection(page, 'topology map with the XSS device');
  await expectNoHorizontalScroll(page, 'topology map with the panel open');
};

export const TOPOLOGY_CHECKS: Readonly<Record<string, ViewsCheck>> = {
  topologyMapEqualsAnswer,
  topologyPanelKeyboard,
  topologySearchProblems,
  topologySavedMapScope,
  topologyEditLayout,
  deviceLocationAndMap,
  topologyLayoutAndText,
  // 2.13-8 and 2.13-9: the map tools (ADR-0011 C-327, required/topologyV2Checks.ts).
  topologyImpactEqualsApi: (ctx) => topologyImpactEqualsApi(ctx),
  topologyEditorUndoLeave: (ctx) => topologyEditorUndoLeave(ctx),
};

// ---------------------------------------------------------------------------------------------
// 2.14 facility checks
// ---------------------------------------------------------------------------------------------

/** 2.14-1: the site tree = the sites answer; a chosen room shows its floor plan and its link. */
const facilityOverviewTree: ViewsCheck = async (ctx) => {
  await withFacility(ctx, async (fixture) => {
    const { page } = ctx;
    const answers = trackAnswers<FacilitySite[]>(page, `${API}/facility/sites`);
    await page.goto(`/network/facility?room=${fixture.room.id}`);
    await expectShell(page);
    await answers.first;
    await expect
      .poll(
        async () => {
          const latest = answers.latest() ?? [];
          const shown = await page
            .getByTestId('facility-site')
            .evaluateAll((els) => els.map((e) => e.getAttribute('data-id') ?? ''));
          return JSON.stringify(shown.sort()) === JSON.stringify(latest.map((s) => s.id).sort());
        },
        { message: 'the tree lists the sites of the answer', timeout: WAIT },
      )
      .toBe(true);
    const site = page.locator(`[data-testid="facility-site"][data-id="${fixture.site.id}"]`);
    await expect(site.getByTestId('facility-room-link')).toContainText('Room 1');
    const preview = page.getByTestId('facility-preview');
    await expect(preview.getByTestId('facility-open-room')).toHaveAttribute(
      'href',
      `/network/facility/rooms/${fixture.room.id}`,
    );
    await expect(preview.getByTestId('floor-rack')).toHaveCount(2);
  });
};

/** 2.14-2: the room's floor plan = the room answer (racks, states); a rack opens beside it. */
const facilityRoomPlan: ViewsCheck = async (ctx) => {
  await withFacility(ctx, async (fixture) => {
    const { page } = ctx;
    const answers = trackAnswers<FacilityRoom>(page, `${API}/facility/rooms/${fixture.room.id}`);
    await page.goto(`/network/facility/rooms/${fixture.room.id}`);
    await expectShell(page);
    await answers.first;
    await expect
      .poll(
        async () => {
          const latest = answers.latest();
          const shown = await page
            .getByTestId('floor-rack')
            .evaluateAll((els) =>
              els.map(
                (e) => `${e.getAttribute('data-id') ?? ''}:${e.getAttribute('data-health') ?? ''}`,
              ),
            );
          const expected = (latest?.racks ?? []).map((r) => `${r.id}:${healthOf(r.status)}`);
          return JSON.stringify(shown.sort()) === JSON.stringify(expected.sort());
        },
        { message: 'the racks and their states = the room answer', timeout: WAIT },
      )
      .toBe(true);
    await expect(page.getByTestId('facility-room-name')).toHaveText('Room 1');
    await page.locator(`[data-testid="floor-rack"][data-id="${fixture.rack.id}"]`).click();
    await expect.poll(() => new URL(page.url()).searchParams.get('rack')).toBe(fixture.rack.id);
    const side = page.getByTestId('facility-rack-side');
    await expect(side.getByTestId('facility-open-rack')).toHaveAttribute(
      'href',
      `/network/facility/racks/${fixture.rack.id}`,
    );
    await expect(side.getByTestId('rack-item')).not.toHaveCount(0);
  });
};

/** 2.14-3: the rack elevation = the rack answer (items, U, states), the item panel and ports. */
const facilityRackElevation: ViewsCheck = async (ctx) => {
  await withFacility(ctx, async (fixture) => {
    const { page, seed } = ctx;
    const answers = trackAnswers<FacilityRack>(page, `${API}/facility/racks/${fixture.rack.id}`);
    await page.goto(`/network/facility/racks/${fixture.rack.id}?item=${fixture.routerItem}`);
    await expectShell(page);
    await answers.first;
    await expect
      .poll(
        async () => {
          const latest = answers.latest();
          const shown = await page
            .getByTestId('rack-item')
            .evaluateAll((els) =>
              els.map(
                (e) =>
                  `${e.getAttribute('data-id') ?? ''}:${e.getAttribute('data-u-start') ?? ''}:${e.getAttribute('data-health') ?? ''}`,
              ),
            );
          const expected = (latest?.items ?? []).map(
            (i) =>
              `${i.id}:${String(i.u_start)}:${i.target === 'entity' ? healthOf(i.status) : 'empty'}`,
          );
          return JSON.stringify([...new Set(shown)].sort()) === JSON.stringify(expected.sort());
        },
        { message: 'the items, their U and states = the rack answer', timeout: WAIT },
      )
      .toBe(true);
    const item = page.getByTestId('facility-item');
    await expect(item).toContainText(manifestDevice(seed, 'router').name);
    await expect(item.getByTestId('facility-item-units')).toContainText('U30');
    await expect(item.getByTestId('facility-item-open')).toHaveAttribute(
      'href',
      `/network/devices/${manifestDevice(seed, 'router').entity_id}`,
    );
    await expect(page.getByTestId('port-cell').first()).toBeVisible({ timeout: WAIT });
  });
};

/** Fills a facility form field (`<form test id>-<key>`). */
async function fill(page: Page, form: string, key: string, value: string): Promise<void> {
  await page.getByTestId(`${form}-${key}`).fill(value);
}

/** 2.14-4: an operator builds a site, a room and a rack and mounts the router through the
 * screens; what the screens show = the API. The room and the rack are edit sessions (ADR-0011
 * C-328): the rack is drawn and the device mounted in a draft, each saved with one batch call. */
const facilityCreateAndMount: ViewsCheck = async (ctx) => {
  const { page, seed } = ctx;
  const router = manifestDevice(seed, 'router');
  const siteName = uniqueName(seed, 'site');
  let siteId: string | null = null;
  try {
    await page.goto('/network/facility');
    await expectShell(page);
    await page.getByTestId('facility-add-site').click();
    await fill(page, 'facility-site-form', 'name', siteName);
    const siteResponse = page.waitForResponse(
      (r) =>
        r.request().method() === 'POST' && new URL(r.url()).pathname === `${API}/facility/sites`,
    );
    await page.getByTestId('facility-site-form-save').click();
    siteId = ((await (await siteResponse).json()) as { data: FacilitySite }).data.id;

    await page
      .locator(`[data-testid="facility-site"][data-id="${siteId}"]`)
      .getByTestId('facility-add-room')
      .click();
    await fill(page, 'facility-room-form', 'name', 'Room 1');
    const roomResponse = page.waitForResponse(
      (r) =>
        r.request().method() === 'POST' && new URL(r.url()).pathname === `${API}/facility/rooms`,
    );
    await page.getByTestId('facility-room-form-save').click();
    const roomId = ((await (await roomResponse).json()) as { data: FacilityRoom }).data.id;
    await expect.poll(() => new URL(page.url()).searchParams.get('room')).toBe(roomId);
    await page.getByTestId('facility-preview').getByTestId('facility-open-room').click();
    await expect.poll(() => new URL(page.url()).pathname).toBe(`/network/facility/rooms/${roomId}`);

    // The room's edit session: draw one rack (1 × 2 cells) with the rack tool, save once.
    const editor = await openRoomEditor(page, roomId);
    await page.getByTestId('facility-tool-rack').click();
    await dragCells(page, editor, [1, 1], [1, 2]);
    const roomSaved = await saveOnce(page, roomId);
    const rackId = roomSaved.created.find((c) => c.target === 'rack')?.id;
    expect(rackId, 'the batch created the drawn rack').toBeDefined();
    if (rackId === undefined) return;
    await page.getByTestId('facility-edit-done').click();
    await page.locator(`[data-testid="floor-rack"][data-id="${rackId}"]`).click();
    await page.getByTestId('facility-rack-side').getByTestId('facility-open-rack').click();
    await expect.poll(() => new URL(page.url()).pathname).toBe(`/network/facility/racks/${rackId}`);

    // The rack's edit session: mount the router found by name in the draft, save once.
    await page.getByTestId('facility-edit').click();
    await page.getByTestId('facility-add-item').click();
    const form = page.getByTestId('facility-item-form');
    await form.getByTestId('facility-entity-search').fill(router.name);
    await form
      .locator(`[data-testid="facility-entity-choice"][data-id="${router.entity_id}"]`)
      .click();
    await fill(page, 'facility-item-form', 'u_start', '20');
    await fill(page, 'facility-item-form', 'u_size', '2');
    await page.getByTestId('facility-item-form-save').click();
    await expect(form).toBeHidden();
    const rackBatch = `${API}/facility/racks/${rackId}/batch`;
    const itemResponse = page.waitForResponse(
      (r) => r.request().method() === 'POST' && new URL(r.url()).pathname === rackBatch,
    );
    await page.getByTestId('facility-save').click();
    expect((await itemResponse).status(), 'the rack batch is accepted').toBe(200);
    await expect(page.getByTestId('facility-saved')).toBeVisible();
    await page.getByTestId('facility-edit-done').click();

    const rack = await asOperator(ctx, (api) =>
      api.data<FacilityRack>(`/facility/racks/${rackId}`),
    );
    const mounted = rack.items.find((i) => i.entity?.id === router.entity_id);
    expect(mounted, 'the router is mounted').toBeDefined();
    expect(mounted?.u_start).toBe(20);
    expect(mounted?.u_size).toBe(2);
    const block = page.locator(`[data-testid="rack-item"][data-id="${mounted?.id ?? ''}"]`).first();
    await expect(block).toHaveAttribute('data-health', healthOf(mounted?.status ?? null));
    await expect(block).toContainText(router.name);
    // The room shows the rack's state from the API too.
    await page.getByTestId('facility-rack-room').click();
    const room = await asOperator(ctx, (api) =>
      api.data<FacilityRoom>(`/facility/rooms/${roomId}`),
    );
    const cell = room.racks.find((r) => r.id === rackId);
    await expect(page.locator(`[data-testid="floor-rack"][data-id="${rackId}"]`)).toHaveAttribute(
      'data-health',
      healthOf(cell?.status ?? null),
    );
  } finally {
    if (siteId !== null) {
      const id = siteId;
      await asOperator(ctx, (api) => deleteSite(api, id));
    }
  }
};

/** 2.14-5: CSV import: the check (dry run) lists each row's action and reason = the answer; the
 * import applies it. */
const facilityImportCsv: ViewsCheck = async (ctx) => {
  const { page, seed } = ctx;
  const firewall = manifestDevice(seed, 'firewall');
  const siteName = uniqueName(seed, 'import');
  const csv = [
    'site,room,rack,u_start,u_size,face,entity,label,kind',
    `${siteName},Hall,K01,10,1,front,${firewall.name},,device`,
    `${siteName},Hall,K01,12,1,front,no-such-device-e2e,,device`,
    `${siteName},Hall,K01,14,1,front,,Patch,patch_panel`,
  ].join('\n');
  try {
    await page.goto('/network/facility');
    await expectShell(page);
    await page.getByTestId('facility-import-open').click();
    await page.getByTestId('facility-import-csv').fill(csv);
    const dry = page.waitForResponse(
      (r) =>
        r.request().method() === 'POST' && new URL(r.url()).pathname === `${API}/facility/import`,
    );
    await page.getByTestId('facility-import-check').click();
    const checked = ((await (await dry).json()) as { data: FacilityImportResult }).data;
    expect(checked.dry_run).toBe(true);
    expect(checked.results.map((r) => r.action)).toEqual(['create', 'error', 'create']);
    expect(checked.results[1]?.reason).toBe('entity_not_found');
    const rows = page.getByTestId('facility-import-row');
    await expect(rows).toHaveCount(3);
    expect(await rows.evaluateAll((els) => els.map((e) => e.getAttribute('data-action')))).toEqual([
      'create',
      'error',
      'create',
    ]);
    await expect(rows.nth(1)).toContainText(t('topology:facility.import.reasons.entity_not_found'));
    // Nothing was written by the check.
    const before = await asOperator(ctx, (api) => api.data<FacilitySite[]>('/facility/sites'));
    expect(before.some((s) => String(s.name) === siteName)).toBe(false);

    const apply = page.waitForResponse(
      (r) =>
        r.request().method() === 'POST' && new URL(r.url()).pathname === `${API}/facility/import`,
    );
    await page.getByTestId('facility-import-apply').click();
    const applied = ((await (await apply).json()) as { data: FacilityImportResult }).data;
    expect(applied.dry_run).toBe(false);
    expect(applied.created).toBe(2);
    expect(applied.failed).toBe(1);
    await expect(page.getByTestId('facility-import-summary')).toBeVisible();
    const after = await asOperator(ctx, (api) => api.data<FacilitySite[]>('/facility/sites'));
    const site = after.find((s) => String(s.name) === siteName);
    expect(site, 'the import made the site').toBeDefined();
    expect(site?.rooms.map((r) => String(r.name))).toEqual(['Hall']);
  } finally {
    await asOperator(ctx, async (api) => {
      const sites = await api.data<FacilitySite[]>('/facility/sites');
      const site = sites.find((s) => String(s.name) === siteName);
      if (site !== undefined) await deleteSite(api, site.id);
    });
  }
};

/** A dashboard of the four view widgets (one rack of the widget deleted), deleted afterwards. */
export async function withViewsDashboard(
  ctx: Pick<ViewsCheckContext, 'apiAs' | 'seed'>,
  fixture: FacilityFixture,
  body: (dashboardId: string, goneRack: string) => Promise<void>,
): Promise<void> {
  const goneRack = '7e0a0000-0000-4000-8000-00000000dead';
  const id = await asOperator(ctx, async (api) => {
    const response = await api.request<{ data: { dashboard_id: string } }>('POST', '/dashboards', {
      body: {
        title: uniqueName(ctx.seed, 'network operations'),
        visibility: 'shared',
        definition: {
          version: 1,
          variables: { apps: [ctx.seed.primary_app_id], env: null, instance: null },
          widgets: [
            {
              id: 'map',
              type: 'network_topology',
              title: 'Topology',
              x: 0,
              y: 0,
              w: 6,
              h: 4,
              options: { map: 'all', labels: 'auto', problems_only: false },
            },
            {
              id: 'room',
              type: 'facility_room',
              title: 'Room',
              x: 6,
              y: 0,
              w: 6,
              h: 4,
              options: { room: fixture.room.id },
            },
            {
              id: 'racks',
              type: 'facility_rack',
              title: 'Racks',
              x: 0,
              y: 4,
              w: 6,
              h: 6,
              options: { racks: [fixture.rack.id, goneRack], face: 'front' },
            },
            {
              id: 'grid',
              type: 'status_grid',
              title: 'Devices',
              x: 6,
              y: 4,
              w: 6,
              h: 3,
              options: { kind: 'network_device', sort: 'problems_first' },
            },
          ],
        },
      },
    });
    const created = response.body?.data.dashboard_id;
    if (created === undefined) throw new Error('POST /dashboards: no dashboard_id');
    return created;
  });
  try {
    await body(id, goneRack);
  } finally {
    await asOperator(ctx, (api) =>
      api.request('DELETE', `/dashboards/${id}`, { expect: [200, 204, 404] }),
    );
  }
}

function widget(page: Page, id: string): Locator {
  return page.locator(`[data-testid="cdash-widget"][data-widget-id="${id}"]`);
}

/** The four view widgets of a dashboard show what the API answers (page or TV board). */
async function expectViewWidgets(
  ctx: ViewsCheckContext,
  fixture: FacilityFixture,
  scope: Locator,
): Promise<void> {
  const { seed } = ctx;
  const [topology, room, grid] = await asRole(
    ctx,
    oracleRole(ctx),
    async (api) =>
      [
        await api.data<NetworkTopology>('/network/topology'),
        await api.data<FacilityRoom>(`/facility/rooms/${fixture.room.id}`),
        await api.data<StatusGrid>('/status-grid', {
          kind: 'network_device',
          sort: 'problems_first',
        }),
      ] as const,
  );
  const map = scope.getByTestId('cdash-topology');
  await expect(map.getByTestId('topo-node').first()).toBeVisible({ timeout: WAIT });
  const shown = await shownNodes(map);
  const known = new Set(topology.nodes.map((n) => n.id));
  for (const device of ['router', 'firewall'] as const) {
    const id = manifestDevice(seed, device).entity_id;
    expect(
      shown.some((n) => n.id === id),
      `${device} on the topology widget`,
    ).toBe(true);
  }
  expect(shown.filter((n) => !known.has(n.id))).toEqual([]);
  await expect(scope.getByTestId('cdash-room').getByTestId('floor-rack')).toHaveCount(
    room.racks.length,
  );
  const racks = scope.getByTestId('cdash-racks');
  await expect(racks.getByTestId('cdash-widget-deleted-rack')).toBeVisible({ timeout: WAIT });
  await expect(racks.getByTestId('rack-item').first()).toBeVisible({ timeout: WAIT });
  const tiles = await scope
    .getByTestId('status-tile')
    .evaluateAll((els) => els.map((e) => e.getAttribute('data-id') ?? ''));
  const answered = new Set(grid.tiles.map((tile) => tile.entity_id));
  expect(tiles.filter((id) => !answered.has(id))).toEqual([]);
  for (const device of ['router', 'firewall', 'xss'] as const) {
    expect(tiles, `${device} on the status board`).toContain(
      manifestDevice(seed, device).entity_id,
    );
  }
}

/** 2.14-6: the four view widgets show the API's answers; a deleted rack reads "Deleted". */
const facilityWidgets: ViewsCheck = async (ctx) => {
  await withFacility(ctx, async (fixture) => {
    await withViewsDashboard(ctx, fixture, async (dashboardId) => {
      const { page } = ctx;
      await page.goto(`/dashboards/${dashboardId}`);
      await expectShell(page);
      await expect(widget(page, 'map')).toBeVisible({ timeout: WAIT });
      await expectViewWidgets(ctx, fixture, page.locator('main'));
      await expect(widget(page, 'racks').getByTestId('cdash-widget-deleted-rack')).toContainText(
        t('dashboards:widget.deleted.title'),
      );
    });
  });
};

/** 2.14-7: TV mode: full screen without the shell, a clock and the last update, the same widgets;
 * the dashboard rotation of /dashboards/tv names the board. */
const facilityTvMode: ViewsCheck = async (ctx) => {
  await withFacility(ctx, async (fixture) => {
    await withViewsDashboard(ctx, fixture, async (dashboardId) => {
      const { page } = ctx;
      await page.goto(`/dashboards/${dashboardId}?tv=1`);
      const board = page.getByTestId('tv-board');
      await expect(board).toBeVisible({ timeout: WAIT });
      await expect(board).toHaveAttribute('data-dashboard', dashboardId);
      await expect(page.getByTestId('topbar')).toHaveCount(0);
      await expect(page.getByTestId('tv-clock')).toBeVisible();
      await expect(page.getByTestId('tv-updated')).toBeVisible({ timeout: WAIT });
      await expectViewWidgets(ctx, fixture, board);
      await page.goto(`/dashboards/tv?ids=${dashboardId}&interval=60`);
      await expect(page.getByTestId('tv-board')).toHaveAttribute('data-dashboard', dashboardId, {
        timeout: WAIT,
      });
      await expect(page.getByTestId('tv-clock')).toBeVisible();
    });
  });
};

/** 2.14-8: 1366×768 in Korean on the dark theme: the room and the rack fit without a horizontal
 * scroll, every text translated, names as text. */
const facilityLayoutAndText: ViewsCheck = async (ctx) => {
  await withFacility(ctx, async (fixture) => {
    const { page } = ctx;
    await page.setViewportSize({ width: 1366, height: 768 });
    await usePreferences(page, { lang: 'ko', theme: 'dark' });
    await page.goto(`/network/facility/rooms/${fixture.room.id}?rack=${fixture.rack.id}`);
    await expectShell(page);
    await expect(page.getByTestId('facility-rack-side')).toBeVisible({ timeout: WAIT });
    await expectNoRawKeys(page, 'room (ko)');
    await expectNoHorizontalScroll(page, 'room 1366×768');
    await page.goto(`/network/facility/racks/${fixture.rack.id}?item=${fixture.routerItem}`);
    await expect(page.getByTestId('facility-item')).toBeVisible({ timeout: WAIT });
    await expectNoRawKeys(page, 'rack (ko)');
    await expectNoHorizontalScroll(page, 'rack 1366×768');
    await page.goto('/network/facility');
    await expect(page.getByRole('heading', { level: 1 })).toHaveText(
      t('topology:facility.page.title', 'ko'),
    );
    await expectNoRawKeys(page, 'facilities (ko)');
    await expectNoHorizontalScroll(page, 'facilities 1366×768');
    await expectNoInjection(page, 'facilities');
  });
};

export const FACILITY_CHECKS: Readonly<Record<string, ViewsCheck>> = {
  facilityOverviewTree,
  facilityRoomPlan,
  facilityRackElevation,
  facilityCreateAndMount,
  facilityImportCsv,
  facilityWidgets,
  facilityTvMode,
  facilityLayoutAndText,
};
