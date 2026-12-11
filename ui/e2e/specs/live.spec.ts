// SPDX-License-Identifier: Apache-2.0
//
// The live console on the seeded stack (docs/15 §9.24, ADR-0011 C-329) and the administrator's
// menu setting (docs/15 §3.3, C-332). Values on the page are compared with the answers the page
// received from the real server (GET /overview, GET /live/pulse) and, in server mode, with the real
// `pulse` push frames; the stub-mode tests push typed windows to check the equalizer, the drawer
// and the stale badge without depending on the seed's live traffic.
//
//   T-E2E-live-1  "/" opens /live at 1366x768 without page scroll; the default choice (busiest
//                 visible applications, at most 12) is the REST fill and the subscription
//   T-E2E-live-2  pushed windows draw the equalizer bars by elapsed band; no push for > 10 s
//                 shows the stale badge
//   T-E2E-live-3  (wsMode server) the real server pushes `pulse` windows of the chosen apps
//   T-E2E-live-4  a bar opens the instance's running transactions in a drawer; Esc closes it
//                 and the focus goes back to the bar
//   T-E2E-live-5  ?kiosk=1 at 1920x1080: the wall layout without the shell or page scroll
//   T-E2E-live-6  theme "system" opens the console dark; the overview is light again
//   T-E2E-live-7  the menu setting hides an area and a screen for everyone, the hidden screen
//                 still opens with its note, Beta shows on the network screens; restored after
//   T-E2E-live-8  the `apps` key chooses the applications; the line mode is URL state
import type { Page, Response } from '@playwright/test';

import { expect, test } from '../fixtures/stack';
import { expectShell, expectUrl, horizontalOverflow } from '../fixtures/ui';
import type { RecordedServerFrame } from '../fixtures/ws';

const LIVE = { type: 'req', description: 'F-U17' };
const C329 = { type: 'req', description: 'C-329' };
const C332 = { type: 'req', description: 'C-332' };

interface OverviewRow {
  readonly app_id: number;
  readonly tps: number | null;
}

/** The ids of the subscription `pulse` params. */
function pulseApps(params: Readonly<Record<string, unknown>>): number[] {
  const apps = params.apps;
  return Array.isArray(apps) ? apps.map(Number) : [];
}

/** The `app` parameters of a GET /live/pulse request, in order. */
function pulseRequestApps(response: Response): number[] {
  return new URL(response.url()).searchParams.getAll('app').map(Number);
}

function isPulse(response: Response): boolean {
  return new URL(response.url()).pathname.endsWith('/api/v1/live/pulse');
}

function isOverview(response: Response): boolean {
  return new URL(response.url()).pathname.endsWith('/api/v1/overview');
}

async function noPageScroll(page: Page): Promise<void> {
  const size = await page.evaluate(() => ({
    scrollHeight: document.documentElement.scrollHeight,
    clientHeight: document.documentElement.clientHeight,
  }));
  expect(size.scrollHeight, 'no vertical page scroll').toBeLessThanOrEqual(size.clientHeight);
  const overflow = await horizontalOverflow(page);
  expect(overflow.scrollWidth, 'no horizontal page scroll').toBeLessThanOrEqual(
    overflow.clientWidth,
  );
}

/** A window that ends now with one instance of `appId` and the given elapsed times. */
function window(appId: number, instanceId: number, elapsed: readonly number[]) {
  return {
    window_end: new Date(Math.floor(Date.now() / 1000) * 1000).toISOString(),
    apps: [
      {
        app_id: appId,
        count: 12,
        tps: 12,
        avg_ms: 140,
        error_count: 1,
        active: elapsed.length,
        instances: [
          {
            instance_id: instanceId,
            count: 12,
            avg_ms: 140,
            error_count: 1,
            active: elapsed.length,
            active_elapsed_ms: [...elapsed],
            active_truncated: false,
            active_at: new Date().toISOString(),
            state: 'UP',
          },
        ],
      },
    ],
  };
}

test(
  'T-E2E-live-1 "/" opens the live console at 1366x768 without page scroll; the busiest applications are the REST fill and the subscription',
  { annotation: [LIVE, C329] },
  async ({ page, ws }) => {
    const overview = page.waitForResponse(isOverview);
    const pulse = page.waitForResponse(isPulse);
    await page.goto('/');
    await expectShell(page);
    await expectUrl(page, (s) => s.path === '/live', '"/" opens /live');
    await expect(page.getByTestId('live-grid')).toHaveAttribute('data-layout', 'standard');
    const rows = ((await (await overview).json()) as { data: { apps: OverviewRow[] } }).data.apps;
    const fill = await pulse;
    expect(fill.status()).toBe(200);
    const chosen = pulseRequestApps(fill);
    // At most 12, all visible, in TPS order (the busiest first).
    expect(chosen.length).toBe(Math.min(12, rows.length));
    const tps = (id: number) => rows.find((r) => r.app_id === id)?.tps ?? -1;
    for (let i = 1; i < chosen.length; i += 1) {
      expect(tps(chosen[i - 1] ?? 0)).toBeGreaterThanOrEqual(tps(chosen[i] ?? 0));
    }
    expect(new URL(fill.url()).searchParams.get('seconds')).toBe('600');
    // The same applications are subscribed and listed in the status strip.
    const sub = await ws.waitForSubscription('pulse');
    expect(pulseApps(sub.params)).toEqual(chosen);
    const strip = page.getByTestId('live-strip');
    const shown = await strip
      .locator('[data-testid^="live-strip-"][data-worst]')
      .evaluateAll((items) =>
        items.map((item) => Number((item.getAttribute('data-testid') ?? '').split('-').pop())),
      );
    expect([...shown].sort((a, b) => a - b)).toEqual([...chosen].sort((a, b) => a - b));
    // The live XLog shows every chosen application.
    await expect(page.getByTestId('live-xlog')).toHaveAttribute('data-apps', chosen.join(','));
    for (const metric of ['tps', 'avg', 'errors', 'active']) {
      await expect(page.getByTestId(`live-line-${metric}`)).toBeVisible();
    }
    await noPageScroll(page);
  },
);

test(
  'T-E2E-live-2 pushed windows draw the equalizer bars by elapsed band; no push for more than 10 s shows the stale badge',
  { annotation: [LIVE, C329] },
  async ({ page, ws, seed }) => {
    const app = seed.apps.find((a) => a.app_id === seed.primary_app_id);
    const instance = app?.instances[0];
    test.skip(instance === undefined, 'the seed has no instance of the primary application');
    await page.goto(`/live?apps=${String(seed.primary_app_id)}`);
    await expectShell(page);
    const sub = await ws.waitForSubscription('pulse');
    expect(pulseApps(sub.params)).toEqual([seed.primary_app_id]);
    const id = instance?.instance_id ?? 0;
    // Default thresholds 1/3/8 s: 9.5 s, 4 s, 2 s and 0.2 s → one per band.
    expect(ws.push('pulse', window(seed.primary_app_id, id, [9500, 4000, 2000, 200]))).toBe(1);
    const bar = page.getByTestId(`live-eq-bar-${String(id)}`);
    await expect(bar).toHaveAttribute('data-buckets', '1,1,1,1');
    await expect(page.getByTestId(`live-eq-count-${String(id)}`)).toHaveText('4');
    await expect(page.getByTestId('live-stale')).toHaveCount(0);
    // No more pushes: stale after 10 s.
    await expect(page.getByTestId('live-stale')).toBeVisible({ timeout: 20_000 });
  },
);

test.describe('live console with the real server socket', () => {
  test.use({ wsMode: 'server' });

  test(
    'T-E2E-live-3 the real server pushes one `pulse` window per second for the chosen applications',
    { annotation: [LIVE, C329] },
    async ({ page, ws, seed }) => {
      await page.goto(`/live?apps=${String(seed.traffic.app_id)}`);
      await expectShell(page);
      const sub = await ws.waitForSubscription('pulse');
      expect(pulseApps(sub.params)).toEqual([seed.traffic.app_id]);
      const isPulsePush = (f: RecordedServerFrame) =>
        f.frame?.op === 'push' && f.frame.topic === 'pulse';
      const end = (f: RecordedServerFrame) =>
        Date.parse(String((f.frame as { data?: { window_end?: string } }).data?.window_end));
      const first = await ws.waitForServerFrame(isPulsePush, 10_000, 'a pulse push');
      const second = await ws.waitForServerFrame(
        (f) => isPulsePush(f) && end(f) > end(first),
        5_000,
        'the next pulse window',
      );
      // One window per second: the next one ends one second later.
      expect(end(second) - end(first)).toBeGreaterThanOrEqual(1000);
      for (const frame of [first, second]) {
        const apps = (frame.frame as { data?: { apps?: { app_id: number }[] } }).data?.apps ?? [];
        expect(apps.every((a) => a.app_id === seed.traffic.app_id)).toBe(true);
      }
    },
  );
});

test(
  'T-E2E-live-4 a bar opens the running transactions of its instance in a drawer; Esc closes it and the focus returns',
  { annotation: [LIVE, C329] },
  async ({ page, ws, seed }) => {
    const instance = seed.apps.find((a) => a.app_id === seed.primary_app_id)?.instances[0];
    test.skip(instance === undefined, 'the seed has no instance of the primary application');
    const id = instance?.instance_id ?? 0;
    await page.goto(`/live?apps=${String(seed.primary_app_id)}`);
    await expectShell(page);
    await ws.waitForSubscription('pulse');
    ws.push('pulse', window(seed.primary_app_id, id, [5000, 100]));
    const open = page.getByTestId(`live-eq-open-${String(id)}`);
    await open.click();
    const drawer = page.getByTestId('live-drawer');
    await expect(drawer).toBeVisible();
    await expect(drawer).toHaveAttribute('role', 'dialog');
    await expect(drawer).toHaveAttribute('data-instance', String(id));
    const link = page.getByTestId('live-drawer-active-link');
    await expect(link).toHaveAttribute(
      'href',
      new RegExp(`^/apps/${String(seed.primary_app_id)}/active\\?`),
    );
    await page.keyboard.press('Escape');
    await expect(drawer).toHaveCount(0);
    await expect(open).toBeFocused();
  },
);

test(
  'T-E2E-live-5 ?kiosk=1 at 1920x1080: the wall layout without the shell and without page scroll',
  { annotation: [LIVE, C329, { type: 'req', description: 'F-U21' }] },
  async ({ page }) => {
    await page.setViewportSize({ width: 1920, height: 1080 });
    await page.goto('/live?kiosk=1');
    await expect(page.getByTestId('live-grid')).toHaveAttribute('data-layout', 'wall');
    await expect(page.getByTestId('side-menu')).toHaveCount(0);
    await expect(page.getByTestId('topbar')).toHaveCount(0);
    await noPageScroll(page);
  },
);

test(
  'T-E2E-live-6 with the theme preference "system" the console opens dark and the overview is light again',
  { annotation: [LIVE, C329] },
  async ({ page }) => {
    // The context's colour scheme is light (playwright.config.ts): "system" would be light.
    await page.goto('/live');
    await expectShell(page);
    await expect(page.locator('html')).toHaveAttribute('data-theme', 'dark');
    await page.goto('/overview');
    await expectShell(page);
    await expect(page.locator('html')).toHaveAttribute('data-theme', 'light');
  },
);

test(
  'T-E2E-live-7 the menu setting hides an area and a screen for everyone; the hidden screen still opens with a note; Beta on the network screens',
  { annotation: [C332, { type: 'req', description: 'SEC-49' }] },
  async ({ page, apiAs }) => {
    const admin = await apiAs('admin');
    const before = await admin.data<{ hidden_areas: string[]; hidden_screens: string[] }>(
      '/ui/menu',
    );
    try {
      await admin.request('PUT', '/admin/ui/menu', {
        body: { hidden_areas: ['logs'], hidden_screens: ['alerts'] },
        expect: [200],
      });
      // Not hideable: the live console (the server refuses, the UI never sends it).
      await admin.request('PUT', '/admin/ui/menu', {
        body: { hidden_areas: [], hidden_screens: ['live'] },
        expect: [400],
      });
      await page.goto('/live');
      await expectShell(page);
      const menu = page.getByTestId('side-menu');
      await expect(menu.locator('[data-area="logs"]')).toHaveCount(0);
      await expect(page.getByTestId('side-menu-alerts')).toHaveCount(0);
      await expect(page.getByTestId('side-menu-live')).toBeVisible();
      // Beta on the network screens (the server's beta list).
      await expect(page.getByTestId('side-menu-network-beta')).toHaveCount(1);
      // The hidden screen still opens by its address, with the note.
      await page.goto('/alerts');
      await expectShell(page);
      await expect(page.getByTestId('route-hidden-note')).toBeVisible();
      await expect(page.getByTestId('route-forbidden')).toHaveCount(0);
    } finally {
      await admin.request('PUT', '/admin/ui/menu', {
        body: { hidden_areas: before.hidden_areas, hidden_screens: before.hidden_screens },
        expect: [200],
      });
    }
  },
);

test(
  'T-E2E-live-8 the `apps` key chooses the applications and the line mode is URL state',
  { annotation: [LIVE, C329, { type: 'req', description: 'F-U14' }] },
  async ({ page, seed, ws }) => {
    const ids = [seed.secondary_app_id, seed.primary_app_id];
    const pulse = page.waitForResponse(isPulse);
    await page.goto(`/live?apps=${ids.join(',')}`);
    await expectShell(page);
    expect(pulseRequestApps(await pulse)).toEqual(ids);
    expect(pulseApps((await ws.waitForSubscription('pulse')).params)).toEqual(ids);
    await page.getByTestId('live-lines-total').click();
    await expectUrl(page, (s) => s.params.get('lines') === 'total', 'lines=total in the URL');
    await page.reload();
    await expectShell(page);
    await expect(page.getByTestId('live-lines-total')).toHaveAttribute('aria-checked', 'true');
  },
);
