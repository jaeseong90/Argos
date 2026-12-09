// SPDX-License-Identifier: Apache-2.0
//
// The network device screens (ADR-0011 C-307, docs/24 §12, docs/18 A.27) end to end on the real
// stack. The stack seeds three SNMP devices (e2e/stack/seed/ndmDevices.ts: snmpsim containers of
// the synthetic recordings on the stack network, registered through the administration API and
// polled once before the tests): `router` (cisco-ios over SNMPv3), `firewall` (fortinet-fortigate
// over SNMPv2c, the sender of the seed's traps) and `xss` (a recording whose device strings are
// the XSS seed payloads). What a screen shows is what the API answers to the same question; the
// checks live in required/ndmChecks.ts (shared with required/ndm.yaml, T-E2E-ndm-40 .. 52).
//
// - T-E2E-ndm-1: the list: summary tiles, rows (order, state, name, address, interfaces), the
//   down filter and the seeded devices = the answers.
// - T-E2E-ndm-2: a device's header and overview tab (charts, busiest interfaces, latest events).
// - T-E2E-ndm-3: the interfaces tab of an administrator (an expected-speed edit per row).
// - T-E2E-ndm-4: the interface page and its way back to the device.
// - T-E2E-ndm-5 .. 7: hardware tree, LLDP neighbours, events and the metric explorer.
// - T-E2E-ndm-8: the collection tab (the router's "no ICMP" hint of docs/24 5.3); a viewer has no
//   settings tab, an administrator sees the device's credential there.
// - T-E2E-ndm-9: the profiles in use.
// - T-E2E-ndm-10: 1366×768: no horizontal scroll and no critical axe finding on any network
//   screen and device tab.
// - T-E2E-ndm-11 .. 15: traps (snmptrap from inside the firewall's container): the list, the
//   repeat summary of three identical linkDown traps, the reboot event of the coldStart trap and
//   the device's traps link, a trap's varbinds, unmatched traps for administrators only.
// - T-SEC-120a (E2E): the XSS device's strings and the XSS varbind are text on every screen.
// - T-E2E-ndm-16 .. 18 (serial, needs the Docker CLI: skipped inside e2e:docker): the recommended
//   rules device_down and snmp_unresponsive, the XSS device's container paused (docker pause) →
//   device_down FIRING, snmp_unresponsive of the same device held by device_down (docs/24 §10:
//   while a device is down no SNMP answer comes, so the held alert is "SNMP not answering"; its
//   interface metrics stop with it), unpaused → RESOLVED and the device up again.
import type { Page } from '@playwright/test';

import type { NetworkDeviceDetail, NetworkSummary, NetworkTrap } from '../../src/api/network';
import { expectNoCriticalA11y } from '../fixtures/a11y';
import { t } from '../fixtures/i18n';
import { expect, test } from '../fixtures/stack';
import { expectShell } from '../fixtures/ui';
import {
  answerOf,
  dataOf,
  deviceRange,
  expectCollectionTab,
  expectDeviceHeader,
  expectDeviceStringsAsText,
  expectEventsTab,
  expectHardwareTab,
  expectInterfacePage,
  expectInterfacesTab,
  expectMetricsTab,
  expectNeighborsTab,
  expectNoHorizontalScroll,
  expectNoInjection,
  expectOverviewTab,
  expectProfilesPage,
  expectRowsEqualAnswer,
  expectSettingsTab,
  expectTilesEqualAnswer,
  expectTrapRows,
  openDevice,
  openNetworkList,
  openTrapDetail,
  openTraps,
  trapRange,
  VIEWER_DEVICE_TABS,
} from '../required/ndmChecks';
import type { ApiSession } from '../stack/api';
import { docker } from '../stack/docker';
import { manifestDevice, manifestNdm, manifestTraps } from '../stack/manifest';
import { LINK_DOWN_REPEATS, TRAP_OIDS, XSS_TRAP_PAYLOAD } from '../stack/seed/ndmDevices';

const REQ = { type: 'req', description: 'C-307' };
const SEC = { type: 'req', description: 'SEC-124' };
/** Playwright inside the e2e:docker image has no Docker CLI (e2e/stack/liveShop.ts). */
const IN_CONTAINER = (process.env.ARGOS_E2E_LINUX_IMAGE ?? '') !== '';
const MINUTE = 60_000;

/** Waits until no skeleton of a loading part is left. */
async function settled(page: Page): Promise<void> {
  await expect(page.locator('.skeleton')).toHaveCount(0, { timeout: 30_000 });
}

test.describe('network device screens (ADR-0011 C-307)', () => {
  test(
    'T-E2E-ndm-1 the list: tiles, rows and the down filter = the answers; the seeded devices are up',
    { annotation: [REQ] },
    async ({ page, seed, apiAs }) => {
      const list = await openNetworkList(page);
      await expectTilesEqualAnswer(page, list);
      await expectRowsEqualAnswer(page, list);
      const rows = await list.devices.first;
      for (const device of manifestNdm(seed).devices) {
        const row = rows.find((r) => r.entity_id === device.entity_id);
        expect(row?.state, `${device.name} after its first poll`).toBe('up');
        await expect(page.locator(`tbody tr[data-row-key="${device.entity_id}"]`)).toHaveAttribute(
          'data-state',
          'up',
        );
      }
      const summary = await (await apiAs('viewer')).data<NetworkSummary>('/network/summary');
      expect(summary.devices_total).toBeGreaterThanOrEqual(manifestNdm(seed).devices.length);
      list.summary.stop();
      list.devices.stop();
      // The devices tile is the "all" filter: pressed without a state in the URL.
      await expect(page.getByTestId('ndm-tile-devices')).toHaveAttribute('aria-pressed', 'true');
    },
  );

  test(
    'T-E2E-ndm-2 a device header and overview tab = the detail, metrics, interfaces and events answers',
    { annotation: [REQ] },
    async ({ page, seed }) => {
      await expectOverviewTab(page, manifestDevice(seed, 'router'));
      await expectOverviewTab(page, manifestDevice(seed, 'firewall'));
    },
  );

  test(
    'T-E2E-ndm-4 the interface page = the interface answer and leads back to its device',
    { annotation: [REQ] },
    async ({ page, seed }) => {
      const router = manifestDevice(seed, 'router');
      expect(router.interface_entity_id, 'the router has a monitored interface').not.toBeNull();
      const detail = await expectInterfacePage(page, router.interface_entity_id ?? '');
      expect(detail.device.entity_id).toBe(router.entity_id);
      await page.getByTestId('ndm-if-back').click();
      await expect(page.getByTestId('ndm-device-page')).toHaveAttribute('data-state', 'ready');
      expect(new URL(page.url()).pathname).toBe(`/network/devices/${router.entity_id}`);
    },
  );

  test(
    'T-E2E-ndm-5 the hardware tab = the hardware answer as a tree',
    { annotation: [REQ] },
    async ({ page, seed }) => {
      await expectHardwareTab(page, manifestDevice(seed, 'router'));
      await expectHardwareTab(page, manifestDevice(seed, 'firewall'));
    },
  );

  test(
    'T-E2E-ndm-6 the neighbours tab = the LLDP answer of the recording',
    { annotation: [REQ] },
    async ({ page, seed }) => {
      const neighbors = await expectNeighborsTab(page, manifestDevice(seed, 'router'));
      expect(neighbors.length, 'the cisco-ios recording has LLDP neighbours').toBeGreaterThan(0);
    },
  );

  test(
    'T-E2E-ndm-7 the events tab and the metric explorer = their answers',
    { annotation: [REQ] },
    async ({ page, seed }) => {
      const router = manifestDevice(seed, 'router');
      await expectEventsTab(page, router, deviceRange(seed));
      await expectMetricsTab(page, router);
    },
  );

  test(
    'T-E2E-ndm-8 the collection tab = the monitoring answer; ping auto says why ICMP is not used',
    { annotation: [REQ] },
    async ({ page, seed }) => {
      const router = manifestDevice(seed, 'router');
      const monitoring = await expectCollectionTab(page, router);
      const ping = monitoring.items.find((i) => i.reason === 'icmp_unavailable');
      expect(ping, 'docs/24 5.3: ping auto reports icmp_unavailable').toBeDefined();
      expect(ping?.status).toBe('unknown');
      const row = page.locator(`tbody tr[data-row-key="${ping?.item ?? ''}"]`);
      await expect(row.getByTestId('ndm-collection-reason')).toContainText(
        t('network:reason.icmp_unavailable.text'),
      );
      await expect(page.getByTestId('ndm-device-tab-settings')).toHaveCount(0);
    },
  );

  test(
    'T-E2E-ndm-9 the profiles in use = the profiles answer; a viewer cannot reload them',
    { annotation: [REQ] },
    async ({ page, seed, apiAs }) => {
      await expectProfilesPage(page, await apiAs('viewer'), 'viewer', seed);
    },
  );

  test(
    'T-E2E-ndm-10 1366×768: every network screen and device tab without horizontal scroll or critical axe findings',
    { annotation: [REQ] },
    async ({ page, seed }, testInfo) => {
      test.setTimeout(5 * MINUTE);
      await page.setViewportSize({ width: 1366, height: 768 });
      const router = manifestDevice(seed, 'router');
      const check = async (label: string): Promise<void> => {
        await settled(page);
        await expectNoHorizontalScroll(page, label);
        await expectNoCriticalA11y(page, testInfo, label);
      };
      const list = await openNetworkList(page);
      list.summary.stop();
      list.devices.stop();
      await check('ndm-list');
      for (const tab of VIEWER_DEVICE_TABS) {
        await openDevice(page, router.entity_id, `?tab=${tab}`);
        await expect(page.getByTestId(`ndm-device-panel-${tab}`)).toBeVisible();
        await check(`ndm-device-${tab}`);
      }
      await expectInterfacePage(page, router.interface_entity_id ?? '');
      await check('ndm-interface');
      await openTraps(page, seed);
      await check('ndm-traps');
      await page.goto('/network/profiles');
      await expectShell(page);
      await expect(page.getByTestId('ndm-profiles')).toBeVisible();
      await check('ndm-profiles');
    },
  );

  test(
    'T-E2E-ndm-11 the trap list = the trap answer; the firewall sent coldStart, linkDown and the enterprise trap',
    { annotation: [REQ] },
    async ({ page, seed, apiAs }) => {
      const firewall = manifestDevice(seed, 'firewall');
      expect(manifestTraps(seed).from).toBe('firewall');
      const { traps } = await openTraps(page, seed);
      await expectTrapRows(page, traps);
      const oids = traps
        .filter((trap) => trap.device_entity_id === firewall.entity_id)
        .map((trap) => trap.trap_oid);
      for (const oid of [TRAP_OIDS.coldStart, TRAP_OIDS.linkDown, TRAP_OIDS.enterprise]) {
        expect(oids, oid).toContain(oid);
      }
      // A numeric search is "that OID and below": the URL carries it, the rows are its answer.
      const searched = answerOf(
        page,
        '/api/v1/network/traps',
        (q) => q.get('q') === TRAP_OIDS.linkDown,
      );
      const range = trapRange(seed);
      await page.goto(
        `/network/traps?from=${encodeURIComponent(range.from)}&to=${encodeURIComponent(range.to)}&q=${TRAP_OIDS.linkDown}`,
      );
      const found = await dataOf<NetworkTrap[]>(await searched);
      expect(found.length).toBeGreaterThan(0);
      expect(found.every((trap) => trap.trap_oid.startsWith(TRAP_OIDS.linkDown))).toBe(true);
      await expectTrapRows(page, found);
      const again = await (
        await apiAs('viewer')
      ).data<NetworkTrap[]>('/network/traps', {
        from: range.from,
        to: range.to,
        q: TRAP_OIDS.linkDown,
      });
      expect(again.map((trap) => trap.id)).toEqual(found.map((trap) => trap.id));
    },
  );

  test(
    'T-E2E-ndm-12 three identical linkDown traps: one row, then one repeat summary row ×2 after the 60-second window',
    { annotation: [REQ] },
    async ({ page, seed, apiAs }) => {
      const firewall = manifestDevice(seed, 'firewall');
      const traps = manifestTraps(seed);
      const range = trapRange(seed);
      const api = await apiAs('viewer');
      const linkDowns = async (): Promise<NetworkTrap[]> =>
        (
          await api.data<NetworkTrap[]>('/network/traps', {
            from: range.from,
            to: new Date(Date.now() + MINUTE).toISOString(),
            device: firewall.entity_id,
            q: TRAP_OIDS.linkDown,
          })
        ).filter((trap) => trap.trap_oid === TRAP_OIDS.linkDown);
      // The window closes 60 s after the first one; the summary row follows within seconds.
      await expect
        .poll(
          async () => (await linkDowns()).some((trap) => trap.flags.includes('dedup_summary')),
          {
            timeout: Math.max(5_000, Date.parse(traps.sent_at) + 3 * MINUTE - Date.now()),
            intervals: [5_000],
          },
        )
        .toBe(true);
      const rows = await linkDowns();
      const summary = rows.filter((trap) => trap.flags.includes('dedup_summary'));
      const single = rows.filter((trap) => !trap.flags.includes('dedup_summary'));
      expect(
        summary.map((trap) => trap.repeat_count),
        'the repeats of the window',
      ).toEqual([LINK_DOWN_REPEATS - 1]);
      expect(
        single.map((trap) => trap.repeat_count),
        'the first one, stored at once',
      ).toEqual([1]);
      const { traps: shown } = await openTraps(
        page,
        seed,
        `&device=${firewall.entity_id}&q=${TRAP_OIDS.linkDown}`,
      );
      await expectTrapRows(page, shown);
      const row = page.locator(`tbody tr[data-row-key="${summary[0]?.id ?? ''}"]`);
      await expect(row.getByTestId('ndm-trap-repeat')).toHaveText(
        `×${String(LINK_DOWN_REPEATS - 1)}`,
      );
    },
  );

  test(
    'T-E2E-ndm-13 the coldStart trap is a reboot event of the device; its traps link lists the device traps = the answer',
    { annotation: [REQ] },
    async ({ page, seed }) => {
      const firewall = manifestDevice(seed, 'firewall');
      const range = trapRange(seed);
      const events = await expectEventsTab(page, firewall, range);
      const reboot = events.find((e) => e.type === 'reboot');
      expect(reboot, 'a reboot event from the coldStart trap').toBeDefined();
      expect(reboot?.detail).toBe('coldStart trap');
      await expect(
        page.getByTestId('ndm-events').locator('tbody tr[data-type="reboot"]').first(),
      ).toBeVisible();
      // The traps link carries the device and the range.
      const listed = answerOf(
        page,
        '/api/v1/network/traps',
        (q) => q.get('device') === firewall.entity_id,
      );
      await page.getByTestId('ndm-device-traps-link').click();
      await expect
        .poll(() => new URL(page.url()).searchParams.get('device'))
        .toBe(firewall.entity_id);
      const traps = await dataOf<NetworkTrap[]>(await listed);
      expect(traps.length).toBeGreaterThan(0);
      expect(traps.every((trap) => trap.device_entity_id === firewall.entity_id)).toBe(true);
      await expectTrapRows(page, traps);
    },
  );

  test(
    'T-E2E-ndm-14 a trap opens with its varbinds = the trap answer; the enterprise varbind is text',
    { annotation: [REQ, SEC] },
    async ({ page, seed }) => {
      const firewall = manifestDevice(seed, 'firewall');
      const { traps } = await openTraps(page, seed, `&device=${firewall.entity_id}`);
      const enterprise = traps.find((trap) => trap.trap_oid === TRAP_OIDS.enterprise);
      expect(enterprise, 'the enterprise trap of the seed').toBeDefined();
      if (enterprise === undefined) return;
      const detail = await openTrapDetail(page, enterprise);
      const text = detail.varbinds.find((v) => v.oid === TRAP_OIDS.enterpriseText);
      expect(String(text?.value), 'trap_varbinds plain (seed privacy setting)').toBe(
        XSS_TRAP_PAYLOAD,
      );
      await expect(page.getByTestId('ndm-trap-varbinds')).toContainText(XSS_TRAP_PAYLOAD);
      await expectNoInjection(page, 'trap detail');
    },
  );

  test(
    'T-SEC-120a (E2E) the XSS device strings are text on the list, device tabs and interface page',
    { annotation: [REQ, SEC] },
    async ({ page, seed }) => {
      test.setTimeout(3 * MINUTE);
      await expectDeviceStringsAsText(page, seed, 'viewer');
    },
  );
});

test.describe('network device screens as an administrator (ADR-0011 C-307)', () => {
  test.use({ role: 'admin' });

  test(
    'T-E2E-ndm-3 the interfaces tab = the interfaces answer; an administrator edits the expected speed of each row',
    { annotation: [REQ] },
    async ({ page, seed }) => {
      await expectInterfacesTab(page, manifestDevice(seed, 'router'), 'admin');
      await expectInterfacesTab(page, manifestDevice(seed, 'firewall'), 'admin');
    },
  );

  test(
    'T-E2E-ndm-8 (admin) the settings tab names the credential the device uses',
    { annotation: [REQ] },
    async ({ page, seed }) => {
      for (const key of ['router', 'firewall', 'xss'] as const) {
        await expectSettingsTab(page, manifestDevice(seed, key));
      }
      await expect(page.getByTestId('ndm-device-tab-settings')).toBeVisible();
    },
  );

  test(
    'T-E2E-ndm-15 unmatched traps are for administrators: the toggle lists the unknown sender; a viewer is refused',
    { annotation: [REQ, SEC] },
    async ({ page, seed, apiAs }) => {
      const traps = manifestTraps(seed);
      expect(traps.unmatched_source, 'the setup sent one trap from no device').not.toBeNull();
      const range = trapRange(seed);
      await openTraps(page, seed);
      await expect(page.getByTestId('ndm-traps-listener')).toBeVisible();
      const unmatched = answerOf(
        page,
        '/api/v1/network/traps',
        (q) => q.get('unmatched') === 'true',
      );
      await page.getByTestId('ndm-traps-unmatched').click();
      const rows = await dataOf<NetworkTrap[]>(await unmatched);
      expect(rows.every((trap) => trap.match_method === 'unmatched')).toBe(true);
      expect(rows.map((trap) => trap.source)).toContain(traps.unmatched_source);
      await expectTrapRows(page, rows);
      const viewer = await apiAs('viewer');
      const refused = await viewer.request('GET', '/network/traps', {
        query: { from: range.from, to: range.to, unmatched: 'true' },
        expect: [403],
      });
      expect(refused.status).toBe(403);
      const seenByViewer = await viewer.data<NetworkTrap[]>('/network/traps', range);
      expect(seenByViewer.some((trap) => trap.match_method === 'unmatched')).toBe(false);
      const seenByAdmin = await (await apiAs('admin')).data<NetworkTrap[]>('/network/traps', range);
      expect(seenByAdmin.some((trap) => trap.source === traps.unmatched_source)).toBe(true);
    },
  );
});

interface AlertRule {
  readonly rule_id: string;
  readonly template_key: string | null;
}

interface AlertEvent {
  readonly event_id: string;
  readonly ts: string;
  readonly state: string;
  readonly rule: { readonly id: string };
  readonly group: Readonly<Record<string, string>> | null;
  readonly inhibited_by: { readonly event_id: string; readonly rule_id: string | null } | null;
}

test.describe.serial('network device alerts (ADR-0011 C-307, docs/24 §10)', () => {
  test.use({ role: 'admin' });
  test.skip(IN_CONTAINER, 'docker pause needs the Docker CLI, which the e2e:docker image has not');

  const rules = { down: '', unresponsive: '' };
  let pausedAt = 0;
  let downFiring: AlertEvent | null = null;

  test.afterAll(async ({ seed }) => {
    // Whatever failed, the device answers again for the specs after this one.
    await docker(['unpause', manifestDevice(seed, 'xss').container], { allowFailure: true });
  });

  const eventsOf = async (api: ApiSession, rule: string, device: string): Promise<AlertEvent[]> =>
    (
      await api.data<AlertEvent[]>('/alerts/events', {
        from: new Date(pausedAt - MINUTE).toISOString(),
        to: new Date(Date.now() + MINUTE).toISOString(),
        rule,
        limit: 200,
      })
    ).filter((e) => Object.values(e.group ?? {}).includes(device));

  test(
    'T-E2E-ndm-16 the XSS device paused: device_down FIRING for it, the device down on the screens = the API',
    { annotation: [REQ] },
    async ({ page, seed, apiAs }) => {
      test.setTimeout(10 * MINUTE);
      const admin = await apiAs('admin');
      const xss = manifestDevice(seed, 'xss');
      await admin.request('POST', '/admin/network/recommended-rules/apply', {
        body: { keys: ['ndm_device_down', 'ndm_snmp_unresponsive'] },
        expect: [200, 201],
      });
      const all = await admin.data<AlertRule[]>('/alerts/rules');
      rules.down = all.find((r) => r.template_key === 'ndm_device_down')?.rule_id ?? '';
      rules.unresponsive =
        all.find((r) => r.template_key === 'ndm_snmp_unresponsive')?.rule_id ?? '';
      expect(
        [rules.down !== '', rules.unresponsive !== ''],
        'the recommended rules exist (a deleted one is not created again: use a new stack)',
      ).toEqual([true, true]);
      pausedAt = Date.now();
      await docker(['pause', xss.container]);
      await expect
        .poll(
          async () =>
            (await eventsOf(admin, rules.down, xss.name)).find((e) => e.state === 'FIRING') ?? null,
          { timeout: 8 * MINUTE, intervals: [10_000] },
        )
        .not.toBeNull();
      downFiring =
        (await eventsOf(admin, rules.down, xss.name)).find((e) => e.state === 'FIRING') ?? null;
      const detail = await admin.data<NetworkDeviceDetail>(`/network/devices/${xss.entity_id}`);
      expect(detail.device.state, 'ping off and no SNMP answer: down').toBe('down');
      const answers = await openDevice(page, xss.entity_id);
      await expectDeviceHeader(page, answers);
      expect(answers.detail.device.state).toBe('down');
      const list = await openNetworkList(page);
      const summary = await list.summary.first;
      list.summary.stop();
      list.devices.stop();
      expect(summary.down_devices.map((d) => d.entity_id)).toContain(xss.entity_id);
      await expect(page.getByTestId('ndm-down-now')).toContainText(xss.name);
    },
  );

  test(
    'T-E2E-ndm-17 snmp_unresponsive of the same device fires held by its device_down (inhibited_by)',
    { annotation: [REQ] },
    async ({ page, seed, apiAs }) => {
      test.setTimeout(10 * MINUTE);
      expect(downFiring, 'T-E2E-ndm-16 saw device_down fire').not.toBeNull();
      const admin = await apiAs('admin');
      const xss = manifestDevice(seed, 'xss');
      await expect
        .poll(
          async () =>
            (await eventsOf(admin, rules.unresponsive, xss.name)).find(
              (e) => e.state === 'FIRING',
            ) ?? null,
          { timeout: 8 * MINUTE, intervals: [10_000] },
        )
        .not.toBeNull();
      const held = (await eventsOf(admin, rules.unresponsive, xss.name)).find(
        (e) => e.state === 'FIRING',
      );
      expect(held?.inhibited_by?.rule_id, 'held by the device_down rule').toBe(rules.down);
      const downEvents = await eventsOf(admin, rules.down, xss.name);
      expect(
        downEvents.map((e) => e.event_id),
        'held by an event of the same device',
      ).toContain(held?.inhibited_by?.event_id);
      // While held, the device page still says down = the API.
      const answers = await openDevice(page, xss.entity_id);
      await expectDeviceHeader(page, answers);
      expect(answers.detail.device.state).toBe('down');
    },
  );

  test(
    'T-E2E-ndm-18 the device answers again: device_down RESOLVED and the device up on the screen = the API',
    { annotation: [REQ] },
    async ({ page, seed, apiAs }) => {
      test.setTimeout(10 * MINUTE);
      const admin = await apiAs('admin');
      const xss = manifestDevice(seed, 'xss');
      await docker(['unpause', xss.container]);
      await expect
        .poll(
          async () =>
            (await eventsOf(admin, rules.down, xss.name)).some((e) => e.state === 'RESOLVED'),
          { timeout: 8 * MINUTE, intervals: [10_000] },
        )
        .toBe(true);
      await expect
        .poll(
          async () =>
            (await admin.data<NetworkDeviceDetail>(`/network/devices/${xss.entity_id}`)).device
              .state,
          { timeout: 2 * MINUTE, intervals: [5_000] },
        )
        .toBe('up');
      const answers = await openDevice(page, xss.entity_id);
      await expectDeviceHeader(page, answers);
      expect(answers.detail.device.state).toBe('up');
    },
  );
});
