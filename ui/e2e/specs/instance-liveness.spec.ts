// SPDX-License-Identifier: Apache-2.0
//
// Instance down detection on the real stack (ADR-0011 C-320/C-321, docs/12 §4.2, docs/15 §6.4,
// docs/18 A.28 T-E2E-instance-liveness-1~4):
//
// - T-E2E-instance-liveness-1 (and T-SV-398a, the real agent and the real server end to end):
//   shop-boot3 with the stack's agent for an application of this file's own (`jp0-live-<run>`,
//   env e2e, token issued through the API) is killed without a Bye (SIGKILL; on Windows the
//   process ends at once). The server marks the stream end at once: the API reports STALE with
//   state_cause stream_closed, the open dashboard tile turns "Suspected down" from the real
//   counter push, and DOWN follows 15 s after the stream end (down-after-close), within 20 s of
//   the kill. A `[jp0-liveness]` line records the times (shared machine: INVALID reference).
// - T-E2E-instance-liveness-2: the seed's collection outage (e2e/stack/seed/outage.ts) froze the
//   traffic agent's gRPC path: the API reported STALE ("Suspected down") within the 12 s of
//   suspect-after plus the sweep and the seed's poll, and the state event says heartbeat_missed.
// - T-E2E-instance-liveness-3: BUSY from a counter push of the WebSocket stub turns the tile
//   "Busy" with the hourglass; a pause of GET /dashboard (`pauses[]`, rewritten by the test) is a
//   purple-hatched band with its own legend, apart from the collection outages.
// - T-E2E-instance-liveness-4 is the updated T-E2E-dashboard-5 (required/dashboard.yaml 2.3-3: the
//   tile label "Suspected down", required/dashboardChecks.ts STATE_LABELS).
//
// Without a host JVM (e2e:docker) test 1 is skipped with the reason.
import { t } from '../fixtures/i18n';
import { expect, test } from '../fixtures/stack';
import {
  createApp,
  deleteAppQuietly,
  issueToken,
  ownShopProblem,
  runSuffix,
  startOwnShop,
  writeTokenFile,
  type OwnShop,
} from '../required/adminChecks';
import type { ApiSession } from '../stack/api';
import { sleep } from '../stack/wait';

const LIVENESS = { type: 'req', description: 'F-S28' };
const MINUTE = 60_000;
const HOUR = 60 * MINUTE;

/** The server's sweep of the liveness rules (docs/12 §4.2: once a second). */
const SWEEP_MS = 1_000;
/** The counter push period of the dashboard (docs/14 §5.3: every 5 s). */
const PUSH_MS = 5_000;
/**
 * "At once" for a stream end (C-320): the OS closes the killed process's socket, the server's
 * stream callback marks STALE; the bound leaves room for the kill itself and the API poll.
 */
const STALE_AT_ONCE_MS = 5_000;
/** The product bound of C-320: DOWN within 20 s. */
const DOWN_WITHIN_MS = 20_000;
/** down-after-close (docs/12 §4.2 default 15 s), less the sweep for the poll granularity. */
const DOWN_AFTER_CLOSE_MIN_MS = 15_000 - SWEEP_MS;
/** suspect-after (docs/12 §4.2 default 12 s). */
const SUSPECT_AFTER_MS = 12_000;
/** The seed's poll of the instance state (seed/outage.ts default pollMs) and one API answer. */
const SEED_POLL_MS = 2_000;
const API_SLACK_MS = 1_000;

const STALE_LABEL = /^(Suspected down|다운 의심)$/;
const DOWN_LABEL = /^(Down|장애)$/;
const BUSY_LABEL = /^(Busy|바쁨)$/;

function req(...ids: string[]): { type: string; description: string }[] {
  return [LIVENESS, ...ids.map((description) => ({ type: 'req', description }))];
}

interface ApiInstanceRow {
  instance_id: number;
  name: string;
  state: string;
  state_cause?: string | null;
}

interface Seen {
  readonly at: number;
  readonly cause: string | null;
}

/**
 * Polls GET /apps/{appId}/instances every 250 ms and keeps the first time the instance was seen
 * in each state, with its state_cause.
 */
function watchStates(
  api: ApiSession,
  appId: number,
  instanceId: number,
): { seen: Map<string, Seen>; stop(): Promise<void> } {
  const seen = new Map<string, Seen>();
  const control = { running: true };
  const loop = (async () => {
    while (control.running) {
      try {
        const rows = await api.data<ApiInstanceRow[]>(`/apps/${String(appId)}/instances`);
        const row = rows.find((r) => r.instance_id === instanceId);
        if (row !== undefined && !seen.has(row.state)) {
          seen.set(row.state, { at: Date.now(), cause: row.state_cause ?? null });
        }
      } catch {
        // One failed read is not this test's subject; the next poll follows.
      }
      await sleep(250);
    }
  })();
  return {
    seen,
    async stop() {
      control.running = false;
      await loop;
    },
  };
}

test.describe('a real agent killed without a Bye (real WebSocket server)', () => {
  test.use({ wsMode: 'server' });

  test(
    'T-E2E-instance-liveness-1, T-SV-398a a real agent killed without a Bye: the API and the open dashboard tile say "Suspected down" at once (stream_closed) and "Down" within 20 s',
    { annotation: req('C-320', 'C-321') },
    async ({ page, seed, apiAs, ws }, testInfo) => {
      const problem = ownShopProblem(seed.run_id);
      testInfo.skip(problem !== null, problem ?? '');
      testInfo.setTimeout(6 * MINUTE);
      const api = await apiAs('admin');
      const name = `jp0-live-${runSuffix(seed.run_id)}`;
      const app = await createApp(api, { name, env: 'e2e' });
      let shop: OwnShop | null = null;
      try {
        const issued = await issueToken(api, app.app_id);
        const tokenFile = writeTokenFile(seed.run_id, `${name}.token`, issued.token);
        shop = await startOwnShop(seed.run_id, api, app, tokenFile, name);
        const instanceId = shop.instanceId;

        await page.goto(`/apps/${String(app.app_id)}/dashboard?from=now-1h&live=1`);
        await ws.waitForSubscription('counter', 20_000);
        await expect(page.getByTestId('dashboard-page')).toHaveAttribute(
          'data-state',
          /^(ready|empty)$/,
          { timeout: 30_000 },
        );
        const tileEl = page.locator(
          `[data-testid="dashboard-instance-tile"][data-instance-id="${String(instanceId)}"]`,
        );
        const badge = tileEl.getByTestId('dashboard-instance-tile-status');
        await expect(tileEl).toHaveAttribute('data-state', /^(UP|WARN)$/, { timeout: 15_000 });

        const watcher = watchStates(api, app.app_id, instanceId);
        const killedAt = Date.now();
        shop.shop.child.kill('SIGKILL');
        let screenStaleMs = Number.NaN;
        let screenDownMs = Number.NaN;
        try {
          await expect(tileEl).toHaveAttribute('data-state', 'STALE', {
            timeout: STALE_AT_ONCE_MS + PUSH_MS + 5_000,
          });
          screenStaleMs = Date.now() - killedAt;
          await expect(badge.locator('.status-badge__label')).toHaveText(STALE_LABEL);
          await expect(tileEl).toHaveAttribute('data-state', 'DOWN', { timeout: 30_000 });
          screenDownMs = Date.now() - killedAt;
          await expect(badge.locator('.status-badge__label')).toHaveText(DOWN_LABEL);
          await expect
            .poll(() => watcher.seen.has('DOWN'), { message: 'the API reports DOWN' })
            .toBe(true);
        } finally {
          await watcher.stop();
        }
        const stale = watcher.seen.get('STALE');
        const down = watcher.seen.get('DOWN');
        const apiStaleMs = stale === undefined ? Number.NaN : stale.at - killedAt;
        const apiDownMs = down === undefined ? Number.NaN : down.at - killedAt;
        const line = `[jp0-liveness] scenario=e2e_kill api_stale_ms=${String(apiStaleMs)} api_down_ms=${String(apiDownMs)} screen_stale_ms=${String(screenStaleMs)} screen_down_ms=${String(screenDownMs)} (shared machine: INVALID reference)`;
        console.log(line);
        testInfo.annotations.push({ type: 'jp0-liveness', description: line });

        expect(stale, 'the API reported STALE between UP and DOWN').toBeDefined();
        expect(down, 'the API reported DOWN').toBeDefined();
        expect(stale?.cause, 'STALE cause: the stream ended without a Bye').toBe('stream_closed');
        expect(down?.cause, 'DOWN cause: no reconnect after the stream end').toBe('stream_closed');
        expect(apiStaleMs, 'STALE at once after the kill (C-320)').toBeLessThanOrEqual(
          STALE_AT_ONCE_MS,
        );
        expect(apiDownMs, 'DOWN within 20 s of the kill (C-320)').toBeLessThanOrEqual(
          DOWN_WITHIN_MS,
        );
        expect(
          apiDownMs - apiStaleMs,
          'DOWN no earlier than down-after-close (15 s) after the stream end',
        ).toBeGreaterThanOrEqual(DOWN_AFTER_CLOSE_MIN_MS);
        // T-SV-398a: DOWN 15 s after the stream end, within one sweep and one API poll.
        expect(
          apiDownMs - apiStaleMs,
          'DOWN at down-after-close (15 s) after the stream end',
        ).toBeLessThanOrEqual(15_000 + SWEEP_MS + API_SLACK_MS);
        expect(screenStaleMs, 'the open tile within one counter push of STALE').toBeLessThanOrEqual(
          STALE_AT_ONCE_MS + PUSH_MS,
        );
        expect(screenDownMs, 'the open tile within one counter push of DOWN').toBeLessThanOrEqual(
          DOWN_WITHIN_MS + PUSH_MS,
        );

        // The instance screen opened afterwards: DOWN with the cause in the badge's description.
        await page.goto(`/apps/${String(app.app_id)}/instances/${String(instanceId)}`);
        const state = page.getByTestId('instance-meta-state');
        await expect(state).toHaveAttribute('data-status', 'DOWN', { timeout: 30_000 });
        await expect(state).toContainText(t('common:component.status.tooltip.downClosed'));
      } finally {
        await shop?.stop();
        await deleteAppQuietly(api, { app_id: app.app_id, name: String(app.name) }, testInfo);
      }
    },
  );
});

interface ApiEvent {
  event_id: string;
  ts: string;
  type: string;
  instance_id?: number | null;
  detail?: unknown;
}

/** The detail of a state event as an object (the API may carry it as a JSON string). */
function detailOf(event: ApiEvent): Record<string, unknown> {
  const raw = event.detail;
  if (typeof raw === 'string') {
    try {
      const parsed: unknown = JSON.parse(raw);
      return typeof parsed === 'object' && parsed !== null
        ? (parsed as Record<string, unknown>)
        : {};
    } catch {
      return {};
    }
  }
  return typeof raw === 'object' && raw !== null ? (raw as Record<string, unknown>) : {};
}

test(
  'T-E2E-instance-liveness-2 the seed froze the agent\'s gRPC path: the API reported "Suspected down" (STALE, heartbeat_missed) within suspect-after (12 s) of the cut',
  { annotation: req('C-320', 'C-321') },
  async ({ seed, apiAs }, testInfo) => {
    const recorded = seed.outage;
    if (recorded === null) {
      const why =
        seed.missing_optional.find((m) => m.category === 'outage')?.reason ?? 'no reason recorded';
      throw new Error(`the stack setup made no collection outage (manifest outage null): ${why}`);
    }
    const cutAt = Date.parse(recorded.cut_at);
    const cutToStaleMs = Date.parse(recorded.stale_seen_at) - cutAt;
    testInfo.annotations.push({
      type: 'jp0-liveness',
      description: `[jp0-liveness] scenario=e2e_seed_freeze cut_to_stale_ms=${String(cutToStaleMs)} (seed poll ${String(SEED_POLL_MS)} ms)`,
    });
    // The last heartbeat came at most one interval before the cut: STALE at most suspect-after
    // after the cut, plus the sweep, the seed's poll and one API answer (was 15 to 25 s with the
    // stack's former 20 s stale-after, ADR-0010 C-216 (1)).
    expect(cutToStaleMs).toBeLessThanOrEqual(
      SUSPECT_AFTER_MS + SWEEP_MS + SEED_POLL_MS + API_SLACK_MS,
    );
    const api = await apiAs('viewer');
    const events = await api.data<ApiEvent[]>(`/apps/${String(recorded.app_id)}/events`, {
      from: new Date(cutAt - MINUTE).toISOString(),
      to: new Date(Date.parse(recorded.up_seen_at) + MINUTE).toISOString(),
      type: ['state'],
    });
    const transitions = events
      .filter((e) => e.type === 'state' && e.instance_id === recorded.instance_id)
      .map(detailOf);
    const stale = transitions.find((d) => d.to === 'STALE');
    expect(stale, `a state event to STALE: ${JSON.stringify(transitions)}`).toBeDefined();
    expect(stale?.cause, 'no heartbeat through the frozen proxy').toBe('heartbeat_missed');
    expect(stale?.reasons).toEqual(['session_lost']);
  },
);

test(
  'T-E2E-instance-liveness-3 BUSY from a counter push (WebSocket stub) turns the tile "Busy" with the hourglass; a pause of GET /dashboard is a hatched band with its own legend, apart from the outages',
  { annotation: req('C-321') },
  async ({ page, seed, apiAs, ws }) => {
    const api = await apiAs('viewer');
    const appId = seed.primary_app_id;
    const hours = Math.ceil((Date.now() - Date.parse(seed.generator.range.start)) / HOUR) + 1;
    const now = Date.now();
    const rest = await api.data<{ instances: { instance_id: number; state: string }[] }>(
      `/apps/${String(appId)}/dashboard`,
      {
        from: new Date(now - hours * HOUR).toISOString(),
        to: new Date(now).toISOString(),
      },
    );
    const instance = rest.instances[0];
    expect(instance, 'an instance of the seed application on the dashboard').toBeDefined();
    if (instance === undefined) {
      return;
    }
    // A pause in the middle of the shown range, wide enough to draw (a tenth of it).
    const span = hours * HOUR;
    const pauseFrom = new Date(Math.floor((now - 0.4 * span) / 1000) * 1000);
    const pauseTo = new Date(Math.floor((now - 0.3 * span) / 1000) * 1000);
    await page.route(`**/api/v1/apps/${String(appId)}/dashboard?**`, async (route) => {
      const response = await route.fetch();
      const body = (await response.json()) as { data: Record<string, unknown> };
      body.data.pauses = [
        {
          instance_id: instance.instance_id,
          from: pauseFrom.toISOString(),
          to: pauseTo.toISOString(),
          cause: 'gc_pressure',
          max_pause_ms: 1800,
        },
      ];
      await route.fulfill({ response, json: body });
    });

    await page.goto(`/apps/${String(appId)}/dashboard?from=now-${String(hours)}h&live=1`);
    await ws.waitForSubscription('counter');
    await expect(page.getByTestId('dashboard-page')).toHaveAttribute('data-state', 'ready', {
      timeout: 30_000,
    });

    // The hatched band of the pause: its own test id, class and legend; never an outage band.
    const band = page.getByTestId('chart-pause').first();
    await expect(band).toHaveAttribute('data-from', String(pauseFrom.getTime()));
    await expect(band).toHaveAttribute('data-to', String(pauseTo.getTime()));
    await expect(band).toHaveClass(/chart-outage--pause/);
    expect(
      await band.evaluate((el) => getComputedStyle(el).backgroundImage),
      'a hatched (repeating gradient) band',
    ).toContain('repeating-linear-gradient');
    await expect(page.getByTestId('chart-pause-legend').first()).toHaveText(
      t('common:component.chart.pauses_one', 'en', { count: '1' }),
    );
    await expect(
      page.locator(`[data-testid="chart-outage"][data-from="${String(pauseFrom.getTime())}"]`),
    ).toHaveCount(0);

    // BUSY from the live push: the tile's badge says Busy with the hourglass.
    expect(
      ws.push('counter', {
        per_instance: [{ instance_id: instance.instance_id, active: null, state: 'BUSY' }],
      }),
      'counter subscriptions of the page',
    ).toBeGreaterThan(0);
    const tileEl = page.locator(
      `[data-testid="dashboard-instance-tile"][data-instance-id="${String(instance.instance_id)}"]`,
    );
    await expect(tileEl).toHaveAttribute('data-state', 'BUSY');
    const badge = tileEl.getByTestId('dashboard-instance-tile-status');
    await expect(badge).toHaveAttribute('data-status', 'BUSY');
    await expect(badge.locator('.status-badge__label')).toHaveText(BUSY_LABEL);
    await expect(badge.locator('.status-badge__hourglass')).toBeVisible();
  },
);

test(
  'T-E2E-instance-liveness-4 the state vocabulary of the instance tile on live pushes (WebSocket stub): STALE "Suspected down" (yellow), BUSY "Busy", DOWN "Down", an unknown value "Unknown" (the real STALE tile is T-E2E-dashboard-5)',
  { annotation: req('C-321', 'F-U01') },
  async ({ page, seed, apiAs, ws }) => {
    const api = await apiAs('viewer');
    const appId = seed.primary_app_id;
    const hours = Math.ceil((Date.now() - Date.parse(seed.generator.range.start)) / HOUR) + 1;
    const now = Date.now();
    const rest = await api.data<{ instances: { instance_id: number }[] }>(
      `/apps/${String(appId)}/dashboard`,
      { from: new Date(now - hours * HOUR).toISOString(), to: new Date(now).toISOString() },
    );
    const instance = rest.instances[0];
    expect(instance, 'an instance of the seed application on the dashboard').toBeDefined();
    if (instance === undefined) {
      return;
    }
    await page.goto(`/apps/${String(appId)}/dashboard?from=now-${String(hours)}h&live=1`);
    await ws.waitForSubscription('counter');
    await expect(page.getByTestId('dashboard-page')).toHaveAttribute('data-state', 'ready', {
      timeout: 30_000,
    });
    const tileEl = page.locator(
      `[data-testid="dashboard-instance-tile"][data-instance-id="${String(instance.instance_id)}"]`,
    );
    const badge = tileEl.getByTestId('dashboard-instance-tile-status');
    const cases: readonly { state: string; status: string; label: RegExp; tone: RegExp }[] = [
      { state: 'STALE', status: 'STALE', label: STALE_LABEL, tone: /status-badge--stale/ },
      { state: 'BUSY', status: 'BUSY', label: BUSY_LABEL, tone: /status-badge--busy/ },
      { state: 'DOWN', status: 'DOWN', label: DOWN_LABEL, tone: /status-badge--down/ },
      { state: 'PAUSED', status: 'UNKNOWN', label: /^(Unknown|알 수 없음)$/, tone: /--unknown/ },
    ];
    for (const c of cases) {
      expect(
        ws.push('counter', {
          per_instance: [{ instance_id: instance.instance_id, active: null, state: c.state }],
        }),
        'counter subscriptions of the page',
      ).toBeGreaterThan(0);
      await expect(badge, `pushed ${c.state}`).toHaveAttribute('data-status', c.status);
      await expect(badge, `pushed ${c.state}`).toHaveClass(c.tone);
      await expect(badge.locator('.status-badge__label'), `pushed ${c.state}`).toHaveText(c.label);
    }
  },
);
