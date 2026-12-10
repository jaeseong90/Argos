// SPDX-License-Identifier: Apache-2.0
//
// The network area (ADR-0011 C-327, docs/26 chapter 3) end to end on the real stack: what the
// screen shows is what the API answers to the same question. The devices are the snmpsim
// containers of the stack seed (e2e/stack/seed/ndmDevices.ts, manifest `ndm`).
//
// - T-E2E-netarea-1: the overview's tiles = GET /network/overview of the page, the device count =
//   the summary's question; the problem devices are its rows.
// - T-E2E-netarea-2: the device list grouped by type holds every row of the device answer; the
//   interfaces of every device = the interfaces answer, with each seeded device's first interface.
// - T-E2E-netarea-3: the events stream = the events answer in its order, its counts = the stats
//   answer; the trap source lists the seed's traps.
// - T-E2E-netarea-4: the response time ranking = its answer in its order.
// - T-E2E-netarea-5: one device's context band = the context answer; its connection tab asks the
//   device's impact.
// - T-E2E-netarea-6: the earlier addresses open their new screens; at 1366×768 the side menu lists
//   the seven screens without scrolling and the screens do not scroll sideways; the menu opens
//   each screen of the area.
// The data-driven items of the same screens are required/network-area.yaml
// (T-E2E-network-area-1 ..).
import { expect, test } from '../fixtures/stack';
import { expectShell } from '../fixtures/ui';
import { menuTo } from '../required/checks';
import {
  netAreaDeviceContext,
  netAreaDeviceGroups,
  netAreaEvents,
  netAreaInterfaces,
  netAreaMenuFits,
  netAreaOverviewTiles,
  netAreaRankings,
  netAreaRedirects,
} from '../required/networkAreaChecks';

const REQ = { type: 'req', description: 'C-327' };
const SEC = { type: 'req', description: 'SEC-135' };

test.describe('network area (ADR-0011 C-327)', () => {
  test(
    'T-E2E-netarea-1 the overview tiles are the overview answer; the device count is the summary',
    { annotation: [REQ, SEC] },
    async ({ page, seed, apiAs }) => {
      await netAreaOverviewTiles({ page, seed, apiAs, role: 'viewer' });
    },
  );

  test(
    'T-E2E-netarea-2 devices grouped by type and the interfaces of every device are their answers',
    { annotation: [REQ, SEC] },
    async ({ page, seed, apiAs }) => {
      await netAreaDeviceGroups({ page, seed, apiAs, role: 'viewer' });
      await netAreaInterfaces({ page, seed, apiAs, role: 'viewer' });
    },
  );

  test(
    'T-E2E-netarea-3 the merged events and their counts are the events and stats answers',
    { annotation: [REQ, SEC] },
    async ({ page, seed, apiAs }) => {
      await netAreaEvents({ page, seed, apiAs, role: 'viewer' });
    },
  );

  test(
    'T-E2E-netarea-4 the response time ranking is its answer in its order',
    { annotation: [REQ, SEC] },
    async ({ page, seed, apiAs }) => {
      await netAreaRankings({ page, seed, apiAs, role: 'viewer' });
    },
  );

  test(
    'T-E2E-netarea-5 the device context band is the context answer; connection asks the impact',
    { annotation: [REQ] },
    async ({ page, seed, apiAs }) => {
      await netAreaDeviceContext({ page, seed, apiAs, role: 'viewer' });
    },
  );

  test(
    'T-E2E-netarea-6 earlier addresses, the area menu at 1366×768 without scrolling, menu to each screen',
    { annotation: [REQ] },
    async ({ page, seed, apiAs }) => {
      await netAreaRedirects({ page, seed, apiAs, role: 'viewer' });
      await netAreaMenuFits({ page, seed, apiAs, role: 'viewer' });
      await page.goto('/network');
      await expectShell(page);
      await menuTo(page, 'network-devices', '/network/devices');
      await expect(page.getByTestId('ndm-list-page')).toBeVisible();
      await menuTo(page, 'network-interfaces', '/network/interfaces');
      await expect(page.getByTestId('netarea-interfaces')).toBeVisible();
      await menuTo(page, 'network-events', '/network/events');
      await expect(page.getByTestId('netarea-events')).toBeVisible();
      await menuTo(page, 'network-performance', '/network/performance');
      await expect(page.getByTestId('netarea-performance')).toBeVisible();
      await menuTo(page, 'network', '/network');
      await expect(page.getByTestId('netarea-overview')).toBeVisible();
    },
  );
});
