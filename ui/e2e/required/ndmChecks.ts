// SPDX-License-Identifier: Apache-2.0
//
// Checks of the network device screens (ADR-0011 C-307, docs/24 §12, docs/05 §2.12 proposal): the
// named checks of required/ndm.yaml (T-E2E-ndm-40 .. 52) and the helpers of specs/network.spec.ts
// (T-E2E-ndm-1 .. 18, T-SEC-120a (E2E)). The devices are the snmpsim containers of the stack seed
// (e2e/stack/seed/ndmDevices.ts, manifest `ndm`): a router over SNMPv3, a firewall over SNMPv2c
// that sent the seed's traps and a device whose recording carries the XSS seed strings.
//
// Every value on a screen is compared with what the real server said in the same test: the answer
// the page itself received (page.waitForResponse armed before the navigation, or the latest answer
// of a refreshing list) and the API asked the same question again (same path and query) as the
// page's role; never with fixed numbers. Values that move between two polls (CPU, rates, last poll
// time) are not compared; states, names, addresses, counts, identities and order are.
import { expect, type Locator, type Page, type Response, type TestInfo } from '@playwright/test';

import type {
  NetworkCredential,
  NetworkDeviceDetail,
  NetworkDeviceRow,
  NetworkDeviceSettings,
  NetworkEvent,
  NetworkHardware,
  NetworkInterface,
  NetworkInterfaceDetail,
  NetworkMonitoring,
  NetworkNeighbor,
  NetworkProfiles,
  NetworkSummary,
  NetworkTrap,
  NetworkTrapDetail,
  NetworkTrapSettings,
} from '../../src/api/network';
import { addressText, hardwareTree } from '../../src/features/network/model';
import { devicePath, interfacePath } from '../../src/features/network/paths';
import { MISSING_DASH } from '../../src/utils/missing';
import { t } from '../fixtures/i18n';
import { expectShell, horizontalOverflow } from '../fixtures/ui';
import { INJECTED_SELECTOR, XSS_MARKER } from '../fixtures/xssSeed';
import type { ApiSession } from '../stack/api';
import {
  manifestDevice,
  manifestNdm,
  manifestTraps,
  type ManifestNdmDevice,
  type Role,
  type SeedManifest,
} from '../stack/manifest';
import { targetsDir } from '../stack/paths';
import { snmpSecrets, TRAP_OIDS, XSS_DEVICE_STRINGS } from '../stack/seed/ndmDevices';

/** The check context of checks.ts (structurally; this file does not import it). */
export interface NdmCheckContext {
  readonly page: Page;
  readonly seed: SeedManifest;
  readonly testInfo: TestInfo;
  readonly apiAs: (role: Role) => Promise<ApiSession>;
  readonly role: Role | null;
}

type NdmCheck = (ctx: NdmCheckContext) => Promise<void>;

const API = '/api/v1';
const WAIT = 60_000;
/** Links of devices down now above the table (NetworkListPage DOWN_LINKS_SHOWN). */
export const DOWN_LINKS_SHOWN = 8;
/** The overview tab's busiest interfaces and latest events (deviceTabs OVERVIEW_TOP/EVENTS). */
export const OVERVIEW_TOP = 5;
export const OVERVIEW_EVENTS = 8;
/** The events tab's page (NETWORK_EVENTS_MAX of src/api/network.ts). */
export const EVENTS_LIMIT = 500;
/** The device charts of the overview tab (deviceTabs OverviewTab). */
export const DEVICE_CHARTS = ['cpu', 'memory', 'response', 'ping'] as const;
/** The device tabs every role sees (settings is the administrators'). */
export const VIEWER_DEVICE_TABS = [
  'overview',
  'interfaces',
  'ports',
  'hardware',
  'connection',
  'events',
  'metrics',
  'collection',
] as const;
/** The metric the metrics tab opens on (deviceTabs DEFAULT_DEVICE_METRIC). */
export const DEFAULT_DEVICE_METRIC = 'snmp_device_response_ms';

// ---------------------------------------------------------------------------------------------
// Answers
// ---------------------------------------------------------------------------------------------

/**
 * Resolves with the page's answer of `<method> <pathname>` whose query satisfies `match`, asked
 * from now on. A request the page sent before (the required engine opens the item's route, then a
 * check navigates again) is not the answer: its document may be gone with its body. The body is
 * read here, so the answer stays readable after a later navigation.
 */
export function answerOf(
  page: Page,
  pathname: string,
  match: (query: URLSearchParams) => boolean = () => true,
  method = 'GET',
): Promise<Response> {
  const since = Date.now();
  return page.waitForResponse(
    async (r) => {
      if (r.request().method() !== method || r.request().timing().startTime < since) {
        return false;
      }
      const url = new URL(r.url());
      if (url.pathname !== pathname || !match(url.searchParams)) {
        return false;
      }
      return r.body().then(
        () => true,
        () => false,
      );
    },
    { timeout: WAIT },
  );
}

/** The `data` of an enveloped answer the page received (status 200). */

export async function dataOf<T>(response: Response): Promise<T> {
  expect(response.status(), `${new URL(response.url()).pathname}: status`).toBe(200);
  return ((await response.json()) as { data: T }).data;
}

/** The API asked the page's question again: the same path and query, as `api`'s role. */

export async function sameQuestion<T>(api: ApiSession, response: Response): Promise<T> {
  const url = new URL(response.url());
  const query: Record<string, string> = {};
  url.searchParams.forEach((value, key) => {
    query[key] = value;
  });
  return api.data<T>(url.pathname, query);
}

/**
 * The answers of a refreshing GET (the list refreshes every 15 seconds): the first and the latest
 * one the page received, so a comparison retried with expect.poll compares with what the page
 * shows now.
 */
export interface Answers<T> {
  readonly first: Promise<T>;
  latest(): T | undefined;
  stop(): void;
}

export function trackAnswers<T>(
  page: Page,
  pathname: string,
  match: (query: URLSearchParams) => boolean = () => true,
): Answers<T> {
  let last: T | undefined;
  let seen: (value: T) => void = () => undefined;
  const first = new Promise<T>((resolve, reject) => {
    const timer = setTimeout(() => {
      reject(new Error(`the page asked GET ${pathname} no question in ${String(WAIT)} ms`));
    }, WAIT);
    seen = (value) => {
      clearTimeout(timer);
      resolve(value);
    };
  });
  const listener = (r: Response): void => {
    const url = new URL(r.url());
    if (r.request().method() !== 'GET' || url.pathname !== pathname || !match(url.searchParams)) {
      return;
    }
    if (r.status() !== 200) {
      return;
    }
    r.json()
      .then((body: unknown) => {
        last = (body as { data: T }).data;
        seen(last);
      })
      .catch(() => undefined);
  };
  page.on('response', listener);
  return {
    first,
    latest: () => last,
    stop: () => {
      page.off('response', listener);
    },
  };
}

// ---------------------------------------------------------------------------------------------
// Page helpers
// ---------------------------------------------------------------------------------------------

/** Body rows of a DataTable inside `container`. */
export function rowsOf(container: Locator): Locator {
  return container.locator('tbody tr[data-row-key]');
}

export async function rowKeys(container: Locator): Promise<string[]> {
  return rowsOf(container).evaluateAll((rows) =>
    rows.map((row) => row.getAttribute('data-row-key') ?? ''),
  );
}

/** The cell of `column` in a DataTable row. */
export function cellOf(row: Locator, column: string): Locator {
  return row.locator(`td[data-column="${column}"]`);
}

/** The role the oracle asks the API as: the page's role (anonymous never reaches these screens). */
export function oracleRole(ctx: Pick<NdmCheckContext, 'role'>): Role {
  return ctx.role ?? 'viewer';
}

/** `from`/`to` of an absolute range around the seed's traps, ending now (ISO, for URLs). */
export function trapRange(seed: SeedManifest): { from: string; to: string } {
  const sent = Date.parse(manifestTraps(seed).sent_at);
  return {
    from: new Date(sent - 5 * 60_000).toISOString(),
    to: new Date(Math.max(Date.now(), sent + 90_000)).toISOString(),
  };
}

/** `from`/`to` from before the devices were registered until now (ISO, for URLs). */
export function deviceRange(seed: SeedManifest): { from: string; to: string } {
  return {
    from: new Date(Date.parse(manifestNdm(seed).ready_at) - 30 * 60_000).toISOString(),
    to: new Date().toISOString(),
  };
}

/** Chooses an option of a shared Segmented control (radio group) by its text. */
export async function chooseSegment(page: Page, testId: string, text: string): Promise<void> {
  const option = page.getByTestId(testId).getByRole('radio', { name: text, exact: true });
  await option.click();
  await expect(option).toHaveAttribute('aria-checked', 'true');
}

/** No horizontal page scroll (docs/15 §13). */
export async function expectNoHorizontalScroll(page: Page, where: string): Promise<void> {
  const { scrollWidth, clientWidth } = await horizontalOverflow(page);
  expect(
    scrollWidth,
    `${where}: scrollWidth <= clientWidth (${String(clientWidth)})`,
  ).toBeLessThanOrEqual(clientWidth);
}

/**
 * Device strings render as text only (SEC-124 (2)): no element or attribute exists that only
 * parsing them as markup could create, no title attribute carries them, nothing ran.
 */
export async function expectNoInjection(page: Page, where: string): Promise<void> {
  await expect(page.locator(INJECTED_SELECTOR), `${where}: injected elements`).toHaveCount(0);
  await expect(page.locator('[title*="xss" i]'), `${where}: title attributes`).toHaveCount(0);
  const ran = await page.evaluate(
    (marker) => (window as unknown as Record<string, unknown>)[marker] ?? null,
    XSS_MARKER,
  );
  expect(ran, `${where}: window.${XSS_MARKER}`).toBeNull();
}

// ---------------------------------------------------------------------------------------------
// The list /network (docs/24 §12.2)
// ---------------------------------------------------------------------------------------------

export interface ListAnswers {
  readonly summary: Answers<NetworkSummary>;
  readonly devices: Answers<NetworkDeviceRow[]>;
  readonly devicesAnswer: Response;
}

/** Opens the list (`search` = `?…`) and waits until it shows its first answers. */
export async function openNetworkList(page: Page, search = ''): Promise<ListAnswers> {
  const summary = trackAnswers<NetworkSummary>(page, `${API}/network/summary`);
  const devices = trackAnswers<NetworkDeviceRow[]>(page, `${API}/network/devices`);
  const devicesWait = answerOf(page, `${API}/network/devices`);
  await page.goto(`/network/devices${search}`);
  await expectShell(page);
  const [devicesAnswer] = await Promise.all([devicesWait, summary.first, devices.first]);
  await expect(page.getByTestId('ndm-list-page')).toHaveAttribute('data-state', /^(ready|empty)$/, {
    timeout: WAIT,
  });
  return { summary, devices, devicesAnswer };
}

/** The tiles of the summary and their values (SummaryTiles). */
export function summaryTiles(summary: NetworkSummary): [string, number | null][] {
  return [
    ['devices', summary.devices_total],
    ['down', summary.devices_by_state.down ?? 0],
    ['unresponsive', summary.devices_by_state.unresponsive ?? 0],
    ['critical-links', summary.critical_links_down],
    ['collection-errors', summary.collection_errors],
    ['traps', summary.traps_1h],
  ];
}

async function tileMismatches(page: Page, summary: NetworkSummary): Promise<string[]> {
  const out: string[] = [];
  for (const [id, value] of summaryTiles(summary)) {
    const shown = await page.getByTestId(`ndm-tile-${id}`).getAttribute('data-value');
    const want = value === null ? 'null' : String(value);
    if (shown !== want) {
      out.push(`tile ${id}: shown ${String(shown)}, answered ${want}`);
    }
  }
  return out;
}

/** The tiles show the summary the page received last (it refreshes every 15 seconds). */
export async function expectTilesEqualAnswer(page: Page, list: ListAnswers): Promise<void> {
  const first = await list.summary.first;
  await expect
    .poll(() => tileMismatches(page, list.summary.latest() ?? first), { timeout: 30_000 })
    .toEqual([]);
}

/** What one device row shows (the default columns), as the oracle reads it from the answer. */
function rowText(row: NetworkDeviceRow): { name: string; address: string; interfaces: string } {
  return {
    name: String(row.name),
    address: addressText(row.address, row.port),
    interfaces:
      row.interfaces_total === 0
        ? MISSING_DASH
        : t('network:list.interfacesUp', 'en', {
            up: String(row.interfaces_up),
            total: String(row.interfaces_total),
          }),
  };
}

async function deviceRowMismatches(page: Page, devices: NetworkDeviceRow[]): Promise<string[]> {
  const list = page.getByTestId('ndm-list');
  const keys = await rowKeys(list);
  const want = devices.map((d) => d.entity_id);
  if (keys.join(',') !== want.join(',')) {
    return [`rows ${keys.join(',')} != answer ${want.join(',')}`];
  }
  const out: string[] = [];
  for (const [i, device] of devices.entries()) {
    const row = rowsOf(list).nth(i);
    const text = rowText(device);
    const state = await row.getAttribute('data-state');
    if (state !== device.state) out.push(`${text.name}: state ${String(state)} != ${device.state}`);
    const name = (await row.getByTestId('ndm-row-link').innerText()).trim();
    if (name !== text.name) out.push(`${device.entity_id}: name ${name} != ${text.name}`);
    const address = (await cellOf(row, 'address').innerText()).trim();
    if (address !== text.address) out.push(`${text.name}: address ${address} != ${text.address}`);
    const interfaces = (await cellOf(row, 'interfaces').innerText()).trim();
    if (interfaces !== text.interfaces) {
      out.push(`${text.name}: interfaces ${interfaces} != ${text.interfaces}`);
    }
    const href = await row.getByTestId('ndm-row-link').getAttribute('href');
    if (href === null || !href.startsWith(devicePath(device.entity_id))) {
      out.push(`${text.name}: link ${String(href)}`);
    }
    const collection = await row.getByTestId('ndm-row-collection').count();
    if (collection !== (device.collection === 'critical' ? 1 : 0)) {
      out.push(`${text.name}: collection pill ${String(collection)} for ${device.collection}`);
    }
  }
  return out;
}

/** The table rows are the devices answer the page received last, in its order. */
export async function expectRowsEqualAnswer(page: Page, list: ListAnswers): Promise<void> {
  const first = await list.devices.first;
  await expect
    .poll(() => deviceRowMismatches(page, list.devices.latest() ?? first), { timeout: 30_000 })
    .toEqual([]);
}

/** 2.12-1: the tiles = the summary answer; down and not-answering tiles filter the table. */
const ndmSummaryTiles: NdmCheck = async (ctx) => {
  const { page, seed } = ctx;
  const list = await openNetworkList(page);
  await expectTilesEqualAnswer(page, list);
  const summary = await list.summary.first;
  const api = await ctx.apiAs(oracleRole(ctx));
  const again = await api.data<NetworkSummary>('/network/summary');
  expect(again.devices_total, 'devices: the same question to the API').toBe(summary.devices_total);
  for (const device of manifestNdm(seed).devices) {
    expect(
      (await list.devices.first).map((d) => d.entity_id),
      `the seeded device ${device.name} is listed`,
    ).toContain(device.entity_id);
  }
  // The seed turned trap reception on: the traps tile counts (it says "Off" only when it is off).
  expect(summary.traps_1h, 'traps in the last hour with reception on').not.toBeNull();
  // Down devices now: the first DOWN_LINKS_SHOWN as links, or no block at all.
  const down = summary.down_devices.slice(0, DOWN_LINKS_SHOWN);
  if (down.length === 0) {
    await expect(page.getByTestId('ndm-down-now')).toHaveCount(0);
  } else {
    await expect(page.getByTestId('ndm-down-link')).toHaveText(down.map((d) => String(d.name)));
  }
  // The down tile filters the table (state=down in the URL and the question), again clears it.
  const filtered = answerOf(page, `${API}/network/devices`, (q) => q.get('state') === 'down');
  await page.getByTestId('ndm-tile-down').click();
  await expect.poll(() => new URL(page.url()).searchParams.get('state')).toBe('down');
  await expect(page.getByTestId('ndm-tile-down')).toHaveAttribute('aria-pressed', 'true');
  const rows = await dataOf<NetworkDeviceRow[]>(await filtered);
  expect(
    rows.every((r) => r.state === 'down'),
    'state=down answer',
  ).toBe(true);
  await expect
    .poll(() => rowKeys(page.getByTestId('ndm-list')))
    .toEqual(rows.map((r) => r.entity_id));
  await page.getByTestId('ndm-tile-down').click();
  await expect.poll(() => new URL(page.url()).searchParams.get('state') ?? 'all').toBe('all');
  await expect(page.getByTestId('ndm-tile-down')).toHaveAttribute('aria-pressed', 'false');
  list.summary.stop();
  list.devices.stop();
};

/** 2.12-2: the table = the devices answer, worst first; sort and search live in the URL. */
const ndmDeviceTable: NdmCheck = async (ctx) => {
  const { page, seed } = ctx;
  const list = await openNetworkList(page);
  await expectRowsEqualAnswer(page, list);
  const api = await ctx.apiAs(oracleRole(ctx));
  const first = await list.devices.first;
  expect(new URL(list.devicesAnswer.url()).searchParams.get('sort'), 'worst first').toBe('state');
  const again = await sameQuestion<NetworkDeviceRow[]>(api, list.devicesAnswer);
  expect(
    again.map((d) => d.entity_id),
    'the same question to the API',
  ).toEqual(first.map((d) => d.entity_id));
  list.summary.stop();
  list.devices.stop();
  // Sort by name: the URL and the question carry it, the rows follow the new answer.
  const byName = answerOf(page, `${API}/network/devices`, (q) => q.get('sort') === 'name');
  await page.getByTestId('data-table-sort-name').click();
  await expect.poll(() => new URL(page.url()).searchParams.get('sort')).toBe('name:asc');
  const sorted = await dataOf<NetworkDeviceRow[]>(await byName);
  await expect
    .poll(() => rowKeys(page.getByTestId('ndm-list')))
    .toEqual(sorted.map((d) => d.entity_id));
  // Search: `q` in the URL after the pause, the question carries it.
  const firewall = manifestDevice(seed, 'firewall');
  const searched = answerOf(page, `${API}/network/devices`, (q) => q.get('q') === firewall.name);
  await page.getByTestId('ndm-search').fill(firewall.name);
  await expect.poll(() => new URL(page.url()).searchParams.get('q')).toBe(firewall.name);
  const found = await dataOf<NetworkDeviceRow[]>(await searched);
  expect(found.map((d) => d.entity_id)).toContain(firewall.entity_id);
  await expect
    .poll(() => rowKeys(page.getByTestId('ndm-list')))
    .toEqual(found.map((d) => d.entity_id));
};

// ---------------------------------------------------------------------------------------------
// One device /network/devices/:entityId (docs/24 §12.3)
// ---------------------------------------------------------------------------------------------

export interface DeviceAnswers {
  readonly detail: NetworkDeviceDetail;
  readonly monitoring: NetworkMonitoring;
  readonly detailAnswer: Response;
  readonly monitoringAnswer: Response;
}

/** Opens a device (`search` = `?tab=…`) and waits until its header shows the answer. */
export async function openDevice(
  page: Page,
  entityId: string,
  search = '',
): Promise<DeviceAnswers> {
  const base = `${API}/network/devices/${encodeURIComponent(entityId)}`;
  const detailWait = answerOf(page, base);
  const monitoringWait = answerOf(page, `${base}/monitoring`);
  await page.goto(`${devicePath(entityId)}${search}`);
  await expectShell(page);
  const [detailAnswer, monitoringAnswer] = await Promise.all([detailWait, monitoringWait]);
  await expect(page.getByTestId('ndm-device-page')).toHaveAttribute('data-state', 'ready', {
    timeout: WAIT,
  });
  return {
    detail: await dataOf<NetworkDeviceDetail>(detailAnswer),
    monitoring: await dataOf<NetworkMonitoring>(monitoringAnswer),
    detailAnswer,
    monitoringAnswer,
  };
}

/** The header and facts = the detail answer; the collection notice iff an item fails or warns. */
export async function expectDeviceHeader(page: Page, answers: DeviceAnswers): Promise<void> {
  const { detail, monitoring } = answers;
  const device = detail.device;
  await expect(page.locator('#ndm-device-title')).toHaveText(String(device.name));
  await expect(page.getByTestId('ndm-device-state')).toHaveAttribute('data-state', device.state);
  await expect(page.getByTestId('ndm-device-address')).toHaveText(
    addressText(device.address, device.port),
  );
  if (device.profile !== null) {
    await expect(page.getByTestId('ndm-device-profile')).toContainText(device.profile);
  }
  for (const key of ['h24', 'd7', 'd30'] as const) {
    const value = detail.availability[key];
    await expect(page.getByTestId(`ndm-device-availability-${key}`)).toHaveAttribute(
      'data-value',
      value === null ? 'null' : String(value),
    );
  }
  if (detail.sys_descr === null) {
    await expect(page.getByTestId('ndm-device-descr')).toHaveCount(0);
  } else {
    await expect(page.getByTestId('ndm-device-descr')).toHaveText(String(detail.sys_descr));
  }
  if (detail.state_since === null) {
    await expect(page.getByTestId('ndm-device-since')).toHaveCount(0);
  } else {
    await expect(page.getByTestId('ndm-device-since')).toBeVisible();
  }
  const traps = await page.getByTestId('ndm-device-traps-link').getAttribute('href');
  expect(traps ?? '', 'the device traps link').toMatch(
    new RegExp(`^/network/traps\\?(.*&)?device=${device.entity_id}(&|$)`),
  );
  const failing = monitoring.items.filter((i) => i.enabled && i.status === 'critical');
  const warning = monitoring.items.filter((i) => i.enabled && i.status === 'warning');
  const shown = failing[0] ?? warning[0];
  const notice = page.getByTestId('ndm-device-collection-notice');
  if (shown === undefined) {
    await expect(notice).toHaveCount(0);
  } else {
    await expect(notice.locator('span[data-reason]').first()).toHaveAttribute(
      'data-reason',
      shown.reason ?? '',
    );
  }
}

/** 2.12-3: the device header = the detail answer (and the API asked again agrees). */
const ndmDeviceHeader: NdmCheck = async (ctx) => {
  const router = manifestDevice(ctx.seed, 'router');
  const answers = await openDevice(ctx.page, router.entity_id);
  await expectDeviceHeader(ctx.page, answers);
  const api = await ctx.apiAs(oracleRole(ctx));
  const again = await sameQuestion<NetworkDeviceDetail>(api, answers.detailAnswer);
  expect(
    [again.device.state, String(again.device.name), again.device.address, again.device.profile],
    'the same question to the API',
  ).toEqual([
    answers.detail.device.state,
    String(answers.detail.device.name),
    answers.detail.device.address,
    answers.detail.device.profile,
  ]);
};

interface MetricResult {
  readonly id: string;
  readonly error: unknown;
  readonly series: readonly { readonly values: readonly (number | null)[] }[];
}

function hasValues(result: MetricResult | undefined): boolean {
  return (
    result !== undefined &&
    result.error === null &&
    result.series.some((s) => s.values.some((v) => v !== null))
  );
}

/**
 * 2.12-4: the overview tab of a device: each chart shows the metrics answer (a chart with values,
 * the "no data" line without), the busiest interfaces and latest events are their answers.
 */
export async function expectOverviewTab(page: Page, device: ManifestNdmDevice): Promise<void> {
  const base = `${API}/network/devices/${device.entity_id}`;
  const busiestWait = answerOf(page, `${base}/interfaces`, (q) => q.get('sort') === 'utilization');
  const latestWait = answerOf(
    page,
    `${base}/events`,
    (q) => q.get('limit') === String(OVERVIEW_EVENTS),
  );
  // The answer of the overview charts is the one whose results carry the chart ids: the request
  // body is not readable here (the shared transport sends a cloned Request, whose body Chromium's
  // network events leave out: postData is null, see alertsChecks recordPostBodies).
  const since = Date.now();
  const chartsWait = page.waitForResponse(
    async (r) => {
      if (
        r.request().method() !== 'POST' ||
        r.request().timing().startTime < since ||
        new URL(r.url()).pathname !== `${API}/metrics/query` ||
        !r.ok()
      ) {
        return false;
      }
      const body = (await r.json().catch(() => null)) as {
        data?: { results?: { id?: string }[] };
      } | null;
      const ids = (body?.data?.results ?? []).map((result) => result.id);
      return DEVICE_CHARTS.every((id) => ids.includes(id));
    },
    { timeout: WAIT },
  );
  const answers = await openDevice(page, device.entity_id);
  await expectDeviceHeader(page, answers);
  const charts = await dataOf<{ results: MetricResult[] }>(await chartsWait);
  const response = charts.results.find((r) => r.id === 'response');
  expect(hasValues(response), 'the response time of the polled device has values').toBe(true);
  for (const id of DEVICE_CHARTS) {
    const result = charts.results.find((r) => r.id === id);
    await expect(page.getByTestId(`ndm-device-charts-${id}`)).toBeVisible();
    await expect(
      page.getByTestId(`ndm-device-charts-${id}-empty`),
      `chart ${id}: "no data" iff the answer has no value`,
    ).toHaveCount(hasValues(result) ? 0 : 1);
  }
  const busiest = await dataOf<NetworkInterface[]>(await busiestWait);
  const busiestRows = page.getByTestId('ndm-device-busiest-row');
  await expect(busiestRows).toHaveCount(Math.min(busiest.length, OVERVIEW_TOP));
  for (const [i, row] of busiest.slice(0, OVERVIEW_TOP).entries()) {
    await expect(busiestRows.nth(i)).toContainText(String(row.name));
  }
  const latest = await dataOf<NetworkEvent[]>(await latestWait);
  if (latest.length === 0) {
    await expect(page.getByTestId('ndm-device-latest-events')).toContainText(
      t('network:events.none24h'),
    );
  } else {
    await expect(page.getByTestId('ndm-device-latest-event')).toHaveCount(latest.length);
  }
}

const ndmDeviceOverview: NdmCheck = async (ctx) => {
  await expectOverviewTab(ctx.page, manifestDevice(ctx.seed, 'router'));
};

/**
 * 2.12-5: the interfaces tab = the interfaces answer (order, state, critical, name, link to the
 * interface page); the expected-speed override is the administrators' (an edit button per row).
 */
export async function expectInterfacesTab(
  page: Page,
  device: ManifestNdmDevice,
  role: Role,
  search = '',
): Promise<NetworkInterface[]> {
  const listWait = answerOf(
    page,
    `${API}/network/devices/${device.entity_id}/interfaces`,
    (q) => q.get('sort') !== 'utilization',
  );
  await openDevice(page, device.entity_id, `?tab=interfaces${search}`);
  const listAnswer = await listWait;
  const rows = await dataOf<NetworkInterface[]>(listAnswer);
  expect(rows.length, `${device.name} has interfaces`).toBeGreaterThan(0);
  const table = page.getByTestId('ndm-interfaces');
  await expect.poll(() => rowKeys(table)).toEqual(rows.map((r) => String(r.if_index)));
  for (const [i, row] of rows.entries()) {
    const tr = rowsOf(table).nth(i);
    await expect(tr).toHaveAttribute('data-status', row.status);
    await expect(tr).toHaveAttribute('data-critical', String(row.critical));
    await expect(tr).toContainText(String(row.name));
    if (row.entity_id !== null) {
      await expect(tr.getByTestId('ndm-if-link')).toHaveAttribute(
        'href',
        new RegExp(`^${interfacePath(row.entity_id)}(\\?|$)`),
      );
    }
  }
  await expect(table.getByTestId('ndm-if-edit')).toHaveCount(role === 'admin' ? rows.length : 0);
  return rows;
}

const ndmInterfacesTab: NdmCheck = async (ctx) => {
  await expectInterfacesTab(ctx.page, manifestDevice(ctx.seed, 'router'), oracleRole(ctx));
};

/** The hardware tab = the hardware answer as a tree (order and depth of hardwareTree). */
export async function expectHardwareTab(page: Page, device: ManifestNdmDevice): Promise<void> {
  const wait = answerOf(page, `${API}/network/devices/${device.entity_id}/hardware`);
  await openDevice(page, device.entity_id, '?tab=hardware');
  const nodes = hardwareTree(await dataOf<NetworkHardware[]>(await wait));
  if (nodes.length === 0) {
    await expect(page.getByTestId('ndm-hardware-empty')).toBeVisible();
    return;
  }
  const rows = page.getByTestId('ndm-hardware-row');
  await expect(rows).toHaveCount(nodes.length);
  expect(
    await rows.evaluateAll((els) => els.map((el) => el.getAttribute('data-depth') ?? '')),
  ).toEqual(nodes.map((n) => String(n.depth)));
  for (const [i, node] of nodes.entries()) {
    const label = node.item.name ?? node.item.descr;
    await expect(rows.nth(i)).toContainText(
      label === null ? `#${String(node.item.index)}` : String(label),
    );
  }
}

/** The neighbours tab = the neighbours answer; Argos devices are links to their page. */
export async function expectNeighborsTab(
  page: Page,
  device: ManifestNdmDevice,
): Promise<NetworkNeighbor[]> {
  const wait = answerOf(page, `${API}/network/devices/${device.entity_id}/neighbors`);
  await openDevice(page, device.entity_id, '?tab=connection');
  const neighbors = await dataOf<NetworkNeighbor[]>(await wait);
  const table = page.getByTestId('ndm-neighbors');
  await expect
    .poll(() => rowKeys(table))
    .toEqual(
      neighbors.map(
        (n) =>
          `${n.protocol}:${String(n.local_if_index)}:${String(n.remote_chassis_id)}:${String(n.remote_port_id)}`,
      ),
    );
  for (const [i, n] of neighbors.entries()) {
    const tr = rowsOf(table).nth(i);
    await expect(tr).toHaveAttribute('data-matched', n.matched_device === null ? 'false' : 'true');
    if (n.matched_device !== null) {
      await expect(tr.getByTestId('ndm-neighbor-device')).toHaveText(String(n.matched_device.name));
    } else {
      await expect(tr).toContainText(String(n.remote_sys_name ?? n.remote_chassis_id));
    }
  }
  return neighbors;
}

/** The events tab over `range` = the events answer, in its order. */
export async function expectEventsTab(
  page: Page,
  device: ManifestNdmDevice,
  range: { from: string; to: string },
): Promise<NetworkEvent[]> {
  const wait = answerOf(
    page,
    `${API}/network/devices/${device.entity_id}/events`,
    (q) => q.get('limit') === String(EVENTS_LIMIT),
  );
  await openDevice(
    page,
    device.entity_id,
    `?tab=events&evsource=state&from=${encodeURIComponent(range.from)}&to=${encodeURIComponent(range.to)}`,
  );
  const events = await dataOf<NetworkEvent[]>(await wait);
  const table = page.getByTestId('ndm-events');
  if (events.length === 0) {
    await expect(table).toContainText(t('network:events.none'));
    return events;
  }
  await expect(rowsOf(table)).toHaveCount(events.length);
  expect(
    await rowsOf(table).evaluateAll((rows) => rows.map((r) => r.getAttribute('data-type') ?? '')),
  ).toEqual(events.map((e) => e.type));
  return events;
}

/** The metrics tab: the catalog answer's snmp_ names, opened on the response time. */
export async function expectMetricsTab(page: Page, device: ManifestNdmDevice): Promise<void> {
  const wait = answerOf(page, `${API}/metrics/names`, (q) => q.get('prefix') === 'snmp_');
  await openDevice(page, device.entity_id, '?tab=metrics');
  const names = (await dataOf<{ name: string }[]>(await wait)).map((n) => n.name);
  expect(names, 'the polled devices report their response time').toContain(DEFAULT_DEVICE_METRIC);
  await expect(page.getByTestId('ndm-metrics-pick')).toContainText(DEFAULT_DEVICE_METRIC);
  await expect(page.getByTestId('ndm-metrics-chart')).toBeVisible({ timeout: WAIT });
}

/** 2.12-6: hardware, neighbours, events and metrics of the router = their answers. */
const ndmDeviceDetailTabs: NdmCheck = async (ctx) => {
  const router = manifestDevice(ctx.seed, 'router');
  await expectHardwareTab(ctx.page, router);
  await expectNeighborsTab(ctx.page, router);
  await expectEventsTab(ctx.page, router, deviceRange(ctx.seed));
  await expectMetricsTab(ctx.page, router);
};

/** The collection tab = the monitoring answer (item, state, reason) and its overall state. */
export async function expectCollectionTab(
  page: Page,
  device: ManifestNdmDevice,
): Promise<NetworkMonitoring> {
  const answers = await openDevice(page, device.entity_id, '?tab=collection');
  const monitoring = answers.monitoring;
  const table = page.getByTestId('ndm-collection');
  await expect(page.getByTestId('ndm-collection-overall')).toHaveAttribute(
    'data-state',
    monitoring.overall,
  );
  await expect.poll(() => rowKeys(table)).toEqual(monitoring.items.map((i) => i.item));
  for (const [i, item] of monitoring.items.entries()) {
    const tr = rowsOf(table).nth(i);
    await expect(tr).toHaveAttribute('data-status', item.status);
    if (item.reason !== null && item.reason !== '') {
      await expect(tr.getByTestId('ndm-collection-reason')).toHaveAttribute(
        'data-reason',
        item.reason,
      );
    }
  }
  return monitoring;
}

/** The settings tab (administrators): the credential the device uses, by its name. */
export async function expectSettingsTab(page: Page, device: ManifestNdmDevice): Promise<void> {
  const settingsWait = answerOf(page, `${API}/admin/network/devices/${device.device_id}`);
  const credentialsWait = answerOf(page, `${API}/admin/network/credentials`);
  await openDevice(page, device.entity_id, '?tab=settings');
  await expect(page.getByTestId('ndm-device-panel-settings')).toBeVisible();
  const settings = await dataOf<NetworkDeviceSettings>(await settingsWait);
  const credentials = await dataOf<NetworkCredential[]>(await credentialsWait);
  expect(settings.credential_id, 'the seed registered the device with its credential').toBe(
    device.credential_id,
  );
  const credential = credentials.find((c) => c.id === settings.credential_id);
  expect(credential, 'the credential of the device is listed').toBeDefined();
  await expect(page.getByTestId('ndm-settings-credential')).toHaveText(credential?.name ?? '');
}

/** 2.12-7: administrators see the settings tab; the collection tab = the monitoring answer. */
const ndmSettingsAndCollection: NdmCheck = async (ctx) => {
  const router = manifestDevice(ctx.seed, 'router');
  if (oracleRole(ctx) === 'admin') {
    await expectSettingsTab(ctx.page, router);
  } else {
    await openDevice(ctx.page, router.entity_id);
    await expect(ctx.page.getByTestId('ndm-device-tab-settings')).toHaveCount(0);
  }
  await expectCollectionTab(ctx.page, router);
};

// ---------------------------------------------------------------------------------------------
// One interface /network/interfaces/:entityId (docs/24 §12.4)
// ---------------------------------------------------------------------------------------------

/** The interface page = the interface answer (state, device link, availability, charts). */
export async function expectInterfacePage(
  page: Page,
  interfaceEntityId: string,
): Promise<NetworkInterfaceDetail> {
  const wait = answerOf(page, `${API}/network/interfaces/${interfaceEntityId}`);
  await page.goto(interfacePath(interfaceEntityId));
  await expectShell(page);
  const detail = await dataOf<NetworkInterfaceDetail>(await wait);
  await expect(page.getByTestId('ndm-interface-page')).toHaveAttribute('data-state', 'ready', {
    timeout: WAIT,
  });
  await expect(page.getByTestId('ndm-if-state')).toHaveAttribute(
    'data-state',
    detail.interface.status,
  );
  await expect(page.getByTestId('ndm-if-device')).toHaveText(String(detail.device.name));
  for (const link of ['ndm-if-device', 'ndm-if-back']) {
    await expect(page.getByTestId(link)).toHaveAttribute(
      'href',
      new RegExp(`^${devicePath(detail.device.entity_id)}(\\?|$)`),
    );
  }
  for (const key of ['h24', 'd7', 'd30'] as const) {
    const value = detail.availability[key];
    await expect(page.getByTestId(`ndm-if-availability-${key}`)).toHaveAttribute(
      'data-value',
      value === null ? 'null' : String(value),
    );
  }
  await expect(page.getByTestId('ndm-if-charts')).toBeVisible();
  await expect(page.getByTestId('ndm-if-timeline')).toBeVisible();
  return detail;
}

/** 2.12-8: the router's first monitored interface. */
const ndmInterfacePage: NdmCheck = async (ctx) => {
  const router = manifestDevice(ctx.seed, 'router');
  if (router.interface_entity_id === null) {
    throw new Error('the router has no monitored interface with an entity (seed manifest)');
  }
  await expectInterfacePage(ctx.page, router.interface_entity_id);
};

// ---------------------------------------------------------------------------------------------
// Traps /network/traps (docs/24 §12.5)
// ---------------------------------------------------------------------------------------------

/** Opens the trap list over the seed's range (`extra` = `&…`) and resolves with its answer. */
export async function openTraps(
  page: Page,
  seed: SeedManifest,
  extra = '',
): Promise<{ traps: NetworkTrap[]; answer: Response }> {
  const range = trapRange(seed);
  const wait = answerOf(page, `${API}/network/traps`);
  await page.goto(
    `/network/traps?from=${encodeURIComponent(range.from)}&to=${encodeURIComponent(range.to)}${extra}`,
  );
  await expectShell(page);
  const answer = await wait;
  const traps = await dataOf<NetworkTrap[]>(answer);
  await expect(page.getByTestId('ndm-traps-page')).toBeVisible();
  return { traps, answer };
}

/** The trap rows = the trap answer (order, severity, match, device, name, repeats). */
export async function expectTrapRows(page: Page, traps: readonly NetworkTrap[]): Promise<void> {
  const table = page.getByTestId('ndm-traps');
  await expect.poll(() => rowKeys(table)).toEqual(traps.map((tr) => tr.id));
  for (const [i, trap] of traps.entries()) {
    const row = rowsOf(table).nth(i);
    await expect(row).toHaveAttribute('data-severity', trap.severity);
    await expect(row).toHaveAttribute('data-match', trap.match_method);
    await expect(row).toContainText(trap.trap_name ?? trap.trap_oid);
    if (trap.device !== null) {
      await expect(row.getByTestId('ndm-trap-device')).toHaveText(String(trap.device.name));
    } else if (trap.match_method === 'unmatched') {
      await expect(row.getByTestId('ndm-trap-unmatched')).toBeVisible();
    }
    if (trap.repeat_count > 1) {
      await expect(row.getByTestId('ndm-trap-repeat')).toHaveText(`×${String(trap.repeat_count)}`);
    } else {
      await expect(row.getByTestId('ndm-trap-repeat')).toHaveCount(0);
    }
  }
}

/** Opens a trap from its row (the URL carries `trap`); the detail = the trap's answer. */
export async function openTrapDetail(page: Page, trap: NetworkTrap): Promise<NetworkTrapDetail> {
  const wait = answerOf(page, `${API}/network/traps/${trap.id}`);
  await cellOf(
    page.getByTestId('ndm-traps').locator(`tbody tr[data-row-key="${trap.id}"]`),
    'version',
  ).click();
  await expect.poll(() => new URL(page.url()).searchParams.get('trap')).toBe(trap.id);
  const detail = await dataOf<NetworkTrapDetail>(await wait);
  const panel = page.getByTestId('ndm-trap-detail');
  await expect(panel.getByTestId('ndm-trap-oid')).toHaveText(detail.trap.trap_oid);
  const varbinds = panel.getByTestId('ndm-trap-varbind');
  await expect(varbinds).toHaveCount(detail.varbinds.length);
  for (const [i, vb] of detail.varbinds.entries()) {
    await expect(varbinds.nth(i)).toContainText(vb.oid);
    await expect(varbinds.nth(i)).toContainText(String(vb.value));
  }
  return detail;
}

/**
 * 2.12-9: the trap list = the answer; the firewall's seed traps are there; a trap opens with its
 * varbinds; unmatched traps and the listener are the administrators' (a viewer is refused).
 */
const ndmTrapList: NdmCheck = async (ctx) => {
  const { page, seed } = ctx;
  const role = oracleRole(ctx);
  const { traps, answer } = await openTraps(page, seed);
  await expectTrapRows(page, traps);
  const firewall = manifestDevice(seed, 'firewall');
  const fromFirewall = traps.filter((tr) => tr.device_entity_id === firewall.entity_id);
  for (const oid of [TRAP_OIDS.coldStart, TRAP_OIDS.linkDown, TRAP_OIDS.enterprise]) {
    expect(
      fromFirewall.map((tr) => tr.trap_oid),
      `the seed's ${oid} from the firewall`,
    ).toContain(oid);
  }
  const api = await ctx.apiAs(role);
  const again = await sameQuestion<NetworkTrap[]>(api, answer);
  expect(
    again.map((tr) => tr.id),
    'the same question to the API',
  ).toEqual(traps.map((tr) => tr.id));
  const enterprise = fromFirewall.find((tr) => tr.trap_oid === TRAP_OIDS.enterprise);
  if (enterprise !== undefined) {
    await openTrapDetail(page, enterprise);
  }
  if (role !== 'admin') {
    expect(
      traps.some((tr) => tr.match_method === 'unmatched'),
      'unmatched rows for a viewer',
    ).toBe(false);
    for (const id of ['ndm-traps-unmatched', 'ndm-traps-unmatched-sources', 'ndm-traps-listener']) {
      await expect(page.getByTestId(id)).toHaveCount(0);
    }
    const refused = await api.request('GET', '/network/traps', {
      query: { unmatched: 'true' },
      expect: [403],
    });
    expect(refused.status, 'unmatched=true for a non-administrator').toBe(403);
  }
};

// ---------------------------------------------------------------------------------------------
// Profiles /network/profiles (docs/24 §12.6)
// ---------------------------------------------------------------------------------------------

/** The profiles in use = the profiles answer's rows with devices; the seeded devices' are there. */
export async function expectProfilesPage(
  page: Page,
  api: ApiSession,
  role: Role,
  seed: SeedManifest,
): Promise<void> {
  const wait = answerOf(page, `${API}/network/profiles`);
  await page.goto('/network/profiles');
  await expectShell(page);
  const profiles = await dataOf<NetworkProfiles>(await wait);
  await expect(page.getByTestId('ndm-profiles-page')).toBeVisible();
  await chooseSegment(page, 'ndm-profiles-origin', t('network:profiles.origin.used'));
  const used = profiles.profiles.filter((p) => p.devices > 0);
  const table = page.getByTestId('ndm-profiles');
  await expect
    .poll(() =>
      rowsOf(table).evaluateAll((rows) => rows.map((r) => r.getAttribute('data-name') ?? '')),
    )
    .toEqual(used.map((p) => p.name));
  for (const [i, profile] of used.entries()) {
    await expect(cellOf(rowsOf(table).nth(i), 'devices')).toHaveText(
      new Intl.NumberFormat('en').format(profile.devices),
    );
  }
  const devices = await api.data<NetworkDeviceRow[]>('/network/devices', { limit: 200 });
  for (const seeded of manifestNdm(seed).devices) {
    const profile = devices.find((d) => d.entity_id === seeded.entity_id)?.profile ?? null;
    expect(profile, `${seeded.name} matched a profile`).not.toBeNull();
    expect(
      used.map((p) => p.name),
      `the profile of ${seeded.name} is in use`,
    ).toContain(profile);
  }
  await expect(page.getByTestId('ndm-profiles-reload')).toHaveCount(role === 'admin' ? 1 : 0);
}

const ndmProfiles: NdmCheck = async (ctx) => {
  const role = oracleRole(ctx);
  await expectProfilesPage(ctx.page, await ctx.apiAs(role), role, ctx.seed);
};

// ---------------------------------------------------------------------------------------------
// Administration /admin/network (docs/24 §12.7)
// ---------------------------------------------------------------------------------------------

/**
 * 2.12-11: the registered devices and credentials = their answers; no credential secret reaches
 * the page or the API answer; the trap tab shows the engine ID and listener state of its answer.
 */
const ndmAdminNetwork: NdmCheck = async (ctx) => {
  const { page, seed } = ctx;
  const devicesWait = answerOf(page, `${API}/admin/network/devices`);
  const credentialsWait = answerOf(page, `${API}/admin/network/credentials`);
  await page.goto('/admin/network');
  await expectShell(page);
  await expect(page.getByTestId('ndm-admin-page')).toBeVisible();
  const devices = await dataOf<NetworkDeviceSettings[]>(await devicesWait);
  const credentialsAnswer = await credentialsWait;
  const credentials = await dataOf<NetworkCredential[]>(credentialsAnswer);
  const deviceTable = page.getByTestId('ndm-admin-devices');
  await expect
    .poll(async () => (await rowKeys(deviceTable)).sort())
    .toEqual(devices.map((d) => d.device_id).sort());
  for (const seeded of manifestNdm(seed).devices) {
    expect(
      devices.map((d) => d.device_id),
      `${seeded.name} is registered`,
    ).toContain(seeded.device_id);
  }
  await page.getByTestId('ndm-admin-tab-credentials').click();
  const credentialTable = page.getByTestId('ndm-admin-credentials');
  await expect
    .poll(async () => (await rowKeys(credentialTable)).sort())
    .toEqual(credentials.map((c) => c.id).sort());
  const secrets = snmpSecrets(targetsDir(seed.run_id));
  expect(secrets.length, 'the run has SNMPv3 passphrases').toBe(2);
  const answerText = await credentialsAnswer.text();
  const pageText = await page.content();
  for (const secret of secrets) {
    expect(answerText.includes(secret), 'a passphrase in the credentials answer').toBe(false);
    expect(pageText.includes(secret), 'a passphrase on the page').toBe(false);
  }
  const router = credentials.find((c) => c.id === manifestDevice(seed, 'router').credential_id);
  expect(
    [router?.auth_passphrase_set, router?.priv_passphrase_set],
    'the v3 credential says its secrets are set, write-only',
  ).toEqual([true, true]);
  const settingsWait = answerOf(page, `${API}/admin/network/traps/settings`);
  await page.getByTestId('ndm-admin-tab-traps').click();
  const settings = await dataOf<NetworkTrapSettings>(await settingsWait);
  await expect(page.getByTestId('ndm-trap-engine-id')).toHaveText(
    settings.engine_id === '' ? MISSING_DASH : settings.engine_id,
  );
  await expect(page.getByTestId('ndm-trap-listener-state')).toHaveAttribute(
    'data-state',
    !settings.enabled ? 'off' : settings.listening ? 'listening' : 'error',
  );
  expect(settings.listening, 'the seed turned trap reception on').toBe(true);
};

// ---------------------------------------------------------------------------------------------
// The overview's network line (docs/24 §12.8)
// ---------------------------------------------------------------------------------------------

/** The tone of the line (docs/24 §12.8): down or critical links red, collection or SNMP warn. */
export function networkLineTone(summary: NetworkSummary): 'critical' | 'warn' | 'ok' {
  if ((summary.devices_by_state.down ?? 0) > 0 || summary.critical_links_down > 0) {
    return 'critical';
  }
  return summary.collection_errors > 0 || (summary.devices_by_state.unresponsive ?? 0) > 0
    ? 'warn'
    : 'ok';
}

/** 2.12-12: the overview's network line = the summary answer. */
const ndmOverviewLine: NdmCheck = async (ctx) => {
  const { page } = ctx;
  const summaries = trackAnswers<NetworkSummary>(page, `${API}/network/summary`);
  await page.goto('/overview');
  await expectShell(page);
  const first = await summaries.first;
  expect(first.devices_total, 'the stack has network devices').toBeGreaterThan(0);
  const line = page.getByTestId('overview-network');
  await expect
    .poll(async () => {
      const s = summaries.latest() ?? first;
      const down = s.devices_by_state.down ?? 0;
      return [
        (await line.getAttribute('data-down')) === String(down),
        (await line.getAttribute('data-critical-links')) === String(s.critical_links_down),
        (await line.getAttribute('data-collection-errors')) === String(s.collection_errors),
        (await line.getAttribute('data-tone')) === networkLineTone(s),
        (await page.getByTestId('overview-network-link').getAttribute('href')) ===
          (down > 0 ? '/network/devices?state=down' : '/network'),
      ];
    })
    .toEqual([true, true, true, true, true]);
  summaries.stop();
};

// ---------------------------------------------------------------------------------------------
// Device strings as text (SEC-124 (2), T-SEC-120a)
// ---------------------------------------------------------------------------------------------

/** The payloads of the XSS device's strings (the seed's recording). */
export const XSS_STRINGS: readonly string[] = Object.values(XSS_DEVICE_STRINGS);

/**
 * 2.12-13 and T-SEC-120a (E2E): at 1366×768 the XSS device's strings are on its screens as text
 * (the answers carry them: the seed set the privacy modes to plain), nothing was injected, nothing
 * ran, no title attribute carries them and no screen scrolls sideways.
 */
export async function expectDeviceStringsAsText(
  page: Page,
  seed: SeedManifest,
  role: Role,
): Promise<void> {
  await page.setViewportSize({ width: 1366, height: 768 });
  const xss = manifestDevice(seed, 'xss');
  const list = await openNetworkList(page, `?q=${encodeURIComponent(xss.name)}`);
  list.summary.stop();
  list.devices.stop();
  await expectNoInjection(page, 'list');
  await expectNoHorizontalScroll(page, 'list');

  const answers = await openDevice(page, xss.entity_id);
  const detail = answers.detail;
  expect(
    [detail.device.sys_name, detail.sys_contact, detail.sys_location].map((v) => String(v)),
    'the device answer carries the recording strings',
  ).toEqual([
    XSS_DEVICE_STRINGS.sys_name,
    XSS_DEVICE_STRINGS.sys_contact,
    XSS_DEVICE_STRINGS.sys_location,
  ]);
  expect(String(detail.sys_descr)).toContain(XSS_DEVICE_STRINGS.sys_descr);
  const facts = page.getByTestId('ndm-device-facts');
  for (const value of [
    XSS_DEVICE_STRINGS.sys_name,
    XSS_DEVICE_STRINGS.sys_contact,
    XSS_DEVICE_STRINGS.sys_location,
  ]) {
    await expect(facts).toContainText(value);
  }
  await expect(page.getByTestId('ndm-device-descr')).toContainText(XSS_DEVICE_STRINGS.sys_descr);
  await expectNoInjection(page, 'device overview');
  await expectNoHorizontalScroll(page, 'device overview');

  const interfaces = await expectInterfacesTab(page, xss, role, '&monitored=all');
  const aliased = interfaces.filter((row) => XSS_STRINGS.includes(String(row.if_alias)));
  expect(aliased.length, 'interfaces whose alias is a seed string').toBeGreaterThan(0);
  const table = page.getByTestId('ndm-interfaces');
  for (const row of aliased) {
    await expect(table.locator(`tbody tr[data-row-key="${String(row.if_index)}"]`)).toContainText(
      String(row.if_alias),
    );
  }
  await expectNoInjection(page, 'interfaces tab');
  await expectNoHorizontalScroll(page, 'interfaces tab');

  const neighbors = await expectNeighborsTab(page, xss);
  const named = neighbors.filter((n) => XSS_STRINGS.includes(String(n.remote_sys_name)));
  expect(named.length, 'LLDP neighbours whose name is a seed string').toBeGreaterThan(0);
  for (const n of named) {
    await expect(page.getByTestId('ndm-neighbors')).toContainText(String(n.remote_sys_name));
  }
  await expectNoInjection(page, 'neighbours tab');
  await expectNoHorizontalScroll(page, 'neighbours tab');

  const withEntity = aliased.find((row) => row.entity_id !== null);
  if (withEntity?.entity_id !== undefined && withEntity.entity_id !== null) {
    const iface = await expectInterfacePage(page, withEntity.entity_id);
    await expect(page.getByTestId('ndm-if-facts')).toContainText(String(iface.interface.if_alias));
    await expectNoInjection(page, 'interface page');
    await expectNoHorizontalScroll(page, 'interface page');
  }
}

const ndmDeviceStringsAsText: NdmCheck = async (ctx) => {
  await expectDeviceStringsAsText(ctx.page, ctx.seed, oracleRole(ctx));
};

export const NDM_CHECKS: Readonly<Record<string, NdmCheck>> = {
  ndmSummaryTiles,
  ndmDeviceTable,
  ndmDeviceHeader,
  ndmDeviceOverview,
  ndmInterfacesTab,
  ndmDeviceDetailTabs,
  ndmSettingsAndCollection,
  ndmInterfacePage,
  ndmTrapList,
  ndmProfiles,
  ndmAdminNetwork,
  ndmOverviewLine,
  ndmDeviceStringsAsText,
};
